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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.command.MessageEntries
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.source.ORDER
import me.ahoo.wow.runtime.source.order
import me.ahoo.wow.runtime.timer.TestClock
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** The park states a run of a topic's subscription runtime starts its partitions with, moved entries re-homed. */
class ParkedAtStartTest {
    private val topics = InMemoryTopics(PARTITIONS).also { it.create(TOPIC, PARTITIONS) }

    /** A topic whose partitions grow: a receipts topic, whose receipts its broker places by their keys. */
    private val source = MessageEntries.receipts(TOPIC, topics, PARTITIONS)
    private val ledger = InMemoryFailureLedger()
    private val clock = TestClock()
    private val listings = AtomicInteger()
    private val failing = AtomicBoolean()

    /** While set, the next listing waits here after it began, until it is completed. */
    private val hold = AtomicReference<CompletableDeferred<Unit>?>()
    private val listing = CompletableDeferred<Unit>()
    private val counted = object : FailureLedger by ledger {
        override suspend fun list(
            subscription: SubscriptionId,
            after: AggregateRef?,
            limit: Int,
            tenantId: String?,
        ): List<ParkedAggregate> {
            listings.incrementAndGet()
            hold.getAndSet(null)?.let {
                listing.complete(Unit)
                it.await()
            }
            check(!failing.getAndSet(false)) { "the ledger is unavailable" }
            return ledger.list(subscription, after, limit, tenantId)
        }
    }

    /** The run's scope, which owns the listings. */
    private val run = CoroutineScope(SupervisorJob())

    @AfterEach
    fun stop() {
        run.cancel()
    }
    private val subscription = Subscription(NAME, SubscriptionFilter(ORDER.context, setOf(ORDER.name))) { }

    /** An order whose key maps to [partition] now. */
    private suspend fun orderIn(partition: Int): AggregateRef = generateSequence(0) { it + 1 }
        .map { order("o-$it") }.first { source.partitionOf(it) == partition }

    @Test
    fun `an entry parked in another partition than its key's is re-homed where the key maps, listed once a run`(): Unit =
        runBlocking {
            val moved = orderIn(1)
            val stays = orderIn(0)
            ParkedAggregates(
                ledger
            ).park(ParkedAggregate.of(SubscriptionId(ORDER.context, NAME), moved, 0, 3, "failed", 0, 7))
            ParkedAggregates(
                ledger
            ).park(ParkedAggregate.of(SubscriptionId(ORDER.context, NAME), stays, 0, 2, "failed", 0, 5))
            val start = ParkedAtStart(source, counted, run, clock)
            // The partition it parked in holds it as it finds it there; re-homing is the other partition's start.
            start.parkedIn(subscription, listOf(0))
                .ordinals().assert().isEqualTo(mapOf(0 to mapOf(stays to 2L, moved to 3L)))
            ledger.parked(SubscriptionId(ORDER.context, NAME), moved)!!.partition.assert().isEqualTo(0)
            start.parkedIn(subscription, listOf(1)).ordinals().assert().isEqualTo(mapOf(1 to mapOf(moved to 3L)))
            val rehomed = ledger.parked(SubscriptionId(ORDER.context, NAME), moved)!!
            rehomed.partition.assert().isEqualTo(1)
            rehomed.skipOnly.assert().isTrue()
            rehomed.reason.assert().contains("partition 0 from offset 7", "partition 1")
            rehomed.fromPosition.assert().isNull()
            // Started again in this run: the entry is in its partition's due listing now; the ledger is not listed again.
            start.parkedIn(subscription, listOf(1)).ordinals().assert().isEqualTo(mapOf(1 to mapOf(moved to 3L)))
            listings.get().assert().isEqualTo(1)
        }

    @Test
    fun `an entry resolved after the listing is neither re-homed nor held`(): Unit = runBlocking {
        val moved = orderIn(1)
        val entry = ParkedAggregate.of(SubscriptionId(ORDER.context, NAME), moved, 0, 3, "failed", 0, 7)
        ParkedAggregates(ledger).park(entry)
        val start = ParkedAtStart(source, counted, run, clock)
        start.parkedIn(subscription, listOf(0))
        ParkedAggregates(ledger).resolve(entry.token)
        start.parkedIn(subscription, listOf(1)).assert().isEmpty()
        ledger.parked(SubscriptionId(ORDER.context, NAME), moved).assert().isNull()
    }

