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

package me.ahoo.wow.runtime.schedule

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.toCommandRequest
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.TickJob
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.runtime.admission.CommandValidator
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.node.AdmissionPlugins
import me.ahoo.wow.runtime.node.CommandOutcomeStatus
import me.ahoo.wow.runtime.node.FireTimerRequest
import me.ahoo.wow.runtime.node.PriorTicks
import me.ahoo.wow.runtime.node.RunJobRequest
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.TriggerStatus
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.ReceiveStock
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.SHOP
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.SHOP_SERVICE
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.StockState
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.manifest
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.orderModel
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.stockModel
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.stockType
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.timer.TestClock
import me.ahoo.wow.runtime.timer.TimedBackends
import me.ahoo.wow.runtime.timer.TimerOptions
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Due-slot `run-job` execution as the slot's own `TickJob` (#9026, #8995): deduplication against regular ticks,
 * per-subscription retry of failing handlers, error/rejection/unchanged handling, and claim loss / cancellation safety.
 */
class ManualRunDueSlotTickTest {
    private val channel = LoopbackClusterChannel()
    private val nodes = CopyOnWriteArrayList<ServiceNode>()
    private val gates = CopyOnWriteArrayList<CompletableDeferred<Unit>>()

    @AfterEach
    fun tearDown(): Unit = runBlocking {
        gates.forEach { it.complete(Unit) }
        nodes.forEach { it.stop() }
    }

    private class Counts {
        private val counts = ConcurrentHashMap<String, AtomicInteger>()

        fun get(name: String): Int = counts[name]?.get() ?: 0

        fun handler(name: String, item: String): ProcessorBinding<*> =
            ProcessorBinding.schedule("Jobs", name, PAIR, derives = listOf(ReceiveStock::class.java)) { tick, _ ->
                counts.computeIfAbsent(name) { AtomicInteger() }.incrementAndGet()
                listOf(ReceiveStock(1).toCommandRequest(stockType.ref(tick.tenantId, item)))
            }

        fun pair(): List<ProcessorBinding<*>> = listOf(
            handler("first", "first-item"),
            handler("second", "second-item"),
        )
    }

    private fun node(
        name: String,
        backends: TimedBackends,
        handlers: List<ProcessorBinding<*>>,
        clock: Clock,
        claimTtl: Duration = CLAIM,
        validators: List<CommandValidator> = emptyList(),
    ): ServiceNode = ServiceNode(
        SHOP_SERVICE,
        name,
        "$name.internal:9090",
        listOf(orderModel(), stockModel()),
        manifest(),
        backends,
        channel,
        clock = clock,
        options = fastNodeOptions().copyWith(
            timers = TimerOptions(pollInterval = 20.milliseconds, lookahead = 2.seconds, claimTtl = claimTtl),
        ),
        subscriptions = SubscriptionBindings(mapOf(SHOP to handlers)),
        admission = AdmissionPlugins(validators = validators),
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
    }

    private suspend fun singleNode(
        handlers: List<ProcessorBinding<*>>,
        validators: List<CommandValidator> = emptyList(),
    ): ServiceNode {
        val clock = Clock.fixed(Instant.ofEpochMilli(SLOT_DUE + 5_000), ZoneOffset.UTC)
        val n = node("due-node-${nodes.size}", TimedBackends(), handlers, clock, 5.seconds, validators)
        n.start()
        n.tickDue(PAIR_REF, SLOT_DUE)
        return n
    }

    private suspend fun cluster(handlers: List<ProcessorBinding<*>>, claimTtl: Duration = CLAIM): Pair<ServiceNode, ServiceNode> {
        val clock = TestClock(SLOT_DUE + 5_000)
        val backends = TimedBackends(partitions = PARTITIONS)
        val started = listOf("node-a", "node-b").map { node(it, backends, handlers, clock, claimTtl) }
        started.forEach { it.start() }
        eventually { started.flatMap { it.context(SHOP).ownership.owned }.toSet().size == PARTITIONS }
        val owner = started.first { Partitioner.partitionOf(PAIR_REF, PARTITIONS) in it.context(SHOP).ownership.owned }
        val other = started.first { it !== owner }
        owner.tickDue(PAIR_REF, SLOT_DUE)
        return owner to other
    }

