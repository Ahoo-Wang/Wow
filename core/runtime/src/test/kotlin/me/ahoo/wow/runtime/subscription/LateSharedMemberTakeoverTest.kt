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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.timer.TestClock
import me.ahoo.wow.spi.ledger.AwaitedReceipts
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.SkippedRange
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.ledger.tokenAsRead
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * What a member of a shared ordered saga subscription leaves parked under its former name is the shared
 * subscription's wherever it starts and whenever it is parked (#7453, #8835, #8841): a member that moves in after the
 * shared subscription saved a checkpoint, an operator's `start` override, a node of the release before that parks
 * under the member's name in a rolling upgrade, at a start or while the partition runs. The adopted entry holds the
 * aggregate's later commits and is retried under the shared name; an adoption run twice converges on one entry.
 *
 * Retries are due an hour after a failure on a clock that stands still, so none runs unless a row moves the clock.
 */
class LateSharedMemberTakeoverTest {
    private val sales = "sales"
    private val orderType = AggregateType(sales, "order")
    private val sharedId = SubscriptionId(sales, SHARED)
    private val onAId = SubscriptionId(sales, ON_A)
    private val onCId = SubscriptionId(sales, ON_C)
    private val clock = TestClock()
    private val log = InMemoryEventLog(partitions = 1)
    private val checkpoints = InMemoryCheckpointStore()
    private val ledger = InMemoryFailureLedger()

    /** While set, the ledger refuses to read the entries parked under onC's name. */
    private val refusingMemberReads = AtomicBoolean(false)

    /** While set, the ledger refuses to read the entries parked under the shared name, and tells [sharedRefused]. */
    private val refusingSharedReads = AtomicBoolean(false)
    private val sharedRefused = CompletableDeferred<Unit>()

    /** Runs once, before the next resolve of an entry parked under onC's name. */
    private val beforeMemberResolve = AtomicReference<(suspend () -> Unit)?>(null)

    /** Runs once, before the next resolve of an entry parked under the shared name. */
    private val beforeSharedResolve = AtomicReference<(suspend () -> Unit)?>(null)

    /** Completed once the runtime read a page holding an entry parked under onC's name. */
    private val memberRead = CompletableDeferred<Unit>()

