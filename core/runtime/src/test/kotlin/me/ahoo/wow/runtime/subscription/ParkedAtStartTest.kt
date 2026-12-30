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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.command.MessageEntries
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.source.ORDER
import me.ahoo.wow.runtime.source.order
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.spi.ledger.AwaitedReceipts
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.SkippedRange
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.hours

/** The park states a run of a topic's subscription runtime starts its partitions with. */
class ParkedAtStartTest {
    private val topics = InMemoryTopics(PARTITIONS).also { it.create(TOPIC, PARTITIONS) }
    private val source = MessageEntries.receipts(TOPIC, topics, PARTITIONS, logPartitions = PARTITIONS)
    private val ledger = InMemoryFailureLedger()

    /** The run's scope, which owns the probes. */
    private val run = CoroutineScope(SupervisorJob())

    @AfterEach
    fun stop() {
        run.cancel()
    }
    private val subscription = Subscription(NAME, SubscriptionFilter(ORDER.context, setOf(ORDER.name))) { }

    /** An order whose log partition is [partition]. */
    private fun orderIn(partition: Int): AggregateRef = generateSequence(0) { it + 1 }
        .map { order("o-$it") }.first { Partitioner.partitionOf(it, PARTITIONS) == partition }

    @Test
    fun `an entry holds its aggregate back in the partition it parked in, and is never moved to another`(): Unit =
        runBlocking {
            // The receipt of `misplaced` lies in partition 0 though its log partition is 1: another producer wrote it.
            val misplaced = orderIn(1)
            val placed = orderIn(0)
            val id = SubscriptionId(ORDER.context, NAME)
            ParkedAggregates(ledger).park(ParkedAggregate.of(id, misplaced, 0, 3, "failed", 0, 7))
            ParkedAggregates(ledger).park(ParkedAggregate.of(id, placed, 0, 2, "failed", 0, 5))
            val parked = ledger.parked(id, misplaced)
            val start = ParkedAtStart(source, ledger, run)
            start.parkedIn(subscription, listOf(0))
                .ordinals().assert().isEqualTo(mapOf(0 to mapOf(placed to 2L, misplaced to 3L)))
            start.parkedIn(subscription, listOf(1)).assert().isEmpty()
            ledger.parked(id, misplaced).assert().isEqualTo(parked)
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
            val start = ParkedAtStart(LogSource(log), gatedLedger, run)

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
            val start = ParkedAtStart(LogSource(log), batchLedger, run)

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
            val start = ParkedAtStart(LogSource(log), flaky, run)
            assertThrows<IllegalStateException> {
                runBlocking { start.parkedIn(subs, listOf(0)) }
            }
            // Next call recovers cleanly.
            start.parkedIn(subs, listOf(0)).assert().isEmpty()

            // Cancelling the run scope completes in-flight and queued probe waiters with CancellationException.
            val localScope = CoroutineScope(SupervisorJob())
            val cancellableStart = ParkedAtStart(LogSource(log), flaky, localScope)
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
                val start = ParkedAtStart(LogSource(log), fatalLedger, fatalScope)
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

    @Test
    fun `multi-page earlier-incarnation entries are reparked page-by-page without accumulating across pages (#10717)`():
        Unit = runBlocking {
        val total = FailureLedger.DEFAULT_PAGE * 2 + 15
        val id = SubscriptionId(ORDER.context, NAME)
        val entries = ParkedAggregates(ledger)
        repeat(total) { i ->
            val ref = order("old-${i.toString().padStart(4, '0')}")
            entries.park(
                ParkedAggregate.of(
                    subscription = id,
                    ref = ref,
                    partition = 0,
                    fromVersion = 1,
                    reason = "old-incarnation failure",
                    failedAt = 100L + i,
                    fromPosition = i.toLong(),
                    fromIncarnation = "inc-old",
                ),
            )
        }
        val reparks = AtomicInteger()
        val pageIndex = AtomicInteger()
        val reparksBeforePage2 = AtomicInteger(-1)
        val trackingLedger = object : FailureLedger by ledger {
            override suspend fun due(
                subscription: SubscriptionId,
                partitions: Collection<Int>,
                now: Long,
                after: DueCursor?,
                limit: Int,
            ): List<ParkedAggregate> {
                val page = pageIndex.incrementAndGet()
                if (page == 2) {
                    reparksBeforePage2.set(reparks.get())
                }
                return ledger.due(subscription, partitions, now, after, limit)
            }

            override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
                val replaced = ledger.replace(before, after)
                if (replaced && after?.skipOnly == true) {
                    reparks.incrementAndGet()
                }
                return replaced
            }
        }
        val newIncarnationSource = object : EntrySource by source {
            override val incarnation: String = "inc-new"
            override fun ofAnotherIncarnation(parked: ParkedAggregate): Boolean =
                parked.fromIncarnation != incarnation
        }
        val start = ParkedAtStart(newIncarnationSource, trackingLedger, run)
        start.parkedIn(subscription, listOf(0)).assert().isEmpty()
        // Page 1's earlier-incarnation entries must be reparked before page 2 is fetched (streaming, not buffered).
        reparksBeforePage2.get().assert().isEqualTo(FailureLedger.DEFAULT_PAGE)
        reparks.get().assert().isEqualTo(total)
        // Every entry in the ledger is now skip-only with the earlier-incarnation reason prefix.
        val sample = checkNotNull(ledger.parked(id, order("old-0000")))
        sample.skipOnly.assert().isTrue()
        sample.reason.assert().contains("It parked for: old-incarnation failure")
    }

