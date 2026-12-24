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

package me.ahoo.wow.mongo.subscription

import com.mongodb.MongoBulkWriteException
import com.mongodb.MongoClientSettings
import com.mongodb.MongoNamespace
import com.mongodb.MongoSocketReadException
import com.mongodb.ReadConcern
import com.mongodb.ReadPreference
import com.mongodb.ServerAddress
import com.mongodb.TransactionOptions
import com.mongodb.WriteConcern
import com.mongodb.bulk.BulkWriteError
import com.mongodb.bulk.BulkWriteResult
import com.mongodb.client.ClientSession
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.MongoDatabase
import com.mongodb.client.TransactionBody
import com.mongodb.client.model.BulkWriteOptions
import com.mongodb.client.model.UpdateOneModel
import com.mongodb.client.model.WriteModel
import io.mockk.MockKMatcherScope
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.bson.BsonDocument
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * What [MongoCheckpointStore.begin] does with the refusals of a race that a server answers in more than one way: a key
 * another node commits between the transaction's read and its write, refused here on the unique key, and what a
 * standalone mongod answers.
 */
class MongoCheckpointBeginTest {
    private val collection = mockk<MongoCollection<Document>>(relaxed = true)
    private val database = mockk<MongoDatabase>(relaxed = true)
    private val session = mockk<ClientSession>(relaxed = true)
    private val client = mockk<MongoClient>()
    private val options = slot<TransactionOptions>()
    private val group = CheckpointGroup.of(LeaseGroup.of("svc", "g"))
    private val asked = listOf(Checkpoint.of("s", 0, 0), Checkpoint.of("s", 1, 0))

    /** What each read finds, the last one again: nothing, unless a test stores some. */
    private val reads = ArrayDeque(listOf(emptyList<Document>()))

    /** What stands in `s` once another node stored partition 1 first, at 4, with the rows of the same parts. */
    private val stored = listOf(document("s", 0, 0), document("s", 1, 4))

    init {
        every { collection.namespace } returns MongoNamespace("wow", "wow_checkpoint")
        every { database.codecRegistry } returns MongoClientSettings.getDefaultCodecRegistry()
        every { database.withCodecRegistry(any()) } returns database
        every { database.withReadPreference(any()) } returns database
        every { database.withWriteConcern(any()) } returns database
        every { database.withTimeout(any(), any()) } returns database
        every { database.getCollection(any()) } returns collection
        every { client.getDatabase("wow") } returns database
        every { client.startSession() } returns session
        every { session.withTransaction(any<TransactionBody<Any>>(), capture(options)) } answers {
            firstArg<TransactionBody<Any>>().execute()
        }
        every { collection.find(any<ClientSession>(), any<Bson>()) } answers { found() }
        every { collection.find(any<Bson>()) } answers { found() }
        hello(Document("setName", "rs"))
    }

    private fun document(subscription: String, partition: Int, position: Long) =
        Document("subscription", subscription).append("partition", partition).append("position", position)

    private fun hello(answer: Document) {
        every { database.runCommand(Document("hello", 1)) } returns answer
    }

    private fun found(): FindIterable<Document> {
        val documents = (if (reads.size > 1) reads.removeFirst() else reads.first()).iterator()
        val cursor = mockk<MongoCursor<Document>>(relaxed = true)
        every { cursor.hasNext() } answers { documents.hasNext() }
        every { cursor.next() } answers { documents.next() }
        return mockk { every { iterator() } returns cursor }
    }

    private fun refused(vararg codes: Int) = MongoBulkWriteException(
        BulkWriteResult.unacknowledged(),
        codes.mapIndexed { index, code -> BulkWriteError(code, "refused", BsonDocument(), index) },
        null,
        ServerAddress(),
        emptySet(),
    )

    private fun store() = MongoCheckpointStore(client, "wow", Dispatchers.Unconfined, operationTimeout = 7.seconds)

    private fun MockKMatcherScope.writes() =
        collection.bulkWrite(session, any<List<WriteModel<Document>>>(), any<BulkWriteOptions>())

    private fun MockKMatcherScope.writesAlone() =
        collection.bulkWrite(any<List<WriteModel<Document>>>(), any<BulkWriteOptions>())

