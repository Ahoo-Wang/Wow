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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.ledger.LedgerAggregate
import me.ahoo.wow.api.ledger.LedgerEntry
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.LedgerResolution
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.command.CommandMessages
import me.ahoo.wow.runtime.command.ITEM
import me.ahoo.wow.runtime.command.STOCK
import me.ahoo.wow.runtime.command.STOCK_SERVICE
import me.ahoo.wow.runtime.command.StockItems
import me.ahoo.wow.runtime.command.TENANT
import me.ahoo.wow.runtime.command.stockManifest
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.health.failingLoopNames
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.SubscriptionFactory
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.Appender
import me.ahoo.wow.runtime.subscription.ParkedNotice
import me.ahoo.wow.runtime.subscription.ParkedNotifier
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.cart
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.transport.EnvelopeCodec
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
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
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Publishing the failure ledger to the ops context (decision D141): what a scan, a notice and an action send. */
class LedgerPublisherTest {
    private val log = InMemoryEventLog(partitions = 2)
    private val appender = Appender(log)
    private val ledger = InMemoryFailureLedger()
    data class Card(val holder: String, val digits: Int)

    private val subscription = Subscription(NAME, SubscriptionFilter("shop")) { entry ->
        if (entry.ref.id == "card") {
            // #6588: an event whose value does not read into the handler's class, as the probe's.
            WowJson.mapper.treeToValue(
                WowJson.mapper.readTree("""{"holder":"$CARD_HOLDER","digits":"$CARD_NUMBER"}"""),
                Card::class.java,
            )
        }
        error("${entry.ref.id} is broken")
    }
    private val spec = ParkedRetrySpec(maxRetries = 2, initialBackoff = 1.hours, claimTtl = 1.seconds)
    private val runtime = SubscriptionRuntime(
        testGroup("group"),
        log,
        InMemoryCheckpointStore(),
        ledger,
        listOf(subscription),
        testOptions(maxAttempts = 1).copyWith(parked = ParkedRetryOptions(spec, scanInterval = 1.hours)),
    )
    private val ops = ParkedOps { listOf(ParkedOps.Scope.of(runtime)) }
    private val sent = CopyOnWriteArrayList<CommandWire>()
    private val clock = TickingClock()
    private val publisher = LedgerPublisher(SERVICE, LedgerPublishing(), ops, { sent += it }, clock)

    private suspend fun parkAll(vararg ids: String) {
        ids.forEach { appender.append(it) }
        runtime.start(setOf(0, 1))
        eventually { ledger.list(SubscriptionId("shop", NAME)).size == ids.size }
    }

    @Test
    fun `an entry parked for a value it could not read should be published without the value`(): Unit = runBlocking {
        // The entry's times from a clock the test sets, not the wall clock (#6639): the record says the same each run.
        val parkedAt = Clock.fixed(Instant.ofEpochMilli(PARKED_AT), ZoneOffset.UTC)
        val fixed = SubscriptionRuntime(
            testGroup("group"),
            log,
            InMemoryCheckpointStore(),
            ledger,
            listOf(subscription),
            testOptions(maxAttempts = 1).copyWith(parked = ParkedRetryOptions(spec, scanInterval = 1.hours)),
            parkedAt,
        )
        val scope = ParkedOps { listOf(ParkedOps.Scope.of(fixed)) }
        appender.append("card")
        fixed.start(setOf(0, 1))
        try {
            eventually { ledger.list(SubscriptionId("shop", NAME)).size == 1 }
            LedgerPublisher(SERVICE, LedgerPublishing(), scope, { sent += it }, clock).scan()
        } finally {
            fixed.stop()
        }
        val record = ClusterCodec.mapper.treeToValue(sent.single().record, LedgerEntry::class.java)
        record.reason.assert()
            .isEqualTo("tools.jackson.databind.exc.MismatchedInputException: cannot read 'digits' as int")
        record.failedAt.assert().isEqualTo(PARKED_AT)
        // The values that failed, as they were sent: text no timestamp, number or id of the record can make.
        sent.single().record.toString().assert().doesNotContain(CARD_NUMBER, CARD_HOLDER)
    }