    private fun ServiceNode.timers() = context(SHOP).backends.timers!!

    private suspend fun ServiceNode.tick(ref: AggregateRef) = timers().find(ref, ScheduleJobs.TICK_KEY)!!

    private suspend fun ServiceNode.tickDue(ref: AggregateRef, slotDueAt: Long) {
        eventually { timers().find(ref, ScheduleJobs.TICK_KEY) != null }
        val waiting = tick(ref)
        val due = waiting.copyWith(
            status = TimerStatus.PENDING,
            slot = 1,
            slotDueAt = slotDueAt,
            dueAt = slotDueAt + 60_000
        )
        timers().settle(listOf(TimerChange(waiting, due))).single().assert().isTrue()
    }

    private suspend fun ServiceNode.received(id: String): Int? {
        @Suppress("UNCHECKED_CAST")
        val model = context(SHOP).models.first { it.type == stockType } as AggregateModel<StockState>
        val ref = stockType.ref(Caller.DEFAULT_TENANT, id)
        return (context(SHOP).kernel.stateAt(model, ref, MAX_INSTANT)?.state as? StockState)?.quantity
    }

    /** Whether each of [handlers] has handled the job instance's last tick, and so left the instance's lock. */
    private suspend fun ServiceNode.handledTheLastTick(handlers: List<ProcessorBinding<*>>): Boolean =
        PriorTicks.waitReason(context(SHOP), handlers, PAIR, PAIR_REF, known = 0, ticks = 0) == null

    private suspend fun ServiceNode.rounds(count: Int) {
        val start = timerLoop.rounds
        eventually { timerLoop.rounds >= start + count }
    }

    @Test
    fun `a due-slot manual run deduplicates against a regular tick retry of the same slot (#8995)`(): Unit =
        runBlocking {
            val counts = Counts()
            val n = singleNode(counts.pair())
            val slot1 = n.tick(PAIR_REF)
            val manual = n.schedules.runJob(RunJobRequest(SHOP, PAIR.name))
            manual.status.assert().isEqualTo(TriggerStatus.DISPATCHED)
            manual.commands.single().commandId.assert().isEqualTo(slot1.requestId)
            eventually { n.received("first-item") == 1 && n.received("second-item") == 1 }

            // Simulate a lost timer settle where the store still holds slot 1 and the regular fire replays it under the
            // same request id: the job aggregate deduplicates TickJob, so neither handler runs again.
            val current = n.tick(PAIR_REF)
            n.timers().settle(listOf(TimerChange(current, slot1))).single().assert().isTrue()
            val replayed = n.schedules.fireTimer(FireTimerRequest(PAIR_REF, ScheduleJobs.TICK_KEY))
            replayed.status.assert().isEqualTo(TriggerStatus.EXECUTED)
            replayed.commands.single().status.assert().isEqualTo(CommandOutcomeStatus.DUPLICATE)
            n.rounds(5)
            counts.get("first").assert().isEqualTo(1)
            counts.get("second").assert().isEqualTo(1)
            n.received("first-item").assert().isEqualTo(1)
            n.received("second-item").assert().isEqualTo(1)
        }

