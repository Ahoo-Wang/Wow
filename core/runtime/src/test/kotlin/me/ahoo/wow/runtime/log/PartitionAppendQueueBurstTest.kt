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

package me.ahoo.wow.runtime.log

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.health.StoreActivity
import me.ahoo.wow.runtime.health.trackedLog
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendConcurrency
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * Adaptive burst mergers in [PartitionAppendQueue]: steady load stays at [AppendQueueOptions.mergers], heavy backlog
 * scales up to the burst ceiling with disjoint partitions, and burst workers retire cleanly when load subsides.
 */
class PartitionAppendQueueBurstTest {
    private val type = AggregateType("bank", "account")
    private val ledgerType = AggregateType("bank", "ledger")

    @Test
    fun `options should validate catchUpMergers and keep value semantics`() {
        assertThrows<IllegalArgumentException> { AppendQueueOptions(catchUpMergers = -1) }
        assertThrows<IllegalArgumentException> { AppendQueueOptions(mergers = 2, catchUpMergers = 1) }

        val defaultOptions = AppendQueueOptions()
        defaultOptions.catchUpMergers.assert().isEqualTo(AppendQueueOptions.DEFAULT_CATCH_UP_MERGERS)

        val burst = AppendQueueOptions(mergers = 2, catchUpMergers = 6)
        val sameBurst = AppendQueueOptions(mergers = 2, catchUpMergers = 6)
        val pinned = AppendQueueOptions(mergers = 2, catchUpMergers = 2)
        burst.assert().isEqualTo(sameBurst)
        burst.hashCode().assert().isEqualTo(sameBurst.hashCode())
        burst.assert().isNotEqualTo(pinned)
        burst.toString().assert().contains("catchUpMergers=6")
    }

    @Test
    fun `maxMergers should follow log AppendConcurrency, options override, and wrapper forwarding`(): Unit =
        runBlocking {
            val plain = InMemoryEventLog(PARTITIONS)
            val nonMerging = object : EventLog by plain {
                override val appendsAcrossPartitions: Boolean = false
            }
            PartitionAppendQueue(nonMerging).apply {
                maxMergers.assert().isEqualTo(0)
                activeMergerCount.assert().isEqualTo(0)
            }.close()

            PartitionAppendQueue(plain).apply {
                maxMergers.assert().isEqualTo(AppendQueueOptions.DEFAULT_MERGERS)
                activeMergerCount.assert().isEqualTo(AppendQueueOptions.DEFAULT_MERGERS)
            }.close()

            val burstLog = BurstAwareLog(plain, catchUpAppendsInFlight = 8)
            PartitionAppendQueue(burstLog).apply {
                maxMergers.assert().isEqualTo(8)
                activeMergerCount.assert().isEqualTo(2)
            }.close()

            val lowCeilingLog = BurstAwareLog(plain, catchUpAppendsInFlight = 1)
            PartitionAppendQueue(lowCeilingLog, AppendQueueOptions(mergers = 2)).apply {
                maxMergers.assert().isEqualTo(2)
            }.close()

            PartitionAppendQueue(burstLog, AppendQueueOptions(mergers = 2, catchUpMergers = 4)).apply {
                maxMergers.assert().isEqualTo(4)
            }.close()

            val trackedBurst = trackedLog(burstLog, StoreActivity(StoreActivity.LOG, "bank"))
            val trackedPlain = trackedLog(plain, StoreActivity(StoreActivity.LOG, "bank"))
            (trackedBurst as AppendConcurrency).catchUpAppendsInFlight.assert().isEqualTo(8)
            (trackedPlain as AppendConcurrency).catchUpAppendsInFlight.assert().isEqualTo(0)

            val handoffBurst = HandoffLog(trackedBurst, "bank")
            val handoffPlain = HandoffLog(plain, "bank")
            handoffBurst.catchUpAppendsInFlight.assert().isEqualTo(8)
            handoffPlain.catchUpAppendsInFlight.assert().isEqualTo(0)

            val routedUniform = LogGroupRouter.of(
                handoffBurst,
                mapOf(ledgerType to BurstAwareLog(InMemoryEventLog(PARTITIONS), 4)),
            )
            (routedUniform as AppendConcurrency).catchUpAppendsInFlight.assert().isEqualTo(4)

            val routedMixed = LogGroupRouter.of(handoffBurst, mapOf(ledgerType to plain))
            (routedMixed as AppendConcurrency).catchUpAppendsInFlight.assert().isEqualTo(0)

            PartitionAppendQueue(handoffBurst).apply {
                maxMergers.assert().isEqualTo(8)
            }.close()
        }