    @Test
    fun `a scan publishes each entry of the partitions this node runs as a command of its ops aggregate`(): Unit =
        runBlocking {
            parkAll("x1")
            publisher.scan()
            val wire = sent.single()
            val target = Ledger.parkedId(SERVICE, "shop", NAME, cart("x1"))
            wire.type.assert().isEqualTo("ops.parked.RecordParked")
            wire.ref.assert().isEqualTo(
                me.ahoo.wow.api.aggregate.AggregateType("ops", "parked").ref(Caller.PLATFORM_TENANT, target)
            )
            wire.operator.assert().isEqualTo(LedgerPublisher.OPERATOR)
            // The framework's own request id, which no caller's may start with (#7064).
            wire.requestId.assert().startsWith("wow:ledger:")
            val record = ClusterCodec.mapper.treeToValue(wire.record, LedgerEntry::class.java)
            record.service.assert().isEqualTo(SERVICE)
            record.context.assert().isEqualTo("shop")
            record.subscription.assert().isEqualTo(NAME)
            record.aggregate.assert().isEqualTo(LedgerAggregate.of(cart("x1")))
            record.fromVersion.assert().isEqualTo(1)
            // #6588: the failure's class, never its message.
            record.reason.assert().isEqualTo("java.lang.IllegalStateException")
            record.status.assert().isEqualTo("scheduled")
            record.recoverable.assert().isEqualTo("unknown")
            record.request.assert().isNull()
            record.retrySpec.maxRetries.assert().isEqualTo(2)
            record.retrySpec.initialBackoff.assert().isEqualTo("PT1H")
            record.retrySpec.applied.assert().isFalse()
            record.nextRetryAt.assert().isEqualTo(record.failedAt + 1.hours.inWholeMilliseconds)
            record.skipOnly.assert().isFalse()

            // An entry its source no longer holds is published so, by the field: never retried, only skipped.
            val parked = checkNotNull(ledger.parked(SubscriptionId("shop", NAME), cart("x1")))
            ParkedAggregates(ledger).repark(parked.token, parked.copyWith(reason = "gone", skipOnly = true)).changed
                .assert().isTrue()
            publisher.scan()
            ClusterCodec.mapper.treeToValue(sent.last().record, LedgerEntry::class.java).let {
                it.skipOnly.assert().isTrue()
                it.reason.assert().isEqualTo("gone")
                it.status.assert().isEqualTo("unrecoverable")
                it.nextRetryAt.assert().isNull()
            }
            runtime.stop()
        }

    @Test
    fun `an operator's request is published, and published gone once a retry that failed again parks it anew`(): Unit =
        runBlocking {
            parkAll("x1")
            val parked = checkNotNull(ledger.parked(ID, cart("x1")))
            ParkedAggregates(ledger).request(parked.token, LedgerRequest.SKIP)
            publisher.scan()
            ClusterCodec.mapper.treeToValue(sent.last().record, LedgerEntry::class.java).request
                .assert().isEqualTo("skip")

            // The skip was asked of that parking: the one a failed retry makes is another, which nobody looked at.
            ParkedAggregates(ledger)
                .repark(
                    parked.token,
                    parked.copyWith(parkingId = "park-new", reason = "failed again", failedAt = parked.failedAt + 1)
                )
                .changed.assert().isTrue()
            publisher.scan()
            ClusterCodec.mapper.treeToValue(sent.last().record, LedgerEntry::class.java).let {
                it.request.assert().isNull()
                it.failedAt.assert().isEqualTo(parked.failedAt + 1)
            }
            runtime.stop()
        }

    @Test
    fun `an unknown request from a later version is published as its stored wire name rather than null`(): Unit =
        runBlocking {
            parkAll("x1")
            val parked = checkNotNull(ledger.parked(ID, cart("x1")))
            ParkedAggregates(ledger).resolve(parked.token).removedOrNull.assert().isNotNull()
            ParkedAggregates(ledger).park(parked.copyWith(request = null, unknownRequest = "later-request")).changed
                .assert().isTrue()
            publisher.scan()
            ClusterCodec.mapper.treeToValue(sent.last().record, LedgerEntry::class.java).request
                .assert().isEqualTo("later-request")
            runtime.stop()
        }

