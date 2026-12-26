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

package me.ahoo.wow.mongo.query

import com.mongodb.MongoClientSettings
import com.mongodb.MongoSocketReadException
import com.mongodb.ServerAddress
import com.mongodb.client.FindIterable
import com.mongodb.client.ListIndexesIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.CountOptions
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.VirtualThreads
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * What a snapshot query asks of its collection's record where the store does not manage its collections (`none`),
 * apart from a server: a record it cannot read, or of a registry in another format, is no answer.
 */
class MongoSnapshotQueryStorageTest {
    private val type = MongoQueryTestSchemas.TYPE
    private val structure = MongoSnapshotStore.collectionName(type.context, type.name)
    private val down = MongoSocketReadException("The connection was reset.", ServerAddress())

    /** The registry's recorded format, null while it has none. */
    private var format: Int? = MongoSnapshotStore.FORMAT

    /** The collection's record, null while it has none. */
    private var record: Document? = null

    /** What the read of the format's record, or of the collection's, fails with. */
    private var formatFailure: Exception? = null
    private var recordFailure: Exception? = null

    private val formats = mockk<MongoCollection<Document>> {
        every { find(any<Bson>()) } answers {
            formatFailure?.let { throw it }
            format?.let { found(Document("_id", MongoSnapshotStore.TABLES).append("version", it)) } ?: found()
        }
    }
    private val records = mockk<MongoCollection<Document>> {
        every { find(any<Bson>()) } answers {
            recordFailure?.let { throw it }
            record?.let { found(it) } ?: found()
        }
    }

    /** A collection of no documents, which has no index either: MongoDB answers a missing one so. */
    private val snapshots = mockk<MongoCollection<Document>>(relaxed = true) {
        every { countDocuments(any<Bson>(), any<CountOptions>()) } returns 0L
        every { listIndexes() } answers {
            mockk<ListIndexesIterable<Document>> { every { iterator() } answers { cursor(emptyList()) } }
        }
        every { find(any<Bson>()) } answers { noDocuments() }
    }

    private fun noDocuments(): FindIterable<Document> {
        val documents = mockk<FindIterable<Document>>()
        every { documents.projection(any()) } returns documents
        every { documents.sort(any()) } returns documents
        every { documents.batchSize(any()) } returns documents
        every { documents.maxTime(any(), any()) } returns documents
        every { documents.cursor() } answers { cursor(emptyList()) }
        return documents
    }

    private val database = mockk<MongoDatabase> {
        every { codecRegistry } returns MongoClientSettings.getDefaultCodecRegistry()
        every { withCodecRegistry(any()) } returns this@mockk
        every { withWriteConcern(any()) } returns this@mockk
        every { withReadPreference(any()) } returns this@mockk
        every { withTimeout(any(), any()) } returns this@mockk
        every { listCollectionNames() } returns mockk(relaxed = true) {
            every { iterator() } returns mockk(relaxed = true) { every { hasNext() } returns false }
        }
        every { getCollection(MongoFormat.COLLECTION) } returns formats
        every { getCollection(MongoSnapshotStore.TABLES) } returns records
        every { getCollection(structure) } returns snapshots
    }
    private val client = mockk<MongoClient> {
        every { getDatabase(any()) } returns database
    }

    private fun found(vararg documents: Document): FindIterable<Document> = mockk {
        every { first() } returns documents.firstOrNull()
        every { iterator() } answers { cursor(documents.toList()) }
    }

    private fun cursor(documents: List<Document>): MongoCursor<Document> {
        val each = documents.iterator()
        return mockk(relaxed = true) {
            every { hasNext() } answers { each.hasNext() }
            every { next() } answers { each.next() }
        }
    }

    private fun backend(ddl: Ddl): QueryBackend =
        checkNotNull(MongoSnapshotQueryStorage(client, "wow", type.context, storeDdl = ddl).binding(type)).backend

