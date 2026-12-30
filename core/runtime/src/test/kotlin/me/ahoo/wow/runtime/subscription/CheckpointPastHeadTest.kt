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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.command.MessageEntries
import me.ahoo.wow.runtime.source.TopicEntries
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.transport.PartitionOffsets
import me.ahoo.wow.spi.transport.PartitionedSource
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Issue #8764: boundary and entry-point checks ensuring no log subscription starts from a saved checkpoint past what
 * the log reaches (`checkCheckpoints`, `start`, `startPartition`, `add`), while topic sources stay under their own
 * transport guard (D500 ⑧) with zero extra broker RPCs.
 */
class CheckpointPastHeadTest {
    private val ledger = InMemoryFailureLedger()

    @Test
    fun `start allows checkpoints at or below the log head and ignores orphans past it`(): Unit = runBlocking {
        val log = HeadCountingLog(InMemoryEventLog(partitions = 1))
        val appender = Appender(log)
        val checkpoints = InMemoryCheckpointStore()
        // Empty log (head = 0): checkpoint 0 and an unregistered orphan past head are allowed without reading heads.
        checkpoints.saveAll(GROUP, listOf(Checkpoint.of("sub", 0, 0L), Checkpoint.of("orphan", 0, 99L)))
        val emptyLogs = LoggedEvents.of<SubscriptionRuntime>()
        val emptyRuntime = logRuntime(log, checkpoints, listOf(Subscription("sub", SubscriptionFilter("shop")) {}))
        try {
            emptyRuntime.start(setOf(0))
            log.headCalls.get().assert().isZero()
            log.headsCalls.get().assert().isZero()
            emptyLogs.events.filter { it.level == Level.ERROR }.assert().isEmpty()
        } finally {
            emptyLogs.close()
            emptyRuntime.stop()
        }

        // Log with 5 entries (head = 5): checkpoint 5 (at head) and 3 (behind head) are allowed.
        repeat(5) { appender.append("a-$it") }
        val nonEmptyCheckpoints = InMemoryCheckpointStore()
        nonEmptyCheckpoints.saveAll(GROUP, listOf(Checkpoint.of("at-head", 0, 5L), Checkpoint.of("behind", 0, 3L)))
        val atHead = Handled()
        val behind = Handled()
        val logs = LoggedEvents.of<SubscriptionRuntime>()
        val runtime = logRuntime(
            log,
            nonEmptyCheckpoints,
            listOf(
                Subscription("at-head", SubscriptionFilter("shop")) { atHead.record(it) },
                Subscription("behind", SubscriptionFilter("shop")) { behind.record(it) },
            ),
        )
        try {
            runtime.start(setOf(0))
            // Checked once via heads(partitions); startsIn reuses startHeads without another RPC.
            log.headsCalls.get().assert().isEqualTo(1)
            log.headCalls.get().assert().isZero()
            eventually { behind.size == 2 }
            behind.sequences().sorted().assert().containsExactly(4L, 5L)
            appender.append("a-next")
            eventually { atHead.size == 1 && behind.size == 3 }
            atHead.sequences().assert().containsExactly(6L)
            logs.events.filter { it.level.toInt() >= Level.WARN_INT }.assert().isEmpty()
        } finally {
            logs.close()
            runtime.stop()
        }
    }

