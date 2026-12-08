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

package me.ahoo.wow.tck.log

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration

/** Streams appended, each with its outcome. */
private typealias Appended = List<Pair<EventStreamRecord, AppendOutcome>>

/**
 * The writer cases of the [EventLog] contract: several nodes of the service appending to one partition at once, each
 * with its own log of the store, one of them held with a stream in flight ([holdingLog]). They read only
 * [EventLogFixtures]' fixtures, hooks and constants; see [EventLogFixtures] for the chain of families this class is
 * part of.
 */
@WowSpi
abstract class EventLogWriterCases internal constructor() : EventLogBatchCases() {
    /**
     * #8430: across nodes a tail never skips a committed entry and never delivers one ahead of a lower sequence that
     * may still commit; an aggregate's streams come in version order; a frontier is never passed by a later commit.
     * Three nodes append to one partition at once while the first is held with a stream in flight: where a log gives
     * its sequences out ahead of its writes, the held stream's sequence lies below the others' commits, and a tail
     * that delivered what committed up to the highest sequence would have passed it for good. One node appends its
     * aggregate's streams a group at a time, as a kernel's batch of the commands its aggregate had queued.
     */
    @Test
    fun `a tail across nodes delivers every commit once and in order, past a writer held in flight`(): Unit =
        runBlocking {
            Assumptions.assumeTrue(
                opensOneStorePerContext,
                "opensOneStorePerContext is false: this backend's logs are stores of their own.",
            )
            val hold = Hold(tailTimeout)
            val probe = holdingLog(context, 1, hold::enter)
            Assumptions.assumeTrue(probe != null, "holdingLog is null: this backend cannot hold a write of its own.")
            val held = checkNotNull(probe)
            val (reader, grouping) = createLog(context, 1) to createLog(context, 1)
            val (delivered, racing) = ConcurrentLinkedQueue<LogEntry>() to ConcurrentLinkedQueue<LogEntry>()
            val tails = mutableListOf(launch { reader.tail(0).collect { delivered += it } })
            try {
                val heldStream = stream("held", 1)
                val holding = async(Dispatchers.IO) { held.append(heldStream) }
                hold.awaitEntered()
                // While it is held, the two other nodes commit, the second its aggregate's streams in one group.
                val (b, c) = stream("b", 1).ref to stream("c", 1, aggregate = other).ref
                val early = bounded(
                    "the other nodes' appends while one is held, which a holding log must not hold up"
                ) {
                    appendAtOnce(reader.oneByOne(b, 1..HELD_RUN), grouping.grouped(c, 1..HELD_RUN))
                }
                hold.assertNotOutlasted()
                val frontier = reader.frontier(0)
                val head = reader.head(0) ?: 0L
                (frontier <= head).assert().describedAs("the frontier $frontier is at most the head $head").isTrue()
                // A tail started now reads at once, while the write is held: one that passes an open sequence does.
                tails += launch { grouping.tail(0).collect { racing += it } }
                withTimeoutOrNull(HOLD_WINDOW) { while (racing.isEmpty()) delay(TAIL_POLL) }
                hold.release()
                val late = bounded("the appends after the held write was released") {
                    appendAtOnce(
                        held.oneByOne(stream("a", 1).ref, 1..HELD_RUN),
                        reader.oneByOne(b, HELD_RUN + 1..2 * HELD_RUN),
                        grouping.grouped(c, HELD_RUN + 1..2 * HELD_RUN),
                    ) + (heldStream to holding.await())
                }
                val committed = assertCommitted(reader, early, late, frontier)
                assertTailGave(delivered, committed, again = grouping)
                assertTailGave(racing, committed, again = grouping)
            } finally {
                hold.release()
                tails.forEach { it.cancel() }
            }
        }