    @Test
    fun `multi-page parked entries stream without retaining transient ledger payloads while preserving blocking and skips (#10717)`():
        Unit = runBlocking {
        val total = FailureLedger.DEFAULT_PAGE * 2 + 25
        val id = SubscriptionId(ORDER.context, NAME)
        repeat(total) { i ->
            val ref = order("p-${i.toString().padStart(4, '0')}")
            val awaited = AwaitedReceipts.of(i + 1, 2, true, setOf("cmd-$i-a", "cmd-$i-b"))
            val entry = ParkedAggregate.of(
                subscription = id,
                ref = ref,
                partition = 0,
                fromVersion = i + 1,
                reason = "java.lang.IllegalStateException",
                failedAt = 1_000L + i,
                fromPosition = i.toLong(),
                retries = 3,
                lastRetryAt = 2_000L + i,
                recoverable = Recoverable.UNRECOVERABLE,
                request = LedgerRequest.RETRY,
                nextAttemptAt = 3_000L + i,
                revision = 5,
                awaited = awaited,
                heldThrough = 9_000L + i,
            )
            store(entry)
        }
        val skippedOnlyRef = order("s-only")
        val skippedRange = SkippedRange.of(1L, 42L)
        storeSkipped(skippedOnlyRef, partition = 0, through = 42L)

        val start = ParkedAtStart(source, ledger, run)
        val loaded = start.parkedIn(subscription, listOf(0)).getValue(0)
        loaded.size.assert().isEqualTo(total + 1)
        val retained = checkNotNull(loaded[order("p-0000")])
        retained.fromVersion.assert().isEqualTo(1)
        retained.reason.assert().isEqualTo("java.lang.IllegalStateException")
        retained.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
        // Transient/heavy ledger payload fields must not be retained in the startup blocking map.
        retained.awaited.assert().isNull()
        retained.request.assert().isNull()
        retained.lastRetryAt.assert().isNull()
        retained.nextAttemptAt.assert().isNull()
        retained.retries.assert().isZero()
        retained.revision.assert().isZero()
        retained.heldThrough.assert().isNull()
        // Skip-only remains (#10763) must still be preserved for ParkStates.
        val skipEntry = checkNotNull(loaded[skippedOnlyRef])
        skipEntry.parked.assert().isFalse()
        skipEntry.skipped.assert().isEqualTo(skippedRange)
    }

    private suspend fun store(entry: ParkedAggregate) = ledger.replace(null, entry).assert().isTrue()

    /** What remains of a parking of [ref] in [partition] that ended by a skip through [through]. */
    private suspend fun storeSkipped(ref: AggregateRef, partition: Int, through: Long) = store(
        ParkedAggregate.of(
            subscription = SubscriptionId(ref.type.context, NAME),
            ref = ref,
            partition = partition,
            fromVersion = 1,
            reason = "why it had parked",
            failedAt = 10L,
            fromPosition = 7L,
            retrySpec = ParkedRetrySpec.of(maxRetries = 1),
            recoverable = Recoverable.UNRECOVERABLE,
            fromIncarnation = "inc-1",
            parked = false,
            skipped = SkippedRange.of(1L, through),
            awaited = AwaitedReceipts.of(version = 1, retries = 1, automatic = true, commands = setOf("cmd-1")),
        ),
    )

