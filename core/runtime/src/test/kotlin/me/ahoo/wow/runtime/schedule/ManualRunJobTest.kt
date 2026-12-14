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
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.client.toCommandRequest
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.Hrw
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.CommandOutcomeStatus
import me.ahoo.wow.runtime.node.FireTimerRequest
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
import me.ahoo.wow.spi.call.CommandCaller
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A manual run of an `@OnSchedule` job ([me.ahoo.wow.runtime.node.ScheduleOps.runJob]) does what
 * `guide/scheduling.md` promises: an in-process run keeps the regular tick off the slot through the claim of the job
 * instance's tick timer for as long as it runs, on whichever node it runs, or answers failed once it finds the claim
 * lost (#8948). A full run of a due slot commits the slot's own `TickJob` under the slot's request id (`timer#slot`)
 * and answers [TriggerStatus.DISPATCHED], so every bound handler runs through its own subscription with retry, park,
 * and deduplication against regular ticks (#8995, #9026).
 */
class ManualRunJobTest {
    private val channel = LoopbackClusterChannel()
    private val nodes = CopyOnWriteArrayList<ServiceNode>()
    private val gates = CopyOnWriteArrayList<CompletableDeferred<Unit>>()

    @AfterEach
    fun tearDown(): Unit = runBlocking {
        gates.forEach { it.complete(Unit) }
        nodes.forEach { it.stop() }
    }

    /** The runs of each handler of a job, by handler and partition; a handler run waits for its partition's gate. */
    private class Runs {
        val entered = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        val gates = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()

        /** What a handler run does on entering, before it derives its command: move the clock, say. */
        val onEnter = ConcurrentHashMap<Int, () -> Unit>()

        /** The handlers, by name, in the order they ran. */
        val order = CopyOnWriteArrayList<String>()

        /** The handlers whose next run fails, each once. */
        val failNext: MutableSet<String> = ConcurrentHashMap.newKeySet()

        fun count(name: String, partition: Int? = null): Int = counts[key(name, partition)]?.get() ?: 0

        fun entered(name: String, partition: Int? = null): CompletableDeferred<Unit> =
            entered.computeIfAbsent(key(name, partition)) { CompletableDeferred() }

        fun handler(name: String, job: ScheduleJob, item: (Int?) -> String) =
            ProcessorBinding.schedule("Jobs", name, job, derives = listOf(ReceiveStock::class.java)) { tick, _ ->
                counts.computeIfAbsent(key(name, tick.partition)) { AtomicInteger() }.incrementAndGet()
                order += name
                entered(name, tick.partition).complete(Unit)
                check(!failNext.remove(name)) { "The handler $name fails." }
                onEnter[tick.partition ?: 0]?.invoke()
                gates[tick.partition ?: 0]?.await()
                listOf(ReceiveStock(1).toCommandRequest(stockType.ref(tick.tenantId, item(tick.partition))))
            }

        private fun key(name: String, partition: Int?) = "$name@${partition ?: 0}"
    }

    private fun node(
        name: String,
        backends: TimedBackends,
        handlers: List<ProcessorBinding<*>>,
        clock: Clock,
        claimTtl: Duration,
        contracts: ContractDirectory = ContractDirectory(manifest()),
        caller: CommandCaller? = null,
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
        contracts = contracts,
        caller = caller,
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
    }

    /** Two nodes over one backend of [partitions] partitions, started, the rebalance settled to its HRW assignment. */
    private suspend fun cluster(
        handlers: List<ProcessorBinding<*>>,
        clock: Clock,
        partitions: Int,
        claimTtl: Duration = CLAIM,
    ): List<ServiceNode> {
        val backends = TimedBackends(partitions = partitions)
        val names = listOf("node-a", "node-b")
        val started = names.map { node(it, backends, handlers, clock, claimTtl) }
        started.forEach { it.start() }
        eventually {
            started.all { it.context(SHOP).ownership.owned == Hrw.partitionsOf(it.node, names, partitions) }
        }
        return started
    }

    private fun ServiceNode.owns(ref: AggregateRef, partitions: Int): Boolean =
        Partitioner.partitionOf(ref, partitions) in context(SHOP).ownership.owned

    /** The lease epoch of [ref]'s partition while this node holds it; changes if the partition ever leaves. */
    private suspend fun ServiceNode.leaseEpoch(ref: AggregateRef, partitions: Int): Long? {
        val partition = Partitioner.partitionOf(ref, partitions)
        val ownership = context(SHOP).ownership
        return context(SHOP).backends.leases.owners(ownership.group)
            .firstOrNull { it.partition == partition && it.owner == node }?.epoch
    }

    private fun ServiceNode.timers() = context(SHOP).backends.timers!!

    private suspend fun ServiceNode.tick(ref: AggregateRef) = timers().find(ref, ScheduleJobs.TICK_KEY)!!

    /** The tick of slot 1 of [ref] fell due at [slotDueAt] and was not sent: its timer waits a minute more. */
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
        val ref = stockType.ref(me.ahoo.wow.api.caller.Caller.DEFAULT_TENANT, id)
        return (context(SHOP).kernel.stateAt(model, ref, MAX_INSTANT)?.state as? StockState)?.quantity
    }

    /** Waits until each loop of [nodes] has run [count] more rounds that read the timers. */
    private suspend fun List<ServiceNode>.rounds(count: Int) {
        val from = map { it.timerLoop.rounds }
        eventually { zip(from).all { (node, start) -> node.timerLoop.rounds >= start + count } }
    }

    @Test
    fun `a manual run on a node not owning the instance holds its claim for as long as its handler runs`(): Unit =
        runBlocking {
            val clock = TestClock(SLOT_DUE + 5_000)
            val runs = Runs()
            val gate = CompletableDeferred<Unit>().also { gates += it }
            runs.gates[0] = gate
            val handler = runs.handler("slow", SLOW, { "slow-item" })
            val cluster = cluster(listOf(handler), clock, PARTITIONS)
            val owner = cluster.first { it.owns(SLOW_REF, PARTITIONS) }
            val epoch = checkNotNull(owner.leaseEpoch(SLOW_REF, PARTITIONS))
            val other = cluster.first { it !== owner }
            owner.tickDue(SLOW_REF, SLOT_DUE)

            coroutineScope {
                val manual = async { other.schedules.runJob(RunJobRequest(SHOP, SLOW.name, now = AS_OF)) }
                runs.entered("slow").await()
                // Three claims' time in the handler, a step of a little more than half a claim at a time; after each,
                // the claim is renewed, unless the owner's loop runs the slot again first.
                repeat(STEPS) {
                    clock.advance(STEP)
                    withTimeoutOrNull(RENEWAL_WAIT) {
                        eventually {
                            runs.count("slow") > 1 || owner.tick(SLOW_REF).dueAt - clock.millis() > STEP.inWholeMilliseconds
                        }
                    }
                }
                cluster.rounds(5)
                runs.count("slow").assert().isEqualTo(1)
                owner.tick(SLOW_REF).status.assert().isEqualTo(TimerStatus.FIRING)
                gate.complete(Unit)
                val result = manual.await()
                result.status.assert().isEqualTo(TriggerStatus.EXECUTED)
            }
            eventually { owner.received("slow-item") == 1 }
            owner.tick(SLOW_REF).slot.assert().isEqualTo(1L)
            cluster.rounds(5)
            runs.count("slow").assert().isEqualTo(1)
            owner.received("slow-item").assert().isEqualTo(1)
            owner.owns(SLOW_REF, PARTITIONS).assert().isTrue()
            owner.leaseEpoch(SLOW_REF, PARTITIONS).assert().isEqualTo(epoch)
        }

    @Test
    fun `a full run of a sharded job claims each shard for a claim's time from its own claim`(): Unit = runBlocking {
        val clock = TestClock(SLOT_DUE + 5_000)
        val runs = Runs()
        val gate = CompletableDeferred<Unit>().also { gates += it }
        val last = SHARDS - 1
        runs.gates[last] = gate
        // Each shard before the last takes a little more than half a claim: together more than a claim.
        (0 until last).forEach { runs.onEnter[it] = { clock.advance(STEP) } }
        val handler = runs.handler("sharded", SHARDED, { "shard-$it" })
        val cluster = cluster(listOf(handler), clock, SHARDS)
        val lastRef = ScheduleJobModel.shardRef(SHOP, SHARDED.name, last, SHARDS)
        val owner = cluster.first { it.owns(lastRef, SHARDS) }
        val epoch = checkNotNull(owner.leaseEpoch(lastRef, SHARDS))
        val runner = cluster.first { it !== owner }
        (0 until SHARDS).forEach { owner.tickDue(ScheduleJobModel.shardRef(SHOP, SHARDED.name, it, SHARDS), SLOT_DUE) }

        coroutineScope {
            val manual = async { runner.schedules.runJob(RunJobRequest(SHOP, SHARDED.name, now = AS_OF)) }
            runs.entered("sharded", last).await()
            // The last shard's claim holds a claim's time from when it was written, not from the run's start.
            val claimed = owner.tick(lastRef)
            claimed.status.assert().isEqualTo(TimerStatus.FIRING)
            (claimed.dueAt > clock.millis()).assert().isTrue()
            cluster.rounds(5)
            runs.count("sharded", last).assert().isEqualTo(1)
            gate.complete(Unit)
            manual.await().status.assert().isEqualTo(TriggerStatus.EXECUTED)
        }
        cluster.rounds(5)
        (0 until SHARDS).forEach { shard ->
            runs.count("sharded", shard).assert().isEqualTo(1)
            owner.tick(ScheduleJobModel.shardRef(SHOP, SHARDED.name, shard, SHARDS)).slot.assert().isEqualTo(1L)
        }
        owner.owns(lastRef, SHARDS).assert().isTrue()
        owner.leaseEpoch(lastRef, SHARDS).assert().isEqualTo(epoch)
    }

    /** One node on a clock standing five seconds after the first slot of the job [SENDING] fell due. */
    private suspend fun sendingNode(
        handlers: List<ProcessorBinding<*>>,
        claimTtl: Duration = 5.seconds,
        contracts: ContractDirectory = ContractDirectory(manifest()),
        caller: CommandCaller? = null,
    ): ServiceNode {
        val clock = Clock.fixed(Instant.ofEpochMilli(SLOT_DUE + 5_000), java.time.ZoneOffset.UTC)
        val n = node("sending-node", TimedBackends(), handlers, clock, claimTtl, contracts, caller)
        n.start()
        n.tickDue(SENDING_REF, SLOT_DUE)
        return n
    }

    /** A caller of another context's commands that records each command it is handed, and commits it. */
    private class RecordingCaller : CommandCaller {
        val calls = CopyOnWriteArrayList<String>()

        override suspend fun call(call: me.ahoo.wow.spi.call.OutgoingCall): CommandResult {
            calls += call.command.ref.id
            return CommandResult(
                commandId = call.command.id,
                requestId = call.command.id,
                correlationId = call.command.id,
                ref = call.command.ref,
                hop = Hop.committed(call.command.ref.type.context),
                function = FunctionInfo(FunctionKind.COMMAND, "billing", "invoice", "ReceiveStock"),
                status = CommandResult.Status.SUCCEEDED,
                signalTime = SLOT_DUE,
            )
        }
    }

    /** Writes the claim of the owner of the partition over [node]'s tick of [SENDING], as its loop does after a lapse. */
    private suspend fun takeOver(node: ServiceNode) {
        val claimed = node.tick(SENDING_REF)
        claimed.status.assert().isEqualTo(TimerStatus.FIRING)
        node.timers().settle(
            listOf(TimerChange(claimed, claimed.copyWith(dueAt = TAKEN_UNTIL)))
        ).single().assert().isTrue()
    }

    @Test
    fun `a run that loses its claim stops between two sends and answers failed, naming what it cannot list`(): Unit =
        runBlocking {
            val caller = RecordingCaller()
            val entered = CompletableDeferred<Unit>()
            val between = CompletableDeferred<Unit>().also { gates += it }
            val invoice = AggregateType("billing", "invoice")
            // The handler sends a command, waits, and would send another: its run is stopped between the two.
            val sending = ProcessorBinding.schedule(
                "Jobs",
                "sending",
                SENDING,
                calls = listOf(ReceiveStock::class.java)
            ) { tick, ctx ->
                ctx.call(ReceiveStock(1).toCommandRequest(invoice.ref(tick.tenantId, "inv-1")))
                entered.complete(Unit)
                between.await()
                ctx.call(ReceiveStock(1).toCommandRequest(invoice.ref(tick.tenantId, "inv-2")))
                emptyList()
            }
            val n = sendingNode(listOf(sending), 300.milliseconds, ScheduleOpsFixtures.billingContracts(), caller)
            coroutineScope {
                val manual = async { n.schedules.runJob(RunJobRequest(SHOP, SENDING.name, now = AS_OF)) }
                entered.await()
                takeOver(n)
                // Bounded: a run that does not learn the loss would wait at its gate for good.
                val result = withTimeout(10.seconds) { manual.await() }
                result.status.assert().isEqualTo(TriggerStatus.FAILED)
                result.reason!!.assert().contains("lost the claim of its tick timer")
                result.reason!!.assert().contains("may have sent commands that are not listed")
                // Said once: the run learned the loss at a renewal, and the release found it lost again.
                Regex("lost the claim").findAll(result.reason!!).count().assert().isEqualTo(1)
                result.commands.assert().isEmpty()
            }
            between.complete(Unit)
            caller.calls.assert().containsExactly("inv-1")
            // Left as the other holds it: the run writes nothing over it.
            n.tick(SENDING_REF).dueAt.assert().isEqualTo(TAKEN_UNTIL)
        }

    @Test
    fun `a run that finds its claim lost at its release answers failed with the commands it executed`(): Unit =
        runBlocking {
            val runs = Runs()
            val gate = CompletableDeferred<Unit>().also { gates += it }
            runs.gates[0] = gate
            // A claim of a minute: no renewal comes before the release.
            val n = sendingNode(listOf(runs.handler("sending", SENDING, { "sent-item" })), 1.minutes)
            coroutineScope {
                val manual = async { n.schedules.runJob(RunJobRequest(SHOP, SENDING.name, now = AS_OF)) }
                runs.entered("sending").await()
                takeOver(n)
                gate.complete(Unit)
                val result = manual.await()
                result.status.assert().isEqualTo(TriggerStatus.FAILED)
                result.reason!!.assert().contains("lost the claim of its tick timer")
                result.commands.map { it.ref.id }.assert().containsExactly("sent-item")
            }
            n.tick(SENDING_REF).dueAt.assert().isEqualTo(TAKEN_UNTIL)
            n.tick(SENDING_REF).slot.assert().isEqualTo(1L)
        }

    @Test
    fun `a failed run that finds its claim lost at its release names both`(): Unit = runBlocking {
        val gate = CompletableDeferred<Unit>().also { gates += it }
        val entered = CompletableDeferred<Unit>()
        val failing = ProcessorBinding.schedule("Jobs", "sending", SENDING) { _, _ ->
            entered.complete(Unit)
            gate.await()
            error("The handler fails.")
        }
        val n = sendingNode(listOf(failing), 1.minutes)
        coroutineScope {
            val manual = async { n.schedules.runJob(RunJobRequest(SHOP, SENDING.name, now = AS_OF)) }
            entered.await()
            takeOver(n)
            gate.complete(Unit)
            val result = manual.await()
            result.status.assert().isEqualTo(TriggerStatus.FAILED)
            result.reason!!.assert().contains("lost the claim of its tick timer")
            // The handler's own failure, as the node's classification gives it where the handler threw it.
            result.reason!!.assert().endsWith("The run had failed: java.lang.IllegalStateException")
        }
    }

    @Test
    fun `fire-timer on a job's tick timer runs its due slot as the regular tick does, each handler once`(): Unit =
        runBlocking {
            // The run of a due slot that run-job refuses for a job of several handlers (#8970): through the slot's own
            // tick, every handler bound to the job on its own subscription.
            val runs = Runs()
            val n = pairNode(runs.pair())
            val fired = n.schedules.fireTimer(FireTimerRequest(PAIR_REF, ScheduleJobs.TICK_KEY))
            fired.status.assert().isEqualTo(TriggerStatus.EXECUTED)
            n.tick(PAIR_REF).slot.assert().isEqualTo(2L)
            eventually { n.received("first-item") == 1 && n.received("second-item") == 1 }
            listOf(n).rounds(5)
            runs.count("first").assert().isEqualTo(1)
            runs.count("second").assert().isEqualTo(1)
        }

    /** One node on [clock], running [handlers], the tick of slot 1 of [PAIR] due at [slotDueAt]. */
    private suspend fun pairNode(
        handlers: List<ProcessorBinding<*>>,
        clock: Clock = Clock.fixed(Instant.ofEpochMilli(SLOT_DUE + 5_000), java.time.ZoneOffset.UTC),
        slotDueAt: Long = SLOT_DUE,
    ): ServiceNode {
        val n = node("pair-node", TimedBackends(), handlers, clock, 5.seconds)
        n.start()
        n.tickDue(PAIR_REF, slotDueAt)
        return n
    }

    private fun Runs.pair() = listOf(
        handler("first", PAIR, { "first-item" }),
        handler("second", PAIR, { "second-item" }),
    )

    /** The tick of slot 1 of [PAIR] waits as [tickDue] left it: not moved, not claimed. */
    private suspend fun ServiceNode.pairUnmoved(slotDueAt: Long = SLOT_DUE) {
        val tick = tick(PAIR_REF)
        tick.status.assert().isEqualTo(TimerStatus.PENDING)
        tick.slot.assert().isEqualTo(1L)
        tick.slotDueAt.assert().isEqualTo(slotDueAt)
        tick.dueAt.assert().isEqualTo(slotDueAt + 60_000)
    }

    @Test
    fun `a run of a job of two handlers with now runs both once, in the order they were registered, the slot unmoved`(): Unit =
        runBlocking {
            val runs = Runs()
            val n = pairNode(runs.pair())
            val result = n.schedules.runJob(RunJobRequest(SHOP, PAIR.name, now = AS_OF))
            result.status.assert().isEqualTo(TriggerStatus.EXECUTED)
            result.now.assert().isEqualTo(AS_OF)
            result.commands.map { it.ref.id }.assert().containsExactly("first-item", "second-item")
            runs.order.assert().containsExactly("first", "second")
            n.pairUnmoved()
            listOf(n).rounds(5)
            runs.order.assert().containsExactly("first", "second")
            n.received("first-item").assert().isEqualTo(1)
            n.received("second-item").assert().isEqualTo(1)
        }

    @Test
    fun `a run with now whose second handler fails answers failed naming it, and leaves the slot to the regular tick`(): Unit =
        runBlocking {
            val runs = Runs()
            runs.failNext += "second"
            val clock = TestClock(SLOT_DUE + 5_000)
            val n = pairNode(runs.pair(), clock)
            val result = n.schedules.runJob(RunJobRequest(SHOP, PAIR.name, now = AS_OF))
            result.status.assert().isEqualTo(TriggerStatus.FAILED)
            result.reason!!.assert().startsWith("Handler 'Jobs.second' failed: ")
            result.reason!!.assert().doesNotContain("Jobs.first")
            result.commands.map { it.ref.id }.assert().containsExactly("first-item")
            runs.order.assert().containsExactly("first", "second")
            n.pairUnmoved()
            // The slot falls due for the loop: its tick runs each handler once, through its own subscription.
            clock.advance(60.seconds)
            eventually { n.tick(PAIR_REF).slot == 2L }
            eventually { n.received("first-item") == 2 && n.received("second-item") == 1 }
            listOf(n).rounds(5)
            runs.count("first").assert().isEqualTo(2)
            runs.count("second").assert().isEqualTo(2)
        }

    @Test
    fun `a run with now whose first handler fails still runs the second`(): Unit = runBlocking {
        val runs = Runs()
        runs.failNext += "first"
        val n = pairNode(runs.pair())
        val result = n.schedules.runJob(RunJobRequest(SHOP, PAIR.name, now = AS_OF))
        result.status.assert().isEqualTo(TriggerStatus.FAILED)
        result.reason!!.assert().startsWith("Handler 'Jobs.first' failed: ")
        result.commands.map { it.ref.id }.assert().containsExactly("second-item")
        runs.order.assert().containsExactly("first", "second")
        n.pairUnmoved()
    }

    @Test
    fun `a filtered run of the due slot of a job of two handlers runs both once, the slot unmoved`(): Unit = runBlocking {
        val runs = Runs()
        val n = pairNode(runs.pair())
        val result = n.schedules.runJob(RunJobRequest(SHOP, PAIR.name, aggregateIds = setOf("second-item")))
        result.status.assert().isEqualTo(TriggerStatus.EXECUTED)
        result.commands.map { it.ref.id }.assert().containsExactly("second-item")
        result.filteredOut.assert().isEqualTo(1)
        runs.order.assert().containsExactly("first", "second")
        n.pairUnmoved()
        n.received("first-item").assert().isNull()
        n.received("second-item").assert().isEqualTo(1)
    }

    @Test
    fun `a full run of a slot not due of a job of two handlers runs both once, the slot unmoved`(): Unit = runBlocking {
        val runs = Runs()
        val later = SLOT_DUE + 3_600_000
        val n = pairNode(runs.pair(), slotDueAt = later)
        val result = n.schedules.runJob(RunJobRequest(SHOP, PAIR.name))
        result.status.assert().isEqualTo(TriggerStatus.EXECUTED)
        result.commands.map { it.ref.id }.assert().containsExactly("first-item", "second-item")
        runs.order.assert().containsExactly("first", "second")
        n.pairUnmoved(later)
    }

    @Test
    fun `a full run of the due slot of a job of two handlers dispatches the slot's own tick to every subscription (#9026, #8995)`(): Unit =
        runBlocking {
            val runs = Runs()
            val n = pairNode(runs.pair())
            val slotRequestId = n.tick(PAIR_REF).requestId
            val result = n.schedules.runJob(RunJobRequest(SHOP, PAIR.name))
            result.status.assert().isEqualTo(TriggerStatus.DISPATCHED)
            result.reason.assert().isNull()
            result.commands.assert().hasSize(1)
            val tickCmd = result.commands.single()
            tickCmd.commandId.assert().isEqualTo(slotRequestId)
            tickCmd.commandType.assert().isEqualTo(ScheduleJobs.TICK_JOB)
            tickCmd.ref.assert().isEqualTo(PAIR_REF)
            tickCmd.status.assert().isEqualTo(CommandOutcomeStatus.COMMITTED)
            val tick = n.tick(PAIR_REF)
            tick.status.assert().isEqualTo(TimerStatus.PENDING)
            tick.slot.assert().isEqualTo(2L)
            eventually { n.received("first-item") == 1 && n.received("second-item") == 1 }
            listOf(n).rounds(5)
            runs.count("first").assert().isEqualTo(1)
            runs.count("second").assert().isEqualTo(1)
        }

    @Test
    fun `a full run of a sharded job of two handlers dispatches its due shard tick and runs the others in-process (#9026)`(): Unit =
        runBlocking {
            val runs = Runs()
            val handlers = listOf(
                runs.handler("first", PAIR_SHARDED, { "first-$it" }),
                runs.handler("second", PAIR_SHARDED, { "second-$it" }),
            )
            val clock = Clock.fixed(Instant.ofEpochMilli(SLOT_DUE + 5_000), java.time.ZoneOffset.UTC)
            val n = node("shard-node", TimedBackends(partitions = SHARDS), handlers, clock, 5.seconds)
            n.start()
            val later = SLOT_DUE + 3_600_000
            val shards = (0 until SHARDS).map { ScheduleJobModel.shardRef(SHOP, PAIR_SHARDED.name, it, SHARDS) }
            shards.forEachIndexed { shard, ref -> n.tickDue(ref, if (shard == 0) SLOT_DUE else later) }
            val shard0RequestId = n.tick(shards[0]).requestId

            val result = n.schedules.runJob(RunJobRequest(SHOP, PAIR_SHARDED.name))
            result.status.assert().isEqualTo(TriggerStatus.DISPATCHED)
            result.reason!!.assert().isEqualTo(
                "1 of $SHARDS instances of job '${PAIR_SHARDED.name}' dispatched their due slot tick to subscriptions " +
                    "and ${SHARDS - 1} ran in-process."
            )
            val tickCommands = result.commands.filter { it.commandType == ScheduleJobs.TICK_JOB }
            tickCommands.map { it.commandId }.assert().containsExactly(shard0RequestId)
            val derivedCommands = result.commands.filter { it.commandType != ScheduleJobs.TICK_JOB }
            val ran = (1 until SHARDS).flatMap { listOf("first-$it", "second-$it") }
            derivedCommands.map { it.ref.id }.assert().containsExactlyInAnyOrderElementsOf(ran)
            eventually { n.received("first-0") == 1 && n.received("second-0") == 1 }
            (0 until SHARDS).forEach { shard ->
                runs.count("first", shard).assert().isEqualTo(1)
                runs.count("second", shard).assert().isEqualTo(1)
            }
            n.tick(shards[0]).slot.assert().isEqualTo(2L)
            (1 until SHARDS).forEach { shard ->
                val tick = n.tick(shards[shard])
                tick.status.assert().isEqualTo(TimerStatus.PENDING)
                tick.slot.assert().isEqualTo(1L)
                tick.slotDueAt.assert().isEqualTo(later)
                tick.dueAt.assert().isEqualTo(later + 60_000)
            }
        }

    @Test
    fun `a full run of the due slot of a job of one handler dispatches its tick and advances the slot (#8995, #9026)`(): Unit =
        runBlocking {
            val runs = Runs()
            val n = pairNode(listOf(runs.handler("first", PAIR, { "first-item" })))
            val slotRequestId = n.tick(PAIR_REF).requestId
            val result = n.schedules.runJob(RunJobRequest(SHOP, PAIR.name))
            result.status.assert().isEqualTo(TriggerStatus.DISPATCHED)
            result.commands.single().commandId.assert().isEqualTo(slotRequestId)
            result.commands.single().commandType.assert().isEqualTo(ScheduleJobs.TICK_JOB)
            val tick = n.tick(PAIR_REF)
            tick.status.assert().isEqualTo(TimerStatus.PENDING)
            tick.slot.assert().isEqualTo(2L)
            eventually { n.received("first-item") == 1 }
            listOf(n).rounds(5)
            runs.count("first").assert().isEqualTo(1)
            n.received("first-item").assert().isEqualTo(1)
        }

    private companion object {
        const val PARTITIONS = 8
        const val SHARDS = 4
        const val STEPS = 5
        val CLAIM = 900.milliseconds
        val STEP = 540.milliseconds
        val RENEWAL_WAIT = 3.seconds
        val SLOT_DUE: Long = Instant.parse("2020-01-02T06:00:00Z").toEpochMilli()
        val MAX_INSTANT: Instant = Instant.ofEpochMilli(Long.MAX_VALUE)
        val SLOW = ScheduleJob("slow", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
        val SLOW_REF = ScheduleJobModel.refOf(SHOP, SLOW.name)
        val SHARDED = ScheduleJob("sharded", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SHARDED)
        val SENDING = ScheduleJob("sending", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
        val SENDING_REF = ScheduleJobModel.refOf(SHOP, SENDING.name)
        val TAKEN_UNTIL: Long = SLOT_DUE + 600_000
        val PAIR = ScheduleJob("pair", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
        val PAIR_REF = ScheduleJobModel.refOf(SHOP, PAIR.name)
        val PAIR_SHARDED = ScheduleJob("pair-sharded", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SHARDED)
        val AS_OF: Instant = Instant.parse("2020-01-01T06:00:00Z")
    }
}