    /**
     * Another node's version of an aggregate lies after the one before it, whichever node appended that: a node that
     * takes its sequences ahead does not number an aggregate's next stream from a block below its last one.
     */
    @Test
    fun `an aggregate's next version, appended by another node, lies after its last and a tail gives them in order`(): Unit =
        runBlocking {
            Assumptions.assumeTrue(
                opensOneStorePerContext,
                "opensOneStorePerContext is false: this backend's logs are stores of their own.",
            )
            val (low, high) = createLog(context, 1) to createLog(context, 1)
            // The first node appends first, so where a log gives each node a block, its block lies below the second's.
            low.append(stream("y", 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            val first = (high.append(stream("x", 1)) as AppendOutcome.Committed).position
            val second = (low.append(stream("x", 2)) as AppendOutcome.Committed).position
            (second.sequence > first.sequence).assert()
                .describedAs("x 2 at ${second.sequence}, appended by another node, lies after x 1 at ${first.sequence}")
                .isTrue()
            val entries = bounded("a tail's three entries") { low.tail(0).take(3).toList() }
            entries.filter { it.stream.ref.id == "x" }.map { it.stream.version }.assert().containsExactly(1, 2)
        }

    /**
     * Asserts that every stream of [early] and [late] committed where its outcome names, and each of [late] past
     * [frontier], read before they were appended; gives their positions in sequence order.
     */
    private suspend fun assertCommitted(
        reader: EventLog,
        early: Appended,
        late: Appended,
        frontier: Long
    ): List<LogPosition> {
        val positions = (early + late).map { (stream, outcome) ->
            outcome.assert().describedAs("${stream.ref.id} ${stream.version}, which nothing refuses, commits")
                .isInstanceOf(AppendOutcome.Committed::class.java)
            reader.positionOf(stream.ref, stream.version).also {
                it.assert().describedAs("the position the outcome of ${stream.ref.id} ${stream.version} names")
                    .isEqualTo((outcome as AppendOutcome.Committed).position)
            }
        }
        positions.takeLast(late.size).forEach { position ->
            (checkNotNull(position).sequence > frontier).assert()
                .describedAs("${position.sequence}, committed after the frontier $frontier was read, lies past it")
                .isTrue()
        }
        return positions.filterNotNull().sortedBy { it.sequence }
    }

    /**
     * Asserts what a tail gave [delivered]: once it had as many as [committed] and a tail of [again] from the start read
     * as many, every commit once, in sequence order (read after the second tail, so that one given again since shows),
     * each aggregate's in version order, and the same entries as the tail of [again].
     */
    private suspend fun assertTailGave(delivered: Collection<LogEntry>, committed: List<LogPosition>, again: EventLog) {
        withTimeoutOrNull(tailTimeout) { while (delivered.size < committed.size) delay(TAIL_POLL) }
        val fromStart = withTimeoutOrNull(tailTimeout) { again.tail(0).take(committed.size).toList() }
        val entries = delivered.toList()
        entries.map { it.position }.assert().describedAs("the tail gives every commit once, in sequence order")
            .isEqualTo(committed)
        entries.groupBy { it.stream.ref }.forEach { (ref, ofOne) ->
            ofOne.map { it.stream.version }.assert().describedAs("${ref.id}'s versions come in version order")
                .isEqualTo(ofOne.map { it.stream.version }.sorted())
        }
        fromStart.assert()
            .describedAs("a second tail from the start gives the same ${entries.size} entries within $tailTimeout")
            .isEqualTo(entries)
    }

    /** [block], failing with what it waited for when it takes longer than [tailTimeout]. */
    private suspend fun <T> bounded(what: String, block: suspend () -> T): T =
        withTimeoutOrNull(tailTimeout) { block() } ?: throw AssertionError("Waited $tailTimeout for $what.")

    /** Runs [writers] at once, each its appends in order, and gives each stream with its outcome. */
    private suspend fun appendAtOnce(
        vararg writers: suspend () -> Appended,
    ): Appended = coroutineScope {
        writers.map { async { it() } }.awaitAll().flatten()
    }

    /** [versions] of [ref], appended one at a time. */
    private fun EventLog.oneByOne(ref: AggregateRef, versions: IntRange): suspend () -> Appended =
        { versions.map { stream(ref, it) }.map { it to append(it) } }

    /** [versions] of [ref], appended as one group. */
    private fun EventLog.grouped(ref: AggregateRef, versions: IntRange): suspend () -> Appended =
        { versions.map { stream(ref, it) }.let { streams -> streams.zip(appendAll(streams.map { Append.of(it) })) } }

    private fun stream(ref: AggregateRef, version: Int) = stream(ref.id, version, aggregate = ref.type)
}

/**
 * The hold a case hands [EventLogFixtures.holdingLog]: the first write that calls [enter] waits there until [release],
 * at most [bound]; every later write passes.
 */
private class Hold(private val bound: Duration) {
    private val armed = AtomicBoolean(true)
    private val entered = CountDownLatch(1)
    private val released = CountDownLatch(1)
    private val outlasted = AtomicBoolean(false)

    fun enter() {
        if (!armed.compareAndSet(true, false)) return
        entered.countDown()
        if (!released.await(bound.inWholeMilliseconds, TimeUnit.MILLISECONDS)) outlasted.set(true)
    }

    suspend fun awaitEntered() {
        withContext(Dispatchers.IO) { entered.await(bound.inWholeMilliseconds, TimeUnit.MILLISECONDS) }
            .assert().describedAs("the held node's write reached its hold within $bound").isTrue()
    }

    fun assertNotOutlasted() {
        outlasted.get().assert()
            .describedAs("the hold lasted until the others committed: its writes do not hold up the other nodes' logs")
            .isFalse()
    }

    fun release() = released.countDown()
}
