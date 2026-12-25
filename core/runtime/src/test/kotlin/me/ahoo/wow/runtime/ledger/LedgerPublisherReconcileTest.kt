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

            // Drift reconciles of unchanged x2 keep the same deterministic requestId with fresh command ids.
            val x2Sends = sent.filter { it.record["aggregate"]["id"].asString() == "x2" }
            x2Sends.size.assert().isEqualTo(4) // initial + 5m confirm + day-1 drift + day-2 drift
            x2Sends.map { it.requestId }.distinct().size.assert().isEqualTo(1)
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
                // (Parked.kt ignores differing entries with recordedAt < state.recordedAt).
                val heldRecordedAt = clock.millis() + 2_000L
                val accepted = mutableListOf<LedgerEntry>()
                val publisher = LedgerPublisher(SERVICE, LedgerPublishing(), ops, { wire ->
                    val entry = ClusterCodec.mapper.treeToValue(wire.record, LedgerEntry::class.java)
                    sent += wire
                    if (entry.recordedAt >= heldRecordedAt) {
                        accepted += entry
                    }
                }, clock)
                parkAll("x1")

                // Initial send has recordedAt < heldRecordedAt, so ops ignores it.
                publisher.scan()
                sent.size.assert().isEqualTo(1)
                accepted.assert().isEmpty()

                // Scans before 5 minutes skip the unchanged entry.
                clock.advance(4.minutes)
                publisher.scan()
                sent.size.assert().isEqualTo(1)

                // At 5 minutes, the one-shot confirmation re-sends with the same requestId and fresher recordedAt,
                // healing ops in 5 minutes rather than waiting up to 24 hours.
                clock.advance(1.minutes)
                publisher.scan()
                sent.size.assert().isEqualTo(2)
                sent[1].requestId.assert().isEqualTo(sent[0].requestId)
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

            // Drift reconcile becomes due after 24h, fails once, then succeeds on the very next 30s scan.
            clock.advance(24.hours)
            fail.set(true)
            publisher.scan()
            sent.size.assert().isEqualTo(1)
            fail.set(false)
            clock.advance(30.seconds)
            publisher.scan()
            sent.size.assert().isEqualTo(2)
            sent[1].requestId.assert().isEqualTo(sent[0].requestId)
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

            // Broker recovers: scan delivers the pending answer and releases ownership tracking.
            fail.set(false)
            publisher.scan()
            sent.size.assert().isEqualTo(1)

            // Subsequent scan does not re-send or track the unowned entry.
            clock.advance(24.hours)
            publisher.scan()
            sent.size.assert().isEqualTo(1)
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
            ops.skip(ID, cart("x2"), backingLedger.parked(ID, cart("x2"))!!.failedAt)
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

            // Explicit operator answer (`answering != null`) sends, stays tracked across scans, and publishes
            // RecordResolved once the ops entry leaves the ledger.
            publisher.parked(ParkedView(opsEntry, spec, opsGroup), answering = "cmd-1")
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
            ids.forEach { appender.append(it) }
            runtime.start(setOf(0))
            eventually { backingLedger.list(ID).size >= 2 }
            val ownedViews = ops.list(ID).entries
            // Park one entry on partition 0 and one on partition 1 directly so both partitions exist in the ledger.
            val p0Ref = ids.map(::cart).first { Partitioner.partitionOf(it, log.partitions) == 0 }
            val p1Ref = ids.map(::cart).first { Partitioner.partitionOf(it, log.partitions) == 1 }
            ParkedAggregates(backingLedger).park(ParkedAggregate(ID, p1Ref, 1, 1, "partition 1", 1_700_000_000_000L))
            val allViews = ops.list(ID).entries
            allViews.forEach { view ->
                ops.owns(view).assert().isEqualTo(ops.owns(view.id, view.entry.ref))
            }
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
            val entry = ParkedAggregate(ID, cart("z1"), 0, 1, "boom", 1_700_000_000_000L)
            ParkedAggregates(sharedLedger).park(entry)
            fun customScope(coversCart: Boolean, owns: Boolean): ParkedOps.Scope {
                val runner = object : ParkedOps.Runner {
                    override suspend fun runs(subscription: String, ref: AggregateRef): Boolean = owns

                    override suspend fun retry(
                        subscription: String,
                        ref: AggregateRef,
                        failedAt: Long?,
                    ): RetryOutcome = RetryOutcome.NOT_HERE

                    override suspend fun skip(subscription: String, ref: AggregateRef, failedAt: Long): Boolean = false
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

    private class CountingFailureLedger(
        private val delegate: FailureLedger,
        private val pointReads: AtomicInteger,
        private val listCalls: AtomicInteger,
    ) : FailureLedger by delegate {
        override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? {
            pointReads.incrementAndGet()
            return delegate.parked(subscription, ref)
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
