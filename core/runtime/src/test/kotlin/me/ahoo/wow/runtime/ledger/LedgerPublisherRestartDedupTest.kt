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

package me.ahoo.wow.runtime.ledger

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.ledger.LedgerEntry
import me.ahoo.wow.api.ledger.LedgerResolution
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.ParkedView
import me.ahoo.wow.runtime.subscription.Appender
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.SystemicFailureOptions
import me.ahoo.wow.runtime.subscription.cart
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** End-to-end convergence and post-restart deduplication tests for [LedgerPublisher] against an ops model (#10711). */
class LedgerPublisherRestartDedupTest {
    private val log = InMemoryEventLog(partitions = 2)
    private val appender = Appender(log)
    private val ledger = InMemoryFailureLedger()
    private val subscription = Subscription(NAME, SubscriptionFilter("shop")) { entry ->
        error("${entry.ref.id} is broken")
    }
    private val spec = ParkedRetrySpec(maxRetries = 2, initialBackoff = 1.hours, claimTtl = 1.seconds)
    private val runtime = SubscriptionRuntime(
        testGroup("group"),
        log,
        InMemoryCheckpointStore(),
        ledger,
        listOf(subscription),
        testOptions(maxAttempts = 1).copyWith(
            parked = ParkedRetryOptions(spec, scanInterval = 1.hours),
            systemic = SystemicFailureOptions(failingAggregates = 0),
        ),
    )
    private val ops = ParkedOps { listOf(ParkedOps.Scope.of(runtime)) }
    private val clock = SettableClock()
    private val parking = ParkedAggregate.of(ID, cart("x1"), 0, 1, "boom", 1_700_000_000_000L)

    private fun publisherTo(target: FakeOps, fail: AtomicBoolean? = null) = LedgerPublisher(
        SERVICE,
        LedgerPublishing(),
        ops,
        { wire ->
            if (fail?.get() == true) error("broker unavailable")
            target.accept(wire)
        },
        clock,
    )

    private suspend fun LedgerPublisher.publish(entry: ParkedAggregate, retrySpec: ParkedRetrySpec = spec) =
        parked(ParkedView(entry, retrySpec, testGroup("group")))

    private suspend fun LedgerPublisher.settleDrift(entry: ParkedAggregate, retrySpec: ParkedRetrySpec = spec) {
        publish(entry, retrySpec)
        clock.advance(LedgerPublisher.CONFIRM_DELAY)
        publish(entry, retrySpec)
        clock.advance(24.hours)
        publish(entry, retrySpec)
    }

    @Test
    fun `ops view converges on A to B to A across restart, config rollback, and crash while normal restarts dedupe`():
        Unit = runBlocking {
        // Case 1: HTTP mark -> deploy/restart -> HTTP unmark heals immediately via monotonic revision.
        val ops1 = FakeOps()
        val entryB = parking.copyWith(recoverable = Recoverable.UNRECOVERABLE, revision = 1L)
        val entryA2 = parking.copyWith(recoverable = Recoverable.UNKNOWN, revision = 2L)
        val n1 = publisherTo(ops1)
        n1.publish(parking)
        n1.publish(entryB)
        ops1.state!!.recoverable.assert().isEqualTo("unrecoverable")
        val n2 = publisherTo(ops1)
        n2.publish(entryB)
        n2.publish(entryA2)
        ops1.state!!.recoverable.assert().isEqualTo("unknown")

        // Case 2: config rollout (maxRetries 2 -> 5 -> rollback to 2) heals via confirmation / drift reconcile.
        val ops2 = FakeOps()
        val exhausted = parking.copyWith(retries = 2, revision = 1L)
        val expanded = ParkedRetrySpec(maxRetries = 5, initialBackoff = 1.hours, claimTtl = 1.seconds)
        publisherTo(ops2).publish(exhausted, spec)
        publisherTo(ops2).publish(exhausted, expanded)
        ops2.state!!.status.assert().isEqualTo("scheduled")
        publisherTo(ops2).settleDrift(exhausted, spec)
        ops2.state!!.status.assert().isEqualTo("exhausted")

        // Case 3: node dies between B (rev 1) and A (rev 2); fresh owner seeing A (rev 2) heals immediately.
        val ops3 = FakeOps()
        val dying = publisherTo(ops3)
        dying.publish(parking)
        dying.publish(entryB)
        ops3.state!!.recoverable.assert().isEqualTo("unrecoverable")
        publisherTo(ops3).publish(entryA2)
        ops3.state!!.recoverable.assert().isEqualTo("unknown")

        // Control: normal forward retry progression across 3 restarts deduplicates as AlreadyCommitted (0 NoChange).
        val ops4 = FakeOps()
        val retried = parking.copyWith(retries = 1, lastRetryAt = parking.failedAt + 1_000L, revision = 1L)
        val initial = publisherTo(ops4)
        initial.publish(parking)
        initial.publish(retried)
        repeat(3) {
            clock.advance(1.hours)
            publisherTo(ops4).publish(retried)
        }
        ops4.alreadyCommitted.assert().isEqualTo(3)
        ops4.noChanges.assert().isZero()
    }

    @Test
    fun `an undelivered operator answer on a non-owner preserves answering if content reverts before broker recovery`():
        Unit = runBlocking {
        try {
            val fakeOps = FakeOps()
            val fail = AtomicBoolean(false)
            appender.append("x1")
            runtime.start(setOf(0, 1))
            eventually { ledger.list(ID).size == 1 }

            // Commit A in ops, then leave an operator request pending in ops.
            publisherTo(fakeOps, fail).scan()
            fakeOps.requested = "mark-recoverable"
            runtime.stop()
            val viewA = checkNotNull(ops.get(ID, cart("x1")))
            val viewB = checkNotNull(ops.markRecoverable(ID, cart("x1"), Recoverable.UNRECOVERABLE))

            // Non-owner tries to answer with B while broker is down (pendingAnswer = "cmd-1").
            fail.set(true)
            val nonOwner = publisherTo(fakeOps, fail)
            nonOwner.parked(viewB, answering = "cmd-1")
            fakeOps.requested.assert().isEqualTo("mark-recoverable")

            // Before broker recovers, entry reverts to A (rev 2); even with clock rollback, scan delivers answering A.
            checkNotNull(ops.markRecoverable(ID, cart("x1"), Recoverable.UNKNOWN))
            clock.advance((-10).seconds)
            fail.set(false)
            nonOwner.scan()
            fakeOps.requested.assert().isNull()
            fakeOps.state!!.recoverable.assert().isEqualTo(viewA.entry.recoverable.name.lowercase())
            fakeOps.state!!.answering.assert().isEqualTo("cmd-1")
        } finally {
            runtime.stop()
        }
    }

    @Test
    fun `gate reopen after revision-only hold derives requestId from the current revision matching a fresh publisher`():
        Unit = runBlocking {
        try {
            val sent = CopyOnWriteArrayList<CommandWire>()
            val publisher = LedgerPublisher(
                SERVICE,
                LedgerPublishing(automatic = true),
                ops,
                { sent += it },
                clock,
                available = { true },
            )
            appender.append("x1")
            runtime.start(setOf(0, 1))
            eventually { ledger.list(ID).size == 1 }
            publisher.refresh { true }
            val initialWire = sent.single()
            // hold() bumps ledger revision without changing visible fields.
            ledger.hold(ID, cart("x1"), 42L).assert().isTrue()
            val held = checkNotNull(ledger.parked(ID, cart("x1")))
            held.revision.assert().isEqualTo(1L)

            publisher.refresh { false }
            clock.advance(30.seconds)
            publisher.refresh { true }
            sent.size.assert().isEqualTo(2)
            val reopenedWire = sent.last()
            reopenedWire.requestId.assert().isNotEqualTo(initialWire.requestId)
            val fresh = CopyOnWriteArrayList<CommandWire>()
            LedgerPublisher(SERVICE, LedgerPublishing(), ops, { fresh += it }, clock).publish(held)
            reopenedWire.requestId.assert().isEqualTo(fresh.single().requestId)
        } finally {
            runtime.stop()
        }
    }

    @Test
    fun `an unchanged operator answer issued while automatic publication is closed is delivered when the gate opens`():
        Unit = runBlocking {
        try {
            appender.append("x1")
            runtime.start(setOf(0, 1))
            eventually { ledger.list(ID).size == 1 }
            val sent = CopyOnWriteArrayList<CommandWire>()
            val gated = LedgerPublisher(
                SERVICE,
                LedgerPublishing(automatic = true),
                ops,
                { sent += it },
                clock,
                available = { false },
            )
            gated.open.assert().isFalse()
            val view = checkNotNull(ops.get(ID, cart("x1")))
            gated.parked(view, answering = "4")
            sent.assert().isEmpty()

            gated.refresh { true }
            sent.size.assert().isEqualTo(1)
            ClusterCodec.mapper.treeToValue(sent.single().record, LedgerEntry::class.java)
                .answering.assert().isEqualTo("4")
        } finally {
            runtime.stop()
        }
    }

    @Test
    fun `an explicit operator resolution while automatic publication is closed is delivered when the gate opens`():
        Unit = runBlocking {
        val sent = CopyOnWriteArrayList<CommandWire>()
        val gated = LedgerPublisher(
            SERVICE,
            LedgerPublishing(automatic = true),
            ops,
            { sent += it },
            clock,
            available = { false },
        )
        gated.open.assert().isFalse()
        gated.resolved(ID, cart("x1"), LedgerResolution.NOT_PARKED, "park-1", answering = "5")
        sent.assert().isEmpty()

        gated.refresh { true }
        sent.size.assert().isEqualTo(1)
        sent.single().type.assert().isEqualTo("ops.parked.RecordResolved")
        val resolution = ClusterCodec.mapper.treeToValue(sent.single().record, LedgerResolution::class.java)
        resolution.outcome.assert().isEqualTo(LedgerResolution.NOT_PARKED)
        resolution.parkingId.assert().isEqualTo("park-1")
    }

    @Test
    fun `a closed-gate remembered answer whose parking resolves before reopen emits RecordResolved and stops tracking`():
        Unit = runBlocking {
        try {
            appender.append("x1")
            runtime.start(setOf(0, 1))
            eventually { ledger.list(ID).size == 1 }
            val sent = CopyOnWriteArrayList<CommandWire>()
            val gated = LedgerPublisher(
                SERVICE,
                LedgerPublishing(automatic = true),
                ops,
                { sent += it },
                clock,
                available = { false },
            )
            val view = checkNotNull(ops.get(ID, cart("x1")))
            val parkingId = view.entry.parkingId
            gated.parked(view, answering = "4")
            // Entry leaves the ledger before the gate opens.
            ops.skip(ID, cart("x1"), parkingId).assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
            sent.assert().isEmpty()

            gated.refresh { true }
            sent.size.assert().isEqualTo(1)
            sent.single().type.assert().isEqualTo("ops.parked.RecordResolved")
            ClusterCodec.mapper.treeToValue(sent.single().record, LedgerResolution::class.java)
                .parkingId.assert().isEqualTo(parkingId)
            // Follow-up scan sends nothing more.
            gated.scan()
            sent.size.assert().isEqualTo(1)
        } finally {
            runtime.stop()
        }
    }

    @Test
    fun `a delayed older-revision notice does not consume a newer failed operator answer`(): Unit = runBlocking {
        try {
            appender.append("x1")
            runtime.start(setOf(0, 1))
            eventually { ledger.list(ID).size == 1 }
            val rev0 = checkNotNull(ledger.parked(ID, cart("x1")))
            val rev1 = checkNotNull(ops.applyRetrySpec(ID, cart("x1"), spec)).entry
            val rev2View = checkNotNull(ops.applyRetrySpec(ID, cart("x1"), spec))
            rev2View.entry.revision.assert().isGreaterThan(rev1.revision)

            val fail = AtomicBoolean(true)
            val sent = CopyOnWriteArrayList<CommandWire>()
            val publisher = LedgerPublisher(SERVICE, LedgerPublishing(), ops, { wire ->
                if (fail.get()) error("broker unavailable")
                sent += wire
            }, clock)
            publisher.parked(rev2View, answering = "7")
            sent.assert().isEmpty()

            // Broker recovers, then a delayed notice from rev0 arrives: ignored without consuming answer "7".
            fail.set(false)
            publisher.parked(ParkedView(rev0, spec, testGroup("group")))
            sent.assert().isEmpty()

            publisher.scan()
            sent.size.assert().isEqualTo(1)
            val delivered = ClusterCodec.mapper.treeToValue(sent.single().record, LedgerEntry::class.java)
            delivered.revision.assert().isEqualTo(rev2View.entry.revision)
            delivered.answering.assert().isEqualTo("7")
        } finally {
            runtime.stop()
        }
    }

    /** Minimal model of ops kernel requestId dedupe + Parked.recorded semantics. */
    private class FakeOps {
        private val committed = HashSet<String>()
        var state: LedgerEntry? = null
        var requested: String? = null
        var alreadyCommitted: Int = 0
        var noChanges: Int = 0

        fun accept(wire: CommandWire) {
            if (wire.requestId in committed) {
                alreadyCommitted++
                return
            }
            val incoming = ClusterCodec.mapper.treeToValue(wire.record, LedgerEntry::class.java)
            val current = state
            val holds = holds(current, incoming)
            if (!shouldCommit(current, incoming, holds)) {
                noChanges++
                return
            }
            val sameParking = current != null && incoming.parkingId == current.parkingId
            committed += wire.requestId
            state = incoming
            if (!sameParking || incoming.answering != null || !holds) requested = null
        }

        private fun holds(current: LedgerEntry?, incoming: LedgerEntry): Boolean =
            current != null &&
                current.copyWith(recordedAt = 0, revision = 0, answering = null) ==
                incoming.copyWith(recordedAt = 0, revision = 0, answering = null)

        private fun shouldCommit(current: LedgerEntry?, incoming: LedgerEntry, holds: Boolean): Boolean = when {
            current == null || incoming.parkingId != current.parkingId -> true
            incoming.revision < current.revision -> false
            incoming.revision > current.revision -> true
            holds -> requested != null && incoming.answering != null
            else -> true
        }
    }

    private class SettableClock(private val now: AtomicLong = AtomicLong(1_700_000_000_000L)) : Clock() {
        fun advance(duration: Duration) {
            now.addAndGet(duration.inWholeMilliseconds)
        }

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = Instant.ofEpochMilli(now.get())
    }

    private companion object {
        const val SERVICE = "shop-service"
        const val NAME = "Projector.onCart"
        val ID = SubscriptionId("shop", NAME)
    }
}
