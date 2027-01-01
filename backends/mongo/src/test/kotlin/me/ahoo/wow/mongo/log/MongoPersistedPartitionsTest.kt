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

import com.mongodb.MongoCommandException
import com.mongodb.MongoException
import com.mongodb.MongoSocketException
import com.mongodb.MongoTimeoutException
import com.mongodb.ServerAddress
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.mongo.MongoFailures
import me.ahoo.wow.mongo.MongoFrozenShapeSupport.findIterableOf
import me.ahoo.wow.mongo.MongoStore
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.store.HeldLogs
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.facet
import me.ahoo.wow.spi.timer.Timer
import org.bson.BsonDocument
import org.bson.BsonInt32
import org.bson.BsonString
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test

/**
 * The partition count a log was created with, as MongoDB holds it ([MongoLogPartitions.persisted]): the registry's
 * marker, else the counters. The collections answer finds alone, so a write, or a collection made, fails a test.
 */
class MongoPersistedPartitionsTest {
    private var marker: Document? = null
    private var counterIds: List<Any> = emptyList()
    private var registryFailure: MongoException? = null
    private var countersFailure: MongoException? = null
    private val asked = mutableListOf<Bson>()

    private val registry: MongoCollection<Document> = mockk {
        every { withReadConcern(any()) } returns this
        every { withWriteConcern(any()) } returns this
        every { find(any<Bson>()) } answers {
            registryFailure?.let { throw it }
            asked += firstArg<Bson>()
            findIterableOf(listOfNotNull(marker))
        }
    }
    private val counters: MongoCollection<Document> = mockk {
        every { withReadConcern(any()) } returns this
        every { withWriteConcern(any()) } returns this
        every { find() } answers {
            countersFailure?.let { throw it }
            findIterableOf(counterIds.map { Document("_id", it) })
        }
    }
    private val database: MongoDatabase = mockk {
        every { codecRegistry } returns mockk(relaxed = true)
        every { withCodecRegistry(any()) } returns this
        every { withWriteConcern(any()) } returns this
        every { withReadPreference(any()) } returns this
        every { withTimeout(any(), any()) } returns this
        every { getCollection(MongoEventLog.REGISTRY) } returns registry
        every { getCollection(COUNTERS) } returns counters
        every { getCollection("wow_timer_aggregate") } returns mockk()
    }
    private val admin: MongoDatabase = mockk {
        every { withTimeout(any(), any()) } returns this
        every { runCommand(any<Bson>()) } returns Document("setName", "rs0")
    }
    private val client: MongoClient = mockk {
        every { getDatabase("admin") } returns admin
        every { getDatabase(DATABASE) } returns database
    }

    private fun persisted(): Int? = MongoLogPartitions.persisted(database, CONTEXT)

    @Test
    fun `the marker should tell the count, the counters not asked`() {
        marker = Document("_id", MARKER).append("partitions", 16)
        persisted().assert().isEqualTo(16)
        asked.single().toBsonDocument().assert().isEqualTo(BsonDocument("_id", BsonString(MARKER)))
        verify(exactly = 0) { counters.find() }
        MongoHeldLogs(database).partitionsOf(CONTEXT).assert().isEqualTo(16)
    }

    @Test
    fun `a marker of no valid count should tell none, whatever the counters`() {
        counterIds = (0 until 16).toList()
        listOf(0, -1, 3, Partitioner.SLOTS * 2, 16L, "16", null).forEach { count ->
            marker = Document("_id", MARKER).append("partitions", count)
            persisted().assert().describedAs("$count").isNull()
        }
        verify(exactly = 0) { counters.find() }
    }

    @Test
    fun `without a marker the counters should tell the count, in any order`() {
        for (count in listOf(1, 2, 16, 64, Partitioner.SLOTS)) {
            counterIds = (0 until count).reversed().toList()
            persisted().assert().isEqualTo(count)
        }
        // One of them missing is told by the start's own check, of the count they were created as.
        counterIds = listOf(0, 1, 3)
        persisted().assert().isEqualTo(4)
    }