    @Test
    fun `a listing that fails fails the start, and the next start lists again`(): Unit = runBlocking {
        val moved = orderIn(1)
        ParkedAggregates(
            ledger
        ).park(ParkedAggregate.of(SubscriptionId(ORDER.context, NAME), moved, 0, 3, "failed", 0, 7))
        val start = ParkedAtStart(source, counted, run, clock)
        failing.set(true)
        assertThrows<IllegalStateException> { runBlocking { start.parkedIn(subscription, listOf(1)) } }
        start.parkedIn(subscription, listOf(1)).ordinals().assert().isEqualTo(mapOf(1 to mapOf(moved to 3L)))
        listings.get().assert().isEqualTo(2)
    }

    @Test
    fun `a start that fails for its own reason while the listing runs leaves the listing to the others`(): Unit =
        runBlocking {
            othersAfterAFailedStart(listingFails = false)
        }

    @Test
    fun `a start waiting on a listing that fails fails with the listing's own failure, and the next lists again`(): Unit =
        runBlocking {
            othersAfterAFailedStart(listingFails = true)
        }

    /**
     * Two starts of one run: the first asks for the listing and fails for a reason of its own, as a start whose
     * `coroutineScope` lost another child does, while the listing is held; then the listing ends, or fails.
     */
    private suspend fun othersAfterAFailedStart(listingFails: Boolean) = coroutineScope {
        val moved = orderIn(1)
        ParkedAggregates(
            ledger
        ).park(ParkedAggregate.of(SubscriptionId(ORDER.context, NAME), moved, 0, 3, "failed", 0, 7))
        val start = ParkedAtStart(source, counted, run, clock)
        val release = CompletableDeferred<Unit>()
        hold.set(release)
        val first = async { start.parkedIn(subscription, listOf(1)) }
        listing.await()
        first.cancel(CancellationException("the first start failed for a reason of its own"))
        // Runs until it waits on the listing the first one started.
        val second =
            async(start = CoroutineStart.UNDISPATCHED) { runCatching { start.parkedIn(subscription, listOf(1)) } }
        failing.set(listingFails)
        release.complete(Unit)
        val outcome = second.await()
        if (listingFails) {
            outcome.exceptionOrNull().assert().isInstanceOf(IllegalStateException::class.java)
            outcome.exceptionOrNull().assert().isNotInstanceOf(CancellationException::class.java)
            // Taken out: the next start lists again.
            start.parkedIn(subscription, listOf(1)).ordinals().assert().isEqualTo(mapOf(1 to mapOf(moved to 3L)))
            listings.get().assert().isEqualTo(2)
        } else {
            outcome.getOrThrow().ordinals().assert().isEqualTo(mapOf(1 to mapOf(moved to 3L)))
            listings.get().assert().isEqualTo(1)
        }
    }

    @Test
    fun `a source whose partitions do not grow lists nothing`(): Unit = runBlocking {
        val log = InMemoryEventLog(partitions = PARTITIONS)
        val ref = cart("x")
        ParkedAggregates(ledger).park(ParkedAggregate.of(SubscriptionId(ORDER.context, NAME), ref, 1, 2, "failed", 0))
        ParkedAtStart(LogSource(log), counted, run, clock).parkedIn(subscription, listOf(1))
            .ordinals().assert().isEqualTo(mapOf(1 to mapOf(ref to 2L)))
        listings.get().assert().isEqualTo(0)
    }

