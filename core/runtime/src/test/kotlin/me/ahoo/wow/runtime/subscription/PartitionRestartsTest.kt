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

package me.ahoo.wow.runtime.subscription

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.store.CoveringCheckpoints
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * #10968: a partition whose store refuses its checkpoints, since the crash-life it started in ended, starts again from
 * the stored ones ([PartitionRestarts]), and no other does. On virtual time: a checkpoint is saved at a tick of
 * [TICK], and between two calls of the scheduler nothing runs, so what a test sees then is all there is.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PartitionRestartsTest {
    private val log = InMemoryEventLog(partitions = PARTITIONS)
    private val appender = Appender(log)
    private val covering = Covering()
    private val handled = Handled()

    private val first = idIn(0)
    private val second = idIn(1)

    private fun idIn(partition: Int): String = generateSequence(0) { it + 1 }.map { "a$it" }
        .first { Partitioner.partitionOf(cart(it), PARTITIONS) == partition }

    private fun TestScope.runtime(vararg subscriptions: Subscription) = SubscriptionRuntime(
        testGroup("group"),
        log,
        covering.checkpoints,
        InMemoryFailureLedger(),
        subscriptions.toList(),
        testOptions(checkpointInterval = TICK, stopTimeout = STOP_TIMEOUT),
        context = StandardTestDispatcher(testScheduler),
        covering = covering,
    )

    private fun recording(name: String = "s") = Subscription(name, SubscriptionFilter("shop")) { handled.record(it) }

    /** Runs [body] on virtual time with [runtime], stopped whatever [body] came to. */
    private fun restartsTest(
        runtime: TestScope.() -> SubscriptionRuntime = { runtime(recording()) },
        body: suspend TestScope.(SubscriptionRuntime) -> Unit,
    ) = runTest {
        val made = runtime()
        try {
            body(made)
        } finally {
            covering.heal()
            made.stop()
        }
    }

    /** Starts partition 0 with one entry handled and saved, a second handled, and the life it started in ended. */
    private suspend fun TestScope.crashedPastCheckpoint(runtime: SubscriptionRuntime) {
        runtime.start(setOf(0))
        appender.append(first)
        advanceTimeBy(TICK * 2)
        covering.savedOf("s", 0).assert().isEqualTo(1)
        appender.append(first)
        runCurrent()
        handled.versionsOf(first).assert().containsExactly(1, 2)
        covering.crash()
    }

    @Test
    fun `partitions of two lives are saved apart, and only the one whose life ended starts again`(): Unit =
        restartsTest { runtime ->
            crashedPastCheckpoint(runtime)
            // Partition 1 starts after the crash, in the life after it.
            runtime.startPartition(1)
            appender.append(second)
            runCurrent()
            covering.asked.clear()

            // A tick to refuse partition 0's checkpoint, another to save it once it was read again.
            advanceTimeBy(TICK * 3)
            covering.asked.first().assert().isEqualTo(Asked("life-1", setOf(0), saved = false))
            covering.asked.assert().contains(Asked("life-2", setOf(1), saved = true))
            // Read again from the checkpoint stored at 1: its entry once more, and past it now, in the new life.
            handled.versionsOf(first).assert().containsExactly(1, 2, 2)
            handled.versionsOf(second).assert().containsExactly(1)
            covering.savedOf("s", 0).assert().isEqualTo(2)
            covering.savedOf("s", 1).assert().isEqualTo(1)
            covering.asked.count { !it.saved }.assert().isEqualTo(1)
            runtime.partitions.assert().containsExactlyInAnyOrder(0, 1)
        }

    @Test
    fun `a save that fails is tried again at the next tick, and starts nothing again`(): Unit =
        restartsTest { runtime ->
            runtime.start(setOf(0))
            covering.failingSaves.set(2)
            appender.append(first)
            advanceTimeBy(TICK * 2)
            // Where it joined, saved as it started.
            covering.savedOf("s", 0).assert().isEqualTo(0)

            advanceTimeBy(TICK * 2)
            covering.savedOf("s", 0).assert().isEqualTo(1)
            handled.versionsOf(first).assert().containsExactly(1)
            covering.lives.get().assert().isEqualTo(1)
        }

    @Test
    fun `a partition that drains before it starts again holds back no other's checkpoint`() {
        val stuck = Subscription("s", SubscriptionFilter("shop")) {
            handled.record(it)
            if (it.version == 3) awaitCancellation()
        }
        restartsTest({ runtime(stuck) }) { runtime ->
            crashedPastCheckpoint(runtime)
            appender.append(first)
            runtime.startPartition(1)
            // The refusal; the third entry's handler then keeps partition 0 draining for the stop timeout.
            advanceTimeBy(TICK + 1.seconds)
            runtime.partitions.assert().containsExactly(1)

            appender.append(second)
            advanceTimeBy(TICK * 2)
            covering.savedOf("s", 1).assert().isEqualTo(1)
            runtime.partitions.assert().containsExactly(1)
            advanceTimeBy(STOP_TIMEOUT)
            runtime.partitions.assert().containsExactlyInAnyOrder(0, 1)
            handled.versionsOf(first).assert().containsExactly(1, 2, 3, 2, 3)
        }
    }

    @Test
    fun `a partition stopped once its life ended saves nothing, and its next start reads the stored checkpoint`(): Unit =
        restartsTest { runtime ->
            crashedPastCheckpoint(runtime)
            runtime.stopPartition(0)
            covering.savedOf("s", 0).assert().isEqualTo(1)
            covering.asked.last().saved.assert().isFalse()
            // Nothing starts it again but its owner.
            advanceTimeBy(TICK * 3)
            runtime.partitions.assert().isEmpty()

            runtime.startPartition(0)
            advanceTimeBy(TICK * 2)
            handled.versionsOf(first).assert().containsExactly(1, 2, 2)
            covering.savedOf("s", 0).assert().isEqualTo(2)
        }

    @Test
    fun `a runtime stopped once its life ended saves nothing, and fails nothing`(): Unit = restartsTest { runtime ->
        crashedPastCheckpoint(runtime)
        runtime.stop()
        covering.savedOf("s", 0).assert().isEqualTo(1)
        covering.asked.last().saved.assert().isFalse()

        runtime.start(setOf(0))
        runCurrent()
        handled.versionsOf(first).assert().containsExactly(1, 2, 2)
    }

    @Test
    fun `partitions refused together are told in one line`(): Unit = restartsTest { runtime ->
        runtime.start(setOf(0, 1))
        appender.append(first)
        appender.append(second)
        runCurrent()
        covering.crash()
        val lines = logged { advanceTimeBy(TICK * 3) }
        lines.map { it.formattedMessage }.filter { RECOVERED in it }.single().assert().contains("$RECOVERED [0, 1] ")
        runtime.partitions.assert().containsExactlyInAnyOrder(0, 1)
    }

    @Test
    fun `a partition stopped between its refusal and its restart is not told as one that starts again`(): Unit =
        restartsTest { runtime ->
            crashedPastCheckpoint(runtime)
            // A subscription being added holds the lifecycle, the stop waits for it, and only then comes the refusal,
            // whose restart waits behind the stop: the mutex is fair.
            val added = CompletableDeferred<Unit>()
            covering.beforeCheckpoints = { added.await() }
            val adding = launch { runtime.add(recording("late")) }
            runCurrent()
            val stopping = launch { runtime.stopPartition(0) }
            runCurrent()
            val lines = logged {
                advanceTimeBy(TICK * 2)
                covering.asked.last().assert().isEqualTo(Asked("life-1", setOf(0), saved = false))
                adding.isCompleted.assert().isFalse()
                covering.beforeCheckpoints = null
                added.complete(Unit)
                stopping.join()
                advanceTimeBy(TICK * 3)
            }
            adding.isCompleted.assert().isTrue()
            lines.map { it.formattedMessage }.filter { RECOVERED in it }.assert().isEmpty()
            runtime.partitions.assert().isEmpty()
            covering.savedOf("s", 0).assert().isEqualTo(1)
        }

    @Test
    fun `a crash between a runtime's reads of the life and of the checkpoints hides no loss`(): Unit =
        restartsTest { runtime -> crashedBetweenReads { runtime.start(setOf(0)) } }

    @Test
    fun `a crash between a partition's reads of the life and of the checkpoints hides no loss`(): Unit =
        restartsTest { runtime ->
            runtime.start()
            crashedBetweenReads { runtime.startPartition(0) }
        }

    /**
     * [start]s partition 0 while the store crashes as its checkpoints are first read. What they cover may be lost with
     * it, so the life must have been read before them: then it is over, and the first save is refused. One read after
     * them would be the life after the crash, and the save would go past the loss.
     */
    private suspend fun TestScope.crashedBetweenReads(start: suspend () -> Unit) {
        covering.beforeCheckpoints = {
            covering.beforeCheckpoints = null
            covering.crash()
        }
        start()
        covering.beforeCheckpoints.assert().isNull()
        appender.append(first)
        advanceTimeBy(TICK * 4)
        covering.asked.assert().containsExactly(
            Asked("life-1", setOf(0), saved = false),
            Asked("life-2", setOf(0), saved = true),
        )
        handled.versionsOf(first).assert().containsExactly(1, 1)
        covering.savedOf("s", 0).assert().isEqualTo(1)
    }

    @Test
    fun `a restart is tried until its start succeeds, and tells the partition failing meanwhile`(): Unit =
        restartsTest { runtime ->
            crashedPastCheckpoint(runtime)
            covering.down = true
            val lines = logged {
                advanceTimeBy(TICK * 3)
            }
            runtime.partitions.assert().isEmpty()
            covering.lives.get().assert().isGreaterThan(3)
            runtime.progressOf.failing().single().let {
                it.subscription.assert().isEqualTo("s")
                it.partition.assert().isEqualTo(0)
                it.failure.assert().isEqualTo(StorageUnavailableException::class.java.name)
            }
            lines.filter { it.level == Level.WARN }.map { it.formattedMessage }
                .count { "$RECOVERED [0]" in it }.assert().isEqualTo(1)

            covering.down = false
            advanceTimeBy(TICK * 2)
            runtime.partitions.assert().containsExactly(0)
            runtime.progressOf.failing().assert().isEmpty()
            handled.versionsOf(first).assert().containsExactly(1, 2, 2)
            covering.savedOf("s", 0).assert().isEqualTo(2)
        }

    @Test
    fun `a stop of a partition ends its restart, and a later start reads it`(): Unit = restartsTest { runtime ->
        crashedPastCheckpoint(runtime)
        covering.down = true
        advanceTimeBy(TICK * 2)
        runtime.stopPartition(0)
        runtime.progressOf.failing().assert().isEmpty()

        covering.down = false
        val lives = covering.lives.get()
        advanceTimeBy(TICK * 5)
        // The restart asked for no start more: the partition stays the next owner's.
        covering.lives.get().assert().isEqualTo(lives)
        runtime.partitions.assert().isEmpty()

        runtime.startPartition(0)
        runCurrent()
        handled.versionsOf(first).assert().containsExactly(1, 2, 2)
    }

    @Test
    fun `a stop that meets the start of a restart under way leaves nothing read`(): Unit = restartsTest { runtime ->
        crashedPastCheckpoint(runtime)
        val gate = CompletableDeferred<Unit>()
        covering.gate = gate
        advanceTimeBy(TICK * 2)
        val stopping = launch { runtime.stopPartition(0) }
        runCurrent()
        stopping.isCompleted.assert().isFalse()

        covering.gate = null
        gate.complete(Unit)
        stopping.join()
        advanceTimeBy(TICK * 3)
        runtime.partitions.assert().isEmpty()
    }

    @Test
    fun `a start asked while a restart cannot start the partition opens it once`(): Unit = restartsTest { runtime ->
        crashedPastCheckpoint(runtime)
        covering.down = true
        advanceTimeBy(TICK * 2)
        covering.down = false
        runtime.startPartition(0)
        advanceTimeBy(TICK * 3)
        runtime.partitions.assert().containsExactly(0)
        handled.versionsOf(first).assert().containsExactly(1, 2, 2)
    }

    @Test
    fun `a stop of the runtime ends a restart, and a later start of it is whole`(): Unit = restartsTest { runtime ->
        crashedPastCheckpoint(runtime)
        covering.down = true
        advanceTimeBy(TICK * 2)
        runtime.stop()
        covering.down = false
        val lives = covering.lives.get()
        advanceTimeBy(TICK * 5)
        covering.lives.get().assert().isEqualTo(lives)

        runtime.start(setOf(0))
        advanceTimeBy(TICK * 2)
        handled.versionsOf(first).assert().containsExactly(1, 2, 2)
        covering.savedOf("s", 0).assert().isEqualTo(2)
    }

    @Test
    fun `a save that fails as a partition stops to start again does not keep it from starting`() {
        val release = CompletableDeferred<Unit>()
        val slow = Subscription("slow", SubscriptionFilter("shop")) { if (it.version == 2) release.await() }
        restartsTest({ runtime(recording(), slow) }) { runtime ->
            crashedPastCheckpoint(runtime)
            // The refusal of `s`; `slow` handles its second entry until the partition drains, so its checkpoint moves
            // only then, and its save fails.
            advanceTimeBy(TICK + 1.seconds)
            covering.failingSaves.set(1)
            release.complete(Unit)
            val lines = logged { advanceTimeBy(TICK * 3) }
            lines.count { "as it stopped to start again" in it.formattedMessage }.assert().isEqualTo(1)
            runtime.partitions.assert().containsExactly(0)
            handled.versionsOf(first).assert().containsExactly(1, 2, 2)
            covering.savedOf("s", 0).assert().isEqualTo(2)
            covering.savedOf("slow", 0).assert().isEqualTo(2)
        }
    }

    @Test
    fun `a start that waited for one that failed starts the partition itself`(): Unit = restartsTest { runtime ->
        runtime.start()
        val gate = CompletableDeferred<Unit>()
        covering.gate = gate
        val failing = launch { assertThrows<StorageUnavailableException> { runtime.startPartition(0) } }
        runCurrent()
        val waiting = launch { runtime.startPartition(0) }
        runCurrent()
        waiting.isCompleted.assert().isFalse()

        covering.gate = null
        gate.completeExceptionally(StorageUnavailableException("The store is recovering."))
        failing.join()
        waiting.join()
        runtime.partitions.assert().containsExactly(0)
    }

    /** What the runtime logs while [block] runs. */
    private inline fun logged(block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(SubscriptionRuntime::class.java.name) as Logger
        val lines = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(lines)
        try {
            block()
        } finally {
            logger.detachAppender(lines)
        }
        return lines.list.toList()
    }

    /** A call to save the checkpoints of [partitions] in [life], and whether the store did. */
    private data class Asked(val life: String, val partitions: Set<Int>, val saved: Boolean)

    /** Checkpoints in memory, saved in the current life alone. */
    private class Covering : CoveringCheckpoints {
        val stored = InMemoryCheckpointStore()

        /** What runs before each read of the checkpoints, when set. */
        @Volatile
        var beforeCheckpoints: (suspend () -> Unit)? = null

        /** [stored], as the runtime reads it. */
        val checkpoints: CheckpointStore = object : CheckpointStore by stored {
            override suspend fun list(group: CheckpointGroup): List<Checkpoint> {
                beforeCheckpoints?.invoke()
                return stored.list(group)
            }

            override suspend fun loadCheckpoint(
                group: CheckpointGroup,
                subscription: String,
                partition: Int,
            ): Checkpoint? {
                beforeCheckpoints?.invoke()
                return stored.loadCheckpoint(group, subscription, partition)
            }
        }
        val asked = CopyOnWriteArrayList<Asked>()

        /** How many times the life was asked for. */
        val lives = AtomicInteger()

        /** How many saves fail from now on. */
        val failingSaves = AtomicInteger()

        /** Whether the store is down for who asks its life. */
        @Volatile
        var down = false

        /** What a read of the life waits for, when set. */
        @Volatile
        var gate: CompletableDeferred<Unit>? = null

        private val crashes = AtomicInteger(1)

        fun crash() {
            crashes.incrementAndGet()
        }

        fun heal() {
            down = false
            failingSaves.set(0)
            gate?.complete(Unit)
            beforeCheckpoints = null
        }

        suspend fun savedOf(subscription: String, partition: Int): Long? =
            stored.loadCheckpoint(testGroup("group"), subscription, partition)?.position

        override suspend fun life(): String {
            lives.incrementAndGet()
            gate?.await()
            if (down) throw StorageUnavailableException("The store is recovering.")
            return "life-$crashes"
        }

        override suspend fun saveAll(life: String, group: CheckpointGroup, checkpoints: List<Checkpoint>): Boolean {
            if (failingSaves.getAndUpdate { maxOf(it - 1, 0) } > 0) {
                throw StorageUnavailableException("The store does not answer.")
            }
            val holds = life == "life-$crashes"
            asked += Asked(life, checkpoints.mapTo(HashSet()) { it.partition }, holds)
            if (holds) stored.saveAll(group, checkpoints)
            return holds
        }
    }

    private companion object {
        const val PARTITIONS = 2

        /** What tells partitions that start again, before their list: the PostgreSQL page quotes it. */
        const val RECOVERED = "recovered from a crash since partitions"
        val TICK = 5.seconds
        val STOP_TIMEOUT = 30.seconds
    }
}