    @Test
    fun `an entry sent again is the same request, and one back to an earlier content a new one`(): Unit = runBlocking {
        parkAll("x1")
        publisher.scan()
        // Immediate follow-up scan skips unchanged delivered entry.
        publisher.scan()
        sent.size.assert().isEqualTo(1)
        // One-shot confirmation re-sends under the same requestId with a new command id.
        clock.advance(LedgerPublisher.CONFIRM_DELAY)
        publisher.scan()
        val (first, again) = sent
        again.requestId.assert().isEqualTo(first.requestId)
        again.id.assert().isNotEqualTo(first.id)
        ops.markRecoverable(ID, cart("x1"), Recoverable.UNRECOVERABLE)
        publisher.scan()
        ClusterCodec.mapper.treeToValue(sent.last().record, LedgerEntry::class.java).status
            .assert().isEqualTo("unrecoverable")
        ops.markRecoverable(ID, cart("x1"), Recoverable.UNKNOWN)
        publisher.scan()
        sent.map { it.requestId }.toSet().size.assert().isEqualTo(3)
        runtime.stop()
    }

    @Test
    fun `an entry that left the ledger is published resolved, one another node runs now is not`(): Unit = runBlocking {
        parkAll("x1", "x2")
        publisher.scan()
        sent.clear()
        ops.skip(
            ID,
            cart("x1"),
            ledger.parked(SubscriptionId("shop", NAME), cart("x1"))!!.failedAt
        ).assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
        publisher.scan()
        val resolved = sent.single { it.type == "ops.parked.RecordResolved" }
        val record = ClusterCodec.mapper.treeToValue(resolved.record, LedgerResolution::class.java)
        record.outcome.assert().isEqualTo(LedgerResolution.RESOLVED)
        record.aggregate.id.assert().isEqualTo("x1")
        record.context.assert().isEqualTo("shop")
        record.failedAt.assert().isNotNull()
        // The node hands the partitions off: x2 is still parked, and its new owner publishes it.
        runtime.stop()
        sent.clear()
        publisher.scan()
        sent.assert().isEmpty()
        publisher.scan()
        sent.assert().isEmpty()
    }

    @Test
    fun `an entry two actions act on at once is theirs to publish until both are done`(): Unit = runBlocking {
        parkAll("x1")
        publisher.scan()
        sent.clear()
        ops.skip(
            ID,
            cart("x1"),
            ledger.parked(SubscriptionId("shop", NAME), cart("x1"))!!.failedAt
        ).assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
        publisher.acting(ID, cart("x1")) {
            publisher.acting(ID, cart("x1")) { publisher.scan() }
            publisher.scan()
        }.assert().isEqualTo(Unit)
        sent.assert().isEmpty()
        publisher.scan()
        sent.single().record["outcome"].asString().assert().isEqualTo(LedgerResolution.RESOLVED)
        runtime.stop()
    }

    @Test
    fun `a notice and an action publish at once`(): Unit = runBlocking {
        parkAll("x1")
        val entry = ledger.parked(SubscriptionId("shop", NAME), cart("x1"))!!
        publisher.notifier.notify(ParkedNotice(ParkedNotice.Kind.EXHAUSTED, testGroup("group"), entry, spec, 0))
        ClusterCodec.mapper.treeToValue(
            sent.single().record,
            LedgerEntry::class.java
        ).context.assert().isEqualTo("shop")
        publisher.resolved(ID, cart("x1"), LedgerResolution.RETRIED)
        val known = ClusterCodec.mapper.treeToValue(sent.last().record, LedgerResolution::class.java)
        known.failedAt.assert().isEqualTo(entry.failedAt)
        known.context.assert().isEqualTo("shop")
        known.outcome.assert().isEqualTo(LedgerResolution.RETRIED)
        // An entry it never published: its subscription's context.
        publisher.resolved(ID, cart("y1"), LedgerResolution.NOT_PARKED)
        val unknown = ClusterCodec.mapper.treeToValue(sent.last().record, LedgerResolution::class.java)
        unknown.failedAt.assert().isNull()
        unknown.context.assert().isEqualTo("shop")
        publisher.resolved(SubscriptionId("sales", NAME), cart("y2"), LedgerResolution.SKIPPED, failedAt = 3)
        val sales = ClusterCodec.mapper.treeToValue(sent.last().record, LedgerResolution::class.java)
        sales.failedAt.assert().isEqualTo(3L)
        sales.context.assert().isEqualTo("sales")
        runtime.stop()
    }

