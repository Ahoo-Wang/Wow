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
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.toCommandRequest
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.ClusterChannel
import me.ahoo.wow.runtime.cluster.ForwardCommand
import me.ahoo.wow.runtime.cluster.ForwardReply
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.cluster.ParkedNotification
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.ReceiveStock
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.SHOP
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.SHOP_SERVICE
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.StockState
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.manifest
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.orderModel
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.stockModel
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.stockType
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.runtime.timer.TestClock
import me.ahoo.wow.runtime.timer.TimedBackends
import me.ahoo.wow.runtime.timer.TimerOptions
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.timer.TimerStore
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Two nodes over one backend, one timer store and one clock, running handlers of the job [JOB] whose runs are counted
 * and held ([Probe]), for #9014: a manual run-job against the handling of the ticks before it.
 */
internal class ManualRunOverlapFixture {
    private val holdReplyFor = AtomicReference<String?>(null)
    val replyRelease = CompletableDeferred<Unit>()
    private val loopback = LoopbackClusterChannel()
    private val channel = object : ClusterChannel {
        override suspend fun forward(address: String, request: ForwardCommand): ForwardReply {
            val reply = loopback.forward(address, request)
            val requestId = request.command.requestId
            if (holdReplyFor.getAndUpdate { if (it == requestId) null else it } == requestId) {
                replyRelease.await()
            }
            return reply
        }

        override suspend fun notifyParked(address: String, notification: ParkedNotification) {
            loopback.notifyParked(address, notification)
        }
    }
    private val nodes = CopyOnWriteArrayList<ServiceNode>()
    private val gates = CopyOnWriteArrayList<CompletableDeferred<Unit>>()

    /** Holds the reply to the next forward carrying [requestId] until [replyRelease]: its sender gives up first. */
    fun holdReplyFor(requestId: String) {
        holdReplyFor.set(requestId)
    }

    /** Opens every gate and stops every node. */
    suspend fun close() {
        replyRelease.complete(Unit)
        gates.forEach { it.complete(Unit) }
        nodes.forEach { it.stop() }
    }

    fun <T : CompletableDeferred<Unit>> opened(gate: T): T = gate.also { gates += it }

    /**
     * A handler [name] of [JOB] that counts its runs, how many are inside it at once (over every probe of [shared]),
     * and the slots it ran; its [holdRun]-th run waits for [gate], and its first [failFirst] runs fail.
     */
    class Probe(
        name: String = "overlap",
        private val holdRun: Int = 0,
        private val failFirst: Int = 0,
        retry: HandlerRetry? = null,
        private val shared: Inside = Inside(),
    ) {
        val runs = AtomicInteger()
        val slots = CopyOnWriteArrayList<Long>()
        val held = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val maxInside: Int get() = shared.max.get()

        val handler = ProcessorBinding.schedule(
            "Jobs",
            name,
            JOB,
            retry = retry,
            derives = listOf(ReceiveStock::class.java),
        ) { tick, _ ->
            val run = runs.incrementAndGet()
            shared.max.accumulateAndGet(shared.now.incrementAndGet(), ::maxOf)
            slots += tick.slot
            try {
                check(run > failFirst) { "Run $run of handler $name fails." }
                if (run == holdRun) {
                    held.complete(Unit)
                    gate.await()
                }
                listOf(ReceiveStock(1).toCommandRequest(stockType.ref(tick.tenantId, ITEM)))
            } finally {
                shared.now.decrementAndGet()
            }
        }
    }

    /** How many runs of the job's handlers are inside them now, and the most at once. */
    class Inside {
        val now = AtomicInteger()
        val max = AtomicInteger()
    }

    /**
     * A timer store that, once [armed], holds the first claim of [JOB_REF]'s tick timer (PENDING to FIRING) right after it
     * lands: the claimer's send has not started, and its claim can lapse meanwhile. With [takeOverRelease], the first
     * release of a claim of it (FIRING to PENDING) finds the timer claimed by another first, as after a lapse.
     */
    class HoldingStore(private val delegate: TimerStore = InMemoryTimerStore()) : TimerStore by delegate {
        @Volatile
        var armed = false

        @Volatile
        var takeOverRelease = false
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
            val tick = changes.singleOrNull()?.takeIf {
                it.loaded.owner == JOB_REF && it.loaded.key == ScheduleJobs.TICK_KEY
            }
            if (takeOverRelease && tick?.isMove(TimerStatus.FIRING, TimerStatus.PENDING) == true) {
                takeOverRelease = false
                val taken = tick.loaded.copyWith(dueAt = tick.loaded.dueAt + TAKEN_FOR)
                delegate.settle(listOf(TimerChange(tick.loaded, taken))).single().assert().isTrue()
            }
            val written = delegate.settle(changes)
            if (armed && written.single() && tick?.isMove(TimerStatus.PENDING, TimerStatus.FIRING) == true) {
                armed = false
                reached.complete(Unit)
                release.await()
            }
            return written
        }

