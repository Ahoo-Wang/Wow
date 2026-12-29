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

package me.ahoo.wow.runtime.command

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.subscription.HandledEntry
import me.ahoo.wow.runtime.subscription.ParkedNotice
import me.ahoo.wow.runtime.subscription.ParkedNotifier
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionOptions
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.SubscriptionWorker
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testLeaseGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * An aggregate the command intake parked in one incarnation of its topic, and that fails again once the intake reads
 * the topic created again (#7410). Every message of a command topic is at version 1, so the new parking ties with the
 * earlier entry, which the start re-parks as skip-only and `FailureLedger.park` keeps: the new parking would be shown
 * to nobody and retried by nothing, and a skip or a restart would lose what it held back. It replaces that entry.
 */
class IntakeRecreatedParkingTest {
    private val inner = InMemoryFailureLedger()
    private val checkpoints = InMemoryCheckpointStore()
    private val handled = CopyOnWriteArrayList<String>()
    private val started = CopyOnWriteArrayList<SubscriptionRuntime>()
    private val notices = CopyOnWriteArrayList<ParkedNotice>()
    private val warnings = LoggedEvents.of<SubscriptionWorker>()
    private val ref = ITEM.ref(TENANT, "i-1")
    private val partition = Partitioner.partitionOf(ref, PARTITIONS)

    /** The commands whose handling fails while they are in it. */
    @Volatile
    private var failing = setOf<String>()

    /**
     * What the ledger was asked of [ref]'s entry, in order: `read`, `resolve`, `park`, which an entry there refuses, and
     * `replace` once A's entry gave way to B's in one write.
     */
    private val calls = CopyOnWriteArrayList<String>()

    /** Run once right before the write that replaces A's entry, read by then, by B's: a test holds the park there. */
    @Volatile
    private var beforeReplace: (suspend () -> Unit)? = null

    private val ledger = object : FailureLedger by inner {
        override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
            row(subscription, ref)?.takeIf { it.parked }

        override suspend fun row(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
            inner.row(subscription, ref).also { if (ref == this@IntakeRecreatedParkingTest.ref) calls += "read" }

        override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
            val overEarlier = before?.fromIncarnation == A && after?.fromIncarnation == B
            if (overEarlier) {
                beforeReplace?.let { hold ->
                    beforeReplace = null
                    hold()
                }
            }
            val ok = inner.replace(before, after)
            when {
                before == null && after != null -> if (after.ref == ref) calls += "park"
                before != null && after == null -> calls += "resolve"
                ok && overEarlier -> calls += "replace"
            }
            return ok
        }
    }

    /** Run once as the next failing command fails, before its park: another writer's park that lands first. */
    @Volatile
    private var onFailure: (suspend () -> Unit)? = null

    private val subscription = Subscription.messages(NAME, STOCK) { entry ->
        val id = (entry.message as CommandWire).id
        if (id in failing) {
            onFailure?.let { racing ->
                onFailure = null
                racing()
            }
            error("$id fails")
        }
        handled += id
        HandledEntry.NOTHING
    }

    @AfterEach
    fun stop(): Unit = runBlocking {
        started.forEach { it.stop() }
        warnings.close()
    }

    private fun topic() = InMemoryTopics(2).also { it.create(COMMANDS, PARTITIONS) }

    /** The intake of [topics], incarnation [incarnation] of the command topic, under that incarnation's group. */
    private suspend fun intake(
        topics: InMemoryTopics,
        incarnation: String?,
        options: SubscriptionOptions = testOptions(maxAttempts = 1),
    ): SubscriptionRuntime = SubscriptionRuntime(
        CheckpointGroup.of(testLeaseGroup("stock"), incarnation.orEmpty()),
        MessageEntries.commands(COMMANDS, topics, PARTITIONS, incarnation = { incarnation }),
        checkpoints,
        ledger,
        listOf(subscription),
        options,
        notifier = ParkedNotifier { notices += it },
    ).also {
        started += it
        it.start((0 until PARTITIONS).toSet())
    }

    private suspend fun send(topics: InMemoryTopics, vararg ids: String) = topics.send(COMMANDS, ids.map(::message))

    /** The command [id] on item `i-1`, as the intake reads it from the topic. */
    private fun message(id: String) =
        CommandMessages.command(ClusterCodec.wire("stock.item.Reserve", Command(id, id, ref, Reserve(1))), PARTITIONS)

    /** Another writer's parking of item `i-1` in incarnation B, from version 1 and the topic's first offset. */
    private fun elsewhere() =
        ParkedAggregate.of(ID, ref, partition, 1, "elsewhere", System.currentTimeMillis(), 0, fromIncarnation = B)

    /** Another node of incarnation B puts its own parking in the place of A's entry. */
    private suspend fun replacedElsewhere() {
        inner.parked(ID, ref)?.let { ParkedAggregates(inner).resolve(it.token) }
        ParkedAggregates(inner).park(elsewhere())
    }

    private suspend fun parked(): ParkedAggregate? = inner.parked(ID, ref)

    /** c-1 parked in incarnation A, read by an intake stopped since, as the topic is deleted and created again. */
    private suspend fun parkedInA() {
        val a = topic()
        failing = setOf("c-1")
        val inA = intake(a, A)
        send(a, "c-1")
        eventually { parked() != null }
        inA.stop()
    }

    /** [parkedInA]; then the intake reads B, the topic created again, where c-2 fails and parks, and c-3 waits. */
    private suspend fun parkedAgainInB(options: SubscriptionOptions = testOptions(maxAttempts = 1)):
        Pair<InMemoryTopics, SubscriptionRuntime> {
        parkedInA()
        val b = topic()
        val inB = intake(b, B, options)
        failing = setOf("c-2")
        send(b, "c-2", "c-3")
        // c-2's park written over the entry of A: the ledger then holds the parking of B.
        eventually { "replace" in calls }
        parked()!!.fromIncarnation.assert().isEqualTo(B)
        return b to inB
    }

    @Test
    fun `a command failing again in the recreated topic replaces the earlier entry, told, and its retry takes all in order`():
        Unit = runBlocking {
        val (_, inB) = parkedAgainInB()

        val entry = parked()!!
        entry.skipOnly.assert().isFalse()
        entry.fromVersion.assert().isEqualTo(1)
        entry.fromPosition.assert().isEqualTo(0L)
        entry.reason.assert().doesNotContain("earlier incarnation")
        // The warning comes once the write is answered, and the notice after it.
        eventually { notices.any { it.entry.fromIncarnation == B } }
        warnings.messages.single { "is replaced" in it }.assert()
            .contains(ref.toString()).contains("incarnation $B of").contains("earlier incarnation $A")
            .contains("what it held back of that topic went with it")
        notices.single { it.entry.fromIncarnation == B }.kind.assert().isEqualTo(ParkedNotice.Kind.PARKED)
        handled.assert().isEmpty()

        failing = emptySet()
        inB.retry(NAME, ref).assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.assert().containsExactly("c-2", "c-3")
        parked().assert().isNull()
    }

    @Test
    fun `the new parking is retried by its spec, with what it held back, in order`(): Unit = runBlocking {
        val spec = ParkedRetrySpec(maxRetries = 10, initialBackoff = 100.milliseconds)
        val retries = ParkedRetryOptions(spec, scanInterval = 10.milliseconds)
        val options = testOptions(maxAttempts = 1).copyWith(parked = retries)
        parkedAgainInB(options)

        failing = emptySet()
        eventually { handled.size == 2 }
        handled.assert().containsExactly("c-2", "c-3")
        eventually { parked() == null }
    }

    @Test
    fun `a restart after the new parking loses nothing of what it parked and held back`(): Unit = runBlocking {
        val (b, inB) = parkedAgainInB()
        inB.stop()

        val restarted = intake(b, B)
        send(b, "c-4")
        eventually {
            (checkpoints.loadCheckpoint(CheckpointGroup.of(testLeaseGroup("stock"), B), NAME, partition)?.position ?: 0L) == 3L
        }
        failing = emptySet()
        restarted.retry(NAME, ref).assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.assert().containsExactly("c-2", "c-3", "c-4")
    }

    @Test
    fun `a skip of the new parking discards what that parking names and held back, knowingly`(): Unit = runBlocking {
        val (b, inB) = parkedAgainInB()
        // c-3 held back: passed over behind the parking, the checkpoint past it. Queued behind c-2 still, it would be
        // run after the skip, which goes first in the aggregate's lane, and be handled as any command after it (#7448).
        eventually {
            (checkpoints.loadCheckpoint(CheckpointGroup.of(testLeaseGroup("stock"), B), NAME, partition)?.position ?: 0L) == 2L
        }
        handled.assert().isEmpty()

        // What the operator sees, and skips, is the parking that failed in this topic, not the earlier topic's.
        val shown = parked()!!
        shown.fromIncarnation.assert().isEqualTo(B)
        shown.skipOnly.assert().isFalse()
        inB.skip(NAME, ref).assert().isTrue()
        failing = emptySet()
        send(b, "c-4")
        eventually { handled.isNotEmpty() }
        handled.assert().containsExactly("c-4")
    }

    @Test
    fun `another writer's park landing between this park's read of the earlier entry and its write is kept, nothing lost`(): Unit =
        runBlocking {
            parkedInA()
            beforeReplace = { replacedElsewhere() }

            val b = topic()
            val inB = intake(b, B)
            failing = setOf("c-2")
            send(b, "c-2", "c-3")
            // c-2's park ended, refused, and c-3 is held back too: the checkpoint is past both.
            eventually {
                (checkpoints.loadCheckpoint(CheckpointGroup.of(testLeaseGroup("stock"), B), NAME, partition)?.position ?: 0L) == 2L
            }
            // It met A's entry and lost the race for it: it replaced none, and says so of none.
            (beforeReplace == null).assert().isTrue()
            calls.filter { it != "read" }.assert().containsExactly("park", "park")
            warnings.messages.filter { "is replaced" in it }.assert().isEmpty()

            // Its entry stays; the aggregate is held back all the same, and a retry takes what it held back in order.
            parked()!!.reason.assert().isEqualTo("elsewhere")
            failing = emptySet()
            inB.retry(NAME, ref).assert().isEqualTo(RetryOutcome.RESOLVED)
            handled.assert().containsExactly("c-2", "c-3")
        }

    @Test
    fun `an entry of this incarnation that another writer parked before this park's read is kept`(): Unit = runBlocking {
        parkedInA()
        val b = topic()
        val inB = intake(b, B)
        // Another node of this incarnation replaced A's entry with its own parking first.
        onFailure = { replacedElsewhere() }
        failing = setOf("c-2")
        send(b, "c-2", "c-3")
        eventually { calls.count { it == "park" } == 2 }

        // Not another incarnation's: the park leaves it, holding the aggregate back from where it names.
        calls.filter { it != "read" }.assert().containsExactly("park", "park")
        parked()!!.reason.assert().isEqualTo("elsewhere")
        failing = emptySet()
        inB.retry(NAME, ref).assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.assert().containsExactly("c-2", "c-3")
    }

    @Test
    fun `a stop before the write over the earlier entry leaves that entry, and the record for the next start to park`(): Unit =
        runBlocking {
            parkedInA()
            val reached = CompletableDeferred<Unit>()
            beforeReplace = {
                reached.complete(Unit)
                awaitCancellation()
            }
            val b = topic()
            val inB = intake(b, B)
            failing = setOf("c-2")
            send(b, "c-2")
            // Bounded: a park that does not write over the earlier entry never reaches the gate.
            withTimeout(10.seconds) { reached.await() }

            // Stopped before the write: the ledger still shows the earlier entry, and c-2 was neither handled nor
            // parked, so the checkpoint is still before it.
            inB.stop()
            parked()!!.fromIncarnation.assert().isEqualTo(A)
            (checkpoints.loadCheckpoint(CheckpointGroup.of(testLeaseGroup("stock"), B), NAME, partition)?.position ?: 0L).assert().isEqualTo(
                0L
            )

            // The next start reads c-2 again, and parks it over the earlier entry.
            val restarted = intake(b, B)
            eventually { parked()?.fromIncarnation == B }
            send(b, "c-3")
            failing = emptySet()
            restarted.retry(NAME, ref).assert().isEqualTo(RetryOutcome.RESOLVED)
            handled.assert().containsExactly("c-2", "c-3")
        }

    @Test
    fun `a source that tells no incarnation parks as before, with no read of the entry first`(): Unit = runBlocking {
        failing = setOf("c-1")
        intake(topic().also { send(it, "c-1") }, incarnation = null)
        eventually { parked() != null }
        calls.assert().containsExactly("park")
        warnings.messages.filter { "is replaced" in it }.assert().isEmpty()
    }

    private companion object {
        const val NAME = "wow.commands"
        const val A = "incarnation-a"
        const val B = "incarnation-b"
        const val PARTITIONS = 4
        const val COMMANDS = PREFIX + "wow.stock.commands"
        val ID = SubscriptionId(STOCK, NAME)
    }
}
