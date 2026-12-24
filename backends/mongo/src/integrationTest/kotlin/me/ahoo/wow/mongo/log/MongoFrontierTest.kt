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

import com.mongodb.MongoException
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Updates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoDatabases
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.unwritten
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.ExecutionLease
import me.ahoo.wow.spi.log.LogEntry
import org.bson.Document
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The frontier of a partition (`MongoEventLog.frontier`, #8429): blocks are per node, so a node's open block below
 * another node's stream can still take a commit below the head. A subscription that starts from the end starts after
 * the frontier, and a tail started there delivers what commits afterwards, below the head or not.
 */
class MongoFrontierTest : MongoLogFixtures() {
    @Test
    fun `an append in flight below another node's stream is delivered to a tail started at the frontier`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext("frontier")
            val order = AggregateType(context, ORDER)
            // Node A's next stream insert is held once armed, its sequence allocated: an append in flight.
            val armed = AtomicBoolean(false)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val hold = { document: Document ->
                if (document.containsKey(MongoEventLog.VERSION) && armed.getAndSet(false)) {
                    entered.countDown()
                    release.await(WAIT, TimeUnit.MILLISECONDS)
                }
            }
            val a = MongoEventLog(
                faulty(
                    many = { documents, insert ->
                        documents.forEach(hold)
                        insert(documents)
                    },
                    insert = { document, write ->
                        hold(document)
                        write()
                    },
                ),
                MongoLogFixture.DATABASE,
                context,
                1,
            ).also { it.createSchema() }
            val first = a.sequenceOf(stream("a-1", 1, aggregate = order))
            armed.set(true)
            val inFlight = async(Dispatchers.IO) { a.append(stream("x", 1, aggregate = order)) }
            entered.await(WAIT, TimeUnit.MILLISECONDS).assert().isTrue()
            // Node B appends without the lease (the degraded path): a block of its own, above A's.
            val b = MongoLogFixture.log(1, context)
            val above = withContext(ExecutionLease.NOT_HELD) { b.sequenceOf(stream("y", 1, aggregate = order)) }
            b.head(0).assert().isEqualTo(above)

            val start = b.frontier(0)
            start.assert().isEqualTo(first)
            val delivered = async(Dispatchers.IO) { b.tailed(start, "x") }
            release.countDown()
            inFlight.await().assert().isInstanceOf(AppendOutcome.Committed::class.java)
            delivered.await().stream.ref.id.assert().isEqualTo("x")
        }

    @Test
    fun `one node's group commit across two collections holds the frontier below a stream it wrote first`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext("frontier")
            val order = AggregateType(context, ORDER)
            val cart = AggregateType(context, "cart")
            // One ordered insertMany per collection: order's streams (1 and 3) first, then cart's (2), held here.
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val log = MongoEventLog(
                faulty(
                    many = { documents, insert ->
                        val held = documents.any {
                            it.containsKey(MongoEventLog.VERSION) && it.getLong(MongoEventLog.SEQUENCE) == 2L
                        }
                        if (held) {
                            entered.countDown()
                            release.await(WAIT, TimeUnit.MILLISECONDS)
                        }
                        insert(documents)
                    },
                ),
                MongoLogFixture.DATABASE,
                context,
                1,
            ).also { it.createSchema() }
            val group = listOf(
                stream("a", 1, aggregate = order),
                stream("b", 1, aggregate = cart),
                stream("c", 1, aggregate = order),
            ).map { Append.of(it) }
            val appended = async(Dispatchers.IO) { log.appendAll(group) }
            entered.await(WAIT, TimeUnit.MILLISECONDS).assert().isTrue()
            log.head(0).assert().isEqualTo(3L)

            val start = log.frontier(0)
            start.assert().isEqualTo(1L)
            val delivered = async(Dispatchers.IO) { log.tailed(start, "b") }
            release.countDown()
            appended.await().forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
            delivered.await().position.sequence.assert().isEqualTo(2L)
        }

    @Test
    fun `a node's open block below another node's stream holds the frontier, read a window at a time`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext("frontier")
            val order = AggregateType(context, ORDER)
            val a = MongoLogFixture.log(1, context)
            val written = (1..3).map { a.sequenceOf(stream("a-$it", 1, aggregate = order)) }
            // Windows of two sequences: the frontier is found in the second.
            val b = MongoLogFixture.log(1, context, tailBatch = 2)
            withContext(ExecutionLease.NOT_HELD) { b.sequenceOf(stream("y", 1, aggregate = order)) }

            val start = b.frontier(0)
            start.assert().isEqualTo(written.last())
            // A's next append lands in its open block, below the head: after the frontier all the same.
            val later = a.sequenceOf(stream("z", 1, aggregate = order))
            (later > start).assert().describedAs("$later lies after the frontier $start").isTrue()
            (later < checkNotNull(b.head(0))).assert().describedAs("$later lies below the head").isTrue()
            b.tailed(start, "z").position.sequence.assert().isEqualTo(later)
        }

    @Test
    fun `once a tail seals a node's open block below another node's stream, the frontier is the head`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext("frontier")
            val order = AggregateType(context, ORDER)
            val a = MongoLogFixture.log(1, context)
            val first = a.sequenceOf(stream("a-1", 1, aggregate = order))
            val b = MongoLogFixture.log(1, context)
            val head = withContext(ExecutionLease.NOT_HELD) { b.sequenceOf(stream("y", 1, aggregate = order)) }
            val reader = SealNode(MongoLogFixture.client, context, "reader")
            val block = reader.blocks().single { first in it.from..it.to }
            b.frontier(0).assert().isEqualTo(first)

            // A third node's tail (a service's own subscription, #8598) waits at A's next sequence, B's stream past it,
            // and seals A's block after the stall grace: it delivers B's stream once the block is off the list.
            MongoLogFixture.log(1, context).tailed(first, "y").position.sequence.assert().isEqualTo(head)
            reader.blocks().none { it.node == block.node && it.from == block.from }.assert().isTrue()

            val start = b.frontier(0)
            start.assert().isEqualTo(head)
            // Every sequence of A's block holds a stream or a seal's placeholder in each collection the block names:
            // no stream can land at or below the start any more, A's next one included.
            val database = MongoDatabases.of(MongoLogFixture.client, MongoLogFixture.DATABASE)
            val inBlock = Filters.and(
                Filters.eq(MongoEventLog.PARTITION, 0),
                Filters.gte(MongoEventLog.SEQUENCE, block.from),
                Filters.lte(MongoEventLog.SEQUENCE, block.to),
            )
            block.collections.forEach { name ->
                database.getCollection(name).countDocuments(inBlock).assert().describedAs(name)
                    .isEqualTo(block.to - block.from + 1)
            }
            val later = a.sequenceOf(stream("a-1", 2, aggregate = order))
            (later > start).assert().describedAs("$later lies after the frontier $start").isTrue()
            b.tailed(start, "a-1").position.sequence.assert().isEqualTo(later)
        }

    @Test
    fun `the frontier is 0 for an empty partition, and the head when no block below it can take a stream`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext("frontier")
            val log = MongoLogFixture.log(1, context)
            log.frontier(0).assert().isZero()
            val head = log.sequenceOf(stream("a-1", 1, aggregate = AggregateType(context, ORDER)))
            // Its own block holds the head: read up to it.
            log.frontier(0).assert().isEqualTo(head)
            // Taken off the list (its node's next reservation, or a tail): no block lists the head.
            counters(context).updateOne(Filters.eq("_id", 0), Updates.set(MongoSequencer.BLOCKS, emptyList<Document>()))
            log.frontier(0).assert().isEqualTo(head)
            assertThrownBy<IllegalArgumentException> { runBlocking { log.frontier(1) } }
                .hasMessage("No partition 1 among 1.")
            assertThrownBy<IllegalArgumentException> { runBlocking { log.frontier(-1) } }
                .hasMessage("No partition -1 among 1.")
        }

    @Test
    fun `a counter read older than the head caps the frontier at the sequence it had reserved`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext("frontier")
        val log = MongoLogFixture.log(1, context)
        log.sequenceOf(stream("a-1", 1, aggregate = AggregateType(context, ORDER)))
        // A majority read of the counter older than the head's (a new primary's commit point, #7619): from before the
        // block was reserved, so it lists none and reserved nothing. A block it does not list starts above that.
        val database = MongoDatabases.of(MongoLogFixture.client, MongoLogFixture.DATABASE)
        val stale = database.getCollection("frontier_stale_${context.replace('-', '_')}")
        stale.insertOne(
            Document("_id", 0).append(MongoEventLog.SEQUENCE, 0L).append(MongoSequencer.BLOCKS, emptyList<Document>()),
        )
        val countersName = MongoNames.of(MongoEventLog.PARTITIONS_PREFIX, context)
        val collections = MongoLogCollections(
            MongoLogFixture.client,
            database,
            database.getCollection(MongoEventLog.REGISTRY),
            context,
            1,
            countersName,
            Ddl.AUTO,
            MongoLogFixture.sharded,
            MongoEventLogOptions().appendTimeout.inWholeMilliseconds,
        )
        val sequencer = MongoSequencer(database.getCollection(countersName), "reader", MongoEventLog.BLOCK, 1)
        val frontier = MongoFrontier(stale, collections, sequencer, MongoEventLogOptions.DEFAULT_TAIL_BATCH) {
            runBlocking { log.head(it) }
        }

        frontier.frontierOf(0).assert().isZero()
    }

    @Test
    fun `a closing's placeholder and a finished seal's are stepped over to the head`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext("frontier")
        val order = AggregateType(context, ORDER)
        // W hands off: its block's remainder is closed, and the block stays listed, done.
        val w = MongoLogFixture.log(1, context, listOf(ORDER))
        w.sequenceOf(stream("w-1", 1, aggregate = order))
        w.handedOff(0)
        // Z's block, above it, is sealed whole by another node: off the list, its placeholders final.
        val z = MongoLogFixture.log(1, context)
        val zombie = z.sequenceOf(stream("z-1", 1, aggregate = order))
        val sealer = SealNode(MongoLogFixture.client, context, "sealer")
        sealer.placeholders.seal(0, sealer.blocks().single { zombie in it.from..it.to })
        val b = MongoLogFixture.log(1, context)
        val head = b.sequenceOf(stream("b-1", 1, aggregate = order))
        (head > zombie).assert().isTrue()

        b.frontier(0).assert().isEqualTo(head)
    }

    @Test
    fun `a fill's placeholder, of an append that wrote nothing, is stepped over`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext("frontier")
        val order = AggregateType(context, ORDER)
        // A's next stream insert is refused as one that wrote nothing: its sequence is filled, final.
        val armed = AtomicBoolean(false)
        val a = MongoEventLog(
            faulty(
                insert = { document, write ->
                    if (document.containsKey(MongoEventLog.VERSION) && armed.getAndSet(false)) throw wroteNothing()
                    write()
                },
            ),
            MongoLogFixture.DATABASE,
            context,
            1,
        ).also { it.createSchema() }
        a.sequenceOf(stream("a-1", 1, aggregate = order))
        armed.set(true)
        a.append(stream("x", 1, aggregate = order)).unwritten<MongoException>()
        val after = a.sequenceOf(stream("a-3", 1, aggregate = order))
        val b = MongoLogFixture.log(1, context)
        withContext(ExecutionLease.NOT_HELD) { b.sequenceOf(stream("y", 1, aggregate = order)) }

        b.frontier(0).assert().isEqualTo(after)
    }

    @Test
    fun `a seal's placeholder in a block still listed holds the frontier before it`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext("frontier")
        val zombie = MongoLogFixture.log(1, context, listOf(ORDER, REFUND))
        val first = zombie.sequenceOf(stream("o-1", 1, aggregate = AggregateType(context, ORDER)))
        // The refund collection's seal fails: the block stays listed, sealed in order alone, where the zombie's late
        // refund stream may still land.
        var seals = 0
        val sealer = SealNode(
            faulty(many = { documents, insert -> if (++seals != 2) insert(documents) }),
            context,
            "sealer",
        )
        val block = sealer.blocks().single()
        assertThrownBy<MongoException> { sealer.placeholders.seal(0, block) }
        val b = MongoLogFixture.log(1, context)
        withContext(ExecutionLease.NOT_HELD) {
            b.sequenceOf(stream("o-2", 1, aggregate = AggregateType(context, ORDER)))
        }

        b.frontier(0).assert().isEqualTo(first)
    }

    private fun counters(context: String) = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
        .getCollection(MongoNames.of(MongoEventLog.PARTITIONS_PREFIX, context))

    /** The sequence [stream] is committed at. */
    private suspend fun MongoEventLog.sequenceOf(stream: EventStreamRecord): Long =
        (append(stream) as AppendOutcome.Committed).position.sequence

    /** The entry of aggregate [id] a tail of partition 0 after [after] delivers, within the stall grace and a margin. */
    private suspend fun MongoEventLog.tailed(after: Long, id: String): LogEntry =
        withTimeout(TAIL_TIMEOUT_MS + MongoEventLog.STALL_GRACE.inWholeMilliseconds * 2) {
            tail(0, after).first { it.stream.ref.id == id }
        }

    private companion object {
        const val ORDER = "order"
        const val REFUND = "refund"

        /** The bound of a wait for the held insert to be reached, or released: the test releases it at once. */
        const val WAIT = 15_000L
    }
}