    @Test
    fun `without a marker, counters of no valid count or of no partition should tell none`() {
        listOf(
            emptyList(),
            listOf(0, 1, 2),
            listOf(-1, 0),
            listOf(0, Partitioner.SLOTS),
            listOf(0, 1L),
            listOf("0", 1),
        ).forEach { ids ->
            counterIds = ids
            persisted().assert().describedAs("$ids").isNull()
        }
    }

    @Test
    fun `an account that may not read the registry or the counters should be told none, for the start to refuse`() {
        registryFailure = commandFailure(MongoFailures.UNAUTHORIZED)
        persisted().assert().isNull()
        registryFailure = null
        countersFailure = commandFailure(MongoFailures.UNAUTHORIZED)
        persisted().assert().isNull()
    }

    @Test
    fun `any other failure should be thrown as it is, never taken for a new log`() {
        val failures = listOf(
            MongoSocketException("connection reset", ServerAddress()),
            MongoTimeoutException("no server"),
            commandFailure(NOT_WRITABLE_PRIMARY),
        )
        failures.forEach { failure ->
            registryFailure = failure
            thrownBy { persisted() }.assert().isSameAs(failure)
            thrownBy { MongoEventLog(client, DATABASE, CONTEXT) }.assert().isSameAs(failure)
            registryFailure = null
            countersFailure = failure
            thrownBy { persisted() }.assert().isSameAs(failure)
            countersFailure = null
        }
    }

    @Test
    fun `a log given no count should take the persisted one, else the default, and one given a count ask nothing`() {
        MongoEventLog(client, DATABASE, CONTEXT).partitions.assert().isEqualTo(64)
        counterIds = (0 until 16).toList()
        MongoEventLog(client, DATABASE, CONTEXT, partitions = null).partitions.assert().isEqualTo(16)

        asked.clear()
        MongoEventLog(client, DATABASE, CONTEXT, 32).partitions.assert().isEqualTo(32)
        asked.assert().isEmpty()
        // Refused before MongoDB is asked anything: this client answers nothing.
        assertThrownBy<IllegalArgumentException> { MongoEventLog(mockk(), DATABASE, CONTEXT, 3) }
            .message().contains("A log has 3 partitions")
    }

    @Test
    fun `the timers of a store should be in the partitions of its opened log, whatever count they are opened with`() {
        val store = MongoStore(StoreConfig("main", "mongo"), client, DATABASE)
        store.log(CONTEXT, 4).partitions.assert().isEqualTo(4)
        val timers = store.timers(CONTEXT, 64)
        val owner = AggregateType(CONTEXT, "order").ref("t", "o-1")
        val elsewhere = (Partitioner.partitionOf(owner, 4) + 1) % 4
        assertThrownBy<IllegalArgumentException> { runBlocking { timers.put(timer(elsewhere)) } }
            .message().endsWith("of 4.")
        // The store's facet asks the same database.
        marker = Document("_id", MARKER).append("partitions", 8)
        store.facet<HeldLogs>()!!.partitionsOf(CONTEXT).assert().isEqualTo(8)
    }

    private fun timer(partition: Int): Timer {
        val owner = AggregateType(CONTEXT, "order").ref("t", "o-1")
        return Timer(
            id = "tm-1",
            owner = owner,
            key = "k",
            version = 1,
            partition = partition,
            rule = ScheduleRule.At(5),
            dueAt = 5,
            target = owner,
            commandType = "$CONTEXT.order.Cancel",
            body = "{}",
            sourceRequestId = "req-tm-1",
            sourceAppendId = "append-1",
        )
    }

    private fun thrownBy(block: () -> Unit): Throwable? = runCatching(block).exceptionOrNull()

    private fun commandFailure(code: Int) = MongoCommandException(
        BsonDocument("ok", BsonInt32(0)).append("code", BsonInt32(code)).append("errmsg", BsonString("refused")),
        ServerAddress(),
    )

    private companion object {
        const val DATABASE = "wow"
        const val CONTEXT = "shop"
        const val COUNTERS = "wow_log_partition__shop"
        const val MARKER = "$COUNTERS#partitions"
        const val NOT_WRITABLE_PRIMARY = 10107
    }
}
