/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.wow.migrate

import com.mongodb.MongoBulkWriteException
import com.mongodb.ServerAddress
import com.mongodb.bulk.BulkWriteError
import com.mongodb.bulk.BulkWriteResult
import com.mongodb.bulk.WriteConcernError
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.BulkWriteOptions
import com.mongodb.client.model.InsertOneModel
import com.mongodb.client.model.WriteModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.reservation.ReservationHold
import me.ahoo.wow.spi.reservation.ReservationRow
import me.ahoo.wow.spi.reservation.ReservationRow.Conf
import me.ahoo.wow.spi.reservation.ReservationRows
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import org.bson.BsonDocument
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Statement
import javax.sql.DataSource
import java.sql.Array as SqlArray

/**
 * Unit tests for page-level reservation batching (#7954):
 * - [reservationStorageName] matching `MongoNames` / `PostgresIdentifiers`
 * - [FallbackReservationBatchOps]
 * - [MongoReservationBatchOps] (batch `$in` find, unordered `bulkWrite`, duplicate-key fallback, error propagation)
 * - [PostgresReservationBatchOps] (batch `unnest` read, JDBC `executeBatch`, conflict fallback)
 * - [MongoNineXEventSource.tenantsOf] batched `$in` query and source count helpers
 */
class ReservationBatchOpsTest {
    private val type = NineXExample.orderModel.type
    private val scopeT1 = ReservationScope.of(type, "t1", "order.no")
    private val scopeSys = ReservationScope.of(type, ReservationScope.SYSTEM_TENANT, "order.code")
    private val k1 = scopeT1.digestOf("K-1")
    private val k2 = scopeT1.digestOf("K-2")
    private val c1 = scopeSys.digestOf("C-1")
    private val conflict = scopeT1.digestOf("K-conflict")
    private val owner1 = type.ref("t1", "o-1")
    private val owner2 = type.ref("t1", "o-2")

    /** The row of a key [owner2] holds by an attempt that has not committed. */
    private val pending = ReservationHold("a-1", owner2, "r-1", drawn = false, version = 1, expiresAt = 9L)
        .let(ReservationRow::first)

    private fun give(scope: ReservationScope, digest: String, owner: AggregateRef) =
        ReservationImport(ReservationKeyRef(scope, digest), owner)

    @Test
    fun `reservationStorageName matches backend naming for short and long aggregate names`() {
        reservationStorageName(type).assert().isEqualTo("wow_reservation__example__order")
        val longType = AggregateType("very-long-bounded-context-name", "very-long-aggregate-root-name")
        val hashed = reservationStorageName(longType)
        hashed.length.assert().isLessThanOrEqualTo(63)
        hashed.assert().startsWith("wow_reservation__very_long_bounded_context_name__")
        reservationStorageName(longType).assert().isEqualTo(hashed)
    }

    @Test
    fun `FallbackReservationBatchOps handles empty inputs, deduplicated finds, and who has each imported key`() = runTest {
        val store = InMemoryReservationStore()
        val ops = FallbackReservationBatchOps(store, concurrency = 2)
        ops.findAll(type, emptyList()).assert().isEmpty()
        ops.importAll(type, emptyList()).assert().isEmpty()

        ReservationRows(store).import(scopeT1, k1, owner1)
        val found = ops.findAll(
            type,
            listOf(
                ReservationKeyRef(scopeT1, k1),
                ReservationKeyRef(scopeT1, k1),
                ReservationKeyRef(scopeT1, k2)
            ),
        )
        found.keys.assert().containsExactly(ReservationKeyRef(scopeT1, k1))
        found.getValue(ReservationKeyRef(scopeT1, k1)).conf.assert()
            .isEqualTo(Conf(owner1, ReservationRow.IMPORTED))

        ops.importAll(type, listOf(give(scopeT1, k1, owner2), give(scopeT1, k2, owner2)))
            .assert().containsExactly(owner1, owner2)
    }

    @Test
    fun `MongoReservationBatchOps batches findAll in one query`() = runTest {
        val collectionName = reservationStorageName(type)
        val storedDocs = listOf(
            Document("_id", Document("t", "t1").append("n", "order.no").append("k", k1))
                .append("tenant_id", "t1")
                .append("key_digest", k1)
                .append("reservation", ReservationRow.imported(owner1)),
            Document("_id", Document("t", "").append("n", "order.code").append("k", c1))
                .append("tenant_id", "")
                .append("key_digest", c1)
                .append("reservation", pending),
        )
        val collection = mockk<MongoCollection<Document>>(relaxed = true) {
            every { find(any<Bson>()) } returns findIterableOf(storedDocs)
        }
        val client = mockk<MongoClient> {
            every { getDatabase("wow") } returns mockMongoDatabase(collectionName, collection)
        }
        val store = mockk<ReservationStore> { coEvery { read(any(), any(), any()) } returns null }
        val ops = MongoReservationBatchOps(client, "wow", store)

        ops.findAll(type, emptyList()).assert().isEmpty()
        val found = ops.findAll(
            type,
            listOf(ReservationKeyRef(scopeT1, k1), ReservationKeyRef(scopeSys, c1)),
        )
        found.size.assert().isEqualTo(2)
        found.getValue(ReservationKeyRef(scopeT1, k1)).text.assert().isEqualTo(ReservationRow.imported(owner1))
        found.getValue(ReservationKeyRef(scopeSys, c1)).text.assert().isEqualTo(pending)
        // The store made the collection sure once, before the page's one query.
        coVerify(exactly = 1) { store.read(any(), any(), any()) }
        verify(exactly = 1) { collection.find(any<Bson>()) }
    }

