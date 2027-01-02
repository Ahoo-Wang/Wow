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
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.ledger.Ledger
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
import me.ahoo.wow.runtime.subscription.ParkedNotice
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.SystemicFailureOptions
import me.ahoo.wow.runtime.subscription.cart
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Reconciliation throttling, one-shot confirmation, zero-point-read ownership, availability-transition catch-up,
 * non-owner answer retries, and self-publishing guard for [LedgerPublisher] (#10711).
 */
class LedgerPublisherReconcileTest {
    private val log = InMemoryEventLog(partitions = 2)
    private val appender = Appender(log)
    private val backingLedger = InMemoryFailureLedger()
    private val pointReads = AtomicInteger()
    private val listCalls = AtomicInteger()
    private val ledger = CountingFailureLedger(backingLedger, pointReads, listCalls)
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
    private val sent = CopyOnWriteArrayList<CommandWire>()
    private val clock = SettableClock()

    private suspend fun parkAll(vararg ids: String, partitions: Set<Int> = setOf(0, 1)) {
        ids.forEach { appender.append(it) }
        runtime.start(partitions)
        eventually { backingLedger.list(ID).size == ids.size }
    }

    @Test
    fun `unchanged entries are skipped between 24h phase-spread drift reconciles while changes publish on next scan`():
        Unit = runBlocking {
        try {
            val publisher = LedgerPublisher(SERVICE, LedgerPublishing(), ops, { sent += it }, clock)
            parkAll("x1", "x2", "x3", "x4")

            // Day 1 (2,880 scans at 30s): 4 initial + 4 one-shot 5m confirms + 1 x1 change + 1 x1 5m confirm + 4 drift.
            val scansPerDay = 2_880
            val day1Counts = mutableListOf<Int>()
            for (step in 0 until scansPerDay) {
                if (step == 1_440) {
                    ops.markRecoverable(ID, cart("x1"), Recoverable.UNRECOVERABLE)
                }
                val before = sent.size
                publisher.scan()
                day1Counts += sent.size - before
                clock.advance(30.seconds)
            }
            day1Counts[0].assert().isEqualTo(4)
            day1Counts[1].assert().isEqualTo(0)
            day1Counts[10].assert().isGreaterThanOrEqualTo(4)
            day1Counts[1_440].assert().isGreaterThanOrEqualTo(1)
            day1Counts[1_450].assert().isGreaterThanOrEqualTo(1)
            val day1Total = sent.size
            // 4 initial + 4 confirms + 1 mutation + 1 confirm + 4 drift = 14 (vs 11,520 before).
            day1Total.assert().isEqualTo(14)

            // Day 2 (2,880 scans at 30s, zero mutations): steady-state unchanged entries emit 4 sends (2,880x reduction),
            // phase-spread across multiple distinct scans so large backlogs never burst on one tick.
            val day2Counts = mutableListOf<Int>()
            for (step in 0 until scansPerDay) {
                val before = sent.size
                publisher.scan()
                day2Counts += sent.size - before
                clock.advance(30.seconds)
            }
            val day2Total = sent.size - day1Total
            day2Total.assert().isEqualTo(4)
            day2Counts.count { it > 0 }.assert().isGreaterThanOrEqualTo(2)

            // The 5m confirm is a request of its own, as each 24h drift period is under its bucket id.
            val x2Sends = sent.filter { it.record["aggregate"]["id"].asString() == "x2" }
            x2Sends.size.assert().isEqualTo(4) // initial + 5m confirm + day-1 drift + day-2 drift
            x2Sends.map { it.requestId }.distinct().size.assert().isEqualTo(4)
            x2Sends.map { it.id }.distinct().size.assert().isEqualTo(4)
        } finally {
            runtime.stop()
        }
    }

    @Test
    fun `a new or changed entry gets a one-shot 5m confirmation that heals cross-node clock skew`(): Unit =
        runBlocking {
            try {
                // Simulate ops holding a previous record whose recordedAt was 2 seconds ahead of this node's clock
                // (Parked.kt ignores differing entries with recordedAt < state.recordedAt). Also simulate a 10-minute
                // initial broker outage (L1) and a failed confirmation send (L6) so confirmation arms from first
                // successful delivery and retries on failure.
                val fail = AtomicBoolean(true)
                val accepted = mutableListOf<LedgerEntry>()
                val publisher = LedgerPublisher(SERVICE, LedgerPublishing(), ops, { wire ->
                    if (fail.get()) error("broker unavailable")
                    val entry = ClusterCodec.mapper.treeToValue(wire.record, LedgerEntry::class.java)
                    sent += wire
                    if (entry.recordedAt >= clock.millis() - 1_000L && sent.size >= 2) {
                        accepted += entry
                    }
                }, clock)
                parkAll("x1")

                // Initial broker outage lasts 10 minutes: first delivery succeeds at t0 + 10m.
                publisher.scan()
                sent.assert().isEmpty()
                clock.advance(10.minutes)
                fail.set(false)
                val heldRecordedAt = clock.millis() + 2_000L
                publisher.scan()
                sent.size.assert().isEqualTo(1)
                accepted.assert().isEmpty()

                // Scans before 5 minutes after first delivery skip the unchanged entry.
                clock.advance(4.minutes)
                publisher.scan()
                sent.size.assert().isEqualTo(1)

                // At 5 minutes after first delivery, confirmation is due: simulate a transient failure then retry 30s later.
                clock.advance(1.minutes)
                fail.set(true)
                publisher.scan()
                sent.size.assert().isEqualTo(1)
                fail.set(false)
                clock.advance(30.seconds)
                publisher.scan()
                sent.size.assert().isEqualTo(2)
                sent[1].requestId.assert().isNotEqualTo(sent[0].requestId)
                ClusterCodec.mapper.treeToValue(sent[1].record, LedgerEntry::class.java)
                    .recordedAt.assert().isGreaterThanOrEqualTo(heldRecordedAt)
                accepted.size.assert().isEqualTo(1)

                // After confirmation succeeds, subsequent scans stay quiet until the 24h drift reconcile.
                clock.advance(10.minutes)
                publisher.scan()
                sent.size.assert().isEqualTo(2)
            } finally {
                runtime.stop()
            }
        }

    @Test
    fun `an operator answer as the first successful delivery still arms the one-shot 5m confirmation`(): Unit =
        runBlocking {
            try {
                parkAll("x1")
                val fail = AtomicBoolean(true)
                val publisher = LedgerPublisher(SERVICE, LedgerPublishing(), ops, { wire ->
                    if (fail.get()) error("broker unavailable")
                    sent += wire
                }, clock)
                publisher.scan()
                sent.assert().isEmpty()
                val view = checkNotNull(ops.get(ID, cart("x1")))
                fail.set(false)
                publisher.parked(view, answering = "cmd-answer")
                sent.size.assert().isEqualTo(1)
                clock.advance(4.minutes)
                publisher.scan()
                sent.size.assert().isEqualTo(1)
                clock.advance(1.minutes)
                publisher.scan()
                sent.size.assert().isEqualTo(2)
                // The confirmation is a request of its own, not the operator answer's again.
                sent[1].requestId.assert().isNotEqualTo(sent[0].requestId)
                clock.advance(10.minutes)
                publisher.scan()
                sent.size.assert().isEqualTo(2)
            } finally {
                runtime.stop()
            }
        }

    @Test
    fun `a failed initial send or failed drift reconcile retries on the next scan until acknowledged`():
        Unit = runBlocking {
        try {
            val fail = AtomicBoolean(true)
            val publisher = LedgerPublisher(
                SERVICE,
                LedgerPublishing(),
                ops,
                { wire ->
                    if (fail.get()) error("broker unavailable")
                    sent += wire
                },
                clock,
                confirm = Duration.ZERO,
            )
            parkAll("x1")

            // Initial send fails: next scan retries immediately (not delayed 24h).
            publisher.scan()
            sent.assert().isEmpty()
            fail.set(false)
            clock.advance(30.seconds)
            publisher.scan()
            sent.size.assert().isEqualTo(1)

            // Subsequent scan skips while unchanged.
            clock.advance(30.seconds)
            publisher.scan()
            sent.size.assert().isEqualTo(1)

            // Drift reconcile becomes due after 24h, fails once, then retries 30s later under the same period bucket id.
            val attempted = CopyOnWriteArrayList<CommandWire>()
            val failRetry = AtomicBoolean(true)
            val trackingPublisher = LedgerPublisher(
                SERVICE,
                LedgerPublishing(),
                ops,
                { wire ->
                    attempted += wire
                    if (failRetry.get()) error("broker unavailable")
                    sent += wire
                },
                clock,
                confirm = Duration.ZERO,
            )
            // Deliver initial send, then advance 24h to trigger a failed drift send and its 30s retry.
            failRetry.set(false)
            trackingPublisher.scan()
            val initialId = sent.last().requestId
            clock.advance(24.hours)
            failRetry.set(true)
            trackingPublisher.scan()
            val failedDriftId = attempted.last().requestId
            failedDriftId.assert().isNotEqualTo(initialId)
            failRetry.set(false)
            clock.advance(30.seconds)
            trackingPublisher.scan()
            sent.last().requestId.assert().isEqualTo(failedDriftId)
        } finally {
            runtime.stop()
        }
    }

    @Test
    fun `a failed operator answer from a non-owner node is retried on scan until delivered and then released`():
        Unit = runBlocking {
        try {
            val fail = AtomicBoolean(true)
            val publisher = LedgerPublisher(
                SERVICE,
                LedgerPublishing(),
                ops,
                { wire ->
                    if (fail.get()) error("broker unavailable")
                    sent += wire
                },
                clock,
            )
            parkAll("x1")
            // Stop the runtime so this node does NOT own x1's partition when answering the operator command.
            runtime.stop()
            val view = checkNotNull(ops.get(ID, cart("x1")))
            ops.owns(view).assert().isFalse()

            // First answer fails on the non-owner node.
            publisher.parked(view, answering = "cmd-1")
            sent.assert().isEmpty()

            // Next scan while broker is still down keeps retrying instead of dropping the entry.
            publisher.scan()
            sent.assert().isEmpty()

            // Broker recovers: scan delivers the pending answer, and tracks the entry until ops surely holds it.
            fail.set(false)
            publisher.scan()
            sent.size.assert().isEqualTo(1)

            // Its confirmation delivered, tracking is the owner's: later scans do not re-send or track the unowned entry.
            clock.advance(24.hours)
            publisher.scan()
            sent.size.assert().isEqualTo(2)
            clock.advance(24.hours)
            publisher.scan()
            sent.size.assert().isEqualTo(2)

            // Second case: entry was already delivered (sentAt != null), partition moved away (non-owner),
            // and a new operator answer fails (pendingAnswer != null): scan retries across failures until it is delivered.
            runtime.start(setOf(0, 1))
            publisher.scan()
            sent.size.assert().isEqualTo(3)
            runtime.stop()
            fail.set(true)
            publisher.parked(view, answering = "cmd-2")
            sent.size.assert().isEqualTo(3)
            // Retried answer fails again on the next scan: stays in published.
            publisher.scan()
            sent.size.assert().isEqualTo(3)
            // Broker recovers: scan delivers the pending answer with cmd-2's requestId.
            fail.set(false)
            publisher.scan()
            sent.size.assert().isEqualTo(4)
            sent[3].requestId.assert().isNotEqualTo(sent[2].requestId)
            // Then the confirmation, and nothing after it.
            repeat(2) {
                clock.advance(24.hours)
                publisher.scan()
                sent.size.assert().isEqualTo(5)
            }
        } finally {
            runtime.stop()
        }
    }

    @Test
    fun `ops availability false to true re-publishes standing entries and resolves entries gone while closed`():
        Unit = runBlocking {
        try {
            val available = AtomicBoolean(true)
            val publisher = LedgerPublisher(
                SERVICE,
                LedgerPublishing(automatic = true),
                ops,
                { sent += it },
                clock,
                available = { available.get() },
            )
            parkAll("x1", "x2")

            // Opens and publishes both entries.
            publisher.refresh { true }
            sent.size.assert().isEqualTo(2)
            sent.clear()

            // Gate closes: x2 resolves while closed, x1 stays parked.
            publisher.refresh { false }
            ops.skip(ID, cart("x2"), backingLedger.parked(ID, cart("x2"))!!.parkingId)
                .assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
            clock.advance(30.seconds)

            // Gate reopens (false -> true): x1 re-publishes immediately despite < 24h, and x2 publishes RecordResolved.
            publisher.refresh { true }
            val parked = sent.filter { it.type == "ops.parked.RecordParked" }
            val resolved = sent.filter { it.type == "ops.parked.RecordResolved" }
            parked.map { it.record["aggregate"]["id"].asString() }.assert().containsExactly("x1")
            resolved.map { it.record["aggregate"]["id"].asString() }.assert().containsExactly("x2")
            ClusterCodec.mapper.treeToValue(resolved.single().record, LedgerResolution::class.java)
                .outcome.assert().isEqualTo(LedgerResolution.RESOLVED)
        } finally {
            runtime.stop()
        }
    }

    @Test
    fun `ops entries never self-publish while answered ops entries stay tracked until resolved and ops-only scans skip reads`():
        Unit = runBlocking {
        val opsLog = InMemoryEventLog(partitions = 1)
        val opsAppender = Appender(opsLog)
        val opsBacking = InMemoryFailureLedger()
        val opsLists = AtomicInteger()
        val opsLedger = CountingFailureLedger(opsBacking, AtomicInteger(), opsLists)
        val opsGroup = testGroup("ops-group")
        val opsSub = Subscription("OpsSaga.onParked", SubscriptionFilter(Ledger.OPS_CONTEXT)) { entry ->
            error("${entry.ref.id} ops failure")
        }
        val opsRuntime = SubscriptionRuntime(
            opsGroup,
            opsLog,
            InMemoryCheckpointStore(),
            opsLedger,
            listOf(opsSub),
            testOptions(maxAttempts = 1).copyWith(
                parked = ParkedRetryOptions(spec, scanInterval = 1.hours),
                systemic = SystemicFailureOptions(failingAggregates = 0),
            ),
        )
        val opsOnly = ParkedOps { listOf(ParkedOps.Scope.of(opsRuntime)) }
        val opsOnlyPublisher = LedgerPublisher("ops-service", LedgerPublishing(), opsOnly, { sent += it }, clock)
        val combined = ParkedOps { listOf(ParkedOps.Scope.of(runtime), ParkedOps.Scope.of(opsRuntime)) }
        val publisher = LedgerPublisher("mixed-service", LedgerPublishing(), combined, { sent += it }, clock)
        try {
            parkAll("x1")
            opsAppender.append("p1", AggregateType(Ledger.OPS_CONTEXT, Ledger.PARKED))
            opsRuntime.start(setOf(0))
            val opsSubId = SubscriptionId(Ledger.OPS_CONTEXT, "OpsSaga.onParked")
            eventually { opsBacking.list(opsSubId).size == 1 }
            val opsEntry = checkNotNull(opsBacking.list(opsSubId).singleOrNull())

            // Pure ops host skips FailureLedger.list completely while no operator answer is tracked.
            opsLists.set(0)
            opsOnlyPublisher.scan()
            opsLists.get().assert().isEqualTo(0)
            sent.assert().isEmpty()

            // Notifier and un-answered parked() skip ops context's own entry.
            publisher.notifier.notify(ParkedNotice(ParkedNotice.Kind.PARKED, opsGroup, opsEntry, spec, 0))
            publisher.parked(ParkedView(opsEntry, spec, opsGroup))
            sent.assert().isEmpty()

            // Scan publishes shop's entry but skips ops's own entry.
            publisher.scan()
            val records = sent.map { ClusterCodec.mapper.treeToValue(it.record, LedgerEntry::class.java) }
            records.map { it.context to it.aggregate.id }.assert().containsExactly("shop" to "x1")

            // Explicit operator answer (`answering != null`) sends, stays tracked across scans even when this replica
            // does NOT own the ops entry's partition (M2), and publishes RecordResolved once the ops entry leaves the ledger.
            opsRuntime.stop()
            val opsView = ParkedView(opsEntry, spec, opsGroup)
            combined.owns(opsView).assert().isFalse()
            publisher.parked(opsView, answering = "cmd-1")
            sent.size.assert().isEqualTo(2)
            publisher.scan()
            opsBacking.replace(opsEntry, null).assert().isTrue()
            publisher.scan()
            sent.last().type.assert().isEqualTo("ops.parked.RecordResolved")
            sent.last().record["aggregate"]["id"].asString().assert().isEqualTo("p1")
        } finally {
            opsRuntime.stop()
            runtime.stop()
        }
    }

    @Test
    fun `an unchanged scan performs zero point reads and ParkedOps owns(view) matches owns(id, ref) across scopes`():
        Unit = runBlocking {
        try {
            // Start only partition 0 of 2 so partition-0 entries are owned while partition-1 entries are not.
            val ids = (1..10).map { "x$it" }
            val (p0Refs, p1Refs) = ids.map(::cart).partition { Partitioner.partitionOf(it, log.partitions) == 0 }
            check(p0Refs.size >= 2 && p1Refs.isNotEmpty())
            ids.forEach { appender.append(it) }
            runtime.start(setOf(0))
            eventually { backingLedger.list(ID).size == p0Refs.size }
            val ownedViews = ops.list(ID).entries
            // Park one partition-1 entry directly so both partitions exist in the ledger.
            val p0Ref = p0Refs.first()
            val p1Ref = p1Refs.first()
            ParkedAggregates(backingLedger).park(ParkedAggregate.of(ID, p1Ref, 1, 1, "partition 1", 1_700_000_000_000L))
            val allViews = ops.list(ID).entries
            allViews.forEach { ops.owns(it).assert().isEqualTo(ops.owns(it.id, it.entry.ref)) }
            ops.owns(allViews.first { it.entry.ref == p0Ref }).assert().isTrue()
            ops.owns(allViews.first { it.entry.ref == p1Ref }).assert().isFalse()

            val publisher = LedgerPublisher(SERVICE, LedgerPublishing(), ops, { sent += it }, clock)
            publisher.scan()
            pointReads.set(0)
            clock.advance(30.seconds)
            publisher.scan()
            pointReads.get().assert().isEqualTo(0)
            sent.size.assert().isEqualTo(ownedViews.size)

            // Multi-scope covering preference: covering scope wins over non-covering scope in the same group,
            // matching locate() / owns(id, ref), and default Runner.runs(entry) delegates to runs(name, ref).
            val sharedLedger = InMemoryFailureLedger()
            val group = testGroup("shared")
            val entry = ParkedAggregate.of(ID, cart("z1"), 0, 1, "boom", 1_700_000_000_000L)
            ParkedAggregates(sharedLedger).park(entry)
            fun customScope(coversCart: Boolean, owns: Boolean): ParkedOps.Scope {
                val runner = object : ParkedOps.Runner {
                    override suspend fun runs(subscription: String, ref: AggregateRef): Boolean = owns

                    override suspend fun retry(
                        subscription: String,
                        ref: AggregateRef,
                        parkingId: String?,
                    ): RetryOutcome = RetryOutcome.NOT_HERE

                    override suspend fun skip(subscription: String, ref: AggregateRef, parkingId: String): Boolean = false
                }
                return ParkedOps.Scope(
                    group = group,
                    ids = { setOf(ID) },
                    ledger = sharedLedger,
                    options = ParkedRetryOptions(spec),
                    runner = { runner },
                    covers = { _, type -> coversCart && type == cart("z1").type },
                )
            }
            val nonCoveringFirst = ParkedOps {
                listOf(customScope(coversCart = false, owns = true), customScope(coversCart = true, owns = false))
            }
            val viewA = nonCoveringFirst.list(ID).entries.single()
            nonCoveringFirst.owns(viewA).assert().isFalse()
            nonCoveringFirst.owns(viewA).assert().isEqualTo(nonCoveringFirst.owns(viewA.id, viewA.entry.ref))

            val coveringOwns = ParkedOps {
                listOf(customScope(coversCart = false, owns = false), customScope(coversCart = true, owns = true))
            }
            val viewB = coveringOwns.list(ID).entries.single()
            coveringOwns.owns(viewB).assert().isTrue()
            coveringOwns.owns(viewB).assert().isEqualTo(coveringOwns.owns(viewB.id, viewB.entry.ref))

            // Null runner and unmatched group/subscription return false without point reads.
            val nullRunnerOps = ParkedOps {
                listOf(
                    ParkedOps.Scope(
                        group = group,
                        ids = { setOf(ID) },
                        ledger = sharedLedger,
                        options = ParkedRetryOptions(spec),
                        runner = { null },
                        covers = { _, _ -> false },
                    ),
                )
            }
            nullRunnerOps.owns(viewB).assert().isFalse()
            nullRunnerOps.owns(viewB).assert().isEqualTo(nullRunnerOps.owns(viewB.id, viewB.entry.ref))
            val otherGroupView = ParkedView(entry, spec, testGroup("other"))
            coveringOwns.owns(otherGroupView).assert().isFalse()
        } finally {
            runtime.stop()
        }
    }

    @Test
    fun `invalid reconcile or confirm durations are refused`() {
        assertThrownBy<IllegalArgumentException> {
            LedgerPublisher(SERVICE, LedgerPublishing(), ops, {}, clock, reconcile = Duration.ZERO)
        }
        assertThrownBy<IllegalArgumentException> {
            LedgerPublisher(SERVICE, LedgerPublishing(), ops, {}, clock, confirm = (-1).seconds)
        }
    }

    @Test
    fun `a restarted publisher emits the same deterministic requestId for standing entries at the same revision while schedule and hold stay quiet between scans`():
        Unit = runBlocking {
        try {
            val firstSent = CopyOnWriteArrayList<CommandWire>()
            val firstPublisher = LedgerPublisher(SERVICE, LedgerPublishing(), ops, { firstSent += it }, clock)
            parkAll("x1")
            // Publish initial state (retries = 0), then advance retries to 1 (simulating normal retry lifecycle).
            firstPublisher.scan()
            val entry = checkNotNull(backingLedger.parked(ID, cart("x1")))
            val entries = ParkedAggregates(backingLedger)
            val claimUntil = clock.millis() + 60_000L
            entries.claimRetry(entry.token.atRevision(entry.revision), claimUntil).changed.assert().isTrue()
            val counted = checkNotNull(entries.countRetry(entry.token, claimUntil, clock.millis()).afterOrNull)
            firstPublisher.scan()
            firstSent.size.assert().isEqualTo(2)
            val preRestartRequestId = firstSent.last().requestId

            // A restart at the same ledger revision emits the exact same deterministic requestId.
            val sameRevRestart = CopyOnWriteArrayList<CommandWire>()
            LedgerPublisher(SERVICE, LedgerPublishing(), ops, { sameRevRestart += it }, clock).scan()
            sameRevRestart.single().requestId.assert().isEqualTo(preRestartRequestId)
            sameRevRestart.single().id.assert().isNotEqualTo(firstSent.last().id)

            // Subsequent schedule() and hold() bump revision without changing visible fields: running scans stay quiet.
            val scheduled = entries.schedule(counted.token.atRevision(counted.revision), ParkedAggregate.NEVER)
            scheduled.changed.assert().isTrue()
            backingLedger.hold(ID, cart("x1"), 99L).assert().isTrue()
            clock.advance(30.seconds)
            firstPublisher.scan()
            firstSent.size.assert().isEqualTo(2)

            // After a restart at the bumped revision, consecutive restarts agree on the new deterministic requestId.
            clock.advance(1.hours)
            val restarted1 = CopyOnWriteArrayList<CommandWire>()
            val restarted2 = CopyOnWriteArrayList<CommandWire>()
            LedgerPublisher(SERVICE, LedgerPublishing(), ops, { restarted1 += it }, clock).scan()
            LedgerPublisher(SERVICE, LedgerPublishing(), ops, { restarted2 += it }, clock).scan()
            restarted1.single().requestId.assert().isEqualTo(restarted2.single().requestId)
            ClusterCodec.mapper.treeToValue(restarted1.single().record, LedgerEntry::class.java)
                .revision.assert().isGreaterThan(counted.revision)
        } finally {
            runtime.stop()
        }
    }

    @Test
    fun `content revisit A to B to A produces distinct requestIds via monotonic revision even with a frozen clock`():
        Unit = runBlocking {
        try {
            val publisher = LedgerPublisher(SERVICE, LedgerPublishing(), ops, { sent += it }, clock)
            parkAll("x1")
            // Frozen clock (never advanced between transitions): A -> B -> A -> B -> A advances revision 0..4.
            publisher.scan() // A (rev 0)
            ops.markRecoverable(ID, cart("x1"), Recoverable.UNRECOVERABLE)
            publisher.scan() // B (rev 1)
            ops.markRecoverable(ID, cart("x1"), Recoverable.UNKNOWN)
            publisher.scan() // A (rev 2)
            ops.markRecoverable(ID, cart("x1"), Recoverable.UNRECOVERABLE)
            publisher.scan() // B (rev 3)
            ops.markRecoverable(ID, cart("x1"), Recoverable.UNKNOWN)
            publisher.scan() // A (rev 4)

            sent.size.assert().isEqualTo(5)
            sent.map { it.requestId }.toSet().size.assert().isEqualTo(5)
            sent.map { ClusterCodec.mapper.treeToValue(it.record, LedgerEntry::class.java).revision }
                .assert().containsExactly(0L, 1L, 2L, 3L, 4L)

            // Restarting while standing at A (rev 4) emits the deterministic requestId of rev 4 (already committed).
            clock.advance(2.hours)
            val afterRestart = CopyOnWriteArrayList<CommandWire>()
            LedgerPublisher(SERVICE, LedgerPublishing(), ops, { afterRestart += it }, clock).scan()
            afterRestart.single().requestId.assert().isEqualTo(sent.last().requestId)
        } finally {
            runtime.stop()
        }
    }

    @Test
    fun `an ops that takes the ledger again gets a standing entry under the request id it committed (#10711)`(): Unit =
        runBlocking {
            try {
                val publisher = LedgerPublisher(
                    SERVICE,
                    LedgerPublishing(automatic = true),
                    ops,
                    { sent += it },
                    clock,
                    available = { true },
                )
                parkAll("x1")
                publisher.refresh { true }
                publisher.refresh { false }
                clock.advance(1.hours)
                publisher.refresh { true }
                sent.size.assert().isEqualTo(2)
                sent[1].requestId.assert().isEqualTo(sent[0].requestId)
                sent[1].id.assert().isNotEqualTo(sent[0].id)
                requestIdAfterRestart(checkNotNull(backingLedger.parked(ID, cart("x1"))))
                    .assert().isEqualTo(sent[0].requestId)
            } finally {
                runtime.stop()
            }
        }

    /** An entry of the ledger, published directly: no runtime runs it. */
    private val parking = ParkedAggregate.of(ID, cart("x1"), 0, 1, "boom", 1_700_000_000_000L)

    private fun publisher() = LedgerPublisher(SERVICE, LedgerPublishing(), ops, { sent += it }, clock)

    private suspend fun LedgerPublisher.publish(entry: ParkedAggregate, answering: String? = null) =
        parked(ParkedView(entry, spec, testGroup("group")), answering)

    /** The request id under which a node that just started publishes [entry]. */
    private suspend fun requestIdAfterRestart(entry: ParkedAggregate): String {
        val restarted = CopyOnWriteArrayList<CommandWire>()
        LedgerPublisher(SERVICE, LedgerPublishing(), ops, { restarted += it }, clock).publish(entry)
        return restarted.single().requestId
    }

    @Test
    fun `monotonic revisions keep every transition deterministic across restarts and clock rollbacks`():
        Unit = runBlocking {
        val publisher = publisher()
        val rev0 = parking.copyWith(revision = 0L)
        val rev1 = parking.copyWith(recoverable = Recoverable.UNRECOVERABLE, revision = 1L)
        val rev2 = parking.copyWith(recoverable = Recoverable.UNKNOWN, revision = 2L)
        val rev3 = parking.copyWith(recoverable = Recoverable.UNRECOVERABLE, revision = 3L)
        val rev4 = parking.copyWith(recoverable = Recoverable.UNKNOWN, revision = 4L)
        listOf(rev0, rev1, rev2).forEach { publisher.publish(it) }
        clock.advance((-1).hours)
        listOf(rev3, rev4).forEach { publisher.publish(it) }
        sent.map { it.requestId }.distinct().size.assert().isEqualTo(5)
        sent.clear()

        val next = parking.copyWith(parkingId = "parking-2", failedAt = parking.failedAt + 1, revision = 0L)
        val nextRetried = next.copyWith(retries = 1, lastRetryAt = next.failedAt + 1_000L, revision = 1L)
        val nextMarked = nextRetried.copyWith(recoverable = Recoverable.UNRECOVERABLE, revision = 2L)
        val nextUnmarked = nextRetried.copyWith(recoverable = Recoverable.UNKNOWN, revision = 3L)
        listOf(next, nextRetried, nextMarked, nextUnmarked).forEach { publisher.publish(it) }
        sent[0].requestId.assert().isEqualTo(requestIdAfterRestart(next))
        sent[1].requestId.assert().isEqualTo(requestIdAfterRestart(nextRetried))
        sent[2].requestId.assert().isEqualTo(requestIdAfterRestart(nextMarked))
        sent[3].requestId.assert().isEqualTo(requestIdAfterRestart(nextUnmarked))
        sent.map { it.requestId }.distinct().size.assert().isEqualTo(4)
    }

    @Test
    fun `long revision sequences including content revisits give every revision a distinct request id without bounded history`():
        Unit = runBlocking {
        val publisher = publisher()
        val revisions = (0L..80L).map { rev ->
            parking.copyWith(
                recoverable = if (rev % 2L == 0L) Recoverable.UNKNOWN else Recoverable.UNRECOVERABLE,
                revision = rev,
            )
        }
        revisions.forEach { publisher.publish(it) }
        val requestIds = sent.map { it.requestId }
        requestIds.distinct().size.assert().isEqualTo(revisions.size)
        requestIds.last().assert().isEqualTo(requestIdAfterRestart(revisions.last()))
    }

    @Test
    fun `an operator's answer never goes under a request id ops committed before the node started (#10711)`(): Unit =
        runBlocking {
            // Before the restart: parked, then marked by an operator.
            val marked = parking.copyWith(recoverable = Recoverable.UNRECOVERABLE)
            publisher().let {
                it.publish(parking)
                it.publish(marked, answering = "cmd-1")
            }
            val committed = sent.map { it.requestId }.toSet()
            sent.clear()

            // After it the operator takes the mark off, which gives the entry the content it first parked with.
            val restarted = publisher()
            restarted.publish(marked)
            clock.advance(1.minutes)
            restarted.publish(parking, answering = "cmd-2")
            (sent[1].requestId in committed).assert().isFalse()
            // Nor does the confirmation, which is a request of its own.
            clock.advance(5.minutes)
            restarted.publish(parking)
            sent.size.assert().isEqualTo(3)
            (sent[2].requestId in committed).assert().isFalse()
            sent[2].requestId.assert().isNotEqualTo(sent[1].requestId)

            // Nor does the answer of a node that knows nothing of the entry, since another one published it.
            publisher().publish(parking, answering = "cmd-3")
            (sent[3].requestId in committed).assert().isFalse()
        }

    private class CountingFailureLedger(
        private val delegate: FailureLedger,
        private val pointReads: AtomicInteger,
        private val listCalls: AtomicInteger,
    ) : FailureLedger by delegate {
        override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
            row(subscription, ref)?.takeIf { it.parked }

        override suspend fun row(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? {
            pointReads.incrementAndGet()
            return delegate.row(subscription, ref)
        }

        override suspend fun list(
            subscription: SubscriptionId,
            after: AggregateRef?,
            limit: Int,
            tenantId: String?,
        ): List<ParkedAggregate> {
            listCalls.incrementAndGet()
            return delegate.list(subscription, after, limit, tenantId)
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
