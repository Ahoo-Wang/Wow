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

import ch.qos.logback.classic.Level
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.cluster.fastOptions
import me.ahoo.wow.runtime.health.ComponentHealth
import me.ahoo.wow.runtime.health.HealthOptions
import me.ahoo.wow.runtime.health.HealthStatus
import me.ahoo.wow.runtime.health.LoopReport
import me.ahoo.wow.runtime.health.TopicsHealth
import me.ahoo.wow.runtime.node.CommandTopics
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.SubscriptionWorker
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testLeaseGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.transport.PartitionOffsets
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.SourceSignal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A topic deleted and created again under its name (#7232): another incarnation, whose offsets name other records.
 * Its subscriptions keep their checkpoints per incarnation, so nothing the new one holds is skipped, whatever its
 * length; until they join it, no read of it is placed from an offset of the one they left.
 */
class TopicRecreatedTest : TopicSubscriptionsFixtures() {
    private val source = Recreatable()
    private val logged = CopyOnWriteArrayList<LoggedEvents>()

    @AfterEach
    fun detach() {
        logged.forEach(LoggedEvents::close)
    }

    private fun groupOf(subscriptions: TopicSubscriptions, incarnation: String) =
        CheckpointGroup.of(subscriptions.group, incarnation)

    private fun reading(
        refresh: Duration = Duration.INFINITE,
        node: String = "node-1",
        checkpoints: CheckpointStore = this.checkpoints,
        ledger: FailureLedger = this.ledger,
    ) = TopicSubscriptions(
        service = SERVICE,
        topic = ORDER_TOPIC,
        node = node,
        addressOf = { "$node.internal:9090" },
        source = source,
        checkpoints = checkpoints,
        leases = leases,
        ledger = ledger,
        subscriptions = listOf(board),
        options = testOptions(),
        cluster = fastOptions(),
        partitionRefreshInterval = refresh,
    ).also { started += it }

    /** The records of [ids] at version 1 written to the topic as it is now. */
    private suspend fun write(vararg ids: String) = source.current.publish(
        *ids.map { orderRecord(it, 1) }.toTypedArray()
    )

    @Test
    fun `until its subscriptions join the new incarnation, no offset of the old one is placed in it or saved under it`(): Unit =
        runBlocking {
            // No refresh round: the subscriptions never join the new incarnation while running.
            val subscriptions = reading().also {
                it.start()
                it.awaitStarted()
            }
            write("o-1", "o-2", "o-3")
            eventually { handled.size == 3 }
            val old = groupOf(subscriptions, A)
            eventually { checkpoints.list(old).sumOf { it.position } == 3L }
            val before = checkpoints.list(old).map { it.partition to it.position }.toSet()

            source.recreate(B)
            // More records than the old incarnation held, on every partition.
            write(*(10 until 30).map { "o-$it" }.toTypedArray())
            // The old incarnation's reads fail, as a deleted topic's do, and are placed again, twice on each partition
            // at least: each is refused, and none starts in the new topic from an old offset.
            eventually { source.placedSince() >= PARTITIONS * 2 }

            handled.size.assert().isEqualTo(3)
            checkpoints.list(groupOf(subscriptions, B)).assert().isEmpty()
            checkpoints.list(old).map { it.partition to it.position }.toSet().assert().isEqualTo(before)
        }

    @Test
    fun `its subscriptions follow the new incarnation at the next refresh, from their start, with no memory of the old`(): Unit =
        runBlocking {
            val warnings = warningsOf<TopicSubscriptions>()
            val subscriptions = reading(refresh = 20.milliseconds).also {
                it.start()
                it.awaitStarted()
            }
            source.current.publish(orderRecord("o-1", 1), orderRecord("o-1", 2), orderRecord("o-1", 3))
            write("o-2", "o-3")
            eventually { handled.size == 5 }
            val old = groupOf(subscriptions, A)
            eventually { checkpoints.list(old).sumOf { it.position } == 5L }
            val before = checkpoints.list(old).map { it.partition to it.position }.toSet()

            source.recreate(B)
            // o-1 goes on at a version past the last one the old incarnation's subscriptions saw: no gap is told.
            source.current.publish(orderRecord("o-1", 7))
            write(*(10 until 30).map { "o-$it" }.toTypedArray())

            eventually { handled.size == 5 + 21 }
            handled.versionsOf("o-1").assert().containsExactly(1, 2, 3, 7)
            (10 until 30).forEach { handled.versionsOf("o-$it").assert().containsExactly(1) }
            ledger.list(BOARD_ID).assert().isEmpty()
            eventually { checkpoints.list(groupOf(subscriptions, B)).sumOf { it.position } == 21L }
            checkpoints.list(old).map { it.partition to it.position }.toSet().assert().isEqualTo(before)
            eventually { warnings.messages.any { "created again" in it } }
            warnings.messages.single { "created again" in it }.assert()
                .contains(ORDER_TOPIC).contains("incarnation $A").contains("incarnation $B")
                .contains("4 checkpoints").contains("$A: 4 ($BOARD)")
        }

    @Test
    fun `a node that starts after the topic was created again reads the new incarnation from its start, and tells of the old`(): Unit =
        runBlocking {
            val first = reading().also {
                it.start()
                it.awaitStarted()
            }
            write("o-1", "o-2", "o-3")
            eventually { handled.size == 3 }
            eventually { checkpoints.list(groupOf(first, A)).sumOf { it.position } == 3L }
            first.stop()
            // A checkpoint a pre-release, or a source that told no incarnation, saved under no incarnation.
            checkpoints.saveAll(CheckpointGroup.of(first.group), listOf(Checkpoint.of(BOARD, 0, 9)))
            source.recreate(B)
            write(*(10 until 30).map { "o-$it" }.toTypedArray())
            val warnings = warningsOf<TopicSubscriptions>()

            reading().also {
                it.start()
                it.awaitStarted()
            }

            eventually { handled.size == 3 + 20 }
            (10 until 30).forEach { handled.versionsOf("o-$it").assert().containsExactly(1) }
            eventually { warnings.messages.any { "earlier incarnations" in it } }
            warnings.messages.single { "earlier incarnations" in it }.assert()
                .contains("incarnation $B").contains("$A: 4 ($BOARD)").contains("none named: 1 ($BOARD)")
                .doesNotContain("created again")
        }

    /** Parks `o-1` at version 2 in incarnation A, read from the topic, and lets it succeed from then on. */
    private suspend fun parkedInA(
        refresh: Duration,
        ledger: FailureLedger = this.ledger,
    ): TopicSubscriptions {
        failing = "o-1" to 2
        val subscriptions = reading(refresh, ledger = ledger).also {
            it.start()
            it.awaitStarted()
        }
        source.current.publish(orderRecord("o-1", 1), orderRecord("o-1", 2))
        eventually { this.ledger.parked(BOARD_ID, order("o-1")) != null }
        val parked = this.ledger.parked(BOARD_ID, order("o-1"))!!
        parked.fromIncarnation.assert().isEqualTo(A)
        parked.fromPosition.assert().isEqualTo(1L)
        handled.versionsOf("o-1").assert().containsExactly(1)
        failing = null
        return subscriptions
    }

    @Test
    fun `an aggregate parked in the old incarnation holds back nothing of the new one, and its skip drops nothing`(): Unit =
        runBlocking {
            val subscriptions = parkedInA(refresh = 20.milliseconds)

            source.recreate(B)
            source.current.publish(orderRecord("o-1", 3), orderRecord("o-1", 4))

            // Read at once, not held behind the park of an offset the new topic gives to other records.
            eventually { handled.versionsOf("o-1") == listOf(1, 3, 4) }
            val left = ledger.parked(BOARD_ID, order("o-1"))!!
            left.skipOnly.assert().isTrue()
            left.fromIncarnation.assert().isEqualTo(A)
            left.reason.assert().contains("earlier incarnation of topic $ORDER_TOPIC ($A)").contains(B)
                .contains("It parked for: ")
            subscriptions.skip(BOARD, order("o-1")).assert().isTrue()
            ledger.parked(BOARD_ID, order("o-1")).assert().isNull()
            source.current.publish(orderRecord("o-1", 5))
            eventually { handled.versionsOf("o-1") == listOf(1, 3, 4, 5) }
        }

    /** [count] ids named [prefix]-n whose orders lie in partition [partition] of the topic. */
    private suspend fun idsIn(partition: Int, prefix: String, count: Int): List<String> {
        val ids = ArrayList<String>()
        var n = 0
        while (ids.size < count) {
            val id = "$prefix-${n++}"
            if (partitionOf(id) == partition) {
                ids += id
            }
        }
        return ids
    }

    /**
     * A read running as its topic is created again, in the window the source cannot close (#7399): the new partition
     * already holds its offset and nothing tells the two topics apart, so it reads on into the new one.
     */
    @Test
    fun `a read that goes on into the new topic hands its later records to the old subscriptions, and loses none`(): Unit =
        runBlocking {
            source.readsOn = true
            val subscriptions = reading(refresh = 1.seconds).also {
                it.start()
                it.awaitStarted()
            }
            val partition = partitionOf("o-1")
            source.current.publish(orderRecord("o-1", 1), orderRecord("o-1", 2))
            eventually { handled.versionsOf("o-1") == listOf(1, 2) }
            val old = groupOf(subscriptions, A)
            eventually { checkpoints.list(old).any { it.partition == partition && it.position == 2L } }

            source.recreate(B)
            val recreated = idsIn(partition, "n", 4)
            source.current.publish(*recreated.map { orderRecord(it, 1) }.toTypedArray())

            // Until the round, the old incarnation's subscriptions handle what lies past their offset, and save it.
            eventually { recreated.drop(2).all { handled.versionsOf(it) == listOf(1) } }
            recreated.take(2).forEach { handled.versionsOf(it).assert().isEmpty() }
            eventually { checkpoints.list(old).any { it.partition == partition && it.position == 4L } }
            // The round joins the new topic and reads it from its start: every record handled, those past the old
            // offset twice, none lost.
            eventually { recreated.take(2).all { handled.versionsOf(it) == listOf(1) } }
            eventually { recreated.drop(2).all { handled.versionsOf(it) == listOf(1, 1) } }
        }

    @Test
    fun `a later version the read meets first parks under the old topic, a parking the new one holds nothing back for`():
        Unit = runBlocking {
        source.readsOn = true
        val subscriptions = reading(refresh = 1.seconds).also {
            it.start()
            it.awaitStarted()
        }
        source.current.publish(orderRecord("o-1", 1), orderRecord("o-1", 2))
        eventually { handled.versionsOf("o-1") == listOf(1, 2) }

        source.recreate(B)
        // The state topic published again from where the aggregate is: its read at offset 2 meets version 5 first.
        source.current.publish(orderRecord("o-1", 3), orderRecord("o-1", 4), orderRecord("o-1", 5))

        eventually { ledger.parked(BOARD_ID, order("o-1")) != null }
        ledger.parked(BOARD_ID, order("o-1"))!!.fromVersion.assert().isEqualTo(3)
        // Once the round joins the new topic, that parking is of the topic left: skip-only, it holds nothing back.
        eventually { handled.versionsOf("o-1") == listOf(1, 2, 3, 4, 5) }
        eventually { ledger.parked(BOARD_ID, order("o-1"))?.skipOnly == true }
        subscriptions.skip(BOARD, order("o-1")).assert().isTrue()
        ledger.parked(BOARD_ID, order("o-1")).assert().isNull()
        handled.versionsOf("o-1").assert().containsExactly(1, 2, 3, 4, 5)
    }

    @Test
    fun `a retry of an aggregate parked in the old incarnation does not re-scan the new topic at its old offset`(): Unit =
        runBlocking {
            val subscriptions = parkedInA(refresh = 20.milliseconds)

            source.recreate(B)
            // At offsets 0 and 1 of the new topic: the old entry's offset, 1, is the second of them.
            source.current.publish(orderRecord("o-1", 3), orderRecord("o-1", 4))
            eventually { handled.versionsOf("o-1") == listOf(1, 3, 4) }

            subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.PARKED)
            handled.versionsOf("o-1").assert().containsExactly(1, 3, 4)
            ledger.parked(BOARD_ID, order("o-1"))!!.skipOnly.assert().isTrue()
        }

    /**
     * [parkedInA]; then the topic is created again, where `o-1` goes on at versions 3 and 4, and fails again at 5,
     * which parks it in incarnation B, 6 held back (#7410).
     */
    private suspend fun parkedAgainInB(): TopicSubscriptions {
        val subscriptions = parkedInA(refresh = 20.milliseconds)
        source.recreate(B)
        source.current.publish(orderRecord("o-1", 3), orderRecord("o-1", 4))
        eventually { handled.versionsOf("o-1") == listOf(1, 3, 4) }
        failing = "o-1" to 5
        source.current.publish(orderRecord("o-1", 5), orderRecord("o-1", 6))
        eventually { ledger.parked(BOARD_ID, order("o-1"))?.fromIncarnation == B }
        // The ledger shows the parking before the worker holds the aggregate, and 6 is held back only once it was read
        // past the parking: the checkpoint moving past 6 (offsets 0 to 3 of B) says it was (#8498).
        eventually { checkpoints.list(groupOf(subscriptions, B)).sumOf { it.position } == 4L }
        return subscriptions
    }

    @Test
    fun `an aggregate failing again in the new incarnation replaces the earlier entry atomically without an empty-ledger gap`():
        Unit = runBlocking {
        val transitions = CopyOnWriteArrayList<Pair<ParkedAggregate?, ParkedAggregate?>>()
        val sawEmpty = AtomicBoolean(false)
        val tracking = AtomicBoolean(false)
        val spyLedger = object : FailureLedger by ledger {
            override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
                val applied = ledger.replace(before, after)
                // Both sides of a replacement have one key.
                val ofOrder = (before ?: after)?.ref == order("o-1")
                if (applied && tracking.get() && ofOrder) {
                    if (ledger.parked(BOARD_ID, order("o-1")) == null || ledger.list(BOARD_ID).isEmpty()) {
                        sawEmpty.set(true)
                    }
                    // Last: the test waits for it, and then reads the rest.
                    transitions += before to after
                }
                return applied
            }
        }
        parkedInA(refresh = 20.milliseconds, ledger = spyLedger)
        tracking.set(true)

        source.recreate(B)
        source.current.publish(orderRecord("o-1", 3), orderRecord("o-1", 4))
        eventually { handled.versionsOf("o-1") == listOf(1, 3, 4) }
        failing = "o-1" to 5
        source.current.publish(orderRecord("o-1", 5), orderRecord("o-1", 6))
        eventually { transitions.any { (_, after) -> after?.fromIncarnation == B } }

        sawEmpty.get().assert().isFalse()
        transitions.filter { (_, after) -> after == null }.assert().isEmpty()
        val replacement = transitions.single { (before, after) ->
            before?.fromIncarnation == A && after?.fromIncarnation == B
        }
        val before = checkNotNull(replacement.first)
        val after = checkNotNull(replacement.second)
        after.failedAt.assert().isGreaterThan(before.failedAt)
        after.revision.assert().isEqualTo(before.revision + 1)
    }

    @Test
    fun `a lost answer when replacing an earlier incarnation's entry still settles and logs the replacement`():
        Unit = runBlocking {
        val warnings = warningsOf<SubscriptionWorker>()
        val dropOnce = AtomicBoolean(true)
        val flakyLedger = object : FailureLedger by ledger {
            override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
                val applied = ledger.replace(before, after)
                val overEarlier = before?.fromIncarnation == A && after?.fromIncarnation == B
                if (applied && overEarlier && dropOnce.compareAndSet(true, false)) {
                    throw StorageUnavailableException("Lost answer after atomic earlier-incarnation replacement.")
                }
                return applied
            }
        }
        val subscriptions = parkedInA(refresh = 20.milliseconds, ledger = flakyLedger)

        source.recreate(B)
        source.current.publish(orderRecord("o-1", 3), orderRecord("o-1", 4))
        eventually { handled.versionsOf("o-1") == listOf(1, 3, 4) }
        failing = "o-1" to 5
        source.current.publish(orderRecord("o-1", 5), orderRecord("o-1", 6))
        eventually { ledger.parked(BOARD_ID, order("o-1"))?.fromIncarnation == B }
        eventually { checkpoints.list(groupOf(subscriptions, B)).sumOf { it.position } == 4L }

        dropOnce.get().assert().isFalse()
        warnings.messages.single { "is replaced" in it }.assert()
            .contains("incarnation $B of").contains("earlier incarnation $A, parked from version 2")
        failing = null
        subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf("o-1").assert().containsExactly(1, 3, 4, 5, 6)
    }

    @Test
    fun `an earlier entry with no named incarnation is replaced atomically and named so in the warning`(): Unit =
        runBlocking {
            val warnings = warningsOf<SubscriptionWorker>()
            val unnamed = ParkedAggregate.of(
                subscription = BOARD_ID,
                ref = order("o-1"),
                partition = partitionOf("o-1"),
                fromVersion = 1,
                reason = "old-reason",
                failedAt = 100L,
                fromPosition = 0L,
                fromIncarnation = null,
            )
            ledger.replace(null, unnamed).assert().isTrue()

            failing = "o-1" to 2
            val subscriptions = reading().also {
                it.start()
                it.awaitStarted()
            }
            val afterStart = checkNotNull(ledger.parked(BOARD_ID, order("o-1")))
            source.current.publish(orderRecord("o-1", 1), orderRecord("o-1", 2))
            eventually { ledger.parked(BOARD_ID, order("o-1"))?.fromIncarnation == A }
            eventually { checkpoints.list(groupOf(subscriptions, A)).sumOf { it.position } == 2L }

            val replaced = checkNotNull(ledger.parked(BOARD_ID, order("o-1")))
            replaced.fromVersion.assert().isEqualTo(2)
            replaced.failedAt.assert().isGreaterThan(afterStart.failedAt)
            replaced.revision.assert().isEqualTo(afterStart.revision + 1)
            warnings.messages.single { "is replaced" in it }.assert()
                .contains("earlier incarnation none named, parked from version 1").contains("old-reason")
            failing = null
            subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.RESOLVED)
            handled.versionsOf("o-1").assert().containsExactly(1, 2)
        }

    @Test
    fun `an aggregate failing again in the new incarnation parks there over the old entry, and its retry takes all`(): Unit =
        runBlocking {
            val warnings = warningsOf<SubscriptionWorker>()
            val subscriptions = parkedAgainInB()

            val entry = ledger.parked(BOARD_ID, order("o-1"))!!
            entry.skipOnly.assert().isFalse()
            entry.fromVersion.assert().isEqualTo(5)
            entry.fromPosition.assert().isEqualTo(2L)
            warnings.messages.single { "is replaced" in it }.assert()
                .contains("incarnation $B of").contains("earlier incarnation $A, parked from version 2")
            failing = null
            subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.RESOLVED)
            handled.versionsOf("o-1").assert().containsExactly(1, 3, 4, 5, 6)
        }

    @Test
    fun `a restart after the new parking loses nothing of what it parked and held back`(): Unit = runBlocking {
        parkedAgainInB().stop()

        val restarted = reading().also {
            it.start()
            it.awaitStarted()
        }
        // The parking of this incarnation holds the aggregate back after the restart: 7 waits behind it.
        source.current.publish(orderRecord("o-1", 7))
        eventually { checkpoints.list(groupOf(restarted, B)).sumOf { it.position } == 5L }
        handled.versionsOf("o-1").assert().containsExactly(1, 3, 4)
        failing = null
        restarted.retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf("o-1").assert().containsExactly(1, 3, 4, 5, 6, 7)
    }

    @Test
    fun `a skip of the new parking discards what that parking names and held back, knowingly`(): Unit = runBlocking {
        val subscriptions = parkedAgainInB()

        // What the operator sees, and skips, is the parking that failed in this topic, from version 5.
        val shown = ledger.parked(BOARD_ID, order("o-1"))!!
        shown.fromIncarnation.assert().isEqualTo(B)
        shown.fromVersion.assert().isEqualTo(5)
        subscriptions.skip(BOARD, order("o-1")).assert().isTrue()
        failing = null
        source.current.publish(orderRecord("o-1", 7))
        eventually { handled.versionsOf("o-1") == listOf(1, 3, 4, 7) }
    }

    @Test
    fun `a node that cannot read the earlier incarnations' checkpoints is joining until it can, then reads the topic`(): Unit =
        runBlocking {
            val base = reading().group
            // The lease group's checkpoints cannot be read at first: the join waits until it can tell none of them is
            // unadopted (#8064), then until it can tell which of its subscriptions read the topic before.
            val reads = AtomicInteger()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val failing = object : CheckpointStore by checkpoints {
                override suspend fun listByIncarnation(group: LeaseGroup): Map<String, List<Checkpoint>> {
                    if (group == base) {
                        when (reads.incrementAndGet()) {
                            1, 2, 4 -> throw IllegalStateException("The store is down.")
                            5 -> {
                                entered.complete(Unit)
                                release.await()
                            }
                        }
                    }
                    return checkpoints.listByIncarnation(group)
                }
            }
            val subscriptions = reading(checkpoints = failing).also { it.start() }
            entered.await()
            subscriptions.joinState.assert().isEqualTo(TopicSubscriptions.JoinState.JOINING)
            subscriptions.joinFailures.assert().isEqualTo(3)
            write("o-1")

            release.complete(Unit)
            subscriptions.awaitStarted()
            eventually { handled.size == 1 }
            subscriptions.joinState.assert().isEqualTo(TopicSubscriptions.JoinState.READING)
            subscriptions.joinFailures.assert().isEqualTo(0)
        }

    /** What the health of a node tells of the topic its [subscriptions] join, which it [required]s to be ready or not. */
    private fun healthOf(subscriptions: TopicSubscriptions, required: Boolean = true): ComponentHealth {
        val commands = mockk<CommandTopics> { every { states } returns emptyList() }
        val node = mockk<ServiceNode> {
            every { topicSubscriptions } returns mapOf(ORDER_TOPIC to subscriptions)
            every { commandTopics } returns commands
            every { standby } returns false
        }
        return TopicsHealth.of(node, HealthOptions(topicsRequired = required)).component(ORDER_TOPIC)!!
    }

    @Test
    fun `a failed earlier-incarnation checkpoint read surfaces in join health and retries until reported`():
        Unit = runBlocking {
        // Seed an earlier incarnation's checkpoint so earlier() is non-empty when joining B.
        checkpoints.saveAll(CheckpointGroup.of(reading().group, A), listOf(Checkpoint.of(BOARD, 0, 1L)))
        source.recreate(B)
        val warnings = warningsOf<TopicSubscriptions>()
        val base = reading().group
        val reads = AtomicInteger()
        val thirdEntered = CompletableDeferred<Unit>()
        val releaseThird = CompletableDeferred<Unit>()
        val failing = object : CheckpointStore by checkpoints {
            override suspend fun listByIncarnation(group: LeaseGroup): Map<String, List<Checkpoint>> {
                if (group == base) {
                    when (reads.incrementAndGet()) {
                        2 -> throw StorageUnavailableException("earlier checkpoints unreadable")
                        3 -> {
                            thirdEntered.complete(Unit)
                            releaseThird.await()
                        }
                    }
                }
                return checkpoints.listByIncarnation(group)
            }
        }
        val subscriptions = reading(checkpoints = failing).also { it.start() }
        thirdEntered.await()

        // While the retry is held after the failed earlier-incarnation read, join health must surface the failure.
        subscriptions.joinState.assert().isEqualTo(TopicSubscriptions.JoinState.JOINING)
        subscriptions.joinFailures.assert().isEqualTo(1)
        subscriptions.lastJoinFailure.assert().isInstanceOf(StorageUnavailableException::class.java)
        healthOf(subscriptions).let {
            it.status.assert().isEqualTo(HealthStatus.DOWN)
            it.details["joinFailures"].assert().isEqualTo(1)
            it.details["lastJoinFailure"].assert().isEqualTo("StorageUnavailableException")
        }
        healthOf(subscriptions, required = false).status.assert().isEqualTo(HealthStatus.DEGRADED)

        releaseThird.complete(Unit)
        subscriptions.awaitStarted()
        subscriptions.joinState.assert().isEqualTo(TopicSubscriptions.JoinState.READING)
        subscriptions.joinFailures.assert().isEqualTo(0)
        subscriptions.lastJoinFailure.assert().isNull()
        healthOf(subscriptions).let {
            it.status.assert().isEqualTo(HealthStatus.UP)
            it.details.keys.assert().doesNotContain("lastJoinFailure")
        }
        warnings.messages.filter { "earlier incarnations" in it && "1 checkpoints" in it }.size.assert().isEqualTo(1)
    }

    @Test
    fun `a join that takes several attempts tells of the earlier incarnations once`(): Unit = runBlocking {
        checkpoints.saveAll(CheckpointGroup.of(reading().group, A), listOf(Checkpoint.of(BOARD, 0, 1L)))
        source.recreate(B)
        val warnings = warningsOf<TopicSubscriptions>()
        // They can be read; what fails comes after them, as the join records how many partitions there are.
        val recorded = AtomicInteger()
        val failing = object : CheckpointStore by checkpoints {
            override suspend fun begin(group: CheckpointGroup, checkpoints: List<Checkpoint>): List<Checkpoint> {
                if (recorded.incrementAndGet() <= 2) throw StorageUnavailableException("The store takes no write.")
                return this@TopicRecreatedTest.checkpoints.begin(group, checkpoints)
            }
        }

        reading(checkpoints = failing).also {
            it.start()
            it.awaitStarted()
        }

        recorded.get().assert().isGreaterThan(2)
        warnings.messages.filter { "earlier incarnations" in it }.assert().hasSize(1)
    }

    @Test
    fun `a refresh that fails to read the topic tries again, and a topic created again without partitions yet waits`():
        Unit = runBlocking {
        val loopLogs = warningsOf<LoopReport>()
        val subscriptionLogs = warningsOf<TopicSubscriptions>()
        reading(refresh = 20.milliseconds).also {
            it.start()
            it.awaitStarted()
        }
        write("o-1")
        eventually { handled.size == 1 }
        source.failing = true
        val failingAsked = source.partitionsAsked.get()
        eventually { source.partitionsAsked.get() >= failingAsked + 5 }
        val refreshWarnings = loopLogs.events.filter {
            it.level == Level.WARN && "partition refresh of $ORDER_TOPIC" in it.formattedMessage
        }
        refreshWarnings.size.assert().isEqualTo(1)
        refreshWarnings.single().formattedMessage.assert()
            .contains("read the partitions or the incarnation of $ORDER_TOPIC")
        subscriptionLogs.events.filter {
            it.level == Level.WARN && "failed to read the partitions or the incarnation" in it.formattedMessage
        }.assert().isEmpty()
        source.failing = false
        eventually {
            loopLogs.events.any {
                it.level == Level.INFO && "partition refresh of $ORDER_TOPIC" in it.formattedMessage
            }
        }
        val refreshRecoveries = loopLogs.events.filter {
            it.level == Level.INFO && "partition refresh of $ORDER_TOPIC" in it.formattedMessage
        }
        refreshRecoveries.size.assert().isEqualTo(1)
        refreshRecoveries.single().formattedMessage.assert().contains("works again")

        // Created again, and its partitions not seen yet: the refresh waits for them.
        source.recreate(B, visible = false)
        write("o-2")
        val asked = source.partitionsAsked.get()
        eventually { source.partitionsAsked.get() >= asked + 3 }
        handled.versionsOf("o-2").assert().isEmpty()
        source.visible = true
        eventually { handled.versionsOf("o-2") == listOf(1) }
    }

    @Test
    fun `a source that tells no incarnation keeps its checkpoints under none`(): Unit =
        runBlocking {
            val subscriptions = start("node-1")
            topics.publish(orderRecord("o-1", 1))
            eventually { handled.size == 1 }
            eventually { checkpoints.list(CheckpointGroup.of(subscriptions.group)).isNotEmpty() }
            val names = checkpoints.list(CheckpointGroup.of(subscriptions.group)).map { it.subscription }
            names.distinct().assert().containsExactly(BOARD)
            checkpoints.listByIncarnation(subscriptions.group).keys.assert().containsExactly("")
            TopicIncarnations(
                ORDER_TOPIC,
                testLeaseGroup("g"),
                checkpoints
            ).groupOf(null).assert().isEqualTo(testGroup("g"))
        }

    /** What [T]'s logger logs from now on, until the test ends. */
    private inline fun <reified T> warningsOf(): LoggedEvents = LoggedEvents.of<T>().also { logged += it }

    /**
     * A topic of [PARTITIONS] partitions that may be deleted and created again ([recreate]): another [InMemoryTopics],
     * another incarnation. A read placed on the one deleted fails, as a read of a deleted topic does.
     */
    private class Recreatable : PartitionedSource {
        @Volatile
        var current = InMemoryTopics(PARTITIONS).also { it.create(ORDER_TOPIC, PARTITIONS) }
            private set

        @Volatile
        private var incarnation = A

        private val placed = AtomicInteger()

        @Volatile
        private var recreatedAt = 0

        /** While set, the incarnation cannot be read, as of a broker that does not answer. */
        @Volatile
        var failing = false

        /** While unset, the topic shows no partitions yet: created, and not yet in the metadata read. */
        @Volatile
        var visible = true

        /** How often the topic's partitions were asked: a refresh round asks once. */
        val partitionsAsked = AtomicInteger()

        fun recreate(next: String, visible: Boolean = true) {
            this.visible = visible
            current = InMemoryTopics(PARTITIONS).also { it.create(ORDER_TOPIC, PARTITIONS) }
            incarnation = next
            recreatedAt = placed.get()
        }

        /**
         * How many reads were placed since the last [recreate], each one either read or, when its placement asks
         * which incarnation the topic is first, asked: an event of a placement whether a guard refuses it or not.
         */
        fun placedSince(): Int = placed.get() - recreatedAt

        override suspend fun incarnation(topic: String): String {
            check(!failing) { "The broker does not answer." }
            return incarnation.also { placed.incrementAndGet() }
        }

        override suspend fun partitions(topic: String): List<Int> {
            partitionsAsked.incrementAndGet()
            return if (visible) current.partitions(topic) else emptyList()
        }

        override suspend fun offsets(topic: String, partition: Int): PartitionOffsets = current.offsets(
            topic,
            partition
        )

        /**
         * While set, a read running as the topic is created again goes on into the new topic from its own offset, as a
         * broker's read by the topic's name does once the new partition holds that offset and nothing tells the two
         * apart (#7399); unset, the read ends, as at an offset the new partition does not hold.
         */
        @Volatile
        var readsOn = false

        override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> =
            if (until != null && from.offset >= until) {
                emptyFlow()
            } else {
                channelFlow {
                    placed.incrementAndGet()
                    var next = from
                    while (true) {
                        val bound = current
                        val tail = launch {
                            bound.read(topic, partition, next, until).collect { signal ->
                                send(signal)
                                next = ReadPosition.Resume.of(signal.next, signal.leaderEpoch)
                            }
                        }
                        if (until != null) {
                            tail.join()
                            return@channelFlow
                        }
                        while (bound === current) {
                            delay(2)
                        }
                        tail.cancelAndJoin()
                        check(readsOn) { "Topic $topic was deleted." }
                        // Simulate a read that resumes only once the recreated partition holds its offset (#7399).
                        while (current.offsets(topic, partition).end < next.offset) {
                            delay(2)
                        }
                    }
                }
            }
    }

    private companion object {
        const val A = "incarnation-a"
        const val B = "incarnation-b"
    }
}
