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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.ledger.LedgerResolution
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.ParkedView
import me.ahoo.wow.runtime.subscription.Appender
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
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
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Edge cases for immediate automatic retry resolution publishing in [LedgerPublisher] (#10656). */
class LedgerPublisherAutoResolveTest {
    private val log = InMemoryEventLog(partitions = 2)
    private val appender = Appender(log)
    private val ledger = InMemoryFailureLedger()
    private val spec = ParkedRetrySpec(maxRetries = 2, initialBackoff = 1.hours, claimTtl = 1.seconds)
    private val subscription = Subscription(NAME, SubscriptionFilter("shop")) { error("${it.ref.id} is broken") }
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
    private val clock = object : Clock() {
        private val now = AtomicLong(1_000)
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = Instant.ofEpochMilli(now.incrementAndGet())
    }
    private val publisher = LedgerPublisher(SERVICE, LedgerPublishing(), ops, { sent += it }, clock)

    private fun resolutions(): List<CommandWire> = sent.filter { it.type == "ops.parked.RecordResolved" }

    @Test
    fun `an entry a retry resolves under an operator's action is left to that action to publish (#10656)`(): Unit =
        runBlocking {
            val broken = AtomicBoolean(true)
            val told = SubscriptionRuntime(
                testGroup("group"),
                log,
                InMemoryCheckpointStore(),
                ledger,
                listOf(Subscription(NAME, SubscriptionFilter("shop")) { if (broken.get()) error("broken") }),
                testOptions(maxAttempts = 1).copyWith(parked = ParkedRetryOptions(spec, scanInterval = 1.hours)),
                onResolved = { publisher.resolvedAutomatic(it) },
            )
            listOf("x1", "x2").forEach { appender.append(it) }
            told.start(setOf(0, 1))
            try {
                eventually { ledger.list(ID).size == 2 }
                val parkingId = ledger.parked(ID, cart("x1"))!!.parkingId
                broken.set(false)
                publisher.acting(ID, cart("x1")) {
                    told.retry(NAME, cart("x1")).assert().isEqualTo(RetryOutcome.RESOLVED)
                    sent.assert().isEmpty()
                    publisher.resolved(ID, cart("x1"), LedgerResolution.RETRIED, parkingId, answering = "c-1")
                }
                sent.single().record["outcome"].asString().assert().isEqualTo(LedgerResolution.RETRIED)
                // Without an action on it, its resolution is published by the time the retry is answered.
                told.retry(NAME, cart("x2")).assert().isEqualTo(RetryOutcome.RESOLVED)
                sent.last().record["aggregate"]["id"].asString().assert().isEqualTo("x2")
                sent.last().record["outcome"].asString().assert().isEqualTo(LedgerResolution.RESOLVED)
            } finally {
                told.stop()
            }
        }

    @Test
    fun `a retry's resolution waiting its turn is left to an operator's action begun meanwhile (#10656)`(): Unit =
        runBlocking {
            listOf("x1", "x2").forEach { appender.append(it) }
            runtime.start(setOf(0, 1))
            eventually { ledger.list(ID).size == 2 }
            val entry = checkNotNull(ledger.parked(ID, cart("x1")))
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val stalling = LedgerPublisher(SERVICE, LedgerPublishing(), ops, { wire ->
                entered.complete(Unit)
                release.await()
                sent += wire
            }, clock)
            val scan = launch { stalling.scan() }
            entered.await()
            val waiting = launch(start = CoroutineStart.UNDISPATCHED) { stalling.resolvedAutomatic(entry) }
            stalling.acting(ID, cart("x1")) {
                release.complete(Unit)
                waiting.join()
            }
            scan.join()
            sent.assert().isNotEmpty()
            resolutions().assert().isEmpty()
            runtime.stop()
        }

    @Test
    fun `a retry's resolution whose send is cut short, by a stop or by itself, is sent by the next scan (#10656)`():
        Unit = runBlocking {
        val down = AtomicBoolean(true)
        val cut = LedgerPublisher(SERVICE, LedgerPublishing(), ops, { wire ->
            val bound = if (wire.record["aggregate"]["id"].asString() == "x1") 1.milliseconds else Duration.INFINITE
            if (down.get()) withTimeout(bound) { awaitCancellation() }
            sent += wire
        }, clock)
        cut.resolvedAutomatic(ParkedAggregate.of(ID, cart("x1"), 0, 1, "broken", 1_000L))
        val stopped = launch(start = CoroutineStart.UNDISPATCHED) {
            cut.resolvedAutomatic(ParkedAggregate.of(ID, cart("x2"), 0, 1, "broken", 1_000L))
        }
        stopped.cancelAndJoin()
        sent.assert().isEmpty()

        down.set(false)
        cut.scan()
        resolutions().map { it.record["aggregate"]["id"].asString() }.assert().containsExactlyInAnyOrder("x1", "x2")
        sent.clear()
        cut.scan()
        sent.assert().isEmpty()
    }

    @Test
    fun `an entry of the ops context itself is published resolved only once an action of it was published (#10656)`():
        Unit = runBlocking {
        val own = LedgerPublisher(SERVICE, LedgerPublishing(context = "shop"), ops, { sent += it }, clock)
        val entry = ParkedAggregate.of(ID, cart("x1"), 0, 1, "broken", 1_000L)
        own.resolvedAutomatic(entry)
        sent.assert().isEmpty()
        own.parked(ParkedView(entry, spec, testGroup("group")), answering = "l-1")
        own.resolvedAutomatic(entry)
        sent.map { it.type }.assert().containsExactly("shop.parked.RecordParked", "shop.parked.RecordResolved")
    }

    @Test
    fun `a stalled ops send does not hold up the resolved aggregate's lane or partition and the next scan publishes it (#10656)`():
        Unit = runBlocking {
        val broken = AtomicBoolean(true)
        val handled = CopyOnWriteArrayList<Pair<String, Int>>()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        lateinit var stalling: LedgerPublisher
        val maxInFlight = 4
        val bounded = SubscriptionRuntime(
            testGroup("group"),
            log,
            InMemoryCheckpointStore(),
            ledger,
            listOf(
                Subscription(NAME, SubscriptionFilter("shop")) { entry ->
                    if (entry.ref.id == "x1" && broken.get()) error("broken")
                    handled += entry.ref.id to entry.version
                },
            ),
            testOptions(maxAttempts = 1)
                .copyWith(maxInFlight = maxInFlight, parked = ParkedRetryOptions(spec, scanInterval = 1.hours)),
            onResolved = { stalling.resolvedAutomatic(it) },
        )
        val boundedOps = ParkedOps { listOf(ParkedOps.Scope.of(bounded)) }
        stalling = LedgerPublisher(
            SERVICE,
            LedgerPublishing(),
            boundedOps,
            { wire ->
                entered.complete(Unit)
                release.await()
                sent += wire
            },
            clock,
            immediateTimeout = 50.milliseconds,
        )
        appender.append("x1")
        bounded.start(setOf(0, 1))
        try {
            eventually { ledger.parked(ID, cart("x1")) != null }
            broken.set(false)
            // Retry resolves x1 while the ops send is stalled; the lane must answer past immediateTimeout.
            bounded.retry(NAME, cart("x1")).assert().isEqualTo(RetryOutcome.RESOLVED)
            entered.isCompleted.assert().isTrue()

            // A further entry of x1 and more than maxInFlight entries of other aggregates proceed while send stalls.
            appender.append("x1")
            repeat(maxInFlight + 4) { appender.append("other-$it") }
            eventually {
                handled.contains("x1" to 2) && (0 until maxInFlight + 4).all { handled.contains("other-$it" to 1) }
            }
            resolutions().assert().isEmpty()

            // Once the ops receiver answers, the next scan publishes the resolution once.
            release.complete(Unit)
            stalling.scan()
            resolutions().map { it.record["aggregate"]["id"].asString() }.assert().containsExactly("x1")
            sent.clear()
            stalling.scan()
            resolutions().assert().isEmpty()
        } finally {
            release.complete(Unit)
            bounded.stop()
        }
    }

    @Test
    fun `an old deferred resolution does not remove a newer parking from published and a non-fatal Error is isolated (#10656)`():
        Unit = runBlocking {
        val broken = AtomicBoolean(true)
        val failWithLinkage = AtomicBoolean(true)
        lateinit var isolated: LedgerPublisher
        val told = SubscriptionRuntime(
            testGroup("group"),
            log,
            InMemoryCheckpointStore(),
            ledger,
            listOf(Subscription(NAME, SubscriptionFilter("shop")) { if (broken.get()) error("broken") }),
            testOptions(maxAttempts = 1).copyWith(parked = ParkedRetryOptions(spec, scanInterval = 1.hours)),
            onResolved = { isolated.resolvedAutomatic(it) },
        )
        isolated = LedgerPublisher(
            SERVICE,
            LedgerPublishing(),
            ParkedOps { listOf(ParkedOps.Scope.of(told)) },
            { wire ->
                if (failWithLinkage.get()) throw LinkageError("broken producer classpath")
                sent += wire
            },
            clock,
            // Ops surely holds a parking once its first record is delivered.
            confirm = Duration.ZERO,
        )
        appender.append("x1")
        told.start(setOf(0, 1))
        try {
            eventually { ledger.parked(ID, cart("x1")) != null }
            broken.set(false)
            // Non-fatal Error from ops send must be isolated and never escape into the aggregate's lane.
            told.retry(NAME, cart("x1")).assert().isEqualTo(RetryOutcome.RESOLVED)
            resolutions().assert().isEmpty()
            failWithLinkage.set(false)
            isolated.scan()
            resolutions().map { it.record["aggregate"]["id"].asString() }.assert().containsExactly("x1")

            // The resolution of another parking ends that one alone, which ops passes over, and evicts no newer one.
            val newer = ParkedAggregate.of(ID, cart("x2"), 0, 1, "new", 2_000L, parkingId = "park-2")
            isolated.parked(ParkedView(newer, spec, testGroup("group")))
            sent.clear()
            isolated.resolvedAutomatic(newer.copyWith(parkingId = "park-1"))
            resolutions().map { it.record["parkingId"].asString() }.assert().containsExactly("park-1")
            // Re-scanning an absent entry reconciles newer (park-2) because park-1 did not evict park-2 from published.
            sent.clear()
            isolated.scan()
            resolutions().map { it.record["parkingId"].asString() }.assert().containsExactly("park-2")
        } finally {
            told.stop()
        }
    }

    @Test
    fun `a resolution that finds a scan running is published by that scan unless an action stands (#10656)`():
        Unit = runBlocking {
        appender.append("x1")
        runtime.start(setOf(0, 1))
        eventually { ledger.parked(ID, cart("x1")) != null }
        val stall = AtomicBoolean(false)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val stalling = LedgerPublisher(SERVICE, LedgerPublishing(), ops, { wire ->
            if (stall.get()) {
                entered.complete(Unit)
                release.await()
            }
            sent += wire
        }, clock, confirm = Duration.ZERO)
        val gone = ParkedAggregate.of(ID, cart("gone"), 0, 1, "broken", 1_000L, parkingId = "park-gone")
        val acted = ParkedAggregate.of(ID, cart("acted"), 0, 1, "broken", 1_000L, parkingId = "park-acted")
        val newer = ParkedAggregate.of(ID, cart("again"), 0, 1, "broken", 2_000L, parkingId = "park-2")
        stalling.parked(ParkedView(newer, spec, testGroup("group")))
        try {
            stall.set(true)
            val scan = launch { stalling.scan() }
            entered.await()
            // The scan holds the publisher: none of these waits for it.
            withTimeout(5.seconds) {
                listOf(gone, acted, newer.copyWith(parkingId = "park-1")).forEach { stalling.resolvedAutomatic(it) }
            }
            resolutions().assert().isEmpty()
            stalling.acting(ID, cart("acted")) {
                release.complete(Unit)
                scan.join()
            }
            resolutions().map { it.record["parkingId"].asString() }.assert()
                .containsExactlyInAnyOrder("park-gone", "park-1", "park-2")
            sent.clear()
            stalling.scan()
            sent.assert().isEmpty()
        } finally {
            release.complete(Unit)
            runtime.stop()
        }
    }

    @Test
    fun `the bound of an immediate resolution must be positive`() {
        assertThrownBy<IllegalArgumentException> {
            LedgerPublisher(SERVICE, LedgerPublishing(), ops, {}, clock, immediateTimeout = Duration.ZERO)
        }
    }

    private companion object {
        const val SERVICE = "shop-service"
        const val NAME = "Projector.onCart"
        val ID = SubscriptionId("shop", NAME)
    }
}