    @Test
    fun `start refuses checkpoints past the log head or in missing partitions and logs an error`(): Unit = runBlocking {
        // Empty log (head = 0) with saved = 1.
        val emptyLog = InMemoryEventLog(partitions = 1)
        val emptyCheckpoints = InMemoryCheckpointStore()
        emptyCheckpoints.saveAll(GROUP, listOf(Checkpoint.of("sub", 0, 1L)))
        val emptyLogs = LoggedEvents.of<SubscriptionRuntime>()
        val emptyRuntime = logRuntime(
            emptyLog,
            emptyCheckpoints,
            listOf(Subscription("sub", SubscriptionFilter("shop")) {}),
        )
        try {
            assertThrownBy<CheckpointPastHeadException> { runBlocking { emptyRuntime.start(setOf(0)) } }
                .hasMessageContaining("sub partition 0 at 1 (head 0)")
                .hasMessageContaining("operate/backup")
            emptyRuntime.isRunning.assert().isFalse()
            emptyLogs.events.filter { it.level == Level.ERROR }.assert().hasSize(1)
        } finally {
            emptyLogs.close()
        }

        // Log with head = 5 and saved = 6.
        val log = InMemoryEventLog(partitions = 1)
        val appender = Appender(log)
        repeat(5) { appender.append("a-$it") }
        val checkpoints = InMemoryCheckpointStore()
        checkpoints.saveAll(GROUP, listOf(Checkpoint.of("sub", 0, 6L)))
        val runtime = logRuntime(log, checkpoints, listOf(Subscription("sub", SubscriptionFilter("shop")) {}))
        assertThrownBy<CheckpointPastHeadException> { runBlocking { runtime.start(setOf(0)) } }
            .hasMessageContaining("sub partition 0 at 6 (head 5)")

        // Checkpoint in a partition the log does not have (partition 4 on a 1-partition log), alone.
        val invalidOnly = InMemoryCheckpointStore()
        invalidOnly.saveAll(GROUP, listOf(Checkpoint.of("sub", 4, 2L)))
        LogSource(log).verifiedHeads(listOf(-1, 4)).assert().isEmpty()
        val invalidRuntime = logRuntime(log, invalidOnly, listOf(Subscription("sub", SubscriptionFilter("shop")) {}))
        assertThrownBy<CheckpointPastHeadException> { runBlocking { invalidRuntime.start() } }
            .hasMessageContaining("sub partition 4 at 2 (not a partition of the log)")
    }

    @Test
    fun `startPartition refuses checkpoints past head without saving first checkpoints and reads head once`(): Unit =
        runBlocking {
            val log = HeadCountingLog(InMemoryEventLog(partitions = 1))
            val appender = Appender(log)
            repeat(3) { appender.append("a-$it") }
            val checkpoints = RecordingCheckpoints()
            val runtime = logRuntime(
                log,
                checkpoints,
                listOf(
                    Subscription("stale", SubscriptionFilter("shop")) {},
                    Subscription("fresh", SubscriptionFilter("shop")) {},
                ),
            )
            // Start with empty checkpoints so start() succeeds, then seed a stale checkpoint before startPartition.
            runtime.start()
            checkpoints.saveAll(GROUP, listOf(Checkpoint.of("stale", 0, 4L)))
            checkpoints.batches.clear()
            val logs = LoggedEvents.of<SubscriptionRuntime>()
            try {
                assertThrownBy<CheckpointPastHeadException> { runBlocking { runtime.startPartition(0) } }
                    .hasMessageContaining("stale partition 0 at 4 (head 3)")
                runtime.partitions.assert().isEmpty()
                // Refused before saveAll: the sibling "fresh" subscription saved no first checkpoint.
                checkpoints.loadCheckpoint(GROUP, "fresh", 0).assert().isNull()
                logs.events.filter { it.level == Level.ERROR }.assert().hasSize(1)
            } finally {
                logs.close()
                runtime.stop()
            }

            // Two valid positive checkpoints in partition 0 read head(0) only once across all workers.
            val validLog = HeadCountingLog(InMemoryEventLog(partitions = 1))
            val validAppender = Appender(validLog)
            repeat(4) { validAppender.append("b-$it") }
            val validCheckpoints = InMemoryCheckpointStore()
            val validRuntime = logRuntime(
                validLog,
                validCheckpoints,
                listOf(
                    Subscription("one", SubscriptionFilter("shop")) {},
                    Subscription("two", SubscriptionFilter("shop")) {},
                ),
            )
            validRuntime.start()
            validCheckpoints.saveAll(GROUP, listOf(Checkpoint.of("one", 0, 2L), Checkpoint.of("two", 0, 4L)))
            validLog.reset()
            try {
                validRuntime.startPartition(0)
                validLog.headsCalls.get().assert().isEqualTo(1)
                validRuntime.partitions.assert().containsExactly(0)
            } finally {
                validRuntime.stop()
            }
        }