    @Test
    fun `steady load should stay at base mergers without waking burst workers`(): Unit = runBlocking {
        val log = BurstHeldLog(InMemoryEventLog(PARTITIONS), catchUpAppendsInFlight = 6)
        val queue = PartitionAppendQueue(
            log,
            AppendQueueOptions(maxBatch = 4, mergers = 2, mergeMax = 64, shareFloor = 2),
        )
        try {
            val held = (0..1).map { partition ->
                append(queue, refIn(partition))
                    .also { eventually(5.seconds) { log.inFlight.get() == partition + 1 } }
            }
            // Five single-stream partitions wait: below wakeFloor * active (4 * 2 = 8), so no burst worker wakes.
            val light = (2..6).map { partition -> append(queue, refIn(partition)) }
            eventually(5.seconds) { queue.queued == 0 }
            log.inFlight.get().assert().isEqualTo(2)
            queue.activeMergerCount.assert().isEqualTo(2)

            log.releaseAll()
            (held + light).awaitAll().forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
            log.maxCalls.get().assert().isEqualTo(2)
            log.maxPerPartition.get().assert().isEqualTo(1)
            queue.activeMergerCount.assert().isEqualTo(2)
        } finally {
            log.releaseAll()
            queue.close()
        }
    }

    @Test
    fun `high backlog should wake burst mergers up to catchUp with disjoint partitions and retire cleanly`(): Unit =
        runBlocking {
            val log = BurstHeldLog(InMemoryEventLog(PARTITIONS), catchUpAppendsInFlight = 6)
            // One lane or merger runs at a time: a woken merger takes its share of what was handed, not of what is
            // handed while it takes, which could be all of the flood.
            val queue = PartitionAppendQueue(
                log,
                AppendQueueOptions(maxBatch = 2, mergers = 2, mergeMax = 64, shareFloor = 2),
                Dispatchers.Default.limitedParallelism(1),
            )
            try {
                // Hold the two base mergers first.
                val held = (0..1).map { partition ->
                    append(queue, refIn(partition))
                        .also { eventually(5.seconds) { log.inFlight.get() == partition + 1 } }
                }
                // Flood the remaining 14 partitions with 2 streams each (28 streams total): wakes burst up to 6. Both are
                // one aggregate's, so one group: groups of one stream can leave too few to wake the sixth (#10624).
                val flood = (2 until PARTITIONS).map { partition ->
                    val ref = refIn(partition)
                    val pair = listOf(1, 2).map { Append.of(stream(ref, version = it)) }
                    async(Dispatchers.Default) { queue.appendAll(pair) }
                }
                eventually(5.seconds) { log.inFlight.get() == 6 }
                queue.activeMergerCount.assert().isEqualTo(6)
                log.maxPerPartition.get().assert().isEqualTo(1)

                log.releaseAll()
                (held.awaitAll() + flood.awaitAll().flatten())
                    .forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }

                // All burst mergers retire cleanly back to the steady count once the queue drains.
                eventually(5.seconds) { queue.activeMergerCount == 2 }
                queue.handedStreams.assert().isEqualTo(0)
                log.calls.sumOf { it.size }.assert().isEqualTo(2 + (PARTITIONS - 2) * 2)
                log.maxCalls.get().assert().isEqualTo(6)
                log.maxPerPartition.get().assert().isEqualTo(1)

                // Subsequent single append uses only steady mergers (zero-copy single-group merge & single-unit commit).
                log.resetMax()
                queue.append(stream(refIn(0, from = 5_000))).assert().isInstanceOf(AppendOutcome.Committed::class.java)
                log.maxCalls.get().assert().isEqualTo(1)
                queue.activeMergerCount.assert().isEqualTo(2)
            } finally {
                log.releaseAll()
                queue.close()
            }
        }

    @Test
    fun `a burst merger committing a small batch under light remaining load should retire`(): Unit = runBlocking {
        val log = BurstHeldLog(InMemoryEventLog(PARTITIONS), catchUpAppendsInFlight = 4)
        // wakeFloor = 4, retireBelow = 2: with shareFloor = 0, a burst merger takes 1-stream shares as backlog drains
        // and retires cleanly once streams < retireBelow (2) and handedStreams < wakeFloor (4).
        val queue = PartitionAppendQueue(
            log,
            AppendQueueOptions(maxBatch = 4, mergers = 2, mergeMax = 64, shareFloor = 0),
        )
        try {
            val base = (0..1).map { partition ->
                append(queue, refIn(partition))
                    .also { eventually(5.seconds) { log.inFlight.get() == partition + 1 } }
            }
            // Eight distinct partitions queue 8 streams (>= wakeFloor * 2 = 8), waking burst mergers up to 4.
            val burst = (2..9).map { partition -> append(queue, refIn(partition)) }
            eventually(5.seconds) { log.inFlight.get() == 4 }

            log.releaseAll()
            (base + burst).awaitAll()
                .forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
            eventually(5.seconds) { queue.activeMergerCount == 2 }
        } finally {
            log.releaseAll()
            queue.close()
        }
    }

    @Test
    fun `failure in a burst merger should propagate to its callers and keep the queue healthy`(): Unit = runBlocking {
        val failing = AtomicBoolean(true)
        val baseLog = BurstHeldLog(InMemoryEventLog(PARTITIONS), catchUpAppendsInFlight = 4)
        val log = object : EventLog by baseLog, AppendConcurrency by baseLog {
            override val appendsAcrossPartitions: Boolean = true

            override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
                if (failing.get() && streams.any { Partitioner.partitionOf(it.stream.ref, PARTITIONS) == 3 }) {
                    error("burst failure")
                }
                return baseLog.appendAll(streams)
            }
        }
        val queue = PartitionAppendQueue(
            log,
            AppendQueueOptions(maxBatch = 1, mergers = 2, mergeMax = 64, shareFloor = 0),
        )
        try {
            val held = (0..1).map { partition ->
                append(queue, refIn(partition))
                    .also { eventually(5.seconds) { baseLog.inFlight.get() == partition + 1 } }
            }
            // Partition 2 hands first, then partition 3 brings queuedStreams to 2 (>= wakeFloor * 2), waking both burst
            // mergers: one takes partition 2 (held) and the second takes partition 3 (throws immediately).
            val p2 = append(queue, refIn(2))
            eventually(5.seconds) { queue.handedStreams == 1 }
            val p3 = async(Dispatchers.Default) { runCatching { queue.append(stream(refIn(3))) } }
            eventually(5.seconds) { p3.isCompleted }
            p3.await().exceptionOrNull()?.message.assert().isEqualTo("burst failure")

            baseLog.releaseAll()
            (held + p2).awaitAll().forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }

            failing.set(false)
            queue.append(stream(refIn(3, from = 2_000))).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            eventually(5.seconds) { queue.activeMergerCount == 2 }
        } finally {
            baseLog.releaseAll()
            queue.close()
        }
    }

    @Test
    fun `close while burst and backlog are active should drain all queued appends cleanly`(): Unit = runBlocking {
        val log = BurstHeldLog(InMemoryEventLog(PARTITIONS), catchUpAppendsInFlight = 6)
        val queue = PartitionAppendQueue(
            log,
            AppendQueueOptions(maxBatch = 1, mergers = 2, mergeMax = 2, shareFloor = 0),
        )
        try {
            val held = (0..1).map { partition ->
                append(queue, refIn(partition))
                    .also { eventually(5.seconds) { log.inFlight.get() == partition + 1 } }
            }
            val backlog = (2 until PARTITIONS).map { partition -> append(queue, refIn(partition)) }
            // Wait until all burst mergers are in-flight and every backlog append has been enqueued and handed off,
            // so close() never races ahead of an un-enqueued producer coroutine.
            eventually(5.seconds) {
                log.inFlight.get() == 6 && log.enteredStreams.get() + queue.handedStreams == PARTITIONS
            }

            val closing = async(Dispatchers.Default) { queue.close() }
            log.releaseAll()
            withTimeout(5.seconds) {
                closing.await()
                (held + backlog).awaitAll().forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
            }
            queue.activeMergerCount.assert().isEqualTo(2)
        } finally {
            log.releaseAll()
            queue.close()
        }
    }

    @Test
    fun `single append fast path should handle cancellation and unwritable outcomes`(): Unit = runBlocking {
        val cause = IllegalStateException("table missing")
        val log = object : EventLog by InMemoryEventLog(PARTITIONS) {
            override val appendsAcrossPartitions: Boolean = true
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()

            override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
                if (streams.any { it.stream.ref.id == "unwritable" }) {
                    return streams.map { AppendOutcome.Unwritable.of(cause) }
                }
                entered.complete(Unit)
                gate.await()
                return streams.map { AppendOutcome.Committed.of(me.ahoo.wow.spi.log.LogPosition(0, 1)) }
            }
        }
        val queue = PartitionAppendQueue(log, AppendQueueOptions(maxBatch = 1, mergers = 1, mergeMax = 4))
        try {
            val refused = queue.append(stream(type.ref("tenant", "unwritable"))) as AppendOutcome.Unwritable
            refused.cause.assert().isSameAs(cause)

            val first = async(Dispatchers.Default) { queue.append(stream(refIn(0))) }
            withTimeout(5.seconds) { log.entered.await() }
            val cancelled = async(Dispatchers.Default) { queue.append(stream(refIn(0, from = 3_000))) }
            eventually(5.seconds) { queue.queued == 1 }
            cancelled.cancel()
            assertThrows<CancellationException> { cancelled.await() }

            log.gate.complete(Unit)
            first.await().assert().isInstanceOf(AppendOutcome.Committed::class.java)
        } finally {
            log.gate.complete(Unit)
            queue.close()
        }
    }

    private fun CoroutineScope.append(queue: PartitionAppendQueue, ref: AggregateRef): Deferred<AppendOutcome> =
        async(Dispatchers.Default) { queue.append(stream(ref)) }

    private fun refIn(partition: Int, from: Int = 0): AggregateRef = generateSequence(from) { it + 1 }
        .map { type.ref("tenant", "account-$it") }
        .first { Partitioner.partitionOf(it, PARTITIONS) == partition }

    private fun stream(ref: AggregateRef, version: Int = 1) = EventStreamRecord(
        ref = ref,
        version = version,
        commandId = "command-${ref.id}-$version",
        requestId = "${ref.id}-$version",
        commandType = "bank.Deposit",
        commitTime = 1L,
        events = listOf(EventRecord("bank.Deposited", 1, """{"amount":1}""")),
        scope = Scope.NONE,
        appendId = "append-${ref.id}-$version",
    )

    private class BurstAwareLog(
        private val delegate: EventLog,
        override val catchUpAppendsInFlight: Int,
    ) : EventLog by delegate,
        AppendConcurrency {
        override val appendsAcrossPartitions: Boolean = true
    }

    private class BurstHeldLog(
        private val delegate: EventLog,
        override val catchUpAppendsInFlight: Int,
    ) : EventLog by delegate,
        AppendConcurrency {
        override val appendsAcrossPartitions: Boolean = true
        val inFlight = AtomicInteger()

        /** The streams of every call entered, held or not. */
        val enteredStreams = AtomicInteger()
        val maxCalls = AtomicInteger()
        val maxPerPartition = AtomicInteger()
        private val perPartition = List(delegate.partitions) { AtomicInteger() }
        private val gate = CompletableDeferred<Unit>()
        val calls = CopyOnWriteArrayList<List<EventStreamRecord>>()

        fun releaseAll() {
            gate.complete(Unit)
        }

        fun resetMax() {
            maxCalls.set(0)
        }

        override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
            enteredStreams.addAndGet(streams.size)
            val parts = streams.map { Partitioner.partitionOf(it.stream.ref, partitions) }.toSet()
            maxCalls.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
            parts.forEach { maxPerPartition.accumulateAndGet(perPartition[it].incrementAndGet(), ::maxOf) }
            try {
                gate.await()
                calls += streams.map { it.stream }
                return delegate.appendAll(streams)
            } finally {
                parts.forEach { perPartition[it].decrementAndGet() }
                inFlight.decrementAndGet()
            }
        }
    }

    private companion object {
        const val PARTITIONS = 16
    }
}