    @Test
    fun `MongoReservationBatchOps batches importAll in one unordered bulkWrite`() = runTest {
        val collectionName = reservationStorageName(type)
        var capturedModels: List<WriteModel<Document>>? = null
        var capturedOptions: BulkWriteOptions? = null
        val collection = mockk<MongoCollection<Document>>(relaxed = true) {
            every { bulkWrite(any<List<WriteModel<Document>>>(), any<BulkWriteOptions>()) } answers {
                capturedModels = firstArg()
                capturedOptions = secondArg()
                mockk<BulkWriteResult>(relaxed = true)
            }
        }
        val client = mockk<MongoClient> {
            every { getDatabase("wow") } returns mockMongoDatabase(collectionName, collection)
        }
        val store = mockk<ReservationStore> { coEvery { read(any(), any(), any()) } returns null }
        val ops = MongoReservationBatchOps(client, "wow", store)
        val entries = listOf(
            give(scopeT1, k2, owner1),
            give(scopeSys, scopeSys.digestOf("C-2"), owner2),
        )

        ops.importAll(type, emptyList()).assert().isEmpty()
        ops.importAll(type, entries).assert().containsExactly(owner1, owner2)
        coVerify(exactly = 1) { store.read(any(), any(), any()) }
        capturedOptions!!.isOrdered.assert().isFalse()
        val insertedDocs = capturedModels!!.map { (it as InsertOneModel<Document>).document }
        insertedDocs[0].get("_id", Document::class.java).assert()
            .isEqualTo(Document("t", "t1").append("n", "order.no").append("k", k2))
        insertedDocs[0].getString("tenant_id").assert().isEqualTo("t1")
        insertedDocs[0].getString("key_digest").assert().isEqualTo(k2)
        insertedDocs[0].getString("reservation").assert()
            .isEqualTo("""{"conf":{"tenantId":"t1","id":"o-1","version":0}}""")
        insertedDocs[0].keys.assert().containsExactly("_id", "tenant_id", "key_digest", "reservation")
    }

    @Test
    fun `MongoReservationBatchOps falls back on duplicate keys and propagates other bulk errors`() = runTest {
        val collectionName = reservationStorageName(type)
        val entries = listOf(
            give(scopeT1, k2, owner1),
            give(scopeSys, scopeSys.digestOf("C-2"), owner2),
        )
        val backingStore = InMemoryReservationStore()
        ReservationRows(backingStore).import(scopeSys, scopeSys.digestOf("C-2"), owner1)
        val dupException = MongoBulkWriteException(
            BulkWriteResult.acknowledged(1, 0, 0, 0, emptyList(), emptyList()),
            listOf(BulkWriteError(11000, "E11000 duplicate key", BsonDocument(), 1)),
            null,
            ServerAddress(),
            emptySet(),
        )
        val collection = mockk<MongoCollection<Document>>(relaxed = true) {
            every { bulkWrite(any<List<WriteModel<Document>>>(), any<BulkWriteOptions>()) } throws dupException
        }
        val client = mockk<MongoClient> {
            every { getDatabase("wow") } returns mockMongoDatabase(collectionName, collection)
        }
        val opsWithFallback = MongoReservationBatchOps(client, "wow", backingStore)
        opsWithFallback.importAll(type, entries).assert().containsExactly(owner1, owner1)

        val nonDupException = MongoBulkWriteException(
            BulkWriteResult.acknowledged(0, 0, 0, 0, emptyList(), emptyList()),
            listOf(BulkWriteError(13, "Unauthorized", BsonDocument(), 0)),
            null,
            ServerAddress(),
            emptySet(),
        )
        every { collection.bulkWrite(any<List<WriteModel<Document>>>(), any<BulkWriteOptions>()) } throws nonDupException
        assertThrows<MongoBulkWriteException> { opsWithFallback.importAll(type, entries) }

        val wcException = MongoBulkWriteException(
            BulkWriteResult.acknowledged(2, 0, 0, 0, emptyList(), emptyList()),
            emptyList(),
            WriteConcernError(64, "WriteConcernFailed", "wtimeout", BsonDocument()),
            ServerAddress(),
            emptySet(),
        )
        every { collection.bulkWrite(any<List<WriteModel<Document>>>(), any<BulkWriteOptions>()) } throws wcException
        assertThrows<MongoBulkWriteException> { opsWithFallback.importAll(type, entries) }
    }

