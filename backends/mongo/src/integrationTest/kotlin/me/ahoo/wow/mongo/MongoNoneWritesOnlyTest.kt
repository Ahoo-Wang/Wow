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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.mongodb.client.model.Filters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import me.ahoo.wow.mongo.log.MongoEventLogOptions
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.subscription.MongoCheckpointStore
import me.ahoo.wow.mongo.subscription.MongoLeaseStore
import me.ahoo.wow.mongo.timer.MongoTimerStore
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.seconds

/**
 * Under `ddl: none` the unique keys are looked for before a write that may insert into a collection (#7545), and only
 * then: a node's start, a read, a cancel and a find look for none, as on any other mode, so a type that never wrote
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
    fun `a none start makes sure of no collection its registries list, lists no indexes and reads no type's record`(): Unit =
        runBlocking {
            val database = newDatabase()
            val context = MongoLogFixture.newContext("none")
            val type = AggregateType(context, ORDER)
            // Both registries list the type: a store under none records a collection at a first use that writes none.
            log(database, context, Ddl.NONE, aggregates = listOf(ORDER))
            timers(database, context, Ddl.NONE).find(type.ref("t", "o-1"), "k")

            val mark = CountedMongo.begin()
            timers(database, context, Ddl.NONE, on = counted)
            // Under ddl none, createSchema still checks wow_format but sends no index listing or registry reads.
            CountedMongo.since(mark).filterNot { it.collection == MongoFormat.COLLECTION }.assert().isEmpty()

            val starting = MongoEventLog(counted, database, context, 1, options = MongoEventLogOptions(ddl = Ddl.NONE))
            starting.accessWalks.serve(mapOf(type to "schema"))
            val started = CountedMongo.commandsOf { starting.createSchema() }.second
            started.filter { it.name == LIST_INDEXES }.assert().isEmpty()
            // Its one read of the registry is its partition count's: no type's record is read.
            started.filter { it.name == "find" && it.collection == MongoEventLog.REGISTRY }.assert().hasSize(1)
        }

    @Test
    fun `a first append and a first put refused for their keys leave no record in the registries`(): Unit =
        runBlocking {
            val database = newDatabase()
            val context = MongoLogFixture.newContext("none")
            val log = log(database, context, Ddl.NONE)
            log.append(stream(AggregateType(context, ORDER).ref("t", "a"))).unwritten<IllegalStateException>()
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
            leases.acquire(LeaseGroup.of("", "g"), 0, "n-1", TTL).assert().isNotNull()
            boundsOfListing(acquired).single().assert().isNotNull().isPositive()
                .isLessThanOrEqualTo(TTL.inWholeMilliseconds)
            val saved = CountedMongo.begin()
            checkpoints.saveAll(CheckpointGroup.of(LeaseGroup.of("svc", "g")), listOf(Checkpoint.of("s", 0, 5)))
            boundsOfListing(saved).single().assert().isNotNull().isGreaterThan(TTL.inWholeMilliseconds)
                .isLessThanOrEqualTo(TIMEOUT.inWholeMilliseconds)
        }

    @Test
    fun `a seal of a block naming a collection that does not exist waits, saying so, until it exists with its keys`(): Unit =
        runBlocking {
            val database = newDatabase()
            val context = MongoLogFixture.newContext("none")
            val order = AggregateType(context, ORDER)
            val refund = AggregateType(context, REFUND)
            val auto = log(database, context, Ddl.AUTO, listOf(ORDER))
            // A read records refund's collection, which nobody created; the stopped node's block then names it.
            log(database, context, Ddl.NONE).readEntries(refund.ref("t", "r")).toList()
            log(database, context, Ddl.NONE).append(stream(order.ref("t", "o-1")))
            val node = log(database, context, Ddl.NONE)
            node.append(stream(order.ref("t", "o-2")))
            val logger = LoggerFactory.getLogger(MongoEventLog::class.java) as Logger
            val errors = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(errors)
            val delivered = ArrayList<String>()
            val tailing = launch(Dispatchers.IO) { node.tail(0, 1).collect { delivered += it.stream.ref.id } }
            try {
                val refunds = MongoNames.of("wow_log", context, REFUND)
                withTimeout(WAIT) {
                    while (synchronized(errors.list) { errors.list.none { it.level == Level.ERROR } }) delay(POLL)
                }
                synchronized(errors.list) { errors.list.first { it.level == Level.ERROR }.formattedMessage }.assert()
                    .contains("The tail of partition 0 of $context waits at sequence 2")
                    .contains("The collection $refunds does not exist")
                collectionExists(database, refunds).assert().isFalse()
                delivered.assert().isEmpty()

                auto.createCollection(REFUND)
                withTimeout(WAIT) { while (delivered.isEmpty()) delay(POLL) }
                delivered.assert().containsExactly("o-2")
            } finally {
                tailing.cancelAndJoin()
                logger.detachAppender(errors)
            }
        }

    /** The collections whose indexes [CountedMongo.client] listed since [mark]. */
    private fun listed(mark: Int): List<String?> =
        CountedMongo.since(mark).filter { it.name == LIST_INDEXES }.map { it.collection }

    /** The time each listing since [mark] gave the server. */
    private fun boundsOfListing(mark: Int): List<Long?> =
        CountedMongo.since(mark).filter { it.name == LIST_INDEXES }.map { it.maxTimeMS }

    private companion object {
        const val LIST_INDEXES = "listIndexes"
        const val REFUND = "refund"
        const val WAIT = 15_000L
        const val POLL = 50L
        val TTL = 3.seconds
        val TIMEOUT = 20.seconds
    }
}