    @Test
    fun `a record the broker refuses is logged, and the others are still sent`(): Unit = runBlocking {
        parkAll("x1", "x2")
        val attempts = AtomicLong()
        val failing = LedgerPublisher(SERVICE, LedgerPublishing(), ops, { wire ->
            attempts.incrementAndGet()
            if (wire.record["aggregate"]["id"].asString() == "x1") error("The broker is down.")
            sent += wire
        }, clock)
        failing.scan()
        attempts.get().assert().isEqualTo(2L)
        sent.single().record["aggregate"]["id"].asString().assert().isEqualTo("x2")
        runtime.stop()
    }

    @Test
    fun `scans that leave records undelivered should be named in the node's loops, until one delivers them`(): Unit =
        runBlocking {
            parkAll("x1", "x2")
            val fatals = NodeFatals("node-1")
            val down = AtomicBoolean(true)
            val failing = LedgerPublisher(
                SERVICE,
                LedgerPublishing(interval = 10.milliseconds),
                ops,
                { wire ->
                    if (down.get()) throw StorageUnavailableException("The broker is down.")
                    sent += wire
                },
                clock,
                context = Dispatchers.Default + fatals.contextOf(Component.LEDGER, "ops"),
            )
            failing.start()
            try {
                eventually { fatals.failingLoopNames() == listOf("ledger/ops/ledger scan of $SERVICE") }
                // By the class of what a record failed with, not of the round that left it.
                fatals.failingLoops.single().failing!!.error.assert()
                    .isEqualTo(StorageUnavailableException::class.java.name)

                down.set(false)
                eventually { fatals.failingLoops.isEmpty() }
                sent.map { it.record["aggregate"]["id"].asString() }.assert().contains("x1", "x2")
            } finally {
                failing.stop()
                runtime.stop()
            }
        }

    /** A publisher whose first send of a resolution fails, as a broker down for a moment; the others are [sent]. */
    private fun failingOnce(): Pair<LedgerPublisher, AtomicLong> {
        val attempts = AtomicLong()
        return LedgerPublisher(SERVICE, LedgerPublishing(), ops, { wire ->
            if (wire.type == "ops.parked.RecordResolved" && attempts.incrementAndGet() == 1L) {
                error("The broker is down.")
            }
            sent += wire
        }, clock) to attempts
    }

    private fun resolutions(): List<CommandWire> = sent.filter { it.type == "ops.parked.RecordResolved" }

    @Test
    fun `a resolution a scan failed to send is sent again by the next scans until it is delivered`(): Unit =
        runBlocking {
            // #5459: the entry left the ledger and the publisher's memory; only the unsent resolution remains.
            val (publisher, attempts) = failingOnce()
            parkAll("x1")
            publisher.scan()
            ops.skip(ID, cart("x1"), ledger.parked(SubscriptionId("shop", NAME), cart("x1"))!!.failedAt)
            publisher.scan()
            resolutions().assert().isEmpty()
            publisher.scan()
            repeat(2) { publisher.scan() }
            attempts.get().assert().isEqualTo(2L)
            val record = ClusterCodec.mapper.treeToValue(resolutions().single().record, LedgerResolution::class.java)
            record.outcome.assert().isEqualTo(LedgerResolution.RESOLVED)
            record.aggregate.id.assert().isEqualTo("x1")
            runtime.stop()
        }

    @Test
    fun `an action's resolution that failed to send is sent again as it was, with its outcome and request id`(): Unit =
        runBlocking {
            val (publisher, attempts) = failingOnce()
            parkAll("x1")
            publisher.scan()
            val parked = checkNotNull(ledger.parked(SubscriptionId("shop", NAME), cart("x1")))
            val failedAt = parked.failedAt
            val parkingId = parked.parkingId
            ops.skip(ID, cart("x1"), failedAt)
            publisher.resolved(ID, cart("x1"), LedgerResolution.SKIPPED, failedAt, parkingId)
            resolutions().assert().isEmpty()
            repeat(3) { publisher.scan() }
            attempts.get().assert().isEqualTo(2L)
            val record = ClusterCodec.mapper.treeToValue(resolutions().single().record, LedgerResolution::class.java)
            record.outcome.assert().isEqualTo(LedgerResolution.SKIPPED)
            record.failedAt.assert().isEqualTo(failedAt)
            record.parkingId.assert().isEqualTo(parkingId)
            // The same request as the one that failed: the ops aggregate takes it once, whichever arrives.
            resolutions().single().requestId.assert().isEqualTo(
                LedgerPublisher(SERVICE, LedgerPublishing(), ops, { sent += it }, clock).let {
                    it.resolved(ID, cart("x1"), LedgerResolution.SKIPPED, failedAt, parkingId)
                    sent.last().requestId
                },
            )
            runtime.stop()
        }

