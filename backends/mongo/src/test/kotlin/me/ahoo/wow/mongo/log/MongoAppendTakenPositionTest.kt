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
import com.mongodb.MongoSocketReadException
import com.mongodb.MongoWriteException
import com.mongodb.ServerAddress
import com.mongodb.WriteError
import com.mongodb.bulk.BulkWriteError
import com.mongodb.bulk.BulkWriteResult
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.InsertManyOptions
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.bson.BsonDocument
import org.bson.Document
import org.junit.jupiter.api.Test
import java.io.IOException

/**
 * An append whose insert was sent and found its position taken, its block sealed by another node, takes another position
 * (#10880): whatever fails from then on, the store out of reach among it, says nothing of the insert that was sent, so
 * the stream is unknown, never unwritable.
 */
class MongoAppendTakenPositionTest {
    private val order = AggregateType("shop", "order")

    /** The store out of reach, as the driver says it. */
    private val lost = MongoSocketReadException("The primary went away.", ServerAddress(), IOException("reset"))

    private val taken = "E11000 duplicate key error collection: wow.wow_log__shop__order index: _id_ dup key: { _id: 1 }"

    private val appends = mockk<MongoCollection<Document>> {
        every { withTimeout(any(), any()) } returns this@mockk
        every { insertOne(any<Document>()) } throws MongoWriteException(
            WriteError(DUPLICATE_KEY, taken, BsonDocument()),
            ServerAddress(),
            emptySet(),
        )
    }

    private val collection = mockk<AggregateCollection> {
        every { name } returns "wow_log__shop__order"
        every { this@mockk.appends } returns this@MongoAppendTakenPositionTest.appends
    }

    private val collections = mockk<MongoLogCollections> {
        every { of(order) } returns collection
        every { known() } returns listOf(collection)
    }

    private val lookups = mockk<MongoLogLookups> { every { partitionOf(any()) } returns 0 }

    /** The positions the sequencer gives out before the store goes out of reach. */
    private var positions = 1

    private val sequencer = mockk<MongoSequencer>(relaxed = true) {
        var given = 0L
        every { allocate(any(), any(), any(), any(), any(), any()) } answers {
            if (given >= positions) throw lost
            MongoSequencer.Allocation(partition = 0, sequence = ++given, closing = null)
        }
    }

    private val lastSequences = LastSequences(16)
    private val placeholders = mockk<MongoLogPlaceholders>(relaxed = true)

    private val single = MongoLogAppender(
        context = order.context,
        partitions = 1,
        sequencer = sequencer,
        collections = collections,
        documents = MongoLogDocuments(order.context),
        lookups = lookups,
        lastSequences = lastSequences,
        placeholders = placeholders,
    )

    private val group = MongoLogGroupAppender(
        single = single,
        sequencer = sequencer,
        collections = collections,
        lookups = lookups,
        lastSequences = lastSequences,
        placeholders = placeholders,
    )

    private fun stream(id: String): EventStreamRecord = EventStreamRecord(
        ref = order.ref("t", id),
        scope = Scope.NONE,
        version = 1,
        commandId = "cmd-$id",
        requestId = "req-$id",
        commandType = "CreateOrder",
        commitTime = 1_000L,
        events = listOf(EventRecord("Created", 1, "{}")),
        appendId = "append-$id",
    )

    private fun alone(): AppendOutcome =
        single.appendNow(stream("a"), transport = null, exact = false, deadline = AppendDeadline(5_000L))

    /** The outcomes of a group whose insert found the positions [takenAt] taken. */
    private fun grouped(ids: List<String>, vararg takenAt: Int): List<AppendOutcome> {
        every { appends.insertMany(any<List<Document>>(), any<InsertManyOptions>()) } throws MongoBulkWriteException(
            BulkWriteResult.unacknowledged(),
            takenAt.map { BulkWriteError(DUPLICATE_KEY, taken, BsonDocument(), it) },
            null,
            ServerAddress(),
            emptySet(),
        )
        return group.appendGroup(
            ids.map { Append.of(stream(it)) },
            exact = false,
            deadline = AppendDeadline(5_000L),
        )
    }

    private fun AppendOutcome.unknownForTheOutage() {
        (this as AppendOutcome.Unknown).cause.assert().isInstanceOf(StorageUnavailableException::class.java)
            .hasCause(lost)
    }

    @Test
    fun `a store that goes away before any insert was sent leaves the stream unwritable`() {
        positions = 0
        (alone() as AppendOutcome.Unwritable).cause.assert().isInstanceOf(StorageUnavailableException::class.java)
            .hasCause(lost)
        verify(exactly = 0) { appends.insertOne(any<Document>()) }
    }

    @Test
    fun `a store that goes away once an insert was sent and found its position taken leaves the stream unknown`() {
        alone().unknownForTheOutage()
        verify(exactly = 1) { appends.insertOne(any<Document>()) }
    }

    @Test
    fun `a stream whose every position is taken is unknown, not unwritable`() {
        positions = Int.MAX_VALUE
        (alone() as AppendOutcome.Unknown).cause.assert().isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("were sealed")
    }

    @Test
    fun `a group's stream whose position was taken is unknown once the store goes away, whichever of them finds out`() {
        positions = 3
        val outcomes = grouped(listOf("a", "b", "c"), 0, 1, 2)
        // The first to be appended again finds the store out of reach; the others are not tried.
        outcomes.assert().hasSize(3)
        outcomes.forEach { it.unknownForTheOutage() }
        verify(exactly = 0) { appends.insertOne(any<Document>()) }
    }

    private companion object {
        const val DUPLICATE_KEY = 11000
    }
}
