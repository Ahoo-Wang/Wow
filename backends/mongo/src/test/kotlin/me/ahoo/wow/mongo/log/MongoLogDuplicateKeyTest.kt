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

package me.ahoo.wow.mongo.log

import com.mongodb.MongoBulkWriteException
import com.mongodb.MongoWriteException
import com.mongodb.ServerAddress
import com.mongodb.WriteError
import com.mongodb.bulk.BulkWriteError
import com.mongodb.bulk.BulkWriteResult
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.BulkWriteOptions
import com.mongodb.client.model.ReplaceOneModel
import com.mongodb.client.model.ReplaceOptions
import io.mockk.every
import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.bson.BsonDocument
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test

/**
 * Duplicate-key index classification in MongoDB log appends matches the server's `index: <name> ` marker before
 * `dup key:`, never a bare substring of the whole server message (#8169).
 */
class MongoLogDuplicateKeyTest {
    private val order = AggregateType("shop", "order")

    @Test
    fun `index classification ignores duplicate key values and collection names containing index names`() {
        val versionWithRequestKeyId =
            "E11000 duplicate key error collection: wow.wow_log__shop__request_key index: version_key " +
                "dup key: { partition: 0, aggregate_id: \"request_key-1\", tenant_id: \"t\", version: 1 }"
        isRequestKey(versionWithRequestKeyId).assert().isFalse()
        isPositionTaken(versionWithRequestKeyId).assert().isFalse()

        val versionWithSpoofedMarker =
            "E11000 duplicate key error collection: wow.wow_log__shop__order index: version_key " +
                "dup key: { partition: 0, aggregate_id: \"index: request_key index: _id_ \", tenant_id: \"t\", version: 1 }"
        isRequestKey(versionWithSpoofedMarker).assert().isFalse()
        isPositionTaken(versionWithSpoofedMarker).assert().isFalse()

        val requestKey =
            "E11000 duplicate key error collection: wow.wow_log__shop__order index: request_key " +
                "dup key: { partition: 0, tenant_id: \"t\", request_id: \"r-1\" }"
        isRequestKey(requestKey).assert().isTrue()
        isPositionTaken(requestKey).assert().isFalse()

        val positionKey =
            "E11000 duplicate key error collection: wow.wow_log__shop__order index: _id_ dup key: { _id: 1 }"
        isPositionTaken(positionKey).assert().isTrue()
        isRequestKey(positionKey).assert().isFalse()
    }

    @Test
    fun `single append answers Conflict when version_key refuses an aggregate id containing request_key`() {
        val appends = mockk<MongoCollection<Document>>()
        every { appends.withTimeout(any(), any()) } returns appends
        val errorMessage =
            "E11000 duplicate key error collection: wow.wow_log__shop__order index: version_key " +
                "dup key: { partition: 0, aggregate_id: \"order-request_key-1\", tenant_id: \"t\", version: 1 }"
        every { appends.replaceOne(any<Bson>(), any<Document>(), any<ReplaceOptions>()) } throws MongoWriteException(
            WriteError(DUPLICATE_KEY, errorMessage, BsonDocument()),
            ServerAddress(),
            emptySet(),
        )

        val stream = stream("order-request_key-1", "req-new")
        val harness = harness(appends, currentVersion = 1, existingRequest = null)

        val outcome = harness.single.appendNow(
            stream,
            transport = null,
            exact = false,
            deadline = AppendDeadline(5_000L),
        )

        outcome.assert().isEqualTo(AppendOutcome.Conflict(1))
    }

    @Test
    fun `group append answers Conflict when version_key refuses an aggregate id containing request_key`() {
        val appends = mockk<MongoCollection<Document>>()
        every { appends.withTimeout(any(), any()) } returns appends
        val errorMessage =
            "E11000 duplicate key error collection: wow.wow_log__shop__order index: version_key " +
                "dup key: { partition: 0, aggregate_id: \"order-request_key-1\", tenant_id: \"t\", version: 1 }"
        every {
            appends.bulkWrite(any<List<ReplaceOneModel<Document>>>(), any<BulkWriteOptions>())
        } throws MongoBulkWriteException(
            BulkWriteResult.unacknowledged(),
            listOf(BulkWriteError(DUPLICATE_KEY, errorMessage, BsonDocument(), 0)),
            null,
            ServerAddress(),
            emptySet(),
        )

        val stream = stream("order-request_key-1", "req-new")
        val harness = harness(appends, currentVersion = 1, existingRequest = null)

        val outcomes = harness.group.appendGroup(
            listOf(Append.of(stream)),
            marks = null,
            exact = false,
            deadline = AppendDeadline(5_000L),
        )

        outcomes.assert().containsExactly(AppendOutcome.Conflict(1))
    }