    private val standing = listOf(Checkpoint.of("s", 0, 0), Checkpoint.of("s", 1, 4))

    @Test
    fun `a transaction the unique key refuses should run again, in a session of its own, and answer what stands`(): Unit =
        runBlocking {
            reads += stored
            every { writes() } throws refused(DUPLICATE_KEY)
            store().begin(group, asked).assert().containsExactlyElementsOf(standing)
            verify(exactly = 2) { client.startSession() }
            verify(exactly = 2) { session.close() }
            // Read again by the second one, which finds them all and writes nothing.
            verify(exactly = 2) { collection.find(session, any<Bson>()) }
            verify(exactly = 1) { writes() }
        }

    @Test
    fun `a transaction should write those that do not stand alone, after its read`(): Unit = runBlocking {
        reads[0] = stored.drop(1)
        val written = slot<List<WriteModel<Document>>>()
        every { collection.bulkWrite(session, capture(written), any<BulkWriteOptions>()) } returns
            BulkWriteResult.unacknowledged()
        store().begin(group, asked).assert().containsExactlyInAnyOrderElementsOf(standing)
        val write = written.captured.single() as UpdateOneModel<Document>
        write.filter.toBsonDocument().toJson().assert().contains("\"partition\": 0")
        write.options.let { it.isUpsert to it.hintString }.assert().isEqualTo(true to "checkpoint_key")
        verifyOrder {
            collection.find(session, any<Bson>())
            writes()
        }
    }

    @Test
    fun `a transaction the unique key goes on refusing should fail after three`(): Unit = runBlocking {
        every { writes() } throws refused(DUPLICATE_KEY)
        assertThrownBy<MongoBulkWriteException> { runBlocking { store().begin(group, asked) } }
        verify(exactly = 3) { client.startSession() }
    }

    @Test
    fun `a transaction refused for anything beside the unique key should fail at once`(): Unit = runBlocking {
        every { writes() } throws refused(DUPLICATE_KEY, VALIDATION)
        assertThrownBy<MongoBulkWriteException> { runBlocking { store().begin(group, asked) } }
        verify(exactly = 1) { client.startSession() }
    }

    @Test
    fun `the transaction should be a majority's, read from the primary, within the operation timeout`(): Unit =
        runBlocking {
            store().begin(group, asked)
            options.captured.let {
                it.writeConcern.assert().isEqualTo(WriteConcern.MAJORITY)
                it.readConcern.assert().isEqualTo(ReadConcern.MAJORITY)
                it.readPreference.assert().isEqualTo(ReadPreference.primary())
                it.getTimeout(TimeUnit.SECONDS).assert().isEqualTo(7L)
            }
        }

    @Test
    fun `a standalone mongod should be written without a session, what stands already left and answered`(): Unit =
        runBlocking {
            hello(Document())
            reads[0] = stored
            every { writesAlone() } throws refused(DUPLICATE_KEY)
            store().begin(group, asked).assert().containsExactlyElementsOf(standing)
            every { writesAlone() } throws refused(DUPLICATE_KEY, VALIDATION)
            assertThrownBy<MongoBulkWriteException> { runBlocking { store().begin(group, asked) } }
            verify(exactly = 0) { client.startSession() }
            // No snapshot holds what a read finds there: the write comes first.
            verifyOrder {
                writesAlone()
                collection.find(any<Bson>())
            }
        }

    @Test
    fun `a mongos has transactions, and the server is asked what it is once it answered, not before`(): Unit =
        runBlocking {
            every { database.runCommand(Document("hello", 1)) } throws
                MongoSocketReadException("away", ServerAddress()) andThen Document("msg", "isdbgrid")
            val store = store()
            assertThrownBy<StorageUnavailableException> { runBlocking { store.begin(group, asked) } }
            repeat(2) { store.begin(group, asked) }
            verify(exactly = 2) { database.runCommand(Document("hello", 1)) }
            verify(exactly = 2) { client.startSession() }
            // Nothing to store asks nothing.
            store().begin(group, emptyList()).assert().isEmpty()
            verify(exactly = 2) { database.runCommand(Document("hello", 1)) }
        }

    private companion object {
        const val DUPLICATE_KEY = 11000
        const val VALIDATION = 121
    }
}