    @Test
    fun `checkCheckpoints and start reuse verified heads across startPartition and re-read on re-acquisition`(): Unit =
        runBlocking {
            val log = HeadCountingLog(InMemoryEventLog(partitions = 2))
            val appender = Appender(log)
            for (partition in 0 until 2) {
                val id = generateSequence(0) { it + 1 }.map { "p-$partition-$it" }
                    .first { Partitioner.partitionOf(cart(it), 2) == partition }
                repeat(2) { appender.append(id) }
            }
            val checkpoints = InMemoryCheckpointStore().also {
                it.saveAll(GROUP, listOf(Checkpoint.of("sub", 0, 2L), Checkpoint.of("sub", 1, 2L)))
            }
            val runtime = logRuntime(log, checkpoints, listOf(Subscription("sub", SubscriptionFilter("shop")) {}))
            try {
                // Pre-start check reads log.heads once.
                runtime.checkCheckpoints()
                log.headsCalls.get().assert().isEqualTo(1)
                // start() reuses checkedHeads, and first startPartition(0/1) consumes startHeads: still 1 RPC total.
                runtime.start()
                runtime.startPartition(0)
                runtime.startPartition(1)
                log.headsCalls.get().assert().isEqualTo(1)
                // Re-acquiring partition 0 after stopPartition reads fresh.
                runtime.stopPartition(0)
                runtime.startPartition(0)
                log.headsCalls.get().assert().isEqualTo(2)
            } finally {
                runtime.stop()
            }
        }

    @Test
    fun `start re-reads heads when checkpoints advance after checkCheckpoints or between list and load`(): Unit =
        runBlocking {
            // Case 1: checkpoint advances between checkCheckpoints() and start().
            val log = HeadCountingLog(InMemoryEventLog(partitions = 1))
            val appender = Appender(log)
            repeat(2) { appender.append("a-$it") }
            val checkpoints = InMemoryCheckpointStore().also { it.saveAll(GROUP, listOf(Checkpoint.of("sub", 0, 2L))) }
            val runtime = logRuntime(log, checkpoints, listOf(Subscription("sub", SubscriptionFilter("shop")) {}))
            runtime.checkCheckpoints()
            log.headsCalls.get().assert().isEqualTo(1)
            appender.append("a-after-check")
            checkpoints.saveAll(GROUP, listOf(Checkpoint.of("sub", 0, 3L)))
            try {
                runtime.start(setOf(0))
                log.headsCalls.get().assert().isEqualTo(2)
            } finally {
                runtime.stop()
            }

            // Case 2: checkpoint advances between list() and loadCheckpoint() inside start(setOf(0)).
            val racyLog = HeadCountingLog(InMemoryEventLog(partitions = 1))
            val racyAppender = Appender(racyLog)
            repeat(2) { racyAppender.append("b-$it") }
            val inner = InMemoryCheckpointStore().also { it.saveAll(GROUP, listOf(Checkpoint.of("sub", 0, 2L))) }
            val advanced = AtomicBoolean(false)
            val racy = object : CheckpointStore by inner {
                override suspend fun loadCheckpoint(
                    group: CheckpointGroup,
                    subscription: String,
                    partition: Int,
                ): Checkpoint? {
                    if (advanced.compareAndSet(false, true)) {
                        racyAppender.append("b-concurrent")
                        inner.saveAll(group, listOf(Checkpoint.of(subscription, partition, 3L)))
                    }
                    return inner.loadCheckpoint(group, subscription, partition)
                }
            }
            val racyRuntime = logRuntime(racyLog, racy, listOf(Subscription("sub", SubscriptionFilter("shop")) {}))
            try {
                racyRuntime.start(setOf(0))
                // 1 call in requireWithinHead (head=2) + 1 re-read in checkLoadedIn when loadCheckpoint() saw 3.
                racyLog.headsCalls.get().assert().isEqualTo(2)
            } finally {
                racyRuntime.stop()
            }
        }