    /** The ledger the runtime is given: [ledger], watched on its reads of onC's entries. */
    private val watched = object : FailureLedger by ledger {
        override suspend fun due(
            subscription: SubscriptionId,
            partitions: Collection<Int>,
            now: Long,
            after: DueCursor?,
            limit: Int,
        ): List<ParkedAggregate> {
            check(subscription != onCId || !refusingMemberReads.get()) { "The ledger refuses to read onC's entries." }
            if (subscription == sharedId && refusingSharedReads.get()) {
                sharedRefused.complete(Unit)
                error("The ledger refuses to read the shared subscription's entries.")
            }
            return ledger.due(subscription, partitions, now, after, limit).also {
                if (subscription == onCId && it.isNotEmpty()) {
                    memberRead.complete(Unit)
                }
            }
        }

        override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
            if (before != null && endsParking(before, after)) {
                if (before.subscription == onCId) {
                    beforeMemberResolve.getAndSet(null)?.invoke()
                }
                if (before.subscription == sharedId) {
                    beforeSharedResolve.getAndSet(null)?.invoke()
                }
            }
            return ledger.replace(before, after)
        }
    }

    /** The position whose handling waits for [release], once it told [held]; none when null. */
    private val holdAt = AtomicReference<Long?>(null)
    private val held = CompletableDeferred<Unit>()
    private val release = CompletableDeferred<Unit>()

    /** The position whose handling fails, once released; none when null. */
    private val failAt = AtomicReference<Long?>(null)
    private val group = CheckpointGroup(LeaseGroup(sales, "late-member"))
    private val handled = CopyOnWriteArrayList<Long>()
    private val runtimes = ArrayList<SubscriptionRuntime>()

    @AfterEach
    fun tearDown(): Unit = runBlocking {
        // A row that failed while its handler held must not hold the stop.
        release.complete(Unit)
        runtimes.forEach { it.stop() }
        runtimes.clear()
    }

    /** Waits for a gate within [BOUND], so that a gate that never opens (the fix removed) fails instead of hanging. */
    private suspend fun <T> CompletableDeferred<T>.within(): T = withTimeout(BOUND) { await() }

    private fun orderStream(ref: AggregateRef, version: Int) = EventStreamRecord(
        ref = ref,
        version = version,
        commandId = "c-${ref.id}-$version",
        requestId = "r-${ref.id}-$version",
        commandType = "sales.order.PlaceOrder",
        commitTime = 1_000L + version,
        events = listOf(EventRecord("sales.order.OrderPlaced", version, "{}")),
        scope = Scope.NONE,
        appendId = "append-${ref.id}-$version",
    )

    /** o-1 to o-5 at their first versions: positions 1 to 5. */
    private suspend fun appendOrders(): List<AggregateRef> = (1..5).map { idx ->
        orderType.ref("t-1", "o-$idx").also { log.append(orderStream(it, 1)) }
    }

    private fun parking(
        subscription: SubscriptionId,
        ref: AggregateRef,
        fromVersion: Int = 1,
        failedAt: Long = clock.millis(),
    ) = ParkedAggregate.of(subscription, ref, 0, fromVersion = fromVersion, reason = "fail", failedAt = failedAt)

    /** Failed two hours ago: its retry is due. */
    private fun dueParking(subscription: SubscriptionId, ref: AggregateRef, fromVersion: Int = 1) =
        parking(subscription, ref, fromVersion, failedAt = clock.millis() - 2.hours.inWholeMilliseconds)

    /** The shared subscription: it reads from the end when nothing says where, and records what it handles. */
    private fun shared(members: List<String> = listOf(ON_A, ON_B, ON_C)) = Subscription.saga(
        name = SHARED,
        filter = SubscriptionFilter(sales, setOf("order")),
        startFrom = StartFrom.END,
        memberNames = members,
    ) { entry ->
        val position = entry.position!!.sequence
        if (position == holdAt.get()) {
            held.complete(Unit)
            release.await()
        }
        check(position != failAt.get()) { "The handler fails at $position." }
        handled += position
        HandledEntry.NOTHING
    }

    private fun runtime(
        members: List<String> = listOf(ON_A, ON_B, ON_C),
        starts: Map<SubscriptionId, SubscriptionStart> = emptyMap(),
        maxInFlight: Int = SubscriptionOptions().maxInFlight,
    ) = SubscriptionRuntime(
        group,
        log,
        checkpoints,
        watched,
        listOf(shared(members)),
        SubscriptionOptions(
            checkpointInterval = 20.milliseconds,
            parked = ParkedRetryOptions(ParkedRetrySpec(initialBackoff = 1.hours), scanInterval = 5.milliseconds),
            starts = starts,
            maxInFlight = maxInFlight,
        ),
        clock,
    ).also { runtimes += it }

    private suspend fun park(entry: ParkedAggregate): Boolean = ParkedAggregates(ledger).park(entry).changed

    /** Waits until [runtime]'s shared subscription came past [position]: what it passed and did not handle is held. */
    private suspend fun passed(runtime: SubscriptionRuntime, position: Long) =
        eventually(BOUND) { (runtime.progress(SHARED, 1) ?: 0L) >= position }

    @Test
    fun `a handler moved into a shared subscription with a checkpoint leaves it its parked aggregate (#8841)`(): Unit =
        runBlocking {
            val refs = appendOrders()
            // onA and onB already share the subscription, which read the partition to its end; onC stood alone at 2.
            checkpoints.saveAll(group, listOf(Checkpoint.of(SHARED, 0, 5L), Checkpoint.of(ON_C, 0, 2L)))
            park(parking(onCId, refs[1]))
            log.append(orderStream(refs[1], 2))

            val runtime = runtime()
            runtime.start(setOf(0))
            passed(runtime, 6L)

            // o-2's second commit waits for the retry of its first.
            handled.assert().doesNotContain(6L)
            ledger.parked(sharedId, refs[1])?.fromVersion.assert().isEqualTo(1)
            ledger.parked(onCId, refs[1]).assert().isNull()
        }

    @Test
    fun `an operator start override says where the subscription reads from, not what is parked (#8841)`(): Unit =
        runBlocking {
            val refs = appendOrders()
            // onA and onB stand alone at 1 and at 3, and onA holds o-1; both move into a new shared subscription.
            checkpoints.saveAll(group, listOf(Checkpoint.of(ON_A, 0, 1L), Checkpoint.of(ON_B, 0, 3L)))
            park(parking(onAId, refs[0]))

            val runtime = runtime(listOf(ON_A, ON_B), mapOf(sharedId to SubscriptionStart.End))
            runtime.start(setOf(0))

            ledger.parked(sharedId, refs[0])?.fromVersion.assert().isEqualTo(1)
            ledger.parked(onAId, refs[0]).assert().isNull()
            checkpoints.loadCheckpoint(group, SHARED, 0)?.position.assert().isEqualTo(5L)
        }

    @Test
    fun `an entry a node of the release before parks under the member name is taken at the next start`(): Unit =
        runBlocking {
            val refs = appendOrders()
            // onC stands alone at 5 and moves in: the shared subscription's first start takes it over there.
            checkpoints.saveAll(group, listOf(Checkpoint.of(ON_C, 0, 5L)))
            runtime().apply { start(setOf(0)) }.stop()
            checkpoints.loadCheckpoint(group, SHARED, 0)?.position.assert().isEqualTo(5L)

            // Meanwhile a node of the release before, which still runs onC alone, parks o-2 under onC's name.
            park(parking(onCId, refs[1]))
            log.append(orderStream(refs[1], 2))
            val runtime = runtime()
            runtime.start(setOf(0))
            passed(runtime, 6L)

            handled.assert().doesNotContain(6L)
            ledger.parked(sharedId, refs[1]).assert().isNotNull()
            ledger.parked(onCId, refs[1]).assert().isNull()
        }

    @Test
    fun `an entry parked under the member name while the partition runs is taken by a scan`(): Unit = runBlocking {
        val refs = appendOrders()
        checkpoints.saveAll(group, listOf(Checkpoint.of(SHARED, 0, 5L)))
        val runtime = runtime()
        runtime.start(setOf(0))

        // A node of the release before takes a rejection receipt of onC's command and parks o-2 under onC's name.
        park(parking(onCId, refs[1]))
        // A scan took it over, then told the worker and scheduled its retry.
        eventually(BOUND) { ledger.parked(sharedId, refs[1])?.nextAttemptAt != null }
        ledger.parked(onCId, refs[1]).assert().isNull()
        log.append(orderStream(refs[1], 2))
        passed(runtime, 6L)

        handled.assert().doesNotContain(6L)
    }

    @Test
    fun `an adopted entry is retried under the shared name, its later commit after it`(): Unit = runBlocking {
        val refs = appendOrders()
        checkpoints.saveAll(group, listOf(Checkpoint.of(SHARED, 0, 5L), Checkpoint.of(ON_C, 0, 2L)))
        park(parking(onCId, refs[1]))
        log.append(orderStream(refs[1], 2))
        val runtime = runtime()
        runtime.start(setOf(0))
        passed(runtime, 6L)

        // Its first backoff, from when it was taken over: a millisecond after the member's failure, on this clock.
        clock.advance(1.hours + 1.milliseconds)
        eventually(BOUND) { ledger.parked(sharedId, refs[1]) == null }

        handled.assert().containsExactly(2L, 6L)
        ledger.parked(onCId, refs[1]).assert().isNull()
    }

    @Test
    fun `a skip of an adopted parking should not discard what the shared subscription has not read yet`(): Unit =
        runBlocking {
            val refs = appendOrders()
            log.append(orderStream(refs[1], 2))
            // onC parked o-2 and held its second commit (position 6) back; onA and onB have not come to that one.
            checkpoints.saveAll(
                group,
                listOf(Checkpoint.of(ON_A, 0, 2L), Checkpoint.of(ON_B, 0, 2L), Checkpoint.of(ON_C, 0, 6L)),
            )
            park(parking(onCId, refs[1]).copyWith(heldThrough = 6L))
            // One entry in flight, and that one waits: the shared subscription, from 2 on, reads no further than 3.
            holdAt.set(3L)
            val runtime = runtime(maxInFlight = 1)
            runtime.start(setOf(0))
            held.within()
            ledger.parked(onCId, refs[1]).assert().isNull()
            ledger.parked(sharedId, refs[1])!!.heldThrough.assert().isNull()

            runtime.skip(SHARED, refs[1]).assert().isTrue()
            ledger.row(sharedId, refs[1])!!.skipped.assert().isEqualTo(SkippedRange.of(1, 2))
            release.complete(Unit)

            // o-2's first commit is skipped, and its second is handled, which onA and onB never did.
            eventually(BOUND) { 6L in handled }
            handled.assert().containsExactly(3L, 4L, 5L, 6L)
        }

    @Test
    fun `a skip of a parking with a covered version beyond the cursor should wait until the shared subscription reads it`():
        Unit = runBlocking {
        val refs = appendOrders()
        log.append(orderStream(refs[1], 2))
        log.append(orderStream(refs[1], 3))
        // Shared subscription starts from position 2 (past v1 at 2, below v2 at 6 and covered v3 at 7).
        checkpoints.saveAll(group, listOf(Checkpoint.of(SHARED, 0, 2L)))
        val covered = AwaitedReceipts.of(
            version = 1,
            retries = 0,
            automatic = false,
            commands = emptySet(),
            coveredVersions = setOf(3),
        )
        park(parking(sharedId, refs[1], fromVersion = 1).copyWith(awaited = covered, request = LedgerRequest.SKIP))

        // Hold position 3 with maxInFlight = 1 so the cursor stays at 3 (past v1 at 2, below covered v3 at 7).
        holdAt.set(3L)
        val runtime = runtime(maxInFlight = 1)
        runtime.start(setOf(0))
        held.within()

        // Direct skip refuses while cursor < sequence(v3), and the pending SKIP request stays unclaimed.
        runtime.skip(SHARED, refs[1]).assert().isFalse()
        ledger.parked(sharedId, refs[1])!!.let {
            it.parked.assert().isTrue()
            it.skipped.assert().isNull()
            it.request.assert().isEqualTo(LedgerRequest.SKIP)
        }

        // Once the cursor advances through covered v3 (position 7), the pending SKIP request runs and discards [1, 7].
        release.complete(Unit)
        eventually(BOUND) { ledger.row(sharedId, refs[1])?.parked == false }
        ledger.row(sharedId, refs[1])!!.let {
            it.skipped.assert().isEqualTo(SkippedRange.of(1, 7))
            it.awaited!!.skippedVersions.assert().isEqualTo(setOf(1, 3))
        }
        handled.assert().containsExactly(3L, 4L, 5L)
    }

    @Test
    fun `a parking taken over leaves behind what was skipped for the member and how far it was held back`() {
        val awaited = AwaitedReceipts.of(
            version = 2,
            retries = 1,
            automatic = true,
            commands = setOf("c-9"),
            skippedVersions = setOf(1),
        )
        val member = parking(onCId, orderType.ref("t-1", "o-1"), fromVersion = 3).copyWith(
            skipped = SkippedRange.of(1, 1),
            heldThrough = 6L,
            awaited = awaited,
        )

        member.takenOverBy(sharedId, clock).let {
            it.subscription.assert().isEqualTo(sharedId)
            it.fromVersion.assert().isEqualTo(3)
            it.skipped.assert().isNull()
            it.heldThrough.assert().isNull()
            // What it awaits is the shared subscription's now: a rejection of it parks the aggregate there.
            it.awaited.assert().isEqualTo(awaited.copyWith(skippedVersions = emptySet()))
        }
        member.copyWith(awaited = awaited.copyWith(commands = emptySet())).takenOverBy(sharedId, clock)
            .awaited.assert().isNull()
    }

    @Test
    fun `an adopted entry earlier than the shared subscription's own parks the aggregate from its version`(): Unit =
        runBlocking {
            val refs = appendOrders()
            log.append(orderStream(refs[1], 2))
            checkpoints.saveAll(group, listOf(Checkpoint.of(SHARED, 0, 6L)))
            park(parking(sharedId, refs[1], fromVersion = 2))
            park(parking(onCId, refs[1], fromVersion = 1))

            runtime().start(setOf(0))

            ledger.parked(sharedId, refs[1])?.fromVersion.assert().isEqualTo(1)
            ledger.parked(onCId, refs[1]).assert().isNull()
        }

    @Test
    fun `an adoption a crash cut between its park and its resolve converges on one entry at the next start`(): Unit =
        runBlocking {
            val refs = appendOrders()
            checkpoints.saveAll(group, listOf(Checkpoint.of(SHARED, 0, 5L)))
            // The park under the shared name was written; the resolve under onC's was not.
            val standing = parking(sharedId, refs[1])
            park(standing)
            park(parking(onCId, refs[1]))

            runtime().start(setOf(0))

            ledger.list(sharedId).map { it.ref to it.fromVersion }.assert().containsExactly(refs[1] to 1)
            ledger.parked(sharedId, refs[1])!!.parkingId.assert().isEqualTo(standing.parkingId)
            ledger.list(onCId).assert().isEmpty()
        }

    @Test
    fun `#11187 an entry adopted again once the shared one was resolved is another parking, made later`(): Unit =
        runBlocking {
            val ref = orderType.ref("t-1", "o-1")
            // The member's node parked it by a clock ahead of this one's.
            val member = parking(onCId, ref, failedAt = clock.millis() + 50)
            park(member)
            val former = FormerMemberEntries({ group }, watched, clock)
            beforeMemberResolve.set { error("The ledger is unavailable.") }
            runCatching { former.adopt(shared(), listOf(0)) { null } }.exceptionOrNull()
                .assert().isInstanceOf(IllegalStateException::class.java)

            // Adopted, the member's entry left where it is.
            val first = ledger.parked(sharedId, ref)!!
            first.parkingId.assert().isNotEqualTo(member.parkingId)
            first.failedAt.assert().isEqualTo(member.failedAt + 1)
            ledger.parked(onCId, ref).assert().isEqualTo(member)

            // The shared subscription resolves its own before the next scan adopts the member's again.
            ParkedAggregates(ledger).resolve(first.token).changed.assert().isTrue()
            clock.advance(1.seconds)
            former.adopt(shared(), listOf(0)).assert().isEqualTo(mapOf(ON_C to 1))

            // The ops context, which recorded the first as resolved, takes neither its id nor an earlier time.
            val again = ledger.parked(sharedId, ref)!!
            listOf(member.parkingId, first.parkingId).assert().doesNotContain(again.parkingId)
            again.failedAt.assert().isEqualTo(clock.millis()).isGreaterThan(first.failedAt)
            again.fromVersion.assert().isEqualTo(1)
            ledger.parked(onCId, ref).assert().isNull()
        }

    @Test
    fun `a scan leaves an aggregate the shared subscription retries to a later scan and does not wait for it`(): Unit =
        runBlocking {
            val refs = appendOrders()
            log.append(orderStream(refs[1], 2))
            checkpoints.saveAll(group, listOf(Checkpoint.of(SHARED, 0, 6L)))
            // The shared subscription parked o-2 from its second version (position 6); its retry is due.
            park(dueParking(sharedId, refs[1], fromVersion = 2))
            holdAt.set(6L)
            runtime().start(setOf(0))
            held.within()

            // While that retry runs, a node of the release before parks o-2 under onC's name from its first version,
            park(parking(onCId, refs[1]))
            memberRead.within()
            // and o-4's retry falls due: a scan runs it while o-2's still runs, and leaves o-2's entry where it is.
            park(dueParking(sharedId, refs[3]))
            eventually(BOUND) { 4L in handled }
            ledger.parked(onCId, refs[1]).assert().isNotNull()
            release.complete(Unit)

            // The retry resolved o-2's entry; a later scan takes onC's: o-2 stays parked from its first version.
            eventually(BOUND) {
                ledger.parked(onCId, refs[1]) == null && ledger.parked(sharedId, refs[1])?.fromVersion == 1
            }
        }

    @Test
    fun `an entry a scan left while the shared subscription retried its aggregate is taken after a failed retry`(): Unit =
        runBlocking {
            val refs = appendOrders()
            log.append(orderStream(refs[1], 2))
            checkpoints.saveAll(group, listOf(Checkpoint.of(SHARED, 0, 6L)))
            // The shared subscription parked o-2 from its second version (position 6); its retry is due.
            park(dueParking(sharedId, refs[1], fromVersion = 2))
            holdAt.set(6L)
            failAt.set(6L)
            runtime().start(setOf(0))
            held.within()

            // While that retry runs, a node of the release before parks o-2 under onC's name from its first version,
            park(parking(onCId, refs[1]))
            memberRead.within()
            release.complete(Unit)

            // The retry failed, o-2 stays parked; a later scan takes onC's entry: o-2 is parked from its first version.
            eventually(BOUND) {
                ledger.parked(onCId, refs[1]) == null && ledger.parked(sharedId, refs[1])?.fromVersion == 1
            }
            handled.assert().doesNotContain(6L)
        }

    @Test
    fun `a park under the member name between an adoption's read and its resolve stays for a later run`(): Unit =
        runBlocking {
            val refs = appendOrders()
            log.append(orderStream(refs[1], 2))
            checkpoints.saveAll(group, listOf(Checkpoint.of(SHARED, 0, 6L)))
            // onC parked o-2 from its second version. While the start takes it, a node of the release before parks o-2
            // under onC's name from its first version, a later failure.
            park(parking(onCId, refs[1], fromVersion = 2))
            beforeMemberResolve.set {
                park(parking(onCId, refs[1], fromVersion = 1, failedAt = clock.millis() + 1))
            }
            runtime().start(setOf(0))

            // The start's resolve named the parking it took, so the earlier one stayed, and a scan takes it.
            eventually(BOUND) {
                ledger.parked(onCId, refs[1]) == null && ledger.parked(sharedId, refs[1])?.fromVersion == 1
            }
        }

    @Test
    fun `a scan tells the worker of an entry it adopted though no retry permit is free`(): Unit = runBlocking {
        val refs = appendOrders()
        checkpoints.saveAll(group, listOf(Checkpoint.of(SHARED, 0, 5L)))
        // The one retry permit is taken by a retry of o-3 that waits.
        park(dueParking(sharedId, refs[2]))
        holdAt.set(3L)
        val runtime = runtime(maxInFlight = 1)
        runtime.start(setOf(0))
        held.within()

        // o-2 is parked under onC's name: the scan that takes it tells the worker. Its retry, due its backoff after
        // that, no scan can run.
        park(dueParking(onCId, refs[1]))
        eventually(BOUND) { ledger.parked(onCId, refs[1]) == null }
        clock.advance(1.hours + 1.milliseconds)
        log.append(orderStream(refs[1], 2))
        passed(runtime, 6L)

        handled.assert().doesNotContain(6L)
        release.complete(Unit)
    }

    @Test
    fun `an adoption a scan fails to make leaves the scan's retries running`(): Unit = runBlocking {
        val refs = appendOrders()
        checkpoints.saveAll(group, listOf(Checkpoint.of(SHARED, 0, 5L)))
        runtime().start(setOf(0))
        refusingMemberReads.set(true)

        // o-3's retry is due: a scan runs it although every adoption of onC's entries fails.
        park(dueParking(sharedId, refs[2]))
        eventually(BOUND) { ledger.parked(sharedId, refs[2]) == null }

        handled.assert().containsExactly(3L)
    }

    @Test
    fun `a shared subscription none of whose members has a checkpoint starts where it says`(): Unit = runBlocking {
        val refs = appendOrders()
        val runtime = runtime()
        runtime.start(setOf(0))
        log.append(orderStream(refs[1], 2))
        passed(runtime, 6L)

        // It reads from the end: o-1 to o-5's first commits came before it.
        handled.assert().containsExactly(6L)
    }

    @Test
    fun `an adoption reads every page of the entries a member left`(): Unit = runBlocking {
        val refs = (1..FailureLedger.DEFAULT_PAGE + 1).map { orderType.ref("t-1", "p-$it") }
        refs.forEach { park(parking(onCId, it)) }

        val adopted = FormerMemberEntries({ group }, ledger, clock).adopt(shared(), listOf(0))

        adopted.assert().isEqualTo(mapOf(ON_C to refs.size))
        refs.filter { ledger.parked(sharedId, it) == null }.assert().isEmpty()
        ledger.list(onCId).assert().isEmpty()
    }

    @Test
    fun `an adoption over no partition reads nothing`(): Unit = runBlocking {
        park(parking(onCId, orderType.ref("t-1", "o-1")))
        refusingMemberReads.set(true)

        FormerMemberEntries({ group }, watched, clock).adopt(shared(), emptyList()).assert().isEmpty()
        ledger.list(sharedId).assert().isEmpty()
    }

    @Test
    fun `a scan's adoption passes a cancellation on, not as a failure to retry`(): Unit = runBlocking {
        val stopping = object : FailureLedger by ledger {
            override suspend fun parkedSubscriptions(subscriptions: Collection<SubscriptionId>): Set<SubscriptionId> =
                throw CancellationException("The scan is stopped.")

            override suspend fun due(
                subscription: SubscriptionId,
                partitions: Collection<Int>,
                now: Long,
                after: DueCursor?,
                limit: Int,
            ): List<ParkedAggregate> = throw CancellationException("The scan is stopped.")
        }

        val thrown = runCatching {
            FormerMemberEntries({ group }, stopping, clock).adopt(shared(), listOf(0)) { null }
        }

        thrown.exceptionOrNull().assert().isInstanceOf(CancellationException::class.java)
    }

    @Test
    fun `a scan whose read of the ledger fails leaves the entry to the next scan`(): Unit = runBlocking {
        val refs = appendOrders()
        checkpoints.saveAll(group, listOf(Checkpoint.of(SHARED, 0, 5L)))
        runtime().start(setOf(0))
        refusingSharedReads.set(true)
        park(dueParking(sharedId, refs[2]))
        sharedRefused.within()
        handled.assert().isEmpty()

        // The ledger reads again: a later scan runs o-3's retry.
        refusingSharedReads.set(false)
        eventually(BOUND) { ledger.parked(sharedId, refs[2]) == null }
        handled.assert().containsExactly(3L)
    }

    @Test
    fun `a claimed scan skip naming its parking does not erase an earlier member entry merged at equal failedAt (#8988)`():
        Unit = runBlocking {
        val refs = appendOrders()
        log.append(orderStream(refs[1], 2))
        checkpoints.saveAll(group, listOf(Checkpoint.of(SHARED, 0, 6L)))
        val sameTime = clock.millis()
        val existing = parking(sharedId, refs[1], fromVersion = 2, failedAt = sameTime)
        park(existing)
        ParkedAggregates(ledger).request(existing.token, LedgerRequest.SKIP).afterOrNull!!

        // Right before the claimed scan skip resolves the shared entry, adopt an earlier member entry at the same ms.
        val merged = CompletableDeferred<Unit>()
        beforeSharedResolve.set {
            park(parking(onCId, refs[1], fromVersion = 1, failedAt = sameTime))
            FormerMemberEntries({ group }, ledger, clock).adopt(shared(), listOf(0))
            merged.complete(Unit)
        }

        runtime().start(setOf(0))
        merged.within()

        // The merged earlier entry has a fresh parkingId and no request, so the claimed skip of existing leaves it.
        eventually(BOUND) { ledger.parked(sharedId, refs[1])?.nextAttemptAt != null }
        val standing = ledger.parked(sharedId, refs[1])!!
        standing.fromVersion.assert().isEqualTo(1)
        standing.failedAt.assert().isEqualTo(sameTime + 1)
        standing.parkingId.assert().isNotEqualTo(existing.parkingId)
        standing.request.assert().isNull()
    }

    @Test
    fun `a concurrent retry does not erase an earlier entry merged with the same failure time (#8988)`(): Unit =
        runBlocking {
            val refs = appendOrders()
            log.append(orderStream(refs[1], 2))
            checkpoints.saveAll(group, listOf(Checkpoint.of(SHARED, 0, 6L)))
            val sameTime = clock.millis() - 2.hours.inWholeMilliseconds
            val existing = parking(sharedId, refs[1], fromVersion = 2, failedAt = sameTime)
            park(existing)
            holdAt.set(6L)
            runtime().start(setOf(0))
            held.within()

            // While the retry of fromVersion = 2 runs, merge an earlier entry with the exact same failedAt.
            park(parking(sharedId, refs[1], fromVersion = 1, failedAt = sameTime)).assert().isTrue()
            release.complete(Unit)

            // The retry's resolve named existing's token; the merged entry has a fresh parkingId and must stay parked!
            eventually(BOUND) { 6L in handled }
            val standing = ledger.parked(sharedId, refs[1])!!
            standing.fromVersion.assert().isEqualTo(1)
            standing.failedAt.assert().isEqualTo(sameTime + 1)
            standing.parkingId.assert().isNotEqualTo(existing.parkingId)
        }

    @Test
    fun `an adopted claimed request keeps its claim TTL and is not run twice before it lapses (#8961)`(): Unit =
        runBlocking {
            val refs = appendOrders()
            checkpoints.saveAll(group, listOf(Checkpoint.of(SHARED, 0, 5L)))
            val until = clock.millis() + 2.minutes.inWholeMilliseconds
            // A previous owner claimed an operator RETRY request on the member's entry until `until`.
            park(
                parking(onCId, refs[1]).copyWith(
                    request = LedgerRequest.RETRY,
                    nextAttemptAt = until,
                ),
            )

            runtime().start(setOf(0))

            // Adopted into sharedId with claim TTL intact: scans before `until` must not run the retry again.
            eventually(BOUND) { ledger.parked(onCId, refs[1]) == null }
            val adopted = ledger.parked(sharedId, refs[1])!!
            adopted.request.assert().isEqualTo(LedgerRequest.RETRY)
            adopted.nextAttemptAt.assert().isEqualTo(until)
            clock.advance(1.minutes)
            handled.assert().isEmpty()

            // Once the claim TTL lapses, the shared owner runs the retry and settles the entry.
            clock.advance(1.minutes)
            eventually(BOUND) { ledger.parked(sharedId, refs[1]) == null }
            handled.assert().containsExactly(2L)
        }

    @Test
    fun `adopting a member entry into an existing equal or earlier shared entry preserves request, mark, and spec (#8961)`():
        Unit = runBlocking {
        val refs = appendOrders()
        log.append(orderStream(refs[1], 2))
        checkpoints.saveAll(group, listOf(Checkpoint.of(SHARED, 0, 6L)))
        val customSpec = ParkedRetrySpec(maxRetries = 5, initialBackoff = 10.minutes, claimTtl = 3.minutes)
        // Shared already parks o-2 at version 1, scheduled at NEVER, with no operator metadata.
        val existing = parking(sharedId, refs[1], fromVersion = 1)
        park(existing)
        ParkedAggregates(ledger).schedule(existing.tokenAsRead, ParkedAggregate.NEVER).afterOrNull!!
        // Member parks o-2 at version 2 with operator SKIP request, UNRECOVERABLE mark, and custom retrySpec.
        park(
            parking(onCId, refs[1], fromVersion = 2).copyWith(
                recoverable = Recoverable.UNRECOVERABLE,
                retrySpec = customSpec,
                request = LedgerRequest.SKIP,
            ),
        )

        val adopted = FormerMemberEntries({ group }, ledger, clock).adopt(shared(), listOf(0))

        adopted.assert().isEqualTo(mapOf(ON_C to 1))
        ledger.parked(onCId, refs[1]).assert().isNull()
        val standing = ledger.parked(sharedId, refs[1])!!
        standing.fromVersion.assert().isEqualTo(1)
        standing.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
        standing.retrySpec.assert().isEqualTo(customSpec)
        standing.request.assert().isEqualTo(LedgerRequest.SKIP)
        standing.nextAttemptAt.assert().isNull()
    }

    @Test
    fun `adopting an earlier member entry keeps its claimed request, unknownRequest, mark, and spec (#8961)`(): Unit =
        runBlocking {
            val refs = appendOrders()
            log.append(orderStream(refs[1], 2))
            val customSpec = ParkedRetrySpec(maxRetries = 5, initialBackoff = 10.minutes, claimTtl = 3.minutes)
            val until = clock.millis() + 2.minutes.inWholeMilliseconds

            // Earlier member entry with claimed RETRY, UNRECOVERABLE, and retrySpec replaces later shared entry.
            park(parking(sharedId, refs[1], fromVersion = 2))
            park(
                parking(onCId, refs[1], fromVersion = 1).copyWith(
                    request = LedgerRequest.RETRY,
                    nextAttemptAt = until,
                    recoverable = Recoverable.UNRECOVERABLE,
                    retrySpec = customSpec,
                ),
            )
            FormerMemberEntries({ group }, ledger, clock).adopt(shared(), listOf(0))
            val standing = ledger.parked(sharedId, refs[1])!!
            standing.fromVersion.assert().isEqualTo(1)
            standing.request.assert().isEqualTo(LedgerRequest.RETRY)
            standing.nextAttemptAt.assert().isEqualTo(until)
            standing.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
            standing.retrySpec.assert().isEqualTo(customSpec)

            // Unknown future request and its claim TTL survive adoption into an existing shared entry.
            park(parking(sharedId, refs[2], fromVersion = 1))
            park(
                parking(onCId, refs[2], fromVersion = 2).copyWith(
                    unknownRequest = "later-op",
                    nextAttemptAt = until,
                ),
            )
            FormerMemberEntries({ group }, ledger, clock).adopt(shared(), listOf(0))
            val withUnknown = ledger.parked(sharedId, refs[2])!!
            withUnknown.request.assert().isNull()
            withUnknown.unknownRequest.assert().isEqualTo("later-op")
            withUnknown.nextAttemptAt.assert().isEqualTo(until)
        }

    @Test
    fun `adopting conflicting operator state keeps the standing entry and reports each dropped field (#8961)`(): Unit =
        runBlocking {
            val refs = appendOrders()
            val specShared = ParkedRetrySpec(maxRetries = 3, initialBackoff = 1.minutes, claimTtl = 2.minutes)
            val specMember = ParkedRetrySpec(maxRetries = 7, initialBackoff = 5.minutes, claimTtl = 4.minutes)
            park(
                parking(sharedId, refs[1], fromVersion = 1).copyWith(
                    request = LedgerRequest.RETRY,
                    recoverable = Recoverable.RECOVERABLE,
                    retrySpec = specShared,
                ),
            )
            val conflicting = parking(onCId, refs[1], fromVersion = 2).copyWith(
                request = LedgerRequest.SKIP,
                recoverable = Recoverable.UNRECOVERABLE,
                retrySpec = specMember,
            )
            park(conflicting)

            FormerMemberEntries({ group }, ledger, clock).adopt(shared(), listOf(0))
            val standing = ledger.parked(sharedId, refs[1])!!
            standing.request.assert().isEqualTo(LedgerRequest.RETRY)
            standing.recoverable.assert().isEqualTo(Recoverable.RECOVERABLE)
            standing.retrySpec.assert().isEqualTo(specShared)

            droppedAdoptedState(conflicting, standing).assert().containsExactly(
                "request=SKIP (kept RETRY)",
                "recoverable=UNRECOVERABLE (kept RECOVERABLE)",
                "retrySpec=$specMember (kept $specShared)",
            )
            // Identical operator state (for example idempotent re-adoption) reports nothing dropped.
            droppedAdoptedState(standing.copyWith(subscription = onCId), standing).assert().isEmpty()
            // Each individual operator field triggers hasOperatorState().
            val plain = parking(onCId, refs[1])
            plain.hasOperatorState().assert().isFalse()
            plain.copyWith(request = LedgerRequest.RETRY).hasOperatorState().assert().isTrue()
            plain.copyWith(unknownRequest = "later-op").hasOperatorState().assert().isTrue()
            plain.copyWith(recoverable = Recoverable.UNRECOVERABLE).hasOperatorState().assert().isTrue()
            plain.copyWith(retrySpec = specMember).hasOperatorState().assert().isTrue()
            // Unknown request dropped against absent or known standing request.
            droppedAdoptedState(
                parking(onCId, refs[1]).copyWith(unknownRequest = "later-op"),
                parking(sharedId, refs[1]),
            ).assert().containsExactly("request=later-op (kept none)")
            droppedAdoptedState(
                parking(onCId, refs[1]).copyWith(request = LedgerRequest.SKIP),
                parking(sharedId, refs[1]).copyWith(unknownRequest = "later-op"),
            ).assert().containsExactly("request=SKIP (kept later-op)")
        }

    private companion object {
        const val SHARED = "OrderSaga.stock"
        const val ON_A = "OrderSaga.onA"
        const val ON_B = "OrderSaga.onB"
        const val ON_C = "OrderSaga.onC"

        /**
         * The bound of every wait here: one no correct run reaches, even on a loaded machine. It only turns a wait that
         * never ends into a failure; no row passes or fails by how long something took.
         */
        val BOUND = 60.seconds
    }
}
