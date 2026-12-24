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

import com.mongodb.client.ClientSession
import com.mongodb.client.MongoClient
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Updates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.CountedMongo
import me.ahoo.wow.mongo.unwritten
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.AppendOutcome
import org.bson.Document
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * An append's round trips, all of them, within `append-timeout` from the call's start (#6744): so that a command
 * appending during an outage is answered before its wait ends. A transaction that holds a document stands for a server
 * that does not answer a write that needs it, and a `$where` that sleeps for one that does not answer a read.
 */
class MongoLogAppenderDeadlineTest : MongoLogFixtures() {
    @Test
    fun `an append that reserves a block while the counter does not answer fails within the append timeout`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext()
            val log = log(context)
            holding(counters(context), Filters.eq("_id", 0)) {
                val started = TimeSource.Monotonic.markNow()
                // The reservation fails: nothing of the append was written.
                log.append(stream("a", 1, aggregate = AggregateType(context, "order")))
                    .unwritten<StorageUnavailableException>()

                // Before, the reservation waited for the operation timeout (6 s here).
                started.elapsedNow().assert().isLessThan(APPEND_TIMEOUT * 2)
            }
        }

    @Test
    fun `an append whose read of the previous stream gets no answer fails within the append timeout`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext()
            val order = AggregateType(context, "order")
            // The aggregate's first stream, appended by another node: this log does not remember it, so it reads it.
            log(context).append(stream("a", 1, aggregate = order)).assert()
                .isInstanceOf(AppendOutcome.Committed::class.java)
            val slow = AtomicBoolean()
            val sleeping = Filters.where("sleep($SLOW_MILLIS) || true")
            val log = log(context, faulty(slowed = { if (slow.get()) Filters.and(it, sleeping) else it }))
            slow.set(true)
            val started = TimeSource.Monotonic.markNow()
            // The read fails: nothing of the append was written.
            log.append(stream("a", 2, aggregate = order)).unwritten<StorageUnavailableException>()

            // Before, the read waited for the server (3 s here), within the operation timeout.
            started.elapsedNow().assert().isLessThan(APPEND_TIMEOUT * 1.5)
        }

    @Test
    fun `an append that waits for its partition's sequencer behind another's reservation counts the wait`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext()
            val log = log(context)
            holding(counters(context), Filters.eq("_id", 0)) {
                // Two appends of one partition at once: one reserves a block while the counter does not answer, the
                // other waits for the partition's sequencer meanwhile.
                val took = runBlocking(Dispatchers.Default) {
                    listOf("a", "b").map { id ->
                        async {
                            val started = TimeSource.Monotonic.markNow()
                            runCatching { log.append(stream(id, 1, aggregate = AggregateType(context, "order"))) }
                            started.elapsedNow()
                        }
                    }.awaitAll()
                }

                // With a bound from its first round trip, the one that waited would reserve for a whole bound after.
                took.forEach { it.assert().isLessThan(APPEND_TIMEOUT * 1.5) }
            }
        }

    @Test
    fun `an append's later round trips take what is left of its bound, not a bound each`(): Unit = runBlocking {
        // Reserve, insert (conflicts on version_key), lookups and placeholder all share one AppendDeadline. Checking
        // each command's maxTimeMS holds the rule directly without depending on wall-clock completion on a loaded host.
        val context = MongoLogFixture.newContext()
        val order = AggregateType(context, "order")
        log(context).append(stream("a", 1, aggregate = order)).assert()
            .isInstanceOf(AppendOutcome.Committed::class.java)

        val firstInsert = AtomicBoolean(true)
        val client = faulty(
            real = CountedMongo.client,
            reserve = { Thread.sleep(STEP.inWholeMilliseconds) },
            insert = { _, write ->
                if (firstInsert.compareAndSet(true, false)) {
                    try {
                        write()
                    } finally {
                        Thread.sleep(STEP.inWholeMilliseconds)
                    }
                } else {
                    write()
                }
            },
        )
        val log = log(
            context,
            client,
            appendTimeout = REMAINING_APPEND_TIMEOUT,
            operationTimeout = REMAINING_OPERATION_TIMEOUT,
        )

        val (outcome, sent) = CountedMongo.commandsOf {
            runBlocking { log.append(stream("a", 1, aggregate = order)) }
        }

        outcome.assert().isInstanceOf(AppendOutcome.Conflict::class.java)
        val countersName = countersCollection(context)
        val orderName = collection(context, "order")
        // Leave out the one-time registry read (`wow_log_aggregate`) that seeds the block's known collections.
        val bounded = sent.filter { it.collection != MongoEventLog.REGISTRY }
        bounded.assert().containsExactly(
            CountedMongo.Sent("findAndModify", countersName),
            CountedMongo.Sent("insert", orderName),
            CountedMongo.Sent("find", orderName),
            CountedMongo.Sent("find", orderName),
            CountedMongo.Sent("insert", orderName),
        )
        val bounds = bounded.map { checkNotNull(it.maxTimeMS) { "Command ${it.name} carried no maxTimeMS." } }
        val reserveBound = bounds[0]
        val insertBound = bounds[1]
        val laterBounds = bounds.drop(2)
        val minDrop = (STEP - BOUND_MARGIN).inWholeMilliseconds
        val fullBound = REMAINING_APPEND_TIMEOUT.inWholeMilliseconds

        reserveBound.assert().isPositive().isLessThanOrEqualTo(fullBound)
        insertBound.assert().isPositive().isLessThanOrEqualTo(reserveBound - minDrop)
        laterBounds.forEach { bound ->
            bound.assert().isPositive().isLessThanOrEqualTo(insertBound - minDrop)
        }
    }

    private fun log(
        context: String,
        client: MongoClient = MongoLogFixture.client,
        appendTimeout: Duration = APPEND_TIMEOUT,
        operationTimeout: Duration = OPERATION_TIMEOUT,
    ) = MongoEventLog(
        client,
        MongoLogFixture.DATABASE,
        context,
        1,
        options = MongoEventLogOptions(appendTimeout = appendTimeout, operationTimeout = operationTimeout),
    ).also {
        it.createSchema()
        it.createCollection("order")
    }

    private fun counters(context: String) =
        MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE).getCollection(countersCollection(context))

    /**
     * Runs [block] while a transaction holds the document [filter] matches in [collection] (an update of it): a write
     * that needs it waits.
     */
    private inline fun <T> holding(
        collection: com.mongodb.client.MongoCollection<Document>,
        filter: org.bson.conversions.Bson,
        block: () -> T,
    ): T = MongoLogFixture.client.startSession().use { session: ClientSession ->
        session.startTransaction()
        collection.updateOne(session, filter, Updates.inc("held", 1))
        try {
            block()
        } finally {
            session.abortTransaction()
        }
    }

    private companion object {
        val APPEND_TIMEOUT = 1.seconds
        val OPERATION_TIMEOUT = 6.seconds
        val REMAINING_APPEND_TIMEOUT = 30.seconds
        val REMAINING_OPERATION_TIMEOUT = 60.seconds
        val STEP = 500.milliseconds
        val BOUND_MARGIN = 150.milliseconds
        const val SLOW_MILLIS = 3_000
    }
}