    private suspend fun storeParked(ref: AggregateRef, partition: Int, skipped: SkippedRange? = null) = store(
        ParkedAggregate.of(
            subscription = SubscriptionId(ref.type.context, NAME),
            ref = ref,
            partition = partition,
            fromVersion = 1,
            reason = "failed",
            failedAt = 10L,
            fromPosition = 7L,
            skipped = skipped,
        ),
    )

    @Test
    fun `what was skipped at or below where a worker starts is not kept, and every parking is (#10717)`(): Unit =
        runBlocking {
            // More than a page of remains the checkpoint of partition 0 has passed.
            repeat(FailureLedger.DEFAULT_PAGE + 5) { storeSkipped(order("past-$it"), partition = 0, through = 40L) }
            storeSkipped(order("at"), partition = 0, through = 50L)
            storeSkipped(order("ahead"), partition = 0, through = 51L)
            storeSkipped(order("behind"), partition = 1, through = 40L)
            storeParked(order("parked-past"), partition = 0, skipped = SkippedRange.of(1L, 50L))
            storeParked(order("parked-ahead"), partition = 0, skipped = SkippedRange.of(1L, 51L))
            // It awaits a receipt alone: nothing a start holds back or passes over.
            store(
                ParkedAggregate.of(
                    subscription = subscription.id,
                    ref = order("awaiting"),
                    partition = 0,
                    fromVersion = 1,
                    reason = "",
                    failedAt = 10L,
                    parked = false,
                    awaited = AwaitedReceipts.of(1, 1, automatic = true, commands = setOf("cmd-1")),
                ),
            )
            val start = ParkedAtStart(source, ledger, run)

            val kept = start.parkedIn(subscription, listOf(0, 1)) { partition -> if (partition == 0) 50L else 10L }
            kept.getValue(0).keys.assert()
                .containsExactlyInAnyOrder(order("ahead"), order("parked-past"), order("parked-ahead"))
            kept.getValue(1).keys.assert().containsExactly(order("behind"))
            kept.getValue(0).getValue(order("parked-past")).let {
                it.parked.assert().isTrue()
                it.skipped.assert().isNull()
            }
            kept.getValue(0).getValue(order("parked-ahead")).skipped.assert().isEqualTo(SkippedRange.of(1L, 51L))

            // Of a parking that ended, what was skipped and where, and nothing of why it had parked.
            val stored = checkNotNull(ledger.row(subscription.id, order("ahead")))
            kept.getValue(0).getValue(order("ahead")).assert().isEqualTo(
                ParkedAggregate.of(
                    subscription = subscription.id,
                    ref = order("ahead"),
                    partition = 0,
                    fromVersion = 1,
                    reason = "",
                    failedAt = 10L,
                    fromIncarnation = "inc-1",
                    parkingId = stored.parkingId,
                    parked = false,
                    skipped = SkippedRange.of(1L, 51L),
                ),
            )
            // A worker that starts at the beginning passes over all of it.
            start.parkedIn(subscription, listOf(0)).getValue(0).size.assert().isEqualTo(FailureLedger.DEFAULT_PAGE + 9)
        }

    /** [text] as its own object, as each row a database answers has it. */
    private fun fresh(text: String): String = text.toCharArray().concatToString()

    private fun ParkedAggregate.asRow(): ParkedAggregate = copyWith(
        ref = AggregateRef(
            AggregateType(fresh(ref.type.context), fresh(ref.type.name)),
            fresh(ref.tenantId),
            fresh(ref.id),
        ),
        reason = fresh(reason),
        retrySpec = retrySpec?.copyWith(),
        fromIncarnation = fromIncarnation?.let(::fresh),
    )

    /** How many objects these are, equal ones told apart. */
    private fun Collection<Any?>.instances(): Int =
        Collections.newSetFromMap(IdentityHashMap<Any?, Boolean>()).also { it.addAll(this) }.size