    @Test
    fun `an unsent resolution of a parking is dropped once the aggregate is parked again`(): Unit = runBlocking {
        val (publisher, attempts) = failingOnce()
        parkAll("x1")
        publisher.scan()
        ops.skip(ID, cart("x1"), ledger.parked(SubscriptionId("shop", NAME), cart("x1"))!!.failedAt)
        publisher.resolved(ID, cart("x1"), LedgerResolution.SKIPPED)
        // x1's next version fails too: the new parking is published, and supersedes the resolution of the last one.
        appender.append("x1")
        eventually { ledger.parked(SubscriptionId("shop", NAME), cart("x1")) != null }
        sent.clear()
        repeat(2) { publisher.scan() }
        attempts.get().assert().isEqualTo(1L)
        sent.map { it.type }.toSet().assert().containsExactly("ops.parked.RecordParked")
        runtime.stop()
    }

    @Test
    fun `the reconciliation loop scans until it is stopped, a failed scan logged`(): Unit = runBlocking {
        parkAll("x1")
        val loopScans = AtomicLong()
        val countingOps = ParkedOps {
            loopScans.incrementAndGet()
            listOf(ParkedOps.Scope.of(runtime))
        }
        val looping = LedgerPublisher(
            SERVICE,
            LedgerPublishing(interval = 10.milliseconds),
            countingOps,
            { sent += it },
            clock,
        )
        looping.start()
        assertThrownBy<IllegalStateException> { looping.start() }
        eventually { sent.size == 1 }
        val scansAfterFirst = loopScans.get()
        // Wait for at least one subsequent scan to pass without duplicating x1, then verify a newly parked entry is picked up.
        eventually { loopScans.get() >= scansAfterFirst + 2 }
        sent.size.assert().isEqualTo(1)
        appender.append("x2")
        eventually { sent.size == 2 }
        looping.stop()
        looping.stop()
        val scans = AtomicLong()
        val broken = LedgerPublisher(
            SERVICE,
            LedgerPublishing(interval = 10.milliseconds),
            ParkedOps {
                scans.incrementAndGet()
                error("The ledger is unreachable.")
            },
            { sent += it },
            clock
        )
        broken.start()
        eventually { scans.get() >= 2 }
        broken.stop()
        runtime.stop()
    }

    @Test
    fun `an automatic publishing sends nothing until the ops context takes the ledger, then catches up`(): Unit =
        runBlocking {
            // Decision D312: the ops command topic stands for ops being deployed; until it exists, the ledger waits.
            parkAll("x1", "x2")
            val deployed = AtomicBoolean(false)
            val gated = LedgerPublisher(
                SERVICE,
                LedgerPublishing(automatic = true),
                ops,
                { sent += it },
                clock,
                available = { deployed.get() },
            )
            gated.open.assert().isFalse()
            gated.scan()
            gated.parked(ops.list(ID).entries.first())
            gated.resolved(ID, cart("x1"), LedgerResolution.RESOLVED)
            sent.assert().isEmpty()
            gated.refresh { deployed.get() }
            sent.assert().isEmpty()
            // Once ops is deployed, the next check opens the gate and publishes every entry at once.
            deployed.set(true)
            gated.refresh { deployed.get() }
            gated.open.assert().isTrue()
            sent.map { it.record["aggregate"]["id"].asString() }.assert().containsExactlyInAnyOrder("x1", "x2")
            // A scan that fails on opening fails the round; the gate stays open, and the loop scans again.
            val unreadable = LedgerPublisher(
                SERVICE,
                LedgerPublishing(automatic = true),
                ParkedOps { error("The ledger is unreachable.") },
                { sent += it },
                clock,
                available = { true },
            )
            assertThrows<IllegalStateException> { unreadable.refresh { true } }
            unreadable.open.assert().isTrue()
            // A failed check fails the round too, and keeps the gate as it is; one that finds the topic gone closes it.
            assertThrows<IllegalStateException> { gated.refresh { error("The broker is unreachable.") } }
            gated.open.assert().isTrue()
            gated.refresh { false }
            gated.open.assert().isFalse()
            runtime.stop()
        }