        private fun TimerChange.isMove(from: TimerStatus, to: TimerStatus) = loaded.status == from && next.status == to
    }

    private fun node(
        name: String,
        backends: TimedBackends,
        handlers: List<ProcessorBinding<*>>,
        clock: TestClock,
        checkpointInterval: Duration,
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
            subscription = testOptions(checkpointInterval = checkpointInterval),
            timers = TimerOptions(pollInterval = 20.milliseconds, lookahead = 2.seconds, claimTtl = CLAIM),
        ),
        subscriptions = SubscriptionBindings(mapOf(SHOP to handlers)),
        contracts = ContractDirectory(manifest()),
    ).also {
        nodes += it
        loopback.bind(it.address, it.forwardHandler)
    }

    /**
     * Two nodes running [handlers], started, the rebalance after the second joined done: the owner of [JOB_REF]'s
     * partition, then the other.
     */
    suspend fun cluster(
        handlers: List<ProcessorBinding<*>>,
        clock: TestClock,
        store: TimerStore = InMemoryTimerStore(),
        checkpointInterval: Duration = 10.milliseconds,
    ): Pair<ServiceNode, ServiceNode> {
        val backends = TimedBackends(partitions = PARTITIONS, timers = { store })
        val started = listOf("node-a", "node-b").map { node(it, backends, handlers, clock, checkpointInterval) }
        started.forEach { it.start() }
        eventually {
            val owned = started.map { it.context(SHOP).ownership.owned }
            owned.all { it.isNotEmpty() } && owned.sumOf { it.size } == PARTITIONS &&
                owned.flatten().toSet().size == PARTITIONS
        }
        val owner = started.first { Partitioner.partitionOf(JOB_REF, PARTITIONS) in it.context(SHOP).ownership.owned }
        return owner to started.first { it !== owner }
    }

    companion object {
        const val PARTITIONS = 8
        const val ITEM = "overlap-item"
        val CLAIM = 5.seconds
        const val TAKEN_FOR = 600_000L
        val SLOT_DUE: Long = Instant.parse("2020-01-02T06:00:00Z").toEpochMilli()
        val MAX_INSTANT: Instant = Instant.ofEpochMilli(Long.MAX_VALUE)
        val JOB = ScheduleJob("overlap", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
        val JOB_REF: AggregateRef = ScheduleJobModel.refOf(SHOP, JOB.name)

        /** [JOB_REF]'s partition stayed with this node for the whole row: no hand-off played a part in it. */
        fun ServiceNode.stillOwns() =
            (Partitioner.partitionOf(JOB_REF, PARTITIONS) in context(SHOP).ownership.owned).assert().isTrue()

        fun ServiceNode.timers() = context(SHOP).backends.timers!!

        suspend fun ServiceNode.tick() = timers().find(JOB_REF, ScheduleJobs.TICK_KEY)!!

        /** The subscriptions of the log group the job's instances are in. */
        fun ServiceNode.jobSubscriptions(): SubscriptionRuntime =
            context(SHOP).logGroups.first { JOB_REF.type in it.types }.subscriptions

        suspend fun ServiceNode.parked(handler: ProcessorBinding<*>): Boolean =
            context(SHOP).backends.ledger.parked(SubscriptionId(SHOP, handler.name), JOB_REF) != null

        /** The tick of slot 1 of [JOB_REF] fell due at [SLOT_DUE]; due again at [dueAt] (the loop sends it once due). */
        suspend fun ServiceNode.slotOne(dueAt: Long) {
            eventually { timers().find(JOB_REF, ScheduleJobs.TICK_KEY) != null }
            val waiting = tick()
            val due = waiting.copyWith(status = TimerStatus.PENDING, slot = 1, slotDueAt = SLOT_DUE, dueAt = dueAt)
            timers().settle(listOf(TimerChange(waiting, due))).single().assert().isTrue()
        }

        /** The stock [ITEM] received: one for each run of a handler whose command was applied. */
        suspend fun ServiceNode.received(): Int? {
            @Suppress("UNCHECKED_CAST")
            val model = context(SHOP).models.first { it.type == stockType } as AggregateModel<StockState>
            val ref = stockType.ref(Caller.DEFAULT_TENANT, ITEM)
            return (context(SHOP).kernel.stateAt(model, ref, MAX_INSTANT)?.state as? StockState)?.quantity
        }

        /** Whether a tick was committed to [JOB_REF] under [requestId], a slot's own ([me.ahoo.wow.spi.timer.Timer.requestId]). */
        suspend fun ServiceNode.ticked(requestId: String): Boolean =
            context(SHOP).backends.log.findByRequestId(JOB_REF, requestId) != null

        /** Waits until each loop of these nodes has run [count] more rounds that read the timers. */
        suspend fun List<ServiceNode>.rounds(count: Int) {
            val from = map { it.timerLoop.rounds }
            eventually { zip(from).all { (node, start) -> node.timerLoop.rounds >= start + count } }
        }
    }
}
