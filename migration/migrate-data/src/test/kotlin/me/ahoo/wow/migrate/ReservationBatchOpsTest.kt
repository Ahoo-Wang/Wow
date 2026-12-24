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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.ReservationAttempt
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
import kotlin.time.Duration.Companion.minutes
import java.sql.Array as SqlArray

/**
 * Unit tests for page-level reservation batching (#7954):
 * - [reservationStorageName] matching `MongoNames` / `PostgresIdentifiers`
 * - [FallbackReservationBatchOps]
 * - [MongoReservationBatchOps] (batch `$in` find, unordered `bulkWrite`, duplicate-key fallback, error propagation)
 * - [PostgresReservationBatchOps] (batch `unnest` find, JDBC `executeBatch`, conflict fallback)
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
    fun `FallbackReservationBatchOps handles empty inputs, deduplicated finds, and confirm outcomes`() = runTest {
        val store = InMemoryReservationStore()
        val ops = FallbackReservationBatchOps(store, concurrency = 2)
        ops.findAll(type, emptyList()).assert().isEmpty()
        ops.confirmAll(type, emptyList()).assert().isEmpty()

        store.confirm(scopeT1, k1, owner1, ReservationStore.UNVERSIONED)
        val found = ops.findAll(
            type,
            listOf(
                ReservationKeyRef(scopeT1, k1),
                ReservationKeyRef(scopeT1, k1),
                ReservationKeyRef(scopeT1, k2)
            ),
        )
        found.keys.assert().containsExactly(ReservationKeyRef(scopeT1, k1))
        found.getValue(ReservationKeyRef(scopeT1, k1)).owner.assert().isEqualTo(owner1)

        val outcomes = ops.confirmAll(
            type,
            listOf(
                ReservationConfirm(scopeT1, k1, owner2),
                ReservationConfirm(scopeT1, k2, owner2),
            ),
        )
        outcomes[0].assert().isInstanceOf(ConfirmOutcome.Taken::class.java)
        outcomes[1].assert().isEqualTo(ConfirmOutcome.Confirmed)
    }

    @Test
    fun `MongoReservationBatchOps batches findAll in one query`() = runTest {
        val collectionName = reservationStorageName(type)
        val now = 1_700_000_000_000L
        val storedDocs = listOf(
            Document("_id", Document("t", "t1").append("n", "order.no").append("k", k1))
                .append("tenant_id", "t1")
                .append("key_digest", k1)
                .append("aggregate", Document("tenant_id", "t1").append("id", "o-1"))
                .append("expires_at", null)
                .append("holds", emptyList<Document>())
                .append("version", 0),
            Document("_id", Document("t", "").append("n", "order.code").append("k", c1))
                .append("tenant_id", "")
                .append("key_digest", c1)
                .append("aggregate", Document("tenant_id", "t1").append("id", "o-2"))
                .append("expires_at", now + 60_000)
                .append(
                    "holds",
                    listOf(
                        Document("attempt", "a-1")
                            .append("request_id", "r-1")
                            .append("version", 1)
                            .append("expires_at", now + 60_000),
                    ),
                )
                .append("version", 0),
        )
        val collection = mockk<MongoCollection<Document>>(relaxed = true) {
            every { find(any<Bson>()) } returns findIterableOf(storedDocs)
        }
        val client = mockk<MongoClient> {
            every { getDatabase("wow") } returns mockMongoDatabase(collectionName, collection)
        }
        val store = mockk<ReservationStore>(relaxed = true) { coEvery { find(any(), any()) } returns null }
        val ops = MongoReservationBatchOps(client, "wow", store, clock = { now })

        ops.findAll(type, emptyList()).assert().isEmpty()
        val found = ops.findAll(
            type,
            listOf(ReservationKeyRef(scopeT1, k1), ReservationKeyRef(scopeSys, c1)),
        )
        found.size.assert().isEqualTo(2)
        found.getValue(ReservationKeyRef(scopeT1, k1)).also {
            it.confirmed.assert().isTrue()
            it.owner.assert().isEqualTo(owner1)
        }
        found.getValue(ReservationKeyRef(scopeSys, c1)).also {
            it.confirmed.assert().isFalse()
            it.owner.assert().isEqualTo(owner2)
            it.holds.single().attempt.assert().isEqualTo(ReservationAttempt.of("a-1", "r-1", 1))
        }
        coVerify(exactly = 1) { store.find(any(), any()) }
    }

    @Test
    fun `MongoReservationBatchOps batches confirmAll in one unordered bulkWrite`() = runTest {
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
        val store = mockk<ReservationStore>(relaxed = true) { coEvery { find(any(), any()) } returns null }
        val ops = MongoReservationBatchOps(client, "wow", store)
        val entries = listOf(
            ReservationConfirm(scopeT1, k2, owner1),
            ReservationConfirm(scopeSys, scopeSys.digestOf("C-2"), owner2),
        )

        ops.confirmAll(type, emptyList()).assert().isEmpty()
        ops.confirmAll(type, entries).assert().containsExactly(ConfirmOutcome.Confirmed, ConfirmOutcome.Confirmed)
        coVerify(exactly = 1) { store.find(any(), any()) }
        capturedOptions!!.isOrdered.assert().isFalse()
        val insertedDocs = capturedModels!!.map { (it as InsertOneModel<Document>).document }
        insertedDocs[0].get("_id", Document::class.java).assert()
            .isEqualTo(Document("t", "t1").append("n", "order.no").append("k", k2))
        insertedDocs[0].getString("tenant_id").assert().isEqualTo("t1")
        insertedDocs[0].getString("key_digest").assert().isEqualTo(k2)
        insertedDocs[0].get("aggregate", Document::class.java).assert()
            .isEqualTo(Document("tenant_id", "t1").append("id", "o-1"))
        insertedDocs[0].containsKey("expires_at").assert().isTrue()
        insertedDocs[0]["expires_at"].assert().isNull()
        insertedDocs[0].getInteger("version").assert().isEqualTo(0)
    }

    @Test
    fun `MongoReservationBatchOps falls back on duplicate keys and propagates other bulk errors`() = runTest {
        val collectionName = reservationStorageName(type)
        val now = 1_700_000_000_000L
        val entries = listOf(
            ReservationConfirm(scopeT1, k2, owner1),
            ReservationConfirm(scopeSys, scopeSys.digestOf("C-2"), owner2),
        )
        val backingStore = InMemoryReservationStore()
        backingStore.reserve(scopeSys, scopeSys.digestOf("C-2"), owner1, ReservationAttempt.of("a", "r", 1), 10.minutes)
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
        val opsWithFallback = MongoReservationBatchOps(client, "wow", backingStore, clock = { now })
        val outcomes = opsWithFallback.confirmAll(type, entries)
        outcomes[0].assert().isEqualTo(ConfirmOutcome.Confirmed)
        outcomes[1].assert().isInstanceOf(ConfirmOutcome.Taken::class.java)

        val nonDupException = MongoBulkWriteException(
            BulkWriteResult.acknowledged(0, 0, 0, 0, emptyList(), emptyList()),
            listOf(BulkWriteError(13, "Unauthorized", BsonDocument(), 0)),
            null,
            ServerAddress(),
            emptySet(),
        )
        every { collection.bulkWrite(any<List<WriteModel<Document>>>(), any<BulkWriteOptions>()) } throws nonDupException
        assertThrows<MongoBulkWriteException> { opsWithFallback.confirmAll(type, entries) }

        val wcException = MongoBulkWriteException(
            BulkWriteResult.acknowledged(2, 0, 0, 0, emptyList(), emptyList()),
            emptyList(),
            WriteConcernError(64, "WriteConcernFailed", "wtimeout", BsonDocument()),
            ServerAddress(),
            emptySet(),
        )
        every { collection.bulkWrite(any<List<WriteModel<Document>>>(), any<BulkWriteOptions>()) } throws wcException
        assertThrows<MongoBulkWriteException> { opsWithFallback.confirmAll(type, entries) }
    }

    @Test
    fun `PostgresReservationBatchOps batches unnest findAll and executeBatch confirmAll, falling back on conflict`() =
        runTest {
            val now = 1_700_000_000_000L
            var rowIndex = -1
            val rows = mockk<ResultSet>(relaxed = true) {
                every { next() } answers { ++rowIndex < 2 }
                every { getString("tenant_id") } answers { if (rowIndex == 0) "t1" else "" }
                every { getString("namespace") } answers { if (rowIndex == 0) "order.no" else "order.code" }
                every { getString("key_digest") } answers { if (rowIndex == 0) k1 else c1 }
                every { getString("aggregate_tenant_id") } returns "t1"
                every { getString("aggregate_id") } answers { if (rowIndex == 0) "o-1" else "o-2" }
                every { getObject("expires_at") } answers { if (rowIndex == 0) null else (now + 60_000) }
                every { getString("holds") } answers {
                    if (rowIndex == 0) {
                        "[]"
                    } else {
                        """[{"attempt":"a-1","request_id":"r-1","version":1,"expires_at":${now + 60_000}}]"""
                    }
                }
                every { getInt("version") } returns 0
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
            backingStore.reserve(scopeT1, conflict, owner1, ReservationAttempt.of("a", "r", 1), 10.minutes)

            val ops = PostgresReservationBatchOps(dataSource, backingStore, clock = { now })
            ops.findAll(type, emptyList()).assert().isEmpty()
            ops.confirmAll(type, emptyList()).assert().isEmpty()

            val found = ops.findAll(
                type,
                listOf(ReservationKeyRef(scopeT1, k1), ReservationKeyRef(scopeSys, c1)),
            )
            found.size.assert().isEqualTo(2)
            found.getValue(ReservationKeyRef(scopeT1, k1)).confirmed.assert().isTrue()
            found.getValue(ReservationKeyRef(scopeSys, c1)).holds.single().attempt.id.assert().isEqualTo("a-1")

            val entries = listOf(
                ReservationConfirm(scopeT1, scopeT1.digestOf("K-new"), owner1),
                ReservationConfirm(scopeT1, conflict, owner2),
                ReservationConfirm(scopeT1, scopeT1.digestOf("K-unknown-count"), owner2),
            )
            val outcomes = ops.confirmAll(type, entries)
            outcomes[0].assert().isEqualTo(ConfirmOutcome.Confirmed)
            outcomes[1].assert().isInstanceOf(ConfirmOutcome.Taken::class.java)
            outcomes[2].assert().isEqualTo(ConfirmOutcome.Confirmed)
            verify(exactly = 1) { statement.executeBatch() }
            // Row 2 fell back to backingStore.confirm because JDBC returned SUCCESS_NO_INFO.
            backingStore.find(scopeT1, scopeT1.digestOf("K-unknown-count"))!!.owner.assert().isEqualTo(owner2)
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