    @Test
    fun `a cancelled check or catch-up is not taken for a failure`(): Unit = runBlocking {
        val cancelled = LedgerPublisher(
            SERVICE,
            LedgerPublishing(automatic = true),
            ParkedOps { throw CancellationException("The node stops.") },
            { sent += it },
            clock,
            available = { true },
        )
        assertThrows<CancellationException> { cancelled.refresh { throw CancellationException("The node stops.") } }
        cancelled.open.assert().isFalse()
        assertThrows<CancellationException> { cancelled.refresh { true } }
        sent.assert().isEmpty()
    }

    @Test
    fun `the gate is asked at start and every check interval until stopped`(): Unit = runBlocking {
        val asks = AtomicLong()
        val gated = LedgerPublisher(
            SERVICE,
            LedgerPublishing(interval = 1.hours, automatic = true),
            ops,
            { sent += it },
            clock,
            available = { asks.incrementAndGet() > 2 },
            availability = 10.milliseconds,
        )
        gated.start()
        eventually { gated.open }
        gated.stop()
        asks.get().assert().isGreaterThanOrEqualTo(3)
    }

    @Test
    fun `publishing names a context and scans at a positive interval`() {
        LedgerPublishing().context.assert().isEqualTo(Ledger.OPS_CONTEXT)
        LedgerPublishing().interval.assert().isEqualTo(LedgerPublishing.DEFAULT_INTERVAL)
        assertThrownBy<IllegalArgumentException> { LedgerPublishing(" ") }
        assertThrownBy<IllegalArgumentException> { LedgerPublishing(interval = Duration.ZERO) }
    }

    @Test
    fun `an automatic retry resolution is published immediately even when the node stops before the next scan (#10656)`():
        Unit = runBlocking {
        val topics = InMemoryTopics(2).also {
            it.create("wow.stock.commands", 2)
            it.create("wow.ops.commands", 2)
            it.create("wow.stock.receipts", 1)
        }
        val backends = InMemoryBackends(2)
        val attempts = AtomicInteger(0)
        val allowRetry = CompletableDeferred<Unit>()
        val webhookNotices = CopyOnWriteArrayList<ParkedNotice>()
        val node = autoRetryNode(topics, backends, webhookNotices) {
            if (attempts.incrementAndGet() == 1) error("transient")
            allowRetry.await()
        }
        node.start()
        try {
            val ref = ITEM.ref(TENANT, "i-1")
            node.gateway.execute(
                ServerCommandRequest(
                    STOCK,
                    "item",
                    "Reserve",
                    CommandBody.of("""{"quantity":1}"""),
                    Caller(TENANT),
                    aggregateId = "i-1"
                ),
            )
            val subId = SubscriptionId(STOCK, "Mirror.onReserve")
            val nodeLedger = backends.backends(STOCK).ledger
            eventually { nodeLedger.parked(subId, ref) != null }
            val parkedEntry = checkNotNull(nodeLedger.parked(subId, ref))
            eventually { opsCommands(topics).any { it.type == "ops.parked.RecordParked" } }
            val noticesBeforeRetry = webhookNotices.size
            allowRetry.complete(Unit)
            eventually { nodeLedger.parked(subId, ref) == null }
            node.stop()

            val resolved = opsCommands(topics)
                .filter { it.type == "ops.parked.RecordResolved" }
                .map { ClusterCodec.mapper.treeToValue(it.record, LedgerResolution::class.java) }
            resolved.assert().hasSize(1)
            resolved.single().outcome.assert().isEqualTo(LedgerResolution.RESOLVED)
            resolved.single().aggregate.id.assert().isEqualTo("i-1")
            resolved.single().failedAt.assert().isEqualTo(parkedEntry.failedAt)
            resolved.single().parkingId.assert().isEqualTo(parkedEntry.parkingId)
            webhookNotices.size.assert().isEqualTo(noticesBeforeRetry)
        } finally {
            allowRetry.complete(Unit)
            node.stop()
        }
    }

