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

package me.ahoo.wow.runtime.source

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.cluster.Hrw
import me.ahoo.wow.runtime.cluster.fastOptions
import me.ahoo.wow.runtime.sink.TopicSink
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.TopicMessage
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A state topic whose records the publisher placed by its log's partition (`wow-partitions`, #6783): a subscriber
 * routes a parked aggregate by where it read it, which no growth of the topic moves, parks the aggregate of a record
 * that names no placement as undecodable (#8547), and warns once per partition of a record placed otherwise.
 */
class TopicPlacementTest : TopicSubscriptionsFixtures() {
    private val warnings = LoggedEvents.of<TopicEntries>()

    @AfterEach
    fun detach() {
        warnings.close()
    }

    private fun placementWarnings(topic: String): List<String> =
        warnings.messages.filter { "of $topic holds a record" in it }

    private suspend fun reading(
        topic: String,
        spec: ParkedRetrySpec = ParkedRetrySpec(),
        node: String = "node-1",
    ) = TopicSubscriptions(
        service = SERVICE,
        topic = topic,
        node = node,
        addressOf = { "$node.internal:9090" },
        source = topics,
        checkpoints = checkpoints,
        leases = leases,
        ledger = ledger,
        subscriptions = listOf(board),
        options = testOptions().copyWith(parked = ParkedRetryOptions(spec, scanInterval = 10.milliseconds)),
        cluster = fastOptions(),
        partitionRefreshInterval = 20.milliseconds,
    ).also {
        started += it
        it.start()
        it.awaitStarted()
    }

    /**
     * An order parked at v1 in its log's partition (among two) of [topic], which then grows to eight, among which its
     * slot is another partition; v2 is written after the growth. Once [retried] (its failure cleared [clearedBefore]
     * the growth or after it), v3 is written. Each is handled in turn only when the retry ran in the partition the
     * entry was read from, whose worker holds the aggregate back: a retry another partition's worker ran would handle
     * v1 and v2 there too, re-reading the right partition, but leave v3 held.
     */
    private suspend fun retriedAcrossGrowth(
        topic: String,
        spec: ParkedRetrySpec,
        clearedBefore: Boolean,
        retried: suspend (TopicSubscriptions, String) -> Unit,
    ) {
        topics.create(topic, LOG)
        val sink = TopicSink(topics, topic, LOG)
        val id = generateSequence(0) { it + 1 }.map { "p-$it" }
            .first { Partitioner.partitionOf(order(it), LOG) != Partitioner.partitionOf(order(it), GROWN) }
        val subscriptions = reading(topic, spec)
        failing = id to 1
        sink.write(listOf(orderRecord(id, 1)))
        eventually { ledger.parked(BOARD_ID, order(id)) != null }
        if (clearedBefore) {
            failing = null
        }
        topics.grow(topic, GROWN)
        eventually { subscriptions.ownership?.owned == (0 until GROWN).toSet() }
        sink.write(listOf(orderRecord(id, 2)))
        // The added partitions started without re-homing it: its records never moved.
        val parked = checkNotNull(ledger.parked(BOARD_ID, order(id)))
        parked.partition.assert().isEqualTo(Partitioner.partitionOf(order(id), LOG))
        parked.skipOnly.assert().isFalse()
        failing = null
        retried(subscriptions, id)
        eventually { handled.versionsOf(id) == listOf(1, 2) }
        // The retry resolves its entry after its handler returned: the scan's retry has no caller to wait for it.
        eventually { ledger.parked(BOARD_ID, order(id)) == null }
        sink.write(listOf(orderRecord(id, 3)))
        eventually { handled.versionsOf(id) == listOf(1, 2, 3) }
        placementWarnings(topic).assert().isEmpty()
    }

    @Test
    fun `an operator's retry after the topic grew should run in the partition the entry was read from`(): Unit =
        runBlocking {
            // No automatic retry: the operator's is the only one.
            retriedAcrossGrowth("wow.sales.placed.state", ParkedRetrySpec(maxRetries = 0), false) { subscriptions, id ->
                subscriptions.retry(BOARD, order(id)).assert().isEqualTo(RetryOutcome.RESOLVED)
            }
        }

    @Test
    fun `the retry scan after the topic grew should run the retry in the partition the entry was read from`(): Unit =
        runBlocking {
            // The scan's retry only, due a second after the failure: after the growth unless that takes longer, when
            // the retry runs before it and the test, passing, holds nothing of the scan's routing.
            val spec = ParkedRetrySpec(maxRetries = 1, initialBackoff = 1.seconds)
            retriedAcrossGrowth("wow.sales.scanned.state", spec, true) { _, _ -> }
        }

    @Test
    fun `a state record without the wow-partitions header should park its aggregate as undecodable`(): Unit =
        runBlocking {
            val topic = "wow.sales.unplaced.state"
            topics.create(topic, LOG)
            reading(topic)
            val (unplaced, other) = generateSequence(0) { it + 1 }.map { "h-$it" }
                .filter { Partitioner.partitionOf(order(it), LOG) == 0 }.take(2).toList()
            // A state event as Wow writes it, but with no `wow-partitions`: no placement this version reads.
            val record = EnvelopeCodec.message(orderRecord(unplaced, 1))
            topics.send(topic, TopicMessage.of(record.key, record.value, record.headers, 0))
            topics.publish(orderRecord(other, 1), topic = topic)

            eventually { handled.versionsOf(other) == listOf(1) }
            eventually { ledger.parked(BOARD_ID, order(unplaced)) != null }
            ledger.parked(BOARD_ID, order(unplaced))!!.reason.assert().isEqualTo(
                "me.ahoo.wow.runtime.subscription.UndecodableEntryException: not decodable by this version; " +
                    "caused by me.ahoo.wow.runtime.source.UnplacedRecordException",
            )
            handled.versionsOf(unplaced).assert().isEmpty()
        }

    @Test
    fun `a record not in the partition its header gives should be warned of once per partition`(): Unit =
        runBlocking {
            val topic = "wow.sales.misplaced.state"
            topics.create(topic, LOG)
            reading(topic)
            val misplaced = "m-1"
            val wrong = (Partitioner.partitionOf(order(misplaced), LOG) + 1) % LOG
            repeat(2) { version ->
                val record = EnvelopeCodec.placed(orderRecord(misplaced, version + 1), LOG)
                topics.send(topic, TopicMessage.of(record.key, record.value, record.headers, wrong))
            }
            eventually { handled.versionsOf(misplaced) == listOf(1, 2) }
            placementWarnings(topic).assert().hasSize(1)
            placementWarnings(topic).single().assert().contains("Partition $wrong of $topic")
                .contains("is not in partition ${Partitioner.partitionOf(order(misplaced), LOG)} of the $LOG")
        }

    @Test
    fun `a parked entry's later records should be where it was read, its offset held there or not`(): Unit =
        runBlocking {
            // A topic created again: the partition the entry was read from holds nothing at its offset, nor after it.
            val topic = "wow.sales.recreated.state"
            topics.create(topic, LOG)
            // Parked where its key does not map: the broker's hash of its key places nothing on a state topic.
            val ref = order("r-1")
            val read = 1 - topics.partitionOf(topic, ref.toString())
            val parked = ParkedAggregate.of(BOARD_ID, ref, read, 1, "failed", 0, fromPosition = 7)
            TopicEntries(topic, topics, LOG).partitionOf(parked).assert().isEqualTo(read)
        }

    @Test
    fun `an operator's action on an aggregate not parked should answer not parked, whatever its key's hash`(): Unit =
        runBlocking {
            // On a state topic the broker's hash of the key places nothing: asked of a node not owning that partition.
            val topic = "wow.sales.unparked.state"
            topics.create(topic, LOG)
            val ref = order("n-1")
            val hashed = topics.partitionOf(topic, ref.toString())
            val other = "node-2"
            val here = generateSequence(1) { it + 1 }.map { "node-a$it" }.first {
                Hrw.owner(hashed, listOf(it, other), LOG) == other && Hrw.owner(1 - hashed, listOf(it, other), LOG) == it
            }
            val asked = reading(topic, node = here)
            reading(topic, node = other)
            eventually { asked.ownership?.owned == setOf(1 - hashed) }
            asked.retry(BOARD, ref).assert().isEqualTo(RetryOutcome.NOT_PARKED)
            asked.skip(BOARD, ref).assert().isFalse()
        }

    @Test
    fun `the retry scan should route and run an entry parked at an offset its partition does not hold`(): Unit =
        runBlocking {
            // Parked after the start, so the scan, not the start, is the first to look for its record.
            val topic = "wow.sales.emptied.state"
            topics.create(topic, LOG)
            reading(topic)
            val ref = order("e-1")
            ParkedAggregates(
                ledger
            ).park(ParkedAggregate.of(BOARD_ID, ref, Partitioner.partitionOf(ref, LOG), 1, "failed", 0, 7))
            // Routed where its later entries are, then retried: refused there, since nothing holds what it parked at.
            eventually { ledger.parked(BOARD_ID, ref)?.skipOnly == true }
        }

    private companion object {
        /** The publishing context's log partitions. */
        const val LOG = 2

        /** The partitions the topic grows to. */
        const val GROWN = 8
    }
}
