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

package me.ahoo.wow.spring.boot

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.schedule.ScheduleContext
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.ClusterOptions
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.ServiceNodeOptions
import me.ahoo.wow.runtime.subscription.RetryPolicy
import me.ahoo.wow.runtime.subscription.SubscriptionOptions
import me.ahoo.wow.runtime.timer.TimerOptions
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.reservation.ReservationHold
import me.ahoo.wow.spi.reservation.ReservationRow
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.StoreProvider
import me.ahoo.wow.spi.store.StoreResources
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerOutcomes
import me.ahoo.wow.spi.timer.TimerStatus
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.ServiceLoader
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What a timer's command does where its target already holds its request, on a real backend and two whole nodes of one
 * service: a repeat of its own source commit is answered as before, and a request held from another source commit parks
 * that target alone, naming both commits, whichever node owns it. A saga's command meets the same conflict, which parks
 * the aggregate whose commit the saga handles.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class ScheduledSourceCommitSpec {
    private class Member(val node: ServiceNode, val store: Store, val decided: CopyOnWriteArrayList<String>)

    /** A context, and a service, of this run alone: the database may be another test's too. */
    private val context = "seating_" + UUID.randomUUID().toString().replace("-", "").take(SUFFIX)
    private val service = "$context-service"
    private val domain = SeatPlanDomain(context)
    private val channel = LoopbackClusterChannel()
    private val members = ArrayList<Member>()
    private val parkedSends = SubscriptionId(context, TimerOptions.PARKED_SUBSCRIPTION)

    /** A store of its own for each node, over the one database. */
    protected abstract fun openStore(): Store

    /** A store of [type] over [resource], the client or data source of its database, opened as the host opens one. */
    protected fun storeOf(type: String, resource: Any, options: Map<String, String> = emptyMap()): Store =
        ServiceLoader.load(StoreProvider::class.java).first { it.type == type }.open(
            StoreConfig.of("main", type, options = options, resources = StoreResources.of(mapOf("data" to resource))),
        )

    /** Closes what [openStore] opened its stores over, once both nodes stopped. */
    protected abstract fun closeDatabase()

    private val backends: ContextBackends get() = members.first().node.context(context).backends
    private val log get() = backends.log
    private val timers get() = checkNotNull(backends.timers)

    private fun member(name: String): Member {
        val store = openStore()
        val opened = ContextBackends.of(
            log = store.log(context, SeatPlanDomain.PARTITIONS),
            checkpoints = store.checkpoints,
            leases = store.leases,
            ledger = store.ledger,
            snapshots = null,
            reservations = store.reservations,
            timers = store.timers(context, SeatPlanDomain.PARTITIONS),
        )
        store.createSchemas()
        val decided = CopyOnWriteArrayList<String>()
        val node = ServiceNode(
            service,
            name,
            "$name.internal:9090",
            listOf(domain.planModel, domain.seatModel(decided, reserving = true)),
            domain.manifest(service),
            BackendFactory { opened },
            channel,
            options = NODE_OPTIONS,
            subscriptions = SubscriptionBindings(mapOf(context to listOf(domain.saga()))),
        )
        channel.bind(node.address, node.forwardHandler)
        return Member(node, store, decided)
    }

    @BeforeAll
    fun start(): Unit = runBlocking {
        listOf("node-1", "node-2").forEach { name ->
            members += member(name).also { it.node.start() }
        }
        // Each owns some partitions, and the first forwards to the second what the second owns.
        eventually {
            val (one, two) = members.map { it.node.context(context).ownership }
            one.owned.isNotEmpty() && two.owned.isNotEmpty() &&
                one.owned.size + two.owned.size == SeatPlanDomain.PARTITIONS &&
                two.owned.all { one.forwardTarget(it)?.node == "node-2" }
        }
    }

    @AfterAll
    fun stop(): Unit = runBlocking {
        members.forEach { it.node.stop() }
        members.forEach { it.store.close() }
        closeDatabase()
    }

    private suspend fun eventually(condition: suspend () -> Boolean) = withTimeout(60.seconds) {
        while (!condition()) {
            delay(20.milliseconds)
        }
    }

    /** An aggregate of [type] named after [name] whose partition [member] owns. */
    private fun owned(member: Member, type: AggregateType, name: String): AggregateRef {
        val partitions = member.node.context(context).ownership.owned
        return generateSequence(0) { it + 1 }.take(CANDIDATES)
            .map { type.ref(SeatPlanDomain.TENANT, "$name-$it") }
            .first { Partitioner.partitionOf(it, SeatPlanDomain.PARTITIONS) in partitions }
    }

    private fun seat(id: String) = domain.seat.ref(SeatPlanDomain.TENANT, id)

    /** The timer [name], a plan's of its own, that books [target] and says the commit [source] set it. */
    private fun timer(name: String, target: AggregateRef, source: String, seatName: String = target.id): Timer =
        domain.timer(domain.plan.ref(SeatPlanDomain.TENANT, "plan-$name"), name, target, source, seatName)

    /**
     * Books [target]; from a [source], as a timer does, its request id the command's id too: forwarded to the seat's
     * owner, it would lose its source otherwise.
     */
    private suspend fun book(target: AggregateRef, requestId: String, source: String?): CommandResult =
        members.first().node.context(context).run {
            coordinator.execute(
                models.first { it.type == domain.seat },
                Command(
                    if (source != null) requestId else "c-$requestId",
                    requestId,
                    target,
                    BookSeat(target.id),
                    headers = if (source != null) {
                        ScheduleContext.of("booked-before", "book", 1, 0).headers()
                    } else {
                        emptyMap()
                    },
                    wait = WaitPlan.COMMITTED,
                    sourceAppendId = source,
                ),
            )
        }

    /** The row of [timer] once its firing ended, fired or parked. */
    private suspend fun ended(timer: Timer): Timer {
        eventually { timers.find(timer.owner, timer.key)?.status in ENDED }
        return checkNotNull(timers.find(timer.owner, timer.key))
    }

    private suspend fun fired(timer: Timer): Timer {
        timers.put(timer).assert().isTrue()
        return ended(timer)
    }

    /** Fires [timer] again, as after a node that stopped before it recorded the answer: its row is due once more. */
    private suspend fun firedAgain(timer: Timer): Timer {
        val row = checkNotNull(timers.find(timer.owner, timer.key))
        val due = row.copyWith(
            status = TimerStatus.PENDING,
            dueAt = System.currentTimeMillis(),
            attempts = 0,
            outcome = null,
        )
        timers.settle(listOf(TimerChange.of(row, due))).assert().containsExactly(true)
        return ended(timer)
    }

    private fun Timer.answered(outcome: String) {
        status.assert().describedAs(key).isEqualTo(TimerStatus.FIRED)
        this.outcome.assert().describedAs(key).isEqualTo(outcome)
    }

    private suspend fun parked(target: AggregateRef): ParkedAggregate? = backends.ledger.parked(parkedSends, target)

    /** The entry [timer] is parked by: its target's, or, when that names no seat, the one of its own request. */
    private suspend fun parked(timer: Timer): ParkedAggregate? = parked(
        timer.target.takeIf { it.isAssigned }
            ?: timer.target.type.ref(timer.target.tenantId, "${AggregateRef.UNASSIGNED}/${timer.requestId}"),
    )

    /** [timer] parked at its first attempt, its reason naming the commits [sent] and [stored]. */
    private suspend fun parkedAtOnce(timer: Timer, sent: String, stored: String) {
        timer.status.assert().isEqualTo(TimerStatus.PARKED)
        timer.attempts.assert().isEqualTo(1)
        eventually { parked(timer) != null }
        checkNotNull(parked(timer)).reason.assert().contains("'$sent'", "'$stored'")
    }

    @Test
    fun `a creation that names no seat makes one, however often its timer fires`(): Unit = runBlocking {
        val timer = timer("unnamed", domain.seat.unassigned(SeatPlanDomain.TENANT), SENT, "unnamed")
        fired(timer).answered(TimerOutcomes.COMMITTED)
        firedAgain(timer).answered(TimerOutcomes.DUPLICATE)

        val made = log.findByRequestId(domain.seat, SeatPlanDomain.TENANT, timer.requestId) as EventStreamRecord
        made.sourceAppendId.assert().isEqualTo(SENT)
        log.read(made.ref).toList().assert().hasSize(1)
        parked(timer).assert().isNull()
    }

    /** The control of the tests that find nothing parked for a timer that names no seat: here is where one parks. */
    @Test
    fun `a creation that names no seat and whose request another source committed parks by its own request`(): Unit =
        runBlocking {
            val timer = timer("held-unnamed", domain.seat.unassigned(SeatPlanDomain.TENANT), SENT, "held-unnamed")
            val held = aimed(timer)
            book(held, timer.requestId, STORED).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)

            parkedAtOnce(fired(timer), SENT, STORED)

            checkNotNull(parked(timer)).ref.assert().isEqualTo(seat("(none)/${timer.requestId}"))
            parked(timer.target).assert().isNull()
            log.read(held).toList().single().sourceAppendId.assert().isEqualTo(STORED)
            members.sumOf { member -> member.decided.count { it == held.id } }.assert().isEqualTo(1)
        }

    @Test
    fun `a creation that names no seat and whose request its own source voided is answered as before`(): Unit =
        runBlocking {
            val timer = timer("voided", domain.seat.unassigned(SeatPlanDomain.TENANT), SENT, "voided")
            val aimed = aimed(timer)
            log.voidRequest(aimed, timer.requestId, SENT).assert().isEqualTo(RequestLookup.Voided.of(SENT))

            fired(timer).answered(TimerOutcomes.REJECTED)
            firedAgain(timer).answered(TimerOutcomes.REJECTED)

            parked(timer).assert().isNull()
            log.read(aimed).toList().assert().isEmpty()
        }

    /** A seat the creation of [timer], which names none, may make: where admission looks for what holds its request. */
    private suspend fun aimed(timer: Timer): AggregateRef = seat(
        checkNotNull(
            members.first().node.context(context).creations
                .idOf(domain.seat, SeatPlanDomain.TENANT, timer.requestId),
        ),
    )

    @Test
    fun `a request a key's takeover voided keeps the source of the command that lost it`(): Unit = runBlocking {
        val lost = timer("lost", seat("seat-lost"), SENT, "window")
        answeredOnceTakenOver(lost, lost.target, "window")
    }

    @Test
    fun `a creation that names no seat and lost its key to a takeover is answered as voided, and not parked`(): Unit =
        runBlocking {
            val lost = timer("lost-unnamed", domain.seat.unassigned(SeatPlanDomain.TENANT), SENT, "aisle")
            answeredOnceTakenOver(lost, aimed(lost), "aisle")
        }

    /**
     * A firing of [lost] reserved [name] for [target] and its node stopped before its append. Its hold has expired when
     * another seat's timer, from a source of its own, takes the name over; fired again, [lost] is answered by the void.
     */
    private suspend fun answeredOnceTakenOver(lost: Timer, target: AggregateRef, name: String) {
        val scope = ReservationScope(domain.seat, SeatPlanDomain.TENANT, SeatPlanDomain.NAMES)
        val hold = ReservationHold(
            UUID.randomUUID().toString(),
            target,
            lost.requestId,
            version = 1,
            sourceAppendId = SENT,
            expiresAt = System.currentTimeMillis() - HELD_SINCE,
        )
        checkNotNull(backends.reservations)
            .replace(scope, scope.digestOf(name), null, ReservationRow.first(hold)).assert().isTrue()

        val taker = seat("taker-$name")
        fired(timer("taker-$name", taker, STORED, name)).answered(TimerOutcomes.COMMITTED)
        log.findByRequestId(target, lost.requestId).assert().isEqualTo(RequestLookup.Voided.of(SENT))

        fired(lost).answered(TimerOutcomes.REJECTED)
        firedAgain(lost).answered(TimerOutcomes.REJECTED)
        parked(lost).assert().isNull()
        // No seat was made for it, whichever id an attempt was given.
        log.findByRequestId(domain.seat, SeatPlanDomain.TENANT, lost.requestId).assert()
            .isEqualTo(RequestLookup.Voided.of(SENT))
        log.read(target).toList().assert().isEmpty()
        log.read(taker).toList().single().sourceAppendId.assert().isEqualTo(STORED)
    }

    @Test
    fun `a seat that holds its timer's request from another source parks alone`() = conflict("near", members[0])

    @Test
    fun `a seat another node owns parks its timer as one of the timer's own node does`() = conflict("far", members[1])

    /** A plan of the first node books two seats [owner] owns, one of which holds its request from another source. */
    private fun conflict(name: String, owner: Member): Unit = runBlocking {
        val plan = owned(members[0], domain.plan, "plan-$name")
        val held = owned(owner, domain.seat, "held-$name")
        val free = owned(owner, domain.seat, "free-$name")
        // The same request set the plan before, in a commit its log has lost: its seat's booking is still there.
        val before = domain.timer(plan, SeatPlanDomain.keyOf(held.id), held, STORED)
        book(held, before.requestId, STORED).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)

        val source = set(plan, SetPlan(listOf(held.id, free.id)))

        val conflicting = ended(before)
        conflicting.requestId.assert().isEqualTo(before.requestId)
        conflicting.sourceAppendId.assert().isEqualTo(source)
        parkedAtOnce(conflicting, source, STORED)
        log.read(held).toList().single().sourceAppendId.assert().isEqualTo(STORED)

        ended(domain.timer(plan, SeatPlanDomain.keyOf(free.id), free, source)).answered(TimerOutcomes.COMMITTED)
        log.read(free).toList().single().sourceAppendId.assert().isEqualTo(source)
        parked(free).assert().isNull()
        owner.decided.assert().contains(free.id)
        members.sumOf { member -> member.decided.count { it == held.id } }.assert().isEqualTo(1)
    }

    /** Sets [plan] as [body] says, on the first node, and returns the id of the commit that did. */
    private suspend fun set(plan: AggregateRef, body: SetPlan): String {
        members[0].node.context(context).run {
            coordinator.execute(
                models.first { it.type == domain.plan },
                Command("c-${plan.id}", SeatPlanDomain.setRequestOf(plan), plan, body, wait = WaitPlan.COMMITTED),
            )
        }.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        return log.read(plan).toList().single().appendId
    }

    @Test
    fun `a seat that holds its saga's request from another source parks the plan at once`() =
        sagaConflict("near", members[0])

    @Test
    fun `a seat another node owns parks its saga's plan as one of the saga's own node does`() =
        sagaConflict("far", members[1])

    /** The saga of a plan of the first node books two seats [owner] owns, one of which holds its request from another source. */
    private fun sagaConflict(name: String, owner: Member): Unit = runBlocking {
        val plan = owned(members[0], domain.plan, "saga-plan-$name")
        val held = owned(owner, domain.seat, "saga-held-$name")
        val free = owned(owner, domain.seat, "saga-free-$name")
        book(held, domain.sagaRequestOf(plan, held), STORED).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)

        val source = set(plan, SetPlan(listOf(held.id, free.id), bySaga = true))

        val saga = SubscriptionId(context, SeatPlanDomain.SAGA)
        eventually { backends.ledger.parked(saga, plan) != null }
        checkNotNull(backends.ledger.parked(saga, plan)).run {
            reason.assert().contains("'$source'", "'$STORED'")
            recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
            retries.assert().isEqualTo(0)
        }
        // The booking beside it was settled first, from the same commit.
        log.read(free).toList().single().sourceAppendId.assert().isEqualTo(source)
        log.read(held).toList().single().sourceAppendId.assert().isEqualTo(STORED)
        listOf(held, free).forEach { target ->
            members.sumOf { member -> member.decided.count { it == target.id } }.assert()
                .describedAs(target.id).isEqualTo(1)
        }
    }

    private companion object {
        const val SUFFIX = 12
        const val CANDIDATES = 1_000
        const val HELD_SINCE = 60_000L
        const val SENT = "019a00d8-cc18-7c5e-9b3a-4f1d2e6a8c07"
        const val STORED = "019a00d8-ce80-7c5e-9b3a-4f1d2e6a8c07"
        val ENDED = setOf(TimerStatus.FIRED, TimerStatus.PARKED)

        val NODE_OPTIONS = ServiceNodeOptions(
            cluster = ClusterOptions(
                leaseTtl = 6.seconds,
                renewInterval = 1.seconds,
                memberTtl = 6.seconds,
                heartbeatInterval = 1.seconds,
                reconcileInterval = 200.milliseconds,
                routeRefreshInterval = 200.milliseconds,
                // A node here decides its first command while it is asked: an answer cut short would be sent again.
                forwardTimeout = 10.seconds,
                drainTimeout = 1.seconds,
            ),
            subscription = SubscriptionOptions(
                retry = RetryPolicy(maxAttempts = 3, initialBackoff = 1.milliseconds, maxBackoff = 5.milliseconds),
                checkpointInterval = 20.milliseconds,
            ),
            timers = TimerOptions(pollInterval = 100.milliseconds),
        )
    }
}
