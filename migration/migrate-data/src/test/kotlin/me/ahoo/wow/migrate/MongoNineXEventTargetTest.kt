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
import com.mongodb.MongoClientSettings
import com.mongodb.ServerAddress
import com.mongodb.bulk.BulkWriteError
import com.mongodb.bulk.BulkWriteResult
import com.mongodb.bulk.WriteConcernError
import com.mongodb.client.AggregateIterable
import com.mongodb.client.FindIterable
import com.mongodb.client.ListIndexesIterable
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.InsertManyOptions
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import me.ahoo.test.asserts.assert
import org.bson.BsonDocument
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.JsonNodeFactory

class MongoNineXEventTargetTest {
    private val aggregate = NineXAggregate("example", "order")

    private fun stream(id: String, version: Int): NineXStream = NineXStream(
        id = "stream-$id-$version",
        aggregate = aggregate,
        aggregateId = NineXAggregateId(id, "(0)"),
        ownerId = "",
        spaceId = "",
        version = version,
        commandId = "cmd-$id-$version",
        requestId = "req-$id-$version",
        createTime = 1000L,
        header = emptyMap(),
        events = listOf(NineXEvent("evt-1", "Created", "1.0", JsonNodeFactory.instance.objectNode())),
    )

    private fun targetWith(insertThrows: MongoBulkWriteException): MongoNineXEventTarget {
        val collection = mockk<MongoCollection<Document>>()
        every { collection.insertMany(any<List<Document>>(), any<InsertManyOptions>()) } throws insertThrows
        return targetOf(collection)
    }

    /** The target of [collection], whose events 9.x groups by name and revision as [groups]. */
    private fun targetOf(
        collection: MongoCollection<Document>,
        groups: List<Document> = emptyList(),
    ): MongoNineXEventTarget {
        val database = mockk<MongoDatabase>()
        every { database.codecRegistry } returns MongoClientSettings.getDefaultCodecRegistry()
        every { database.withCodecRegistry(any()) } returns database
        every { database.getCollection("order_event_stream") } returns collection

        val indexDoc = Document("unique", true).append("key", Document("aggregateId", 1).append("version", 1))
        val listIndexes = mockk<ListIndexesIterable<Document>>(relaxed = true)
        every { (listIndexes as Iterable<Document>).iterator() } answers { listOf(indexDoc).iterator() }
        every { collection.listIndexes() } returns listIndexes

        val aggIterable = mockk<AggregateIterable<Document>>(relaxed = true)
        every { (aggIterable as Iterable<Document>).iterator() } answers { groups.iterator() }
        every { collection.aggregate(any<List<Document>>()) } returns aggIterable
        return MongoNineXEventTarget(database)
    }

    /** A group of the events [name] at [revision], the last of which records [bodyType]. */
    private fun group(name: String, revision: String?, bodyType: Any?): Document =
        Document("_id", Document("name", name).append("revision", revision)).append("bodyType", bodyType)

    @Test
    fun `an event 9x recorded without a bodyType, or none of text, keeps its revision and goes back by its name`() {
        val collection = mockk<MongoCollection<Document>>()
        val written = slot<List<Document>>()
        every { collection.insertMany(capture(written), any<InsertManyOptions>()) } returns mockk()
        val groups = listOf(
            group("Created", "0.0.2", null),
            group("Paid", "0.0.2", 7),
            // One event type, which some of its events record without a revision.
            group("Shipped", "0.0.1", "example.Shipped"),
            group("Shipped", null, null),
        )
        listOf(groups, groups.reversed()).forEach { ordered ->
            val target = targetOf(collection, ordered)
            target.revisionsOf(aggregate, "Created").assert().isEqualTo(listOf("0.0.2"))
            target.revisionsOf(aggregate, "Paid").assert().isEqualTo(listOf("0.0.2"))
            target.revisionsOf(aggregate, "Shipped").assert().isEqualTo(listOf("0.0.1"))

            val body = JsonNodeFactory.instance.objectNode()
            val events = listOf("Created" to "0.0.2", "Paid" to "0.0.2", "Shipped" to "0.0.1")
                .mapIndexed { index, (name, revision) -> NineXEvent("evt-$index", name, revision, body) }
            target.insert(aggregate, listOf(stream("order-1", 1).copy(events = events))).assert().isEmpty()
            written.captured.single().getList("body", Document::class.java).map { it.getString("bodyType") }
                .assert().containsExactly("Created", "Paid", "example.Shipped")
        }
    }