    @Test
    fun `entries are given page by page, none as the ledger gave it, and what they repeat is kept once (#10717)`():
        Unit = runBlocking {
        val total = FailureLedger.DEFAULT_PAGE * 2 + 5
        repeat(total) { i ->
            store(
                ParkedAggregate.of(
                    subscription = subscription.id,
                    ref = order("p-$i"),
                    partition = 0,
                    fromVersion = 1,
                    reason = "java.lang.IllegalStateException",
                    failedAt = 10L,
                    fromPosition = i.toLong(),
                    retrySpec = ParkedRetrySpec.of(maxRetries = 3),
                    fromIncarnation = "inc-1",
                ),
            )
        }
        val given = ArrayList<ParkedAggregate>()
        val rows = ArrayList<ParkedAggregate>()
        val givenAtPage = ArrayList<Int>()
        val rowLedger = object : FailureLedger by ledger {
            override suspend fun due(
                subscription: SubscriptionId,
                partitions: Collection<Int>,
                now: Long,
                after: DueCursor?,
                limit: Int,
            ): List<ParkedAggregate> {
                givenAtPage += given.size
                return ledger.due(subscription, partitions, now, after, limit).map { it.asRow() }.also { rows += it }
            }
        }
        ParkedAtStart(source, rowLedger, run).forEachIn(subscription, listOf(0)) { given += it }

        val page = FailureLedger.DEFAULT_PAGE
        givenAtPage.assert().containsExactly(0, page, page * 2)
        given.map { it.ref }.assert().containsExactlyElementsOf(rows.map { it.ref })
        (rows + given).instances().assert().isEqualTo(total * 2)
        rows.map { it.reason }.instances().assert().isEqualTo(total)
        given.map { it.reason }.instances().assert().isEqualTo(1)
        given.map { it.fromIncarnation }.instances().assert().isEqualTo(1)
        given.map { it.retrySpec }.instances().assert().isEqualTo(1)
        given.map { it.ref.type }.instances().assert().isEqualTo(1)
        given.map { it.ref.tenantId }.instances().assert().isEqualTo(1)
        given.map { it.retrySpec }.distinct().assert().containsExactly(ParkedRetrySpec.of(maxRetries = 3))
    }

    @Test
    fun `entries that repeat nothing do not grow what a load shares past its bound (#10717)`() {
        val start = ParkedStart()
        fun kept(reason: String): ParkedAggregate {
            val row = ParkedAggregate.of(subscription.id, order("p"), 0, 1, fresh(reason), 10L)
            return checkNotNull(start.keptOf(subscription.id, row, watermark = 0L))
        }
        val early = kept("reason 0").reason
        repeat(ParkedStart.MAX_SHARED) { kept("reason $it") }
        (kept("reason 0").reason === early).assert().isTrue()
        val late = kept("a late reason").reason
        val again = kept("a late reason").reason
        again.assert().isEqualTo(late)
        (again === late).assert().isFalse()
    }

    @Test
    fun `a worker moved to its checkpoint holds back what every page parks, but one resolved meanwhile (#10717)`():
        Unit = runBlocking {
        val refs = (0 until FailureLedger.DEFAULT_PAGE + 10).map { cart("p-${it.toString().padStart(4, '0')}") }
        refs.forEach { storeParked(it, partition = 0) }
        storeSkipped(cart("s-ahead"), partition = 0, through = 42L)
        storeSkipped(cart("s-past"), partition = 0, through = 10L)
        val carts = Subscription(NAME, SubscriptionFilter(CART.context)) {}
        lateinit var worker: SubscriptionWorker
        fun tracked(): Int = synchronized(worker) { refs.count { worker.parking.tracks(it) } }
        val trackedAtPage = ArrayList<Int>()
        val racing = object : FailureLedger by ledger {
            override suspend fun due(
                subscription: SubscriptionId,
                partitions: Collection<Int>,
                now: Long,
                after: DueCursor?,
                limit: Int,
            ): List<ParkedAggregate> {
                trackedAtPage += tracked()
                val page = ledger.due(subscription, partitions, now, after, limit)
                // The worker resolves a parking of the second page between that page's read and its park.
                if (after != null) worker.marks.resolved(subscription, refs.last())
                return page
            }
        }
        val log = LogSource(InMemoryEventLog(partitions = 1))
        worker = SubscriptionWorker(
            testGroup("group"),
            carts,
            partition = 0,
            log,
            racing,
            testOptions(),
            Clock.systemUTC(),
            run,
            SignalSender.NONE,
            checkpoint = 0L,
            parked = emptyMap(),
        )
        val running = Running(SupervisorJob(), run, ParkedAtStart(log, racing, run))
        moveWorkerTo(running, worker, 0, Checkpoint.of(NAME, 0, 10L))

        trackedAtPage.assert().containsExactly(0, FailureLedger.DEFAULT_PAGE)
        tracked().assert().isEqualTo(refs.size - 1)
        worker.cursor.assert().isEqualTo(10L)
        worker.watermark.assert().isEqualTo(10L)
        synchronized(worker) {
            worker.parking.tracks(refs.last()).assert().isFalse()
            worker.parking.holds(refs[refs.size - 2], 1L).assert().isTrue()
            worker.parking.discarded(cart("s-ahead"), 1L, 42L).assert().isTrue()
            worker.parking.discarded(cart("s-past"), 1L, 10L).assert().isFalse()
        }
    }