    @Test
    fun `concurrent partition starts coalesce batch probes and isolate single-waiter cancellation`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 16)
            val subs = (1..4).map { Subscription("sub-$it", SubscriptionFilter(ORDER.context, setOf(ORDER.name))) {} }
            val targetSub = subs.first()
            (0 until 16).forEach { p ->
                ParkedAggregates(ledger).park(ParkedAggregate.of(targetSub.id, cart("c-$p"), p, p + 1, "failed", 0))
            }
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val probeCalls = AtomicInteger()
            val dueCalls = AtomicInteger()
            val gatedLedger = object : FailureLedger by ledger {
                override suspend fun parkedSubscriptions(
                    subscriptions: Collection<SubscriptionId>,
                ): Set<SubscriptionId> {
                    if (probeCalls.incrementAndGet() == 1) {
                        firstStarted.complete(Unit)
                        releaseFirst.await()
                    }
                    return subscriptions.filterTo(LinkedHashSet()) { id -> ledger.count(id, 1) > 0 }
                }

                override suspend fun due(
                    subscription: SubscriptionId,
                    partitions: Collection<Int>,
                    now: Long,
                    after: DueCursor?,
                    limit: Int,
                ): List<ParkedAggregate> {
                    dueCalls.incrementAndGet()
                    return ledger.due(subscription, partitions, now, after, limit)
                }
            }
            val start = ParkedAtStart(LogSource(log), gatedLedger, run, clock)

            val first = async { start.parkedIn(subs, listOf(0)) }
            firstStarted.await()
            val cancelledWaiter = async(start = CoroutineStart.UNDISPATCHED) {
                start.parkedIn(subs, listOf(1))
            }
            val followers = (2 until 16).map { p ->
                async(start = CoroutineStart.UNDISPATCHED) {
                    p to start.parkedIn(subs, listOf(p))
                }
            }
            // Cancelling one follower cancels only its own await; the coalesced probe still serves the others.
            cancelledWaiter.cancel(CancellationException("one partition start aborted"))
            releaseFirst.complete(Unit)

            first.await().getValue(targetSub.id).ordinals().assert().isEqualTo(mapOf(0 to mapOf(cart("c-0") to 1L)))
            followers.awaitAll().forEach { (p, result) ->
                result.getValue(targetSub.id).ordinals()
                    .assert().isEqualTo(mapOf(p to mapOf(cart("c-$p") to (p + 1).toLong())))
            }
            // 16 concurrent partition starts collapsed into 2 probes (not 16) and only queried due for the 1 active sub.
            probeCalls.get().assert().isEqualTo(2)
            dueCalls.get().assert().isEqualTo(15)
        }

    @Test
    fun `batch probe skips empty subscriptions while single-subscription single-partition queries directly`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 8)
            val subs = (1..20).map { Subscription("sub-$it", SubscriptionFilter(ORDER.context, setOf(ORDER.name))) {} }
            val probeCalls = AtomicInteger()
            val dueCalls = AtomicInteger()
            val batchLedger = object : FailureLedger by ledger {
                override suspend fun parkedSubscriptions(
                    subscriptions: Collection<SubscriptionId>,
                ): Set<SubscriptionId> {
                    probeCalls.incrementAndGet()
                    return subscriptions.filterTo(LinkedHashSet()) { id ->
                        ledger.count(id, 1) > 0
                    }
                }

                override suspend fun due(
                    subscription: SubscriptionId,
                    partitions: Collection<Int>,
                    now: Long,
                    after: DueCursor?,
                    limit: Int,
                ): List<ParkedAggregate> {
                    dueCalls.incrementAndGet()
                    return ledger.due(subscription, partitions, now, after, limit)
                }
            }
            val start = ParkedAtStart(LogSource(log), batchLedger, run, clock)

            // Empty collections short-circuit with zero ledger calls.
            start.parkedIn(emptyList(), listOf(0)).assert().isEmpty()
            start.parkedIn(subs, emptyList()).assert().isEmpty()
            probeCalls.get().assert().isZero()
            dueCalls.get().assert().isZero()

            // Single subscription + single partition goes straight to due() without extra probe round trip.
            start.parkedIn(subs.first(), listOf(0)).assert().isEmpty()
            probeCalls.get().assert().isZero()
            dueCalls.get().assert().isEqualTo(1)

            // 20 subscriptions × 8 partitions when empty: 1 batch probe, 0 due calls.
            start.parkedIn(subs, (0 until 8).toSet()).assert().isEmpty()
            probeCalls.get().assert().isEqualTo(1)
            dueCalls.get().assert().isEqualTo(1)

            // 1 of 20 subscriptions has a parked entry: 1 batch probe + 1 due call (instead of 20).
            val target = subs[5]
            val ref = cart("parked-1")
            ParkedAggregates(ledger).park(ParkedAggregate.of(target.id, ref, 3, 4, "boom", 10))
            val result = start.parkedIn(subs, (0 until 8).toSet())
            result.keys.assert().containsExactly(target.id)
            result.getValue(target.id).ordinals().assert().isEqualTo(mapOf(3 to mapOf(ref to 4L)))
            probeCalls.get().assert().isEqualTo(2)
            dueCalls.get().assert().isEqualTo(2)
        }

    @Test
    fun `a failed probe delivers the failure to waiters, allows recovery, and scope cancellation aborts cleanly`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 4)
            val other = Subscription("other", SubscriptionFilter(ORDER.context, setOf(ORDER.name))) {}
            val subs = listOf(subscription, other)
            val failNext = AtomicBoolean(true)
            val holdProbe = AtomicReference<CompletableDeferred<Unit>?>(null)
            val entered = CompletableDeferred<Unit>()
            val flaky = object : FailureLedger by ledger {
                override suspend fun parkedSubscriptions(
                    subscriptions: Collection<SubscriptionId>,
                ): Set<SubscriptionId> {
                    holdProbe.getAndSet(null)?.let {
                        entered.complete(Unit)
                        it.await()
                    }
                    check(!failNext.getAndSet(false)) { "transient ledger failure" }
                    return emptySet()
                }
            }
            val start = ParkedAtStart(LogSource(log), flaky, run, clock)
            assertThrows<IllegalStateException> {
                runBlocking { start.parkedIn(subs, listOf(0)) }
            }
            // Next call recovers cleanly.
            start.parkedIn(subs, listOf(0)).assert().isEmpty()

            // Cancelling the run scope completes in-flight and queued probe waiters with CancellationException.
            val localScope = CoroutineScope(SupervisorJob())
            val cancellableStart = ParkedAtStart(LogSource(log), flaky, localScope, clock)
            val gate = CompletableDeferred<Unit>()
            holdProbe.set(gate)
            val inflight = async { runCatching { cancellableStart.parkedIn(subs, listOf(0)) } }
            entered.await()
            val queued = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { cancellableStart.parkedIn(subs, listOf(1)) }
            }
            localScope.cancel(CancellationException("runtime stopped"))
            inflight.await().exceptionOrNull().assert().isInstanceOf(CancellationException::class.java)
            queued.await().exceptionOrNull().assert().isInstanceOf(CancellationException::class.java)
            // Calling after scope is already cancelled fails immediately without hanging.
            assertThrows<CancellationException> {
                runBlocking { cancellableStart.parkedIn(subs, listOf(2)) }
            }
        }

    @Test
    fun `a fatal error during a coalesced probe cancels queued probes and records on NodeFatals`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 4)
            val other = Subscription("other", SubscriptionFilter(ORDER.context, setOf(ORDER.name))) {}
            val subs = listOf(subscription, other)
            val fatals = NodeFatals("node-probe")
            val fatalScope = CoroutineScope(
                SupervisorJob() + fatals.contextOf(ObservedEvent.Fatal.Component.SUBSCRIPTION, "sales"),
            )
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val oom = OutOfMemoryError("probe heap")
            val fatalLedger = object : FailureLedger by ledger {
                override suspend fun parkedSubscriptions(
                    subscriptions: Collection<SubscriptionId>,
                ): Set<SubscriptionId> {
                    entered.complete(Unit)
                    gate.await()
                    throw IllegalStateException("wrapped probe failure", oom)
                }
            }
            try {
                val start = ParkedAtStart(LogSource(log), fatalLedger, fatalScope, clock)
                val first = async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { start.parkedIn(subs, listOf(0)) }
                }
                entered.await()
                val queued = async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { start.parkedIn(subs, listOf(1)) }
                }
                gate.complete(Unit)
                val firstErr = first.await().exceptionOrNull()
                val queuedErr = queued.await().exceptionOrNull()
                firstErr.assert().isInstanceOf(OutOfMemoryError::class.java)
                queuedErr.assert().isInstanceOf(OutOfMemoryError::class.java)
                (firstErr === oom || firstErr?.cause === oom).assert().isTrue()
                (queuedErr === oom || queuedErr?.cause === oom).assert().isTrue()
                eventually { fatals.isFatal }
                fatals.first!!.error.assert().isEqualTo(OutOfMemoryError::class.java.name)
            } finally {
                fatalScope.cancel()
            }
        }

    private companion object {
        const val TOPIC = "wow.sales.receipts"
        const val NAME = "Board.onOrder"
        const val PARTITIONS = 2
    }
}

/** The ordinal each aggregate is parked from, by partition: of a log, its parked version. */
private fun Map<Int, Map<AggregateRef, ParkedAggregate>>.ordinals(): Map<Int, Map<AggregateRef, Long>> =
    mapValues { (_, parked) -> parked.mapValues { it.value.fromVersion.toLong() } }