    @Test
    fun `a restart checks the checkpoints of the subscriptions added since against the head`(): Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        val appender = Appender(log)
        repeat(2) { appender.append("a-$it") }
        val checkpoints = InMemoryCheckpointStore()
        val runtime = logRuntime(log, checkpoints, listOf(Subscription("existing", SubscriptionFilter("shop")) {}))
        runtime.start(setOf(0))
        runtime.stop()
        try {
            // Checkpoint past head -> refused, nothing started, and error logged.
            checkpoints.saveAll(GROUP, listOf(Checkpoint.of("late-bad", 0, 3L)))
            runtime.add(Subscription("late-bad", SubscriptionFilter("shop")) {})
            val logs = LoggedEvents.of<SubscriptionRuntime>()
            try {
                assertThrownBy<CheckpointPastHeadException> { runBlocking { runtime.start(setOf(0)) } }
                    .hasMessageContaining("late-bad partition 0 at 3 (head 2)")
                runtime.isRunning.assert().isFalse()
                logs.events.filter { it.level == Level.ERROR }.assert().hasSize(1)
            } finally {
                logs.close()
            }

            // Checkpoint at head -> allowed and receives new entries; checkpoint at 0 -> allowed and replays from 1.
            appender.append("a-2")
            checkpoints.saveAll(GROUP, listOf(Checkpoint.of("late-ok", 0, 3L), Checkpoint.of("late-zero", 0, 0L)))
            val handled = Handled()
            val replayed = Handled()
            runtime.add(Subscription("late-ok", SubscriptionFilter("shop")) { handled.record(it) })
            runtime.add(Subscription("late-zero", SubscriptionFilter("shop")) { replayed.record(it) })
            runtime.start(setOf(0))
            appender.append("a-3")
            eventually { handled.size == 1 && replayed.size == 4 }
            handled.sequences().assert().containsExactly(4L)
            replayed.sequences().sorted().assert().containsExactly(1L, 2L, 3L, 4L)
        } finally {
            runtime.stop()
        }
    }

    @Test
    fun `a refusal names the shown group and the stored one, whose rows deleted clear it`(): Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        val checkpoints = DeletableCheckpoints().also { it.saveAll(GROUP, listOf(Checkpoint.of("sub", 0, 5L))) }
        val shownGroup = testGroup("past-head#archive")
        val runtime = SubscriptionRuntime(
            group = GROUP,
            source = LogSource(log),
            checkpoints = checkpoints,
            ledger = ledger,
            subscriptions = listOf(Subscription("sub", SubscriptionFilter("shop")) {}),
            options = testOptions(),
            shown = { shownGroup },
        )
        val logs = LoggedEvents.of<SubscriptionRuntime>()
        try {
            val failure = assertThrows<CheckpointPastHeadException> { runtime.start(setOf(0)) }
            failure.group.assert().isEqualTo(shownGroup)
            failure.stored.assert().isEqualTo(GROUP)
            // The views know the group as the shown one; an operator deletes the rows by the stored one (#11118).
            val named = "Subscription group ${shownGroup.display} (stored as ${GROUP.display}) has checkpoints past the log"
            failure.message.assert().contains(named)
            logs.events.single { it.level == Level.ERROR }.formattedMessage.assert().contains(named)

            checkpoints.delete(shownGroup).assert().isFalse()
            checkpoints.delete(failure.stored).assert().isTrue()
            runtime.start(setOf(0))
            runtime.partitions.assert().containsExactly(0)
        } finally {
            logs.close()
            runtime.stop()
        }
    }

    @Test
    fun `a refusal of a group stored as it is shown names it once`(): Unit = runBlocking {
        val checkpoints = InMemoryCheckpointStore().also { it.saveAll(GROUP, listOf(Checkpoint.of("sub", 0, 5L))) }
        val subscriptions = listOf(Subscription("sub", SubscriptionFilter("shop")) {})
        val runtime = logRuntime(InMemoryEventLog(partitions = 1), checkpoints, subscriptions)

        assertThrows<CheckpointPastHeadException> { runtime.start(setOf(0)) }.message.assert()
            .contains("Subscription group ${GROUP.display} has checkpoints past the log")
            .doesNotContain("stored as")
    }

    @Test
    fun `topic and command sources do not check checkpoints against head or read broker offsets at start`(): Unit =
        runBlocking {
            val topics = InMemoryTopics(1).also {
                it.create(STATE_TOPIC, 1)
                it.create(COMMAND_TOPIC, 1)
            }
            val counted = OffsetCountingSource(topics)
            val stateEntries = TopicEntries(STATE_TOPIC, counted, partitions = 1)
            val commandEntries = MessageEntries.commands(COMMAND_TOPIC, counted, partitions = 1)
            stateEntries.verifiedHeads(listOf(0)).assert().isNull()
            commandEntries.verifiedHeads(listOf(0)).assert().isNull()

            // Saved checkpoints past end on empty topics do not trigger WorkerStarts refusal or broker offset RPCs
            // (Kafka topics guard offsets per partition via OffsetGaps, D500 ⑧).
            for (source in listOf(stateEntries, commandEntries)) {
                val checkpoints = InMemoryCheckpointStore().also {
                    it.saveAll(GROUP, listOf(Checkpoint.of("proj", 0, 9L), Checkpoint.of("late", 0, 9L)))
                }
                val runtime = SubscriptionRuntime(
                    GROUP,
                    source,
                    checkpoints,
                    ledger,
                    listOf(Subscription("proj", SubscriptionFilter("shop")) {}),
                    testOptions(),
                )
                try {
                    runtime.add(Subscription("late", SubscriptionFilter("shop")) {})
                    runtime.start()
                    runtime.startPartition(0)
                } finally {
                    runtime.stop()
                }
            }
            counted.offsetCalls.get().assert().isZero()
        }

    private fun logRuntime(
        log: EventLog,
        checkpoints: CheckpointStore,
        subscriptions: List<Subscription>,
    ): SubscriptionRuntime = SubscriptionRuntime(GROUP, log, checkpoints, ledger, subscriptions, testOptions())

    /** Checkpoints whose rows of one stored group an operator can delete, as `DELETE ... WHERE lease_group =` does. */
    private class DeletableCheckpoints : CheckpointStore {
        private val kept = ConcurrentHashMap<CheckpointGroup, InMemoryCheckpointStore>()

        /** Whether there were rows of [group] to delete. */
        fun delete(group: CheckpointGroup): Boolean = kept.remove(group) != null

        private fun of(group: CheckpointGroup): CheckpointStore = kept[group] ?: InMemoryCheckpointStore()

        override suspend fun loadCheckpoint(group: CheckpointGroup, subscription: String, partition: Int): Checkpoint? =
            of(group).loadCheckpoint(group, subscription, partition)

        override suspend fun list(group: CheckpointGroup): List<Checkpoint> = of(group).list(group)

        override suspend fun listByIncarnation(group: LeaseGroup): Map<String, List<Checkpoint>> =
            kept.filterKeys { it.group == group }.map { (key, store) -> key.incarnation to store.list(key) }.toMap()

        override suspend fun services(group: String): Set<String> =
            kept.keys.filter { it.group.name == group }.mapTo(HashSet()) { it.group.service }

        override suspend fun saveAll(group: CheckpointGroup, checkpoints: List<Checkpoint>) =
            kept.computeIfAbsent(group) { InMemoryCheckpointStore() }.saveAll(group, checkpoints)

        override suspend fun begin(group: CheckpointGroup, checkpoints: List<Checkpoint>): List<Checkpoint> =
            kept.computeIfAbsent(group) { InMemoryCheckpointStore() }.begin(group, checkpoints)
    }

    private class HeadCountingLog(private val delegate: EventLog) : EventLog by delegate {
        val headCalls = AtomicInteger()
        val headsCalls = AtomicInteger()

        fun reset() {
            headCalls.set(0)
            headsCalls.set(0)
        }

        override suspend fun head(partition: Int): Long? {
            headCalls.incrementAndGet()
            return delegate.head(partition)
        }

        override suspend fun heads(partitions: Collection<Int>): Map<Int, Long?> {
            headsCalls.incrementAndGet()
            return delegate.heads(partitions)
        }
    }

    private class OffsetCountingSource(private val delegate: PartitionedSource) : PartitionedSource by delegate {
        val offsetCalls = AtomicInteger()

        override suspend fun offsets(topic: String, partition: Int): PartitionOffsets {
            offsetCalls.incrementAndGet()
            return delegate.offsets(topic, partition)
        }
    }

    private companion object {
        val GROUP = testGroup("past-head")
        const val STATE_TOPIC = "test.wow.shop.cart.state"
        const val COMMAND_TOPIC = "test.wow.shop.commands"
    }
}