    private fun autoRetryNode(
        topics: InMemoryTopics,
        backends: InMemoryBackends,
        webhookNotices: CopyOnWriteArrayList<ParkedNotice>,
        handle: suspend () -> Unit,
    ): ServiceNode {
        val channel = LoopbackClusterChannel()
        val manifest = stockManifest()
        val retrySpec = ParkedRetrySpec(maxRetries = 3, initialBackoff = 10.milliseconds, claimTtl = 1.seconds)
        val options = fastNodeOptions().copyWith(
            ledger = LedgerPublishing(interval = 1.hours),
            subscription = testOptions(maxAttempts = 1)
                .copyWith(parked = ParkedRetryOptions(retrySpec, scanInterval = 20.milliseconds)),
        )
        return ServiceNode(
            STOCK_SERVICE,
            "stock-1",
            "stock-1.internal:9090",
            listOf(StockItems().model),
            manifest,
            backends,
            channel,
            options = options,
            subscriptions = SubscriptionFactory {
                listOf(Subscription("Mirror.onReserve", SubscriptionFilter(STOCK)) { handle() })
            },
            contracts = ContractDirectory(manifest),
            topics = SourceTopics(topics, "", topics, intake = false),
            parkedNotifier = ParkedNotifier { webhookNotices += it },
        ).also { channel.bind(it.address, it.forwardHandler) }
    }

    private fun opsCommands(topics: InMemoryTopics): List<CommandWire> =
        topics.messages("wow.ops.commands").map { CommandMessages.commandOf(EnvelopeCodec.decode(it.value)) }

    @Test
    fun `notifier bounds queued parked notices when the receiver stalls and the next scan publishes dropped entries (#10656)`():
        Unit = runBlocking {
        val total = 200
        val ids = (1..total).map { "stall-$it" }
        runtime.start(setOf(0, 1))
        val entries = ids.map { id ->
            val ref = cart(id)
            val partition = Partitioner.partitionOf(ref, log.partitions)
            val entry = ParkedAggregate.of(ID, ref, partition, 1, "broken", 1_000L)
            ParkedAggregates(ledger).park(entry).afterOrNull!!
        }
        val firstEntered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val stalling = LedgerPublisher(
            SERVICE,
            LedgerPublishing(),
            ops,
            { wire ->
                firstEntered.complete(Unit)
                release.await()
                sent += wire
            },
            clock,
        )
        val completed = AtomicInteger(0)
        coroutineScope {
            val jobs = entries.map { entry ->
                launch(Dispatchers.Default) {
                    stalling.notifier.notify(ParkedNotice(ParkedNotice.Kind.PARKED, testGroup("group"), entry, spec, 0))
                    completed.incrementAndGet()
                }
            }
            try {
                firstEntered.await()
                // Excess notices beyond the queue bound must drop immediately instead of piling up behind the stalled send.
                eventually(2.seconds) { completed.get() > total / 2 }
                val droppedWhileStalled = completed.get()
                droppedWhileStalled.assert().isGreaterThan(0).isLessThan(total)
                val waitingWhileStalled = total - droppedWhileStalled
                waitingWhileStalled.assert().isLessThan(total)
            } finally {
                release.complete(Unit)
                jobs.forEach { it.join() }
            }
        }
        // The next scan publishes every parked entry, including the ones dropped by the notifier.
        stalling.scan()
        sent.map { it.record["aggregate"]["id"].asString() }.toSet().assert().containsAll(ids)
        runtime.stop()
    }

    /** A clock that moves a millisecond each time it is read, and can advance by [Duration]. */
    private class TickingClock(private val now: AtomicLong = AtomicLong(1_000)) : Clock() {
        fun advance(duration: Duration) {
            now.addAndGet(duration.inWholeMilliseconds)
        }

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = Instant.ofEpochMilli(now.incrementAndGet())
    }

    private companion object {
        const val SERVICE = "shop-service"
        const val NAME = "Projector.onCart"

        /** The card's number and holder, the value an event carries that its handler cannot read. */
        const val CARD_NUMBER = "4111 1111 1111 1111"
        const val CARD_HOLDER = "Alice Smith"

        /** When the card's entry parks: any time does, the record says the same at each. */
        const val PARKED_AT = 1_700_000_000_000L
        val ID = SubscriptionId("shop", NAME)
    }
}