    @Test
    fun `a due-slot manual run retries only the failing handler and deduplicates committed derived commands (#8995, #9026)`(): Unit =
        runBlocking {
            val firstAttempts = AtomicInteger()
            val secondAttempts = AtomicInteger()
            val retry = HandlerRetry(maxAttempts = 3, initialBackoff = 20.milliseconds)
            val firstHandler = ProcessorBinding.schedule(
                "Jobs",
                "first",
                PAIR,
                derives = listOf(ReceiveStock::class.java),
                retry = retry,
            ) { tick, _ ->
                firstAttempts.incrementAndGet()
                listOf(ReceiveStock(1).toCommandRequest(stockType.ref(tick.tenantId, "first-item")))
            }
            val secondHandler = ProcessorBinding.schedule(
                "Jobs",
                "second",
                PAIR,
                derives = listOf(ReceiveStock::class.java),
                retry = retry,
            ) { tick, _ ->
                val attempt = secondAttempts.incrementAndGet()
                listOf(
                    ReceiveStock(1).toCommandRequest(stockType.ref(tick.tenantId, "second-ok")),
                    ReceiveStock(if (attempt == 1) -999 else 1)
                        .toCommandRequest(stockType.ref(tick.tenantId, "second-retry")),
                )
            }
            val n = singleNode(listOf(firstHandler, secondHandler))
            val result = n.schedules.runJob(RunJobRequest(SHOP, PAIR.name))
            result.status.assert().isEqualTo(TriggerStatus.DISPATCHED)
            n.tick(PAIR_REF).slot.assert().isEqualTo(2L)
            eventually {
                n.received("first-item") == 1 &&
                    n.received("second-ok") == 1 &&
                    n.received("second-retry") == 1
            }
            n.rounds(5)
            firstAttempts.get().assert().isEqualTo(1)
            secondAttempts.get().assert().isEqualTo(2)
            n.received("first-item").assert().isEqualTo(1)
            n.received("second-ok").assert().isEqualTo(1)
            n.received("second-retry").assert().isEqualTo(1)
        }

    @Test
    fun `a due-slot manual run handles unreadable rule and unchanged tick cleanly (#9026)`(): Unit = runBlocking {
        val handlers = Counts().pair()
        val n = singleNode(handlers)
        val loaded = n.tick(PAIR_REF)
        val badRule = loaded.copyWith(
            id = "$PAIR_REF#${ScheduleJobs.TICK_KEY}@99",
            version = 99,
            rule = ScheduleRule.Cron("0 0 6 * * *", timeZone = "No/Such_Zone"),
        )
        n.timers().put(badRule)
        val unreadable = n.schedules.runJob(RunJobRequest(SHOP, PAIR.name))
        unreadable.status.assert().isEqualTo(TriggerStatus.FAILED)
        unreadable.reason!!.assert().contains("cannot be read")
        n.tick(PAIR_REF).status.assert().isEqualTo(TimerStatus.PENDING)

        val valid = loaded.copyWith(id = "$PAIR_REF#${ScheduleJobs.TICK_KEY}@100", version = 100)
        n.timers().put(valid)
        val first = n.schedules.runJob(RunJobRequest(SHOP, PAIR.name))
        first.status.assert().isEqualTo(TriggerStatus.DISPATCHED)
        eventually { n.received("first-item") == 1 && n.received("second-item") == 1 }
        // A handler leaves the instance's lock after its command has committed: a run before that is in progress.
        eventually { n.handledTheLastTick(handlers) }

        // Set by another request: its TickJob is no repeat of the one above, and meets a later timer's tick.
        val staleSlot = loaded.copyWith(
            id = "$PAIR_REF#${ScheduleJobs.TICK_KEY}@1",
            version = 101,
            slot = 1L,
            sourceRequestId = "another-request",
        )
        n.timers().put(staleSlot)
        val unchanged = n.schedules.runJob(RunJobRequest(SHOP, PAIR.name))
        unchanged.status.assert().describedAs(unchanged.reason).isEqualTo(TriggerStatus.NO_WORK)
        unchanged.commands.single().status.assert().isEqualTo(CommandOutcomeStatus.UNCHANGED)
        unchanged.reason!!.assert().contains("made no change")
    }