    /** What the count and the list of the collection answer under [ddl], as how many snapshots. */
    private fun answers(ddl: Ddl = Ddl.NONE): List<Result<Long>> = runBlocking {
        val backend = backend(ddl)
        val admission = QueryAdmission.Trusted
        listOf(
            runCatching { backend.count(admission.count(CountQuery(), MongoQueryTestSchemas.SCHEMA)) },
            runCatching {
                backend.stream(admission.list(ListQuery(), MongoQueryTestSchemas.SCHEMA)).toList().size.toLong()
            },
        )
    }

    private fun failures(ddl: Ddl = Ddl.NONE): List<Throwable?> = answers(ddl).map(Result<Long>::exceptionOrNull)

    @Test
    fun `under none a collection without a record should be answered, and one missing under it refused`() {
        answers().map(Result<Long>::getOrThrow).assert().containsOnly(0L)
        record = Document("_id", structure)
            .append("revision", 1)
            .append("access_schema", "")
            .append("epoch", 1)
            .append("rebuilding", false)
            .append("backfilled", true)
            .append("fill", "subscription")
            .append("generation", 1)
            .append("marks", 0L)
        failures().assert().allMatch { it is QueryDatasetUnavailableException }
    }

    @Test
    fun `under none a record that cannot be read should fail the query as unavailable, never answer it empty`() {
        recordFailure = down
        failures().assert().allMatch { it is StorageUnavailableException }
        recordFailure = null
        formatFailure = down
        failures().assert().allMatch { it is StorageUnavailableException }
        formatFailure = null
        answers().map(Result<Long>::getOrThrow).assert().containsOnly(0L)
    }

    @Test
    fun `under none a registry of another format should be refused before a record is read from it`() {
        format = MongoSnapshotStore.FORMAT + 1
        failures().forEach { failure ->
            failure.assert().isInstanceOf(IllegalStateException::class.java)
            checkNotNull(failure).message.assert().contains(MongoSnapshotStore.TABLES, "this version")
        }
        verify(exactly = 0) { records.find(any<Bson>()) }
    }

    @Test
    fun `where the store manages its collections a query should ask nothing of the record`() {
        recordFailure = down
        formatFailure = down
        listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
            answers(ddl).map(Result<Long>::getOrThrow).assert().containsOnly(0L)
        }
    }

    @Test
    fun `cursor close errors are swallowed on normal completion and interrupted reads (#10642)`() {
        val failingClose = mockk<MongoCursor<Document>> {
            every { available() } returns 0
            every { hasNext() } returns false
            every { close() } throws down
        }
        val failingFind = mockk<FindIterable<Document>> {
            every { projection(any()) } returns this
            every { sort(any()) } returns this
            every { batchSize(any()) } returns this
            every { maxTime(any(), any()) } returns this
            every { cursor() } returns failingClose
        }
        val collection = mockk<MongoCollection<Document>> {
            every { find(any<Bson>()) } returns failingFind
        }
        val backend = MongoSnapshotQueryBackend(
            QueryModelRef.Snapshot(type),
            collection,
            MongoQueryOptions(),
            VirtualThreads.dispatcher,
        )
        val query = QueryAdmission.Trusted.list(ListQuery(), MongoQueryTestSchemas.SCHEMA)
        runBlocking { backend.stream(query).toList() }.assert().isEmpty()
        verify(exactly = 1) { failingClose.close() }

        val bgClosed = CountDownLatch(1)
        val interruptedCursor = mockk<MongoCursor<Document>> {
            every { available() } returns 0
            every { hasNext() } answers {
                Thread.currentThread().interrupt()
                throw down
            }
            every { close() } answers {
                bgClosed.countDown()
                throw down
            }
        }
        every { failingFind.cursor() } returns interruptedCursor
        assertThrows<CancellationException> { runBlocking { backend.stream(query).toList() } }
        bgClosed.await(2, TimeUnit.SECONDS).assert().isTrue()
    }
}