    private fun bulkFailure(
        writeErrors: List<BulkWriteError> = emptyList(),
        writeConcernError: WriteConcernError? = null,
    ): MongoBulkWriteException = MongoBulkWriteException(
        BulkWriteResult.unacknowledged(),
        writeErrors,
        writeConcernError,
        ServerAddress("localhost", 27017),
        emptySet(),
    )

    @Test
    fun `stored reads the context of each stream, whichever it is of, and none where none is recorded`() {
        val documents = listOf(
            Document("_id", "s-1").append("aggregateId", "order-1").append("version", 1).append("tenantId", "(0)")
                .append("commandId", "c-1").append("contextName", "another"),
            Document("_id", "s-2").append("aggregateId", "order-2").append("version", 1),
        )
        val projected = slot<Bson>()
        val iterator = documents.iterator()
        val cursor = mockk<MongoCursor<Document>>(relaxed = true) {
            every { hasNext() } answers { iterator.hasNext() }
            every { next() } answers { iterator.next() }
        }
        val found = mockk<FindIterable<Document>>(relaxed = true)
        every { found.projection(capture(projected)) } returns found
        every { found.cursor() } returns cursor
        val collection = mockk<MongoCollection<Document>>()
        every { collection.find(any<Bson>()) } returns found
        val database = mockk<MongoDatabase>()
        every { database.codecRegistry } returns MongoClientSettings.getDefaultCodecRegistry()
        every { database.withCodecRegistry(any()) } returns database
        every { database.getCollection("order_event_stream") } returns collection

        val keys = listOf(NineXStreamKey("order-1", 1), NineXStreamKey("order-2", 1))
        MongoNineXEventTarget(database).stored(aggregate, keys).assert().isEqualTo(
            mapOf(
                keys.first() to NineXStoredStream("(0)", "c-1", "another"),
                keys.last() to NineXStoredStream("", "", null),
            ),
        )
        (projected.captured as Document).keys.assert()
            .containsExactlyInAnyOrder("aggregateId", "version", "tenantId", "commandId", "contextName")
    }

    @Test
    fun `insert rethrows writeConcernError even when writeErrors is empty`() {
        val failure = bulkFailure(
            writeErrors = emptyList(),
            writeConcernError = WriteConcernError(
                64,
                "WriteConcernFailed",
                "waiting for replication timed out",
                BsonDocument(),
            ),
        )
        val target = targetWith(failure)

        val thrown = assertThrows<MongoBulkWriteException> {
            target.insert(aggregate, listOf(stream("order-1", 1)))
        }
        thrown.assert().isSameAs(failure)
    }

    @Test
    fun `insert rethrows writeConcernError even when all writeErrors are duplicate keys`() {
        val failure = bulkFailure(
            writeErrors = listOf(BulkWriteError(11000, "E11000 duplicate key", BsonDocument(), 0)),
            writeConcernError = WriteConcernError(
                64,
                "WriteConcernFailed",
                "waiting for replication timed out",
                BsonDocument(),
            ),
        )
        val target = targetWith(failure)

        val thrown = assertThrows<MongoBulkWriteException> {
            target.insert(aggregate, listOf(stream("order-1", 1), stream("order-2", 1)))
        }
        thrown.assert().isSameAs(failure)
    }

    @Test
    fun `insert returns duplicate keys when there is no writeConcernError and all errors are duplicates`() {
        val failure = bulkFailure(
            writeErrors = listOf(BulkWriteError(11000, "E11000 duplicate key", BsonDocument(), 0)),
            writeConcernError = null,
        )
        val target = targetWith(failure)

        val duplicates = target.insert(aggregate, listOf(stream("order-1", 1), stream("order-2", 2)))
        duplicates.assert().containsExactly(NineXStreamKey("order-1", 1))
    }

    @Test
    fun `insert rethrows non-duplicate write errors`() {
        val failure = bulkFailure(
            writeErrors = listOf(BulkWriteError(13, "Unauthorized", BsonDocument(), 0)),
            writeConcernError = null,
        )
        val target = targetWith(failure)

        val thrown = assertThrows<MongoBulkWriteException> {
            target.insert(aggregate, listOf(stream("order-1", 1)))
        }
        thrown.assert().isSameAs(failure)
    }
}