    @Test
    fun `single and group appends answer AlreadyCommitted when index request_key refuses a retried request`() {
        val stream = stream("order-1", "req-1")
        val errorMessage =
            "E11000 duplicate key error collection: wow.wow_log__shop__order index: request_key " +
                "dup key: { partition: 0, tenant_id: \"t\", request_id: \"req-1\" }"
        val appends = mockk<MongoCollection<Document>>()
        every { appends.withTimeout(any(), any()) } returns appends
        every { appends.replaceOne(any<Bson>(), any<Document>(), any<ReplaceOptions>()) } throws MongoWriteException(
            WriteError(DUPLICATE_KEY, errorMessage, BsonDocument()),
            ServerAddress(),
            emptySet(),
        )
        every {
            appends.bulkWrite(any<List<ReplaceOneModel<Document>>>(), any<BulkWriteOptions>())
        } throws MongoBulkWriteException(
            BulkWriteResult.unacknowledged(),
            listOf(BulkWriteError(DUPLICATE_KEY, errorMessage, BsonDocument(), 0)),
            null,
            ServerAddress(),
            emptySet(),
        )

        val harness = harness(appends, currentVersion = 1, existingRequest = stream)

        harness.single.appendNow(stream, transport = null, exact = false, deadline = AppendDeadline(5_000L))
            .assert().isEqualTo(AppendOutcome.AlreadyCommitted(stream))
        harness.group.appendGroup(
            listOf(Append.of(stream)),
            marks = null,
            exact = false,
            deadline = AppendDeadline(5_000L),
        ).assert().containsExactly(AppendOutcome.AlreadyCommitted(stream))
    }

    private class Harness(val single: MongoLogAppender, val group: MongoLogGroupAppender)

    private fun harness(
        appends: MongoCollection<Document>,
        currentVersion: Int,
        existingRequest: EventStreamRecord?,
    ): Harness {
        val collection = mockk<AggregateCollection> {
            every { name } returns "wow_log__shop__order"
            every { this@mockk.appends } returns appends
        }
        val collections = mockk<MongoLogCollections> {
            every { of(order) } returns collection
            every { known() } returns listOf(collection)
        }
        val sequencer = mockk<MongoSequencer>(relaxed = true) {
            every { allocate(any(), any(), any(), any(), any(), any()) } returns
                MongoSequencer.Allocation(partition = 0, sequence = 1L, closing = null)
        }
        val lookups = mockk<MongoLogLookups> {
            every { partitionOf(any()) } returns 0
            every { currentVersion(collection, any(), any()) } returns currentVersion
            every { requestIn(collection, any(), any(), any()) } returns existingRequest
            every { heldOnPrimary(collection, any(), any()) } returns false
        }
        val lastSequences = LastSequences(16)
        val placeholders = mockk<MongoLogPlaceholders>(relaxed = true)
        val single = MongoLogAppender(
            context = order.context,
            partitions = 1,
            sequencer = sequencer,
            collections = collections,
            documents = MongoLogDocuments(order.context),
            lookups = lookups,
            lastSequences = lastSequences,
            placeholders = placeholders,
        )
        val group = MongoLogGroupAppender(
            single = single,
            sequencer = sequencer,
            collections = collections,
            lookups = lookups,
            lastSequences = lastSequences,
            placeholders = placeholders,
        )
        return Harness(single, group)
    }

    private fun stream(aggregateId: String, requestId: String): EventStreamRecord = EventStreamRecord(
        ref = order.ref("t", aggregateId),
        scope = Scope.NONE,
        version = 1,
        commandId = "cmd-1",
        requestId = requestId,
        commandType = "CreateOrder",
        commitTime = 1_000L,
        events = listOf(EventRecord("Created", 1, "{}")),
    )

    private companion object {
        const val DUPLICATE_KEY = 11000
    }
}
