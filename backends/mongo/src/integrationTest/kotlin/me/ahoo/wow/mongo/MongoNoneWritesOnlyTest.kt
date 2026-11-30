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

package me.ahoo.wow.mongo

import com.mongodb.client.model.Filters
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoNoneFixtures.ORDER
import me.ahoo.wow.mongo.MongoNoneFixtures.collectionExists
import me.ahoo.wow.mongo.MongoNoneFixtures.log
import me.ahoo.wow.mongo.MongoNoneFixtures.logName
import me.ahoo.wow.mongo.MongoNoneFixtures.newDatabase
import me.ahoo.wow.mongo.MongoNoneFixtures.stream
import me.ahoo.wow.mongo.MongoNoneFixtures.timer
import me.ahoo.wow.mongo.MongoNoneFixtures.timers
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.subscription.MongoCheckpointStore
import me.ahoo.wow.mongo.subscription.MongoLeaseStore
import me.ahoo.wow.mongo.timer.MongoTimerStore
import me.ahoo.wow.spi.Ddl
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Under `ddl: none` the unique keys are looked for before a write that may insert into a collection (#7545), and only
 * then: a node's start, a read, a cancel and a find check nothing, as on any other mode, so a type that never wrote
 * needs no collection; a write refused for its keys leaves no record in the registries; and the listing keeps to the
 * bound of the call that makes it.
 */
class MongoNoneWritesOnlyTest {
    private val client = MongoLogFixture.client
    private val counted = CountedMongo.client

    @Test
    fun `a none log's start and reads of a collection that does not exist are not refused, and list no indexes`(): Unit =
        runBlocking {
            val database = newDatabase()
            val context = MongoLogFixture.newContext("none")
            val ref = AggregateType(context, ORDER).ref("t", "a")
            val mark = CountedMongo.begin()
            // What a node's start does for each type when it serves its events queries (createCollection), then reads.
            val log = log(database, context, Ddl.NONE, aggregates = listOf(ORDER), on = counted)
            log.readEntries(ref).toList().assert().isEmpty()
            log.readTail(ref, 1, 0).streams.assert().isEmpty()
            listed(mark).assert().isEmpty()
            collectionExists(database, logName(context)).assert().isFalse()
        }

    @Test
    fun `a none timer store's find and cancels of a type without a collection are not refused, and need none`(): Unit =
        runBlocking {
            val database = newDatabase()
            val context = MongoLogFixture.newContext("none")
            val ref = AggregateType(context, ORDER).ref("t", "o-1")
            val mark = CountedMongo.begin()
            val timers = timers(database, context, Ddl.NONE, on = counted)
            timers.find(ref, "k").assert().isNull()
            timers.cancel(ref, "k", 1)
            timers.cancelAll(ref, 1)
            listed(mark).assert().isEmpty()
            collectionExists(database, timers.collectionName(ORDER)).assert().isFalse()
        }

    @Test
    fun `a first append and a first put refused for their keys leave no record in the registries`(): Unit =
        runBlocking {
            val database = newDatabase()
            val context = MongoLogFixture.newContext("none")
            val log = log(database, context, Ddl.NONE)
            assertThrownBy<IllegalStateException> {
                runBlocking { log.append(stream(AggregateType(context, ORDER).ref("t", "a"))) }
            }
            val timers = timers(database, context, Ddl.NONE)
            assertThrownBy<IllegalStateException> {
                runBlocking { timers.put(timer(AggregateType(context, ORDER).ref("t", "o-1"))) }
            }
            client.getDatabase(database).getCollection(MongoEventLog.REGISTRY)
                .find(Filters.eq("_id", logName(context))).first().assert().isNull()
            client.getDatabase(database).getCollection(MongoTimerStore.REGISTRY)
                .find(Filters.eq("_id", timers.collectionName(ORDER))).first().assert().isNull()
        }

    @Test
    fun `a lease call lists within what is left of its deadline, and the other stores within their timeout`(): Unit =
        runBlocking {
            val database = newDatabase()
            MongoLeaseStore(client, database).createSchema()
            MongoCheckpointStore(client, database).createSchema()
            val leases = MongoLeaseStore(counted, database, ddl = Ddl.NONE, operationTimeout = TIMEOUT)
            val checkpoints = MongoCheckpointStore(counted, database, ddl = Ddl.NONE, operationTimeout = TIMEOUT)

            val acquired = CountedMongo.begin()
            leases.acquire("g", 0, "n-1", TTL).assert().isNotNull()
            boundsOfListing(acquired).single().assert().isNotNull().isPositive()
                .isLessThanOrEqualTo(TTL.inWholeMilliseconds)
            val saved = CountedMongo.begin()
            checkpoints.save("g", "s", 0, 5)
            boundsOfListing(saved).single().assert().isNotNull().isGreaterThan(TTL.inWholeMilliseconds)
                .isLessThanOrEqualTo(TIMEOUT.inWholeMilliseconds)
        }

    /** The collections whose indexes [CountedMongo.client] listed since [mark]. */
    private fun listed(mark: Int): List<String?> =
        CountedMongo.since(mark).filter { it.name == LIST_INDEXES }.map { it.collection }

    /** The time each listing since [mark] gave the server. */
    private fun boundsOfListing(mark: Int): List<Long?> =
        CountedMongo.since(mark).filter { it.name == LIST_INDEXES }.map { it.maxTimeMS }

    private companion object {
        const val LIST_INDEXES = "listIndexes"
        val TTL = 3.seconds
        val TIMEOUT = 20.seconds
    }
}
