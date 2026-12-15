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

package me.ahoo.wow.spring.boot

import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.runtime.log.HandoffLog
import me.ahoo.wow.runtime.subscription.SubscriptionStart
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.ExecutionLease
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * Where a subscription's first start in a partition puts it on MongoDB, whose nodes take blocks of sequences ahead
 * (#8429): node A holds an open block, node B commits above it without the lease, a new subscription starts, then A's
 * next stream commits below B's. The subscription must handle it: a start never lies past a sequence that can still
 * commit.
 */
class MongoSubscriptionStartTest {
    private val context = "start_${UUID.randomUUID().toString().take(8)}"
    private val order = AggregateType(context, "order")

    private fun log(): MongoEventLog = MongoEventLog(client, DATABASE, context, 1).also { it.createSchema() }

    /** A's first stream, then B's above A's block: A's block is open below the head. */
    private suspend fun openBelowTheHead(): Pair<MongoEventLog, MongoEventLog> {
        val a = log()
        a.committed(stream("a", 1))
        val b = log()
        val head = withContext(ExecutionLease.NOT_HELD) { b.committed(stream("b", 1)) }
        b.head(0).assert().isEqualTo(head)
        return a to b
    }

    @Test
    fun `a subscription that starts from the end handles a stream committed afterwards below the head`(): Unit =
        runBlocking {
            val (a, b) = openBelowTheHead()
            val checkpoint = SubscriptionStart.End.checkpointIn(b, 0)
            val later = a.committed(stream("a", 2))
            (later < checkNotNull(b.head(0))).assert().describedAs("$later lies below the head").isTrue()
            b.handled(checkpoint, "a", 2)
        }

    @Test
    fun `a subscription of a node starts from the end of the log the node assembles, its frontier`(): Unit =
        runBlocking {
            val host = startHost(
                "wow.mongo.database" to HOST_DATABASE,
                "wow.log.partitions" to 1,
                "test.mongo.url" to WowContainers.mongoUrl,
                sources = listOf(HostTestApp::class.java, MongoClientConfiguration::class.java),
            )
            try {
                // What the node's subscriptions read: its hand-over over its tracked MongoDB log.
                val wired = host.node.contexts.getValue(BANK).logGroups.single().log
                wired.assert().isInstanceOf(HandoffLog::class.java)
                // Another type of the bank's log, which no subscription of the node handles, written by two other nodes.
                val probe = AggregateType(BANK, "probe")
                val a = MongoEventLog(client, HOST_DATABASE, BANK, 1).also { it.createSchema() }
                val first = a.committed(stream(probe, "a", 1))
                val b = MongoEventLog(client, HOST_DATABASE, BANK, 1)
                val head = withContext(ExecutionLease.NOT_HELD) { b.committed(stream(probe, "b", 1)) }

                // A's block is open below B's stream until the node's own tail, waiting at A's next sequence with B's
                // stream past it, seals the block after the stall grace (#8598): the start is before A's next sequence
                // until then, the head once the seal took the block off the counter's list. A block taken off never
                // returns, so a frontier still before A's next sequence when read after the start pins the start there.
                val early = SubscriptionStart.End.checkpointIn(wired, 0)
                if (b.frontier(0) == first) {
                    early.assert().isEqualTo(first)
                } else {
                    early.assert().isIn(first, head)
                }
                b.awaitFrontier(head)
                val start = SubscriptionStart.End.checkpointIn(wired, 0)
                start.assert().isEqualTo(head)
                // Nothing lands below the start any more: A's next stream meets a sealed sequence and takes a new block.
                val later = a.committed(stream(probe, "a", 2))
                (later > start).assert().describedAs("$later lies after the start $start").isTrue()
                wired.handled(early, "a", 2)
                wired.handled(start, "a", 2)
            } finally {
                host.close()
            }
        }

    @Test
    fun `a subscription that starts at an instant handles a stream committed afterwards`(): Unit = runBlocking {
        val (a, b) = openBelowTheHead()
        // No entry is written at or after it: the search reads up to the head, waiting at A's open block.
        val checkpoint = SubscriptionStart.At(Instant.now().plusSeconds(HOUR)).checkpointIn(b, 0)
        checkpoint.assert().isEqualTo(b.head(0))
        a.committed(stream("a", 2))
        b.handled(checkpoint, "a", 2)
    }

    private fun stream(id: String, version: Int) = stream(order, id, version)

    private fun stream(type: AggregateType, id: String, version: Int) = EventStreamRecord(
        type.ref("tenant", id),
        version,
        "c-$id-$version",
        "r-$id-$version",
        "$type.Act",
        1_700_000_000_000L + version,
        listOf(EventRecord("$type.Acted", 1, "{}")),
        Scope.NONE,
    )

    private suspend fun EventLog.committed(stream: EventStreamRecord): Long =
        (append(stream) as AppendOutcome.Committed).position.sequence

    /** Waits until the frontier of partition 0 is [head]: a tail sealed the open block below it. */
    private suspend fun EventLog.awaitFrontier(head: Long) = withTimeout(TAIL_TIMEOUT_MS) {
        while (frontier(0) < head) {
            delay(SEAL_POLL_MS)
        }
    }

    /** A subscription's tail after [checkpoint] gives [id]'s stream at [version], within the bound. */
    private suspend fun EventLog.handled(checkpoint: Long, id: String, version: Int) {
        withTimeout(TAIL_TIMEOUT_MS) {
            tail(0, checkpoint).first { it.stream.ref.id == id && it.stream.version == version }
        }
    }

    private companion object {
        val client: MongoClient by lazy { MongoClients.create(WowContainers.mongoUrl) }
        const val DATABASE = "wow_v10_start"
        const val HOST_DATABASE = "wow_v10_start_host"
        const val HOUR = 3_600L

        /** A tail's poll backs off to 1 s, and a seal waits 1 s more: 20 s leaves a loaded machine ten times that. */
        const val TAIL_TIMEOUT_MS = 20_000L

        /** How often a wait for the node's seal reads the frontier. */
        const val SEAL_POLL_MS = 100L
    }
}