    @Test
    fun `a manual job forwarded through its owner node answers UNCHANGED for both derived NoOp and stale TickJob`(): Unit =
        runBlocking {
            lateinit var ownedTargetId: String
            val handler = ProcessorBinding.schedule(
                "Jobs",
                "noop",
                PAIR,
                derives = listOf(ReceiveStock::class.java),
            ) { tick, _ ->
                listOf(ReceiveStock(0).toCommandRequest(stockType.ref(tick.tenantId, ownedTargetId)))
            }
            val handlers = listOf(handler)
            val (owner, other) = cluster(handlers)
            val ownerPartitions = owner.context(SHOP).ownership.owned
            ownedTargetId = (0 until 64).map { "noop-$it" }.first {
                Partitioner.partitionOf(stockType.ref(Caller.DEFAULT_TENANT, it), PARTITIONS) in ownerPartitions
            }

            // 1. Custom-now manual run on non-owner forwards a NoOp derived command to the owner.
            val derivedNoop = other.schedules.runJob(
                RunJobRequest(SHOP, PAIR.name, now = Instant.parse("2026-10-20T06:00:00Z")),
            )
            derivedNoop.status.assert().isEqualTo(TriggerStatus.EXECUTED)
            derivedNoop.commands.single().status.assert().isEqualTo(CommandOutcomeStatus.UNCHANGED)

            // 2. Due-slot manual run on non-owner forwards a stale TickJob to the owner and answers NO_WORK / UNCHANGED.
            val loaded = owner.tick(PAIR_REF)
            owner.timers().put(loaded.copyWith(id = "$PAIR_REF#${ScheduleJobs.TICK_KEY}@100", version = 100))
            val first = owner.schedules.runJob(RunJobRequest(SHOP, PAIR.name))
            first.status.assert().isEqualTo(TriggerStatus.DISPATCHED)
            eventually { owner.handledTheLastTick(handlers) }

            val stale = loaded.copyWith(
                id = "$PAIR_REF#${ScheduleJobs.TICK_KEY}@1",
                version = 101,
                status = TimerStatus.PENDING,
                slot = 1L,
                sourceRequestId = "stale-forwarded-request",
            )
            owner.timers().put(stale)

            val forwardedTick = other.schedules.runJob(RunJobRequest(SHOP, PAIR.name))
            forwardedTick.status.assert().describedAs(forwardedTick.reason).isEqualTo(TriggerStatus.NO_WORK)
            forwardedTick.commands.single().status.assert().isEqualTo(CommandOutcomeStatus.UNCHANGED)
        }

    @Test
    fun `a due-slot manual run reports rejected TickJob as failed and settles the slot (#9026)`(): Unit = runBlocking {
        val counts = Counts()
        val rejectingValidator = CommandValidator { command ->
            if (command.body is TickJob) {
                listOf(Violation("tick", "blocked", "Tick blocked by policy"))
            } else {
                emptyList()
            }
        }
        val guarded = singleNode(counts.pair(), validators = listOf(rejectingValidator))
        val rejected = guarded.schedules.runJob(RunJobRequest(SHOP, PAIR.name))
        rejected.status.assert().isEqualTo(TriggerStatus.FAILED)
        rejected.commands.single().status.assert().isEqualTo(CommandOutcomeStatus.REJECTED)
        rejected.reason!!.assert().contains(ScheduleJobs.TICK_JOB)
        rejected.commands.single().error!!.violations.single().message.assert().isEqualTo("Tick blocked by policy")
        guarded.tick(PAIR_REF).slot.assert().isEqualTo(2L)
    }

    @Test
    fun `a due-slot manual run whose TickJob send fails puts the timer back with its failure outcome (#9026)`(): Unit =
        runBlocking {
            val (owner, other) = cluster(Counts().pair())
            channel.unbind(owner.address)
            channel.bind(owner.address) { error("forward transport down") }
            val failed = other.schedules.runJob(RunJobRequest(SHOP, PAIR.name))
            failed.status.assert().isEqualTo(TriggerStatus.FAILED)
            failed.reason.assert().isNotNull()
            val after = owner.tick(PAIR_REF)
            after.status.assert().isEqualTo(TimerStatus.PENDING)
            after.slot.assert().isEqualTo(1L)
            after.outcome.assert().isNotNull()
            val held = other.schedules.runJob(RunJobRequest(SHOP, PAIR.name))
            held.status.assert().isEqualTo(TriggerStatus.IN_PROGRESS)
            held.reason!!.assert().contains("ended with its outcome unknown")
        }