    @Test
    fun `several pages of parkings hold back after a rebalance and a restart, until retried or skipped (#10717)`():
        Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        val appender = Appender(log)
        val checkpoints = InMemoryCheckpointStore()
        val handled = Handled()
        val carts = Subscription(NAME, SubscriptionFilter(CART.context)) { entry -> handled.record(entry) }
        val ids = (0 until FailureLedger.DEFAULT_PAGE + 10).map { "p-${it.toString().padStart(4, '0')}" }
        ids.forEach { id ->
            appender.append(id)
            storeParked(cart(id), partition = 0)
        }
        fun node() = SubscriptionRuntime(
            testGroup("group"),
            log,
            checkpoints,
            ledger,
            listOf(carts),
            testOptions().copyWith(parked = ParkedRetryOptions(scanInterval = 1.hours)),
        )
        suspend fun SubscriptionRuntime.caughtUp() =
            eventually { positions().singleOrNull()?.watermark == appender.ends[0] }
        val first = node()
        val second = node()
        try {
            first.start(setOf(0))
            first.caughtUp()
            // The partition leaves the node and comes back.
            first.stopPartition(0)
            ids.forEach { appender.append(it) }
            first.startPartition(0)
            first.caughtUp()
            first.stop()

            appender.append("free")
            second.start(setOf(0))
            second.caughtUp()
            handled.entries.map { it.first }.assert().containsExactly("free")

            // One of the last page is retried from where it parked, one of the first page skipped.
            second.retry(NAME, cart(ids.last())).assert().isEqualTo(RetryOutcome.RESOLVED)
            handled.versionsOf(ids.last()).assert().containsExactly(1, 2)
            second.skip(NAME, cart(ids.first())).assert().isTrue()
            listOf(ids.first(), ids[1]).forEach { appender.append(it) }
            second.caughtUp()
            handled.versionsOf(ids.first()).assert().containsExactly(3)
            handled.versionsOf(ids[1]).assert().isEmpty()
        } finally {
            first.stop()
            second.stop()
        }
    }

    private companion object {
        const val TOPIC = "wow.sales.receipts"
        const val NAME = "Board.onOrder"
        const val PARTITIONS = 2
    }
}

/** What [ParkedAtStart.parkedIn] answers for [subscription] alone, by partition. */
private suspend fun ParkedAtStart.parkedIn(
    subscription: Subscription,
    partitions: Collection<Int>,
    watermarkOf: (partition: Int) -> Long = { 0L },
): Map<Int, Map<AggregateRef, ParkedAggregate>> =
    parkedIn(listOf(subscription), partitions) { _, partition -> watermarkOf(partition) }[subscription.id].orEmpty()

/** The ordinal each aggregate is parked from, by partition: of a log, its parked version. */
private fun Map<Int, Map<AggregateRef, ParkedAggregate>>.ordinals(): Map<Int, Map<AggregateRef, Long>> =
    mapValues { (_, parked) -> parked.mapValues { it.value.fromVersion.toLong() } }
