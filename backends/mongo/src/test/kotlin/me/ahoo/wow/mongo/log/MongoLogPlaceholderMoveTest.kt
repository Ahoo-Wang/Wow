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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.mongodb.MongoCommandException
import com.mongodb.MongoTimeoutException
import com.mongodb.MongoWriteException
import com.mongodb.ServerAddress
import com.mongodb.WriteError
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.result.InsertOneResult
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import me.ahoo.test.asserts.assert
import me.ahoo.wow.mongo.MongoFailures
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_FAILED
import org.bson.BsonDocument
import org.bson.BsonInt32
import org.bson.BsonString
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * [MongoLogPlaceholders.elsewhere] tries remaining candidates when a candidate's write does not settle (non-grant
 * failure or uncovered duplicate) and warns of a move only once a candidate settles it (#8077, #8129).
 */
class MongoLogPlaceholderMoveTest {
    private fun unauthorized() = MongoCommandException(
        BsonDocument("ok", BsonInt32(0))
            .append("code", BsonInt32(MongoFailures.UNAUTHORIZED))
            .append("errmsg", BsonString("not authorized")),
        ServerAddress(),
    )

    private fun duplicate() = MongoWriteException(
        WriteError(11000, "E11000 duplicate key error index: _id_ dup key: { _id: 7 }", BsonDocument()),
        ServerAddress(),
        emptySet(),
    )

    private fun emptyFind(): FindIterable<Document> {
        val cursor = mockk<MongoCursor<Document>>(relaxed = true) {
            every { hasNext() } returns false
        }
        return mockk<FindIterable<Document>>(relaxed = true) {
            every { projection(any()) } returns this
            every { first() } returns null
            every { iterator() } returns cursor
            every { (this@mockk as Iterable<Document>).iterator() } returns cursor
        }
    }

    private fun collection(name: String, onInsert: () -> InsertOneResult): Pair<String, AggregateCollection> {
        val appends = mockk<MongoCollection<Document>> {
            every { insertOne(any<Document>()) } answers { onInsert() }
        }
        val reads = mockk<MongoCollection<Document>> {
            every { withReadConcern(any()) } returns this
            every { withReadPreference(any()) } returns this
            every { find(any<Bson>()) } answers { emptyFind() }
        }
        val mock = mockk<AggregateCollection> {
            every { this@mockk.name } returns name
            every { this@mockk.appends } returns appends
            every { log } returns reads
            every { committed } returns reads
        }
        return name to mock
    }

    private fun setupCollections(vararg all: Pair<String, AggregateCollection>): MongoLogCollections = mockk {
        every { appendMillis } returns 1_000L
        every { known() } returns all.map { it.second }
        every { mayInsert(any()) } returns true
        every { insertRefusal(any()) } returns null
        all.forEach { (name, collection) -> every { named(name) } returns collection }
    }

    @Test
    fun `fill skips a candidate that times out and warns only for the candidate that settles`() {
        val refused = collection("wow_log__shop__refused") { throw unauthorized() }
        val timedOut = collection("wow_log__shop__cand1") { throw MongoTimeoutException("timeout") }
        val ok = collection("wow_log__shop__cand2") { InsertOneResult.unacknowledged() }
        val sequencer = mockk<MongoSequencer>(relaxed = true)
        val placeholders = MongoLogPlaceholders(sequencer, setupCollections(refused, timedOut, ok))
        val pastAppend = TimeSource.Monotonic.markNow() - 2.seconds

        val logged = warnings {
            placeholders.fill(refused.second, 0, SEQUENCE, GAP_FAILED, deadline = null, since = pastAppend)
        }

        verify(exactly = 1) { sequencer.settle(0, SEQUENCE) }
        verify(exactly = 0) { sequencer.unfilled(any(), any(), any(), any()) }
        val message = logged.single().formattedMessage
        message.assert()
            .contains("is sent to wow_log__shop__cand2 instead")
            .doesNotContain("wow_log__shop__cand1")
    }

    private fun failingCollection(
        name: String,
        failure: () -> RuntimeException,
    ): Pair<String, AggregateCollection> = collection(name) { throw failure() }

    @Test
    fun `fill records unfilled under the original collection when no candidate settles`() {
        val refused = failingCollection("wow_log__shop__refused", ::unauthorized)
        val timedOut = failingCollection("wow_log__shop__cand1") { MongoTimeoutException("timeout") }
        val uncovered = failingCollection("wow_log__shop__cand2", ::duplicate)
        val sequencer = mockk<MongoSequencer>(relaxed = true)
        val placeholders = MongoLogPlaceholders(sequencer, setupCollections(refused, timedOut, uncovered))
        val pastAppend = TimeSource.Monotonic.markNow() - 2.seconds

        val logged = warnings {
            placeholders.fill(refused.second, 0, SEQUENCE, GAP_FAILED, deadline = null, since = pastAppend)
        }

        verify(exactly = 0) { sequencer.settle(any(), any()) }
        verify(exactly = 1) { sequencer.unfilled(0, SEQUENCE, "wow_log__shop__refused", GAP_FAILED) }
        logged.single().formattedMessage.assert()
            .contains("no other log collection took")
            .doesNotContain("is sent to")
    }

    @Test
    fun `close skips candidates that fail without throwing and settles on a later candidate`() {
        val refused = failingCollection("wow_log__shop__refused", ::unauthorized)
        val timedOut = failingCollection("wow_log__shop__cand1") { MongoTimeoutException("timeout") }
        val uncovered = failingCollection("wow_log__shop__cand2", ::duplicate)
        val ok = collection("wow_log__shop__cand3") { InsertOneResult.unacknowledged() }
        val sequencer = mockk<MongoSequencer>(relaxed = true)
        val placeholders = MongoLogPlaceholders(sequencer, setupCollections(refused, timedOut, uncovered, ok))
        val closing = MongoSequencer.Closing(0, 10L, 12L, refused.first)

        val logged = warnings {
            placeholders.close(closing, deadline = null)
        }

        verify(exactly = 1) { sequencer.settle(closing) }
        logged.single().formattedMessage.assert()
            .contains("is sent to wow_log__shop__cand3 instead")
            .doesNotContain("wow_log__shop__cand1")
            .doesNotContain("wow_log__shop__cand2")
    }

    @Test
    fun `close warns none took and does not settle when every candidate fails to settle`() {
        val refused = collection("wow_log__shop__refused") { throw unauthorized() }
        val timedOut = collection("wow_log__shop__cand1") { throw MongoTimeoutException("timeout") }
        val sequencer = mockk<MongoSequencer>(relaxed = true)
        val placeholders = MongoLogPlaceholders(sequencer, setupCollections(refused, timedOut))
        val closing = MongoSequencer.Closing(0, 10L, 12L, refused.first)

        val logged = warnings {
            placeholders.close(closing, deadline = null)
        }

        verify(exactly = 0) { sequencer.settle(any<MongoSequencer.Closing>()) }
        logged.single().formattedMessage.assert()
            .contains("no other log collection took")
            .doesNotContain("is sent to")
    }

    private fun warnings(block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(MongoEventLog::class.java) as Logger
        val lines = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(lines)
        try {
            block()
        } finally {
            logger.detachAppender(lines)
        }
        return lines.list.filter { it.level == Level.WARN }
    }

    private companion object {
        const val SEQUENCE = 7L
    }
}