    @Test
    fun `putBackFailedTick does not overwrite a timer row already taken over by another holder (#9026)`(): Unit =
        runBlocking {
            val (owner, other) = cluster(Counts().pair(), claimTtl = 10.seconds)
            val entered = CompletableDeferred<Unit>()
            val proceed = CompletableDeferred<Unit>().also { gates += it }
            channel.unbind(owner.address)
            channel.bind(owner.address) {
                entered.complete(Unit)
                proceed.await()
                error("forward failed after takeover")
            }
            coroutineScope {
                val failed = async { other.schedules.runJob(RunJobRequest(SHOP, PAIR.name)) }
                entered.await()
                val claimed = owner.tick(PAIR_REF)
                owner.timers().settle(
                    listOf(TimerChange(claimed, claimed.copyWith(dueAt = TAKEN_UNTIL))),
                ).single().assert().isTrue()
                proceed.complete(Unit)
                val result = failed.await()
                result.status.assert().isEqualTo(TriggerStatus.FAILED)
            }
            // The new holder's FIRING row is untouched because putBackFailedTick's conditional settle returned false.
            val current = owner.tick(PAIR_REF)
            current.status.assert().isEqualTo(TimerStatus.FIRING)
            current.dueAt.assert().isEqualTo(TAKEN_UNTIL)
        }

    @Test
    fun `a due-slot manual run losing its claim while sending TickJob answers failed naming deduplication (#9026, #8995)`(): Unit =
        runBlocking {
            val (owner, other) = cluster(Counts().pair(), claimTtl = 300.milliseconds)
            val entered = CompletableDeferred<Unit>()
            val hold = CompletableDeferred<Unit>().also { gates += it }
            channel.unbind(owner.address)
            channel.bind(owner.address) {
                entered.complete(Unit)
                hold.await()
                error("should have been cancelled by claim loss")
            }
            coroutineScope {
                val manual = async { other.schedules.runJob(RunJobRequest(SHOP, PAIR.name)) }
                entered.await()
                val claimed = owner.tick(PAIR_REF)
                owner.timers().settle(
                    listOf(TimerChange(claimed, claimed.copyWith(dueAt = TAKEN_UNTIL))),
                ).single().assert().isTrue()
                val lost = withTimeout(10.seconds) { manual.await() }
                lost.status.assert().isEqualTo(TriggerStatus.FAILED)
                lost.reason!!.assert().contains("lost the claim of its tick timer while sending the due slot's tick")
                lost.reason!!.assert().contains("deduplicates")
            }
            hold.complete(Unit)
        }

    @Test
    fun `a due-slot manual run cancelled or throwing while sending TickJob puts the timer back with outcome (#9026)`(): Unit =
        runBlocking {
            val (owner, other) = cluster(Counts().pair())
            val entered = CompletableDeferred<Unit>()
            val hold = CompletableDeferred<Unit>().also { gates += it }
            channel.unbind(owner.address)
            channel.bind(owner.address) {
                entered.complete(Unit)
                hold.await()
                error("cancelled")
            }
            coroutineScope {
                val job = async { other.schedules.runJob(RunJobRequest(SHOP, PAIR.name)) }
                entered.await()
                job.cancel()
                runCatching { job.await() }
            }
            hold.complete(Unit)
            val afterCancel = owner.tick(PAIR_REF)
            afterCancel.status.assert().isEqualTo(TimerStatus.PENDING)
            afterCancel.outcome.assert().isNotNull()

            // Direct exception during TickJob firing on owner (part != null) puts timer back PENDING with outcome.
            val brokenBody = owner.tick(PAIR_REF).copyWith(
                id = "$PAIR_REF#${ScheduleJobs.TICK_KEY}@102",
                version = 102,
                body = "{not-json",
                outcome = null,
            )
            owner.timers().put(brokenBody)
            val failed = owner.schedules.runJob(RunJobRequest(SHOP, PAIR.name))
            failed.status.assert().isEqualTo(TriggerStatus.FAILED)
            failed.reason.assert().isNotNull()
            owner.tick(PAIR_REF).status.assert().isEqualTo(TimerStatus.PENDING)
            owner.tick(PAIR_REF).outcome.assert().isNotNull()
        }

    private companion object {
        const val PARTITIONS = 8
        val CLAIM = 900.milliseconds
        val SLOT_DUE: Long = Instant.parse("2020-01-02T06:00:00Z").toEpochMilli()
        val TAKEN_UNTIL: Long = SLOT_DUE + 600_000
        val MAX_INSTANT: Instant = Instant.ofEpochMilli(Long.MAX_VALUE)
        val PAIR = ScheduleJob("pair", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
        val PAIR_REF = ScheduleJobModel.refOf(SHOP, PAIR.name)
    }
}