    @Test
    fun `PostgresReservationBatchOps batches unnest findAll and executeBatch importAll, falling back on conflict`() =
        runTest {
            var rowIndex = -1
            val rows = mockk<ResultSet>(relaxed = true) {
                every { next() } answers { ++rowIndex < 2 }
                // The second key asked for comes first.
                every { getInt(1) } answers { 2 - rowIndex }
                every { getString(2) } answers { if (rowIndex == 0) pending else ReservationRow.imported(owner1) }
            }
            var batchCounts = intArrayOf(1, 0, Statement.SUCCESS_NO_INFO)
            val statement = mockk<PreparedStatement>(relaxed = true) {
                every { executeQuery() } returns rows
                every { executeBatch() } answers { batchCounts }
            }
            val connection = mockk<Connection>(relaxed = true) {
                answersSession()
                every { createArrayOf(any(), any()) } returns mockk<SqlArray>(relaxed = true)
                every { prepareStatement(any<String>()) } returns statement
            }
            val dataSource = mockk<DataSource> { every { this@mockk.connection } returns connection }
            val backingStore = InMemoryReservationStore()
            ReservationRows(backingStore).import(scopeT1, conflict, owner1)

            val ops = PostgresReservationBatchOps(dataSource, backingStore)
            ops.findAll(type, emptyList()).assert().isEmpty()
            ops.importAll(type, emptyList()).assert().isEmpty()

            ops.findAll(type, listOf(ReservationKeyRef(scopeT1, k1), ReservationKeyRef(scopeSys, c1)))
                .mapValues { it.value.text }.assert().isEqualTo(
                    mapOf(
                        ReservationKeyRef(scopeT1, k1) to ReservationRow.imported(owner1),
                        ReservationKeyRef(scopeSys, c1) to pending,
                    ),
                )

            val entries = listOf(
                give(scopeT1, scopeT1.digestOf("K-new"), owner1),
                give(scopeT1, conflict, owner2),
                give(scopeT1, scopeT1.digestOf("K-unknown-count"), owner2),
            )
            ops.importAll(type, entries).assert().containsExactly(owner1, owner1, owner2)
            verify(exactly = 1) { statement.executeBatch() }
            // The third was imported alone, because JDBC returned SUCCESS_NO_INFO.
            backingStore.held(scopeT1, "K-unknown-count").assert().isEqualTo(owner2)
        }

    @Test
    fun `MongoNineXEventSource tenantsOf batches ids in one query and sources count totals`() {
        val aggregate = NineXAggregate("example-service", "order")
        val streamDocs = listOf(
            Document("aggregateId", "o-1").append("tenantId", "t1"),
            Document("aggregateId", "o-2").append("tenantId", "t2"),
            Document("aggregateId", "o-2").append("tenantId", "t1"),
        )
        val streamCollection = mockk<MongoCollection<Document>>(relaxed = true) {
            every { find(any<Bson>()) } returns findIterableOf(streamDocs)
            every { countDocuments(any<Bson>()) } returns 42L
        }
        val prepareCollection = mockk<MongoCollection<Document>>(relaxed = true) {
            every { countDocuments() } returns 15L
        }
        val snapshotCollection = mockk<MongoCollection<Document>>(relaxed = true) {
            every { countDocuments(any<Bson>()) } returns 30L
        }
        val database = mockk<MongoDatabase>(relaxed = true) {
            every { withCodecRegistry(any()) } returns this
            every { getCollection("order_event_stream") } returns streamCollection
            every { getCollection("prepare_order_no") } returns prepareCollection
            every { getCollection("order_snapshot") } returns snapshotCollection
        }
        val source = MongoNineXEventSource(database)
        source.tenantsOf(aggregate, emptyList()).assert().isEmpty()
        source.tenantsOf(aggregate, listOf("o-1", "o-2", "o-1", "o-missing")).assert().isEqualTo(
            mapOf("o-1" to listOf("t1"), "o-2" to listOf("t1", "t2"), "o-missing" to emptyList()),
        )
        verify(exactly = 1) { streamCollection.find(any<Bson>()) }
        source.countInstances(aggregate).assert().isEqualTo(42L)
        MongoNineXReservationSource(database).count("order_no").assert().isEqualTo(15L)
        MongoNineXSnapshotSource(database).count(aggregate).assert().isEqualTo(30L)
    }

    private fun mockMongoDatabase(collectionName: String, collection: MongoCollection<Document>): MongoDatabase =
        mockk(relaxed = true) {
            every { withCodecRegistry(any()) } returns this
            every { withWriteConcern(any()) } returns this
            every { withReadPreference(any()) } returns this
            every { withTimeout(any(), any()) } returns this
            every { getCollection(collectionName) } returns collection
        }

    private fun findIterableOf(docs: List<Document>): FindIterable<Document> = mockk(relaxed = true) {
        every { projection(any()) } returns this
        every { cursor() } answers { cursorOf(docs) }
        every { iterator() } answers { cursorOf(docs) }
    }

    private fun cursorOf(docs: List<Document>): MongoCursor<Document> {
        val iterator = docs.iterator()
        return mockk(relaxed = true) {
            every { hasNext() } answers { iterator.hasNext() }
            every { next() } answers { iterator.next() }
        }
    }
}
