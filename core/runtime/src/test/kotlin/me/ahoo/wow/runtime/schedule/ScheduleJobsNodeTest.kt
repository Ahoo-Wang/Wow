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

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.schedule.DisableJob
import me.ahoo.wow.api.schedule.EnableJob
import me.ahoo.wow.api.schedule.JobRule
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.RescheduleJob
import me.ahoo.wow.api.schedule.ScheduleContext
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.ScheduleTick
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.api.schedule.TickJob
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.kernel.schedule.JobState
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.ClusterOptions
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.cluster.fastOptions
import me.ahoo.wow.runtime.health.HealthStatus
import me.ahoo.wow.runtime.health.NodeHealth
import me.ahoo.wow.runtime.node.NodeSampler
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SubscriptionFactory
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.RetryPolicy
import me.ahoo.wow.runtime.subscription.SubscriptionOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.timer.SHOP
import me.ahoo.wow.runtime.timer.SHOP_SERVICE
import me.ahoo.wow.runtime.timer.TimedBackends
import me.ahoo.wow.runtime.timer.TimerOptions
import me.ahoo.wow.runtime.timer.orderModel
import me.ahoo.wow.runtime.timer.shopManifest
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.observation.Observation
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.timer.TimerStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The jobs of `@OnSchedule` handlers on service nodes (decision D198), with in-memory backends: a SYSTEM job enabled
 * at startup ticks its handler slot after slot, a TENANT job runs per tenant once enabled there, in its own time
 * zone, a SHARDED job ticks every partition's instance exactly once per slot, each job's subscription reads its own
 * instances alone, and the host's configuration (`wow.schedules.<job>.*`, and only there) overrides or disables a job
 * and sets the retries of its subscription.
 */
class ScheduleJobsNodeTest {
    private val channel = LoopbackClusterChannel()
    private val nodes = CopyOnWriteArrayList<ServiceNode>()
    private val ticks = CopyOnWriteArrayList<ScheduleTick>()

    /** Each tick with the handler that got it. */
    private val handled = CopyOnWriteArrayList<Pair<String, ScheduleTick>>()

    /** The job instances each node's startup bringing-in-line commands have executed. */
    private val startupExecuted: MutableSet<Pair<String, AggregateRef>> = ConcurrentHashMap.newKeySet()

    @AfterEach
    fun stop(): Unit = runBlocking {
        nodes.forEach { it.stop() }
    }

    private fun handler(job: ScheduleJob, function: String = "on${job.name}"): ProcessorBinding<JobState> =
        ProcessorBinding.schedule("Jobs", function, job) { tick, _ ->
            ticks += tick
            handled += function to tick
            emptyList()
        }

    private fun node(
        name: String,
        backends: TimedBackends,
        jobs: List<ScheduleJob>,
        schedules: Map<String, JobOptions> = emptyMap(),
        handlers: List<ProcessorBinding<*>> = jobs.map { handler(it) },
        subscription: SubscriptionOptions = fastNodeOptions().subscription,
        cluster: ClusterOptions = fastNodeOptions().cluster,
        timers: TimerOptions = DEFAULT_TIMERS,
    ): ServiceNode = ServiceNode(
        SHOP_SERVICE,
        name,
        "$name.internal:9090",
        listOf(orderModel()),
        shopManifest(),
        backends,
        channel,
        options = fastNodeOptions().copyWith(
            cluster = cluster,
            timers = timers,
            schedules = schedules,
            subscription = subscription,
        ),
        subscriptions = SubscriptionBindings(mapOf(SHOP to handlers)),
        observer = object : Observer {
            override fun executing(command: Command<*>, commandType: String): Observation =
                if (command.operator == Operator.system(ScheduleJobs.COMPONENT)) {
                    object : Observation {
                        override fun end() {
                            startupExecuted += name to command.ref
                        }
                    }
                } else {
                    Observation.NONE
                }
        },
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
    }

    private suspend fun ServiceNode.send(ref: AggregateRef, body: Any): CommandResult {
        val context = context(SHOP)
        val model = context.models.first { it.type == ref.type }
        val id = "${ref.id}-${body.javaClass.simpleName}-${System.nanoTime()}"
        return context.coordinator.execute(
            model,
            Command(id, id, ref, body, operator = Operator("admin", ref.tenantId), wait = WaitPlan.COMMITTED),
        )
    }

    private suspend fun ServiceNode.tickTimer(ref: AggregateRef): Timer? =
        context(SHOP).backends.timers!!.find(ref, ScheduleJobs.TICK_KEY)

    /** The names of the events of [ref]'s last commit. */
    private suspend fun ServiceNode.lastEvents(ref: AggregateRef): List<String> =
        context(SHOP).backends.log.read(ref).toList().last().events.map { it.name }

    /**
     * Waits until this node's startup bringing-in-line command for [ref] has executed (alongside [SWEEP]'s shard in
     * [ref]'s partition, each instance in the partition running in its own coroutine).
     */
    private suspend fun ServiceNode.broughtInLine(ref: AggregateRef) {
        val shard = ScheduleJobModel.shardRef(SHOP, SWEEP.name, Partitioner.partitionOf(ref, PARTITIONS), PARTITIONS)
        eventually { (node to ref) in startupExecuted && tickTimer(shard)?.rule == SWEEP_LATER_RULE }
    }

    /**
     * Waits until this node, started beside [other], owns a share of the partitions: [other] handed it some, so it has
     * long answered what this node sent it as it started.
     */
    private suspend fun ServiceNode.splitWith(other: ServiceNode) {
        eventually {
            val mine = context(SHOP).ownership.owned
            mine.isNotEmpty() && (mine + other.context(SHOP).ownership.owned).size == PARTITIONS
        }
    }

    @Test
    fun `a SYSTEM job is enabled at startup and its handler gets each slot`(): Unit = runBlocking {
        // The outcome of each slot is written late, as under load: the handler gets a tick while its timer is FIRING.
        val backends = TimedBackends { SlowOutcomes(InMemoryTimerStore()) }
        val node = node("node-1", backends, listOf(EVERY_SECOND_SYSTEM)).also { it.start() }
        eventually { ticks.size >= 2 }
        // Slot after slot, each once (the subscription may start after the first one committed).
        ticks.map { it.slot }.zipWithNext().forEach { (before, after) -> after.assert().isGreaterThan(before) }
        ticks.first().tenantId.assert().isEqualTo(Caller.DEFAULT_TENANT)
        ticks.first().job.assert().isEqualTo("heartbeat")
        ticks.first().partition.assert().isNull()
        // A tick reaches its handler once its slot committed, which may be before the firing loop wrote the slot's
        // outcome: the timer is FIRING until then, and PENDING at a later slot after.
        val instance = ScheduleJobModel.refOf(SHOP, "heartbeat")
        val ticked = ticks.last().slot
        eventually { node.tickTimer(instance)?.let { it.status == TimerStatus.PENDING && it.slot > ticked } == true }
        val timer = checkNotNull(node.tickTimer(instance))
        timer.operator.assert().isEqualTo(Operator.system(ScheduleJobs.COMPONENT))
        node.registry.find(ScheduleJobs.typeOf(SHOP)).assert().isNotNull()
    }

    @Test
    fun `a TENANT job runs per tenant once enabled there, each by its own rule`(): Unit = runBlocking {
        val node = node("node-1", TimedBackends(), listOf(EVERY_SECOND_TENANT)).also { it.start() }
        val acme = ScheduleJobModel.refOf(SHOP, "report", "acme")
        val globex = ScheduleJobModel.refOf(SHOP, "report", "globex")
        node.send(acme, EnableJob("report", JobRule(timeZone = "Asia/Shanghai"))).status.assert()
            .isEqualTo(CommandResult.Status.SUCCEEDED)
        node.send(globex, EnableJob("report")).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        eventually { ticks.map { it.tenantId }.toSet() == setOf("acme", "globex") }
        node.tickTimer(acme)?.rule.assert().isEqualTo(ScheduleRule.Cron("* * * * * *", "Asia/Shanghai"))
        node.tickTimer(acme)?.operator.assert().isEqualTo(Operator.system(ScheduleJobs.COMPONENT, "acme"))
        // An unknown job is refused.
        node.send(ScheduleJobModel.refOf(SHOP, "report", "acme"), EnableJob("missing")).status.assert()
            .isEqualTo(CommandResult.Status.REJECTED)
        node.send(globex, DisableJob()).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        eventually { node.tickTimer(globex)?.status == TimerStatus.CANCELLED }
    }

    @Test
    fun `a sharded job ticks every partition's instance, each slot once`(): Unit = runBlocking {
        val backends = TimedBackends(partitions = 4)
        val node = node("node-1", backends, listOf(SHARDED)).also { it.start() }
        eventually { ticks.filter { it.slot >= 2 }.mapNotNull { it.partition }.toSet() == setOf(0, 1, 2, 3) }
        val byPartitionAndSlot = ticks.groupBy { it.partition to it.slot }
        byPartitionAndSlot.values.forEach { it.size.assert().isEqualTo(1) }
        ticks.mapNotNull { it.partition }.toSet().assert().containsExactlyInAnyOrder(0, 1, 2, 3)
        // Disabling and enabling through the gateway by job name acts on every partition's instance.
        val shards = (0 until 4).map { ScheduleJobModel.shardRef(SHOP, SHARDED.name, it, 4) }
        val disable = node.gateway.execute(
            ServerCommandRequest(
                context = SHOP,
                aggregate = ScheduleJobs.AGGREGATE,
                command = ScheduleJobs.DISABLE_JOB,
                body = CommandBody.Value(DisableJob()),
                caller = Caller.of(Caller.DEFAULT_TENANT, subject = "operator"),
                aggregateId = SHARDED.name,
            ),
        )
        disable.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        disable.ref.id.assert().isEqualTo(SHARDED.name)
        eventually { shards.all { node.tickTimer(it)?.status == TimerStatus.CANCELLED } }
        val enable = node.gateway.execute(
            ServerCommandRequest(
                context = SHOP,
                aggregate = ScheduleJobs.AGGREGATE,
                command = ScheduleJobs.ENABLE_JOB,
                body = CommandBody.Value(EnableJob(SHARDED.name)),
                caller = Caller.of(Caller.DEFAULT_TENANT, subject = "operator"),
                aggregateId = SHARDED.name,
            ),
        )
        enable.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        enable.ref.id.assert().isEqualTo(SHARDED.name)
        eventually { shards.all { node.tickTimer(it)?.status == TimerStatus.PENDING } }
    }

    @Test
    fun `each job's subscription should read its own instances alone`(): Unit = runBlocking {
        node("node-1", TimedBackends(partitions = 2), listOf(SHARDED, EVERY_SECOND_SYSTEM)).also { it.start() }
        eventually { handled.map { it.first }.toSet() == setOf("onshard", "onheartbeat") }
        eventually { handled.count { it.first == "onheartbeat" } >= 2 && handled.count { it.first == "onshard" } >= 4 }
        // A shard instance's tick names its partition: none reaches the SYSTEM job's handler, and each reaches the
        // SHARDED job's once.
        handled.filter { it.first == "onheartbeat" }.forEach { it.second.partition.assert().isNull() }
        val sharded = handled.filter { it.first == "onshard" }.map { it.second }
        sharded.forEach { it.partition.assert().isNotNull() }
        sharded.groupBy { it.partition to it.slot }.values.forEach { it.size.assert().isEqualTo(1) }
    }

    @Test
    fun `a job's retries should be configured under its name`(): Unit = runBlocking {
        val backends = TimedBackends()
        val attempts = AtomicInteger()
        val failing = ProcessorBinding.schedule("Jobs", "onheartbeat", EVERY_SECOND_SYSTEM) { _, _ ->
            attempts.incrementAndGet()
            error("The job's downstream is down.")
        }
        // The node's own retry takes three attempts; the job's one.
        val once = mapOf("heartbeat" to JobOptions(retry = HandlerRetry(maxAttempts = 1)))
        node("node-1", backends, listOf(EVERY_SECOND_SYSTEM), once, listOf(failing)).also { it.start() }
        val instance = ScheduleJobModel.refOf(SHOP, "heartbeat")
        eventually { backends.backends(SHOP).ledger.parked(SubscriptionId(SHOP, "Jobs.onheartbeat"), instance) != null }
        attempts.get().assert().isEqualTo(1)
    }

    @Test
    fun `a job's subscription configured by its name should fail the node`() {
        val retries = fastNodeOptions().subscription.copyWith(
            retries = mapOf(SubscriptionId(SHOP, "Jobs.onnightly") to HandlerRetry(maxAttempts = 2)),
        )
        assertThrownBy<WowConfigurationException> {
            node("node-1", TimedBackends(), listOf(NIGHTLY), subscription = retries)
        }.isInstanceOfSatisfying(WowConfigurationException::class.java) {
            it.key.assert().isEqualTo("wow.subscriptions.[shop.Jobs.onnightly]")
            it.message.assert().contains("runs the job nightly, which is configured under wow.schedules.nightly")
        }
    }

    @Test
    fun `the host's configuration overrides a job's rule, and a restart reschedules its instance`(): Unit =
        runBlocking {
            val backends = TimedBackends()
            val first = node("node-1", backends, listOf(NIGHTLY)).also { it.start() }
            val ref = ScheduleJobModel.refOf(SHOP, "nightly")
            eventually { first.tickTimer(ref)?.rule == NIGHTLY.rule }
            first.stop()
            val override = mapOf("nightly" to JobOptions(cron = "0 0 4 * * *", timeZone = "Asia/Tokyo"))
            val second = node("node-2", backends, listOf(NIGHTLY), override).also { it.start() }
            eventually { second.tickTimer(ref)?.rule == ScheduleRule.Cron("0 0 4 * * *", "Asia/Tokyo") }
            second.stop()
            val disabled = mapOf("nightly" to JobOptions(enabled = false))
            val third = node("node-3", backends, listOf(NIGHTLY), disabled).also { it.start() }
            eventually { third.tickTimer(ref)?.status == TimerStatus.CANCELLED }
        }

    @Test
    fun `an operator's disable outlives a node's start, and an operator's enable undoes it`(): Unit = runBlocking {
        // #7361: the next start enabled the instance again, as if nobody had disabled it.
        val backends = TimedBackends()
        val nightly = ScheduleJobModel.refOf(SHOP, "nightly")
        val first = node("node-1", backends, listOf(NIGHTLY, SWEEP)).also { it.start() }
        eventually { first.tickTimer(nightly)?.status == TimerStatus.PENDING }
        first.send(nightly, DisableJob()).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        first.stop()
        // Once the second node brought the instance's partition in line, its command was decided: it committed nothing.
        val second = node("node-2", backends, listOf(NIGHTLY, SWEEP), SWEEP_LATER).also { it.start() }
        second.broughtInLine(nightly)
        second.lastEvents(nightly).assert().containsExactly(ScheduleJobs.JOB_DISABLED, Schedules.SCHEDULE_CANCELLED)
        second.tickTimer(nightly)?.status.assert().isEqualTo(TimerStatus.CANCELLED)
        second.send(nightly, EnableJob("nightly")).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        eventually { second.tickTimer(nightly)?.status == TimerStatus.PENDING }
    }

    @Test
    fun `the configuration's disable ends when it enables the job again, an operator's over it does not`(): Unit =
        runBlocking {
            val backends = TimedBackends()
            val nightly = ScheduleJobModel.refOf(SHOP, "nightly")
            val disabled = mapOf("nightly" to JobOptions(enabled = false))
            suspend fun started(name: String, jobs: List<ScheduleJob>, options: Map<String, JobOptions>) =
                node(name, backends, jobs, options).also { it.start() }
            started("node-1", listOf(NIGHTLY), emptyMap()).let { node ->
                eventually { node.tickTimer(nightly)?.status == TimerStatus.PENDING }
                node.stop()
            }
            started("node-2", listOf(NIGHTLY), disabled).let { node ->
                eventually { node.tickTimer(nightly)?.status == TimerStatus.CANCELLED }
                node.stop()
            }
            // The configuration enables the job again: the start enables the instance it disabled.
            started("node-3", listOf(NIGHTLY), emptyMap()).let { node ->
                eventually { node.tickTimer(nightly)?.status == TimerStatus.PENDING }
                node.stop()
            }
            started("node-4", listOf(NIGHTLY), disabled).let { node ->
                eventually { node.tickTimer(nightly)?.status == TimerStatus.CANCELLED }
                // An operator disables it too, while the configuration does: the operator's disable holds.
                node.send(nightly, DisableJob()).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
                node.stop()
            }
            val last = node("node-5", backends, listOf(NIGHTLY, SWEEP), SWEEP_LATER).also { it.start() }
            last.broughtInLine(nightly)
            last.lastEvents(nightly).assert().containsExactly(ScheduleJobs.JOB_DISABLED)
        }

    @Test
    fun `a job a release adds is enabled once a node of that release acquires its instances' partitions`(): Unit =
        runBlocking {
            // #7351: the node of the new release sent the job's EnableJob as it started, to each partition's owner, a
            // node of the release before, which has other jobs but not this one and refused it: never enabled. A
            // SHARDED job has an instance in each partition, so some lie in those the earlier node keeps as they split.
            val backends = TimedBackends()
            val old = node("old", backends, listOf(YEARLY)).also { it.start() }
            // The earlier release runs, its own job's instance enabled.
            eventually { old.tickTimer(ScheduleJobModel.refOf(SHOP, YEARLY.name))?.status == TimerStatus.PENDING }
            val next = node("next", backends, listOf(YEARLY, SWEEP)).also { it.start() }
            next.splitWith(old)
            val shards = (0 until PARTITIONS).map { ScheduleJobModel.shardRef(SHOP, SWEEP.name, it, PARTITIONS) }
            // Once the instances in its share run, the earlier node decided what the new one sent it for the others.
            val share = next.context(SHOP).ownership.owned
            eventually { share.all { next.tickTimer(shards[it])?.status == TimerStatus.PENDING } }
            old.stop()
            eventually { shards.all { next.tickTimer(it)?.status == TimerStatus.PENDING } }
            shards.forEach { next.tickTimer(it)?.rule.assert().isEqualTo(SWEEP.rule) }
        }

    @Test
    fun `a job's changed default applies once a node with it acquires the instance's partition`(): Unit = runBlocking {
        val backends = TimedBackends()
        val nightly = ScheduleJobModel.refOf(SHOP, "nightly")
        val old = node("old", backends, listOf(NIGHTLY)).also { it.start() }
        eventually { old.tickTimer(nightly)?.rule == NIGHTLY.rule }
        val later = mapOf("nightly" to JobOptions(cron = "0 0 4 * * *"))
        val next = node("next", backends, listOf(NIGHTLY), later).also { it.start() }
        next.splitWith(old)
        old.stop()
        eventually { next.tickTimer(nightly)?.rule == ScheduleRule.Cron("0 0 4 * * *") }
    }

    @Test
    fun `an operator's disable and an operator's rule survive an acquisition`(): Unit = runBlocking {
        val backends = TimedBackends()
        val nightly = ScheduleJobModel.refOf(SHOP, "nightly")
        val yearly = ScheduleJobModel.refOf(SHOP, "yearly")
        val jobs = listOf(NIGHTLY, YEARLY, SWEEP)
        val first = node("node-1", backends, jobs).also { it.start() }
        eventually { first.tickTimer(nightly) != null && first.tickTimer(yearly) != null }
        first.send(nightly, DisableJob()).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        val june = JobRule(cron = "0 0 0 1 6 *")
        first.send(yearly, RescheduleJob(june)).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        first.stop()
        val second = node("node-2", backends, jobs, SWEEP_LATER).also { it.start() }
        second.broughtInLine(nightly)
        second.broughtInLine(yearly)
        second.lastEvents(nightly).assert().containsExactly(ScheduleJobs.JOB_DISABLED, Schedules.SCHEDULE_CANCELLED)
        second.tickTimer(yearly)?.rule.assert().isEqualTo(june.over(YEARLY.rule))
    }

    @Test
    fun `a configured job no handler runs, or two jobs of one name, fail the node`() {
        assertThrownBy<WowConfigurationException> {
            node("node-1", TimedBackends(), listOf(NIGHTLY), mapOf("other" to JobOptions()))
        }.hasMessageContaining("the job other").isInstanceOfSatisfying(WowConfigurationException::class.java) {
            it.key.assert().isEqualTo("wow.schedules.other")
        }
        assertThrownBy<IllegalArgumentException> {
            ScheduleJobRuntime.configured(
                mapOf(SHOP to listOf(NIGHTLY, NIGHTLY.copyWith(scope = JobScope.SHARDED))),
                emptyMap(),
            )
        }.hasMessageContaining("two jobs named nightly")
        ScheduleJobRuntime.configured(mapOf(SHOP to listOf(NIGHTLY, NIGHTLY), "empty" to emptyList()), emptyMap())
            .assert().isEqualTo(mapOf(SHOP to listOf(NIGHTLY)))
    }

    @Test
    fun `a node without jobs serves its job aggregate deciding for none, and the startup of a TENANT job sends nothing`():
        Unit = runBlocking {
        val node = node("node-1", TimedBackends(), emptyList()).also { it.start() }
        node.registry.find(ScheduleJobs.typeOf(SHOP)).assert().isNotNull()
        // An Enable of a job the node does not declare is refused as an unknown job.
        val refused = node.send(ScheduleJobModel.refOf(SHOP, "nightly"), EnableJob("nightly"))
        refused.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        refused.error?.code.assert().isEqualTo(FrameworkCodes.SCHEDULE_JOB_INVALID)
        ScheduleJobRuntime.startup(SHOP, listOf(EVERY_SECOND_TENANT), emptyMap(), 4).assert().isEmpty()
        ScheduleJobRuntime.startup(SHOP, listOf(SHARDED), emptyMap(), 2).map { it.second }.assert()
            .containsExactly(EnableJob("shard"), EnableJob("shard"))
        SubscriptionFactory.NONE.jobs(SHOP).assert().isEmpty()
        (SubscriptionFactory.NONE + SubscriptionBindings(mapOf(SHOP to listOf(handler(NIGHTLY))))).jobs(SHOP)
            .assert().isEqualTo(mapOf("Jobs.onnightly" to NIGHTLY))
    }

    @Test
    fun `the instance of a sharded job removed with the last handler is disabled at its next tick, its schedule cancelled`():
        Unit = runBlocking {
        val backends = TimedBackends(partitions = 1)
        val ref = ScheduleJobModel.shardRef(SHOP, SHARDED.name, 0, 1)
        val stores = backends.backends(SHOP)
        val old = node("old", backends, listOf(SHARDED)).also { it.start() }
        eventually { old.tickTimer(ref) != null }
        old.stop()
        // The next version declares no job at all: a SHARDED instance keeps its clean-up.
        val next = node("next", backends, emptyList()).also { it.start() }
        eventually { next.tickTimer(ref)?.status == TimerStatus.CANCELLED }
        stores.log.read(ref).toList().flatMap { it.events }.map { it.name }.assert()
            .contains(ScheduleJobs.JOB_DISABLED)
        stores.ledger.parked(SubscriptionId(SHOP, TimerOptions.PARKED_SUBSCRIPTION), ref).assert().isNull()
    }

    @Test
    fun `a leftover forwarded tick disables a sharded job and fails without disabling a non-sharded job`():
        Unit = runBlocking {
        val backends = TimedBackends(partitions = 2)
        val shardRef = ScheduleJobModel.shardRef(SHOP, SHARDED.name, 0, 2)
        val systemRef = ScheduleJobModel.refOf(SHOP, YEARLY.name)
        val old = node("old", backends, listOf(SHARDED, YEARLY)).also { it.start() }
        eventually { old.tickTimer(shardRef) != null && old.tickTimer(systemRef) != null }
        val shardTimer = checkNotNull(old.tickTimer(shardRef))
        val systemTimer = checkNotNull(old.tickTimer(systemRef))
        old.stop()
        // Two nodes of the next version, which declares no job, share the partitions. A forward waits for the owner's
        // reply until the command's own deadline, as a node's does by default (#7408).
        val forwards = fastOptions(forwardTimeout = WaitPlan.DEFAULT_TIMEOUT)
        val one = node("one", backends, emptyList(), cluster = forwards).also { it.start() }
        val two = node("two", backends, emptyList(), cluster = forwards).also { it.start() }
        eventually {
            val owned = one.context(SHOP).ownership.owned + two.context(SHOP).ownership.owned
            owned == setOf(0, 1) && one.context(SHOP).ownership.owned.intersect(two.context(SHOP).ownership.owned).isEmpty()
        }
        fun nonOwner(ref: AggregateRef): ServiceNode =
            if (Partitioner.partitionOf(ref, 2) in one.context(SHOP).ownership.owned) two else one

        // Non-sharded forwarded tick fails with SCHEDULE_JOB_INVALID and commits no JobDisabled (#10420).
        val systemSender = nonOwner(systemRef)
        val systemModel = checkNotNull(systemSender.registry.find(ScheduleJobs.typeOf(SHOP)))
        val systemSlot = ScheduleContext(systemTimer.id, ScheduleJobs.TICK_KEY, 1, System.currentTimeMillis(), 0)
        val systemTick = Command(
            systemTimer.requestId,
            systemTimer.requestId,
            systemRef,
            TickJob(),
            headers = systemSlot.headers(),
            wait = WaitPlan.COMMITTED,
            sourceAppendId = systemTimer.sourceAppendId,
        )
        val failed = systemSender.context(SHOP).coordinator.execute(systemModel, systemTick)
        failed.status.assert().isEqualTo(CommandResult.Status.FAILED)
        failed.error?.code.assert().isEqualTo(FrameworkCodes.SCHEDULE_JOB_INVALID)
        backends.backends(SHOP).log.read(systemRef).toList().flatMap { it.events }.map { it.name }.assert()
            .doesNotContain(ScheduleJobs.JOB_DISABLED)
        systemSender.tickTimer(systemRef)?.status.assert().isEqualTo(TimerStatus.PENDING)

        // Sharded forwarded tick still disables the instance on its owner.
        val shardSender = nonOwner(shardRef)
        val shardModel = checkNotNull(shardSender.registry.find(ScheduleJobs.typeOf(SHOP)))
        val shardSlot = ScheduleContext(shardTimer.id, ScheduleJobs.TICK_KEY, 1, System.currentTimeMillis(), 0)
        val shardTick = Command(
            shardTimer.requestId,
            shardTimer.requestId,
            shardRef,
            TickJob(),
            headers = shardSlot.headers(),
            wait = WaitPlan.COMMITTED,
            sourceAppendId = shardTimer.sourceAppendId,
        )
        shardSender.context(SHOP).coordinator.execute(shardModel, shardTick).status.assert()
            .isEqualTo(CommandResult.Status.SUCCEEDED)
        eventually { shardSender.tickTimer(shardRef)?.status == TimerStatus.CANCELLED }
        backends.backends(SHOP).log.read(shardRef).toList().flatMap { it.events }.map { it.name }.assert()
            .contains(ScheduleJobs.JOB_DISABLED)
    }

    @Test
    fun `a tenant job stays enabled and never parks while a rolled-back node without it ticks, then ticks once back`():
        Unit = runBlocking {
        // #10420: a release adds a TENANT job, a tenant enables it, the service rolls back to a node without the job
        // past the timer's retry attempts, then the release comes back: the instance must still tick.
        val backends = TimedBackends(partitions = 1)
        val ref = ScheduleJobModel.refOf(SHOP, EVERY_SECOND_TENANT.name, "acme")
        val stores = backends.backends(SHOP)
        val fastTimers = TimerOptions(
            pollInterval = 20.milliseconds,
            lookahead = 2.seconds,
            claimTtl = 1.seconds,
            retry = RetryPolicy(maxAttempts = 2, initialBackoff = 50.milliseconds, maxBackoff = 100.milliseconds),
        )
        val first = node("first", backends, listOf(EVERY_SECOND_TENANT), timers = fastTimers)
        first.start()
        first.send(ref, EnableJob(EVERY_SECOND_TENANT.name)).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        eventually { ticks.any { it.tenantId == "acme" && it.job == EVERY_SECOND_TENANT.name } }
        first.stop()
        val beforeRollback = ticks.last().slot

        // Roll back to a node without the job and let several retry rounds pass (well past maxAttempts = 2).
        val rolledBack = node("rolled-back", backends, emptyList(), timers = fastTimers).also { it.start() }
        val health = NodeHealth(rolledBack, NodeSampler(rolledBack))
        eventually {
            health.health().component(NodeHealth.SCHEDULES)?.let {
                it.status == HealthStatus.DEGRADED && it.details["unknownJobs"] == listOf("$SHOP.report")
            } == true
        }
        health.readiness().status.assert().isEqualTo(HealthStatus.UP)
        health.liveness().status.assert().isEqualTo(HealthStatus.UP)
        delay(500.milliseconds)
        eventually { rolledBack.tickTimer(ref)?.status == TimerStatus.PENDING }
        stores.log.read(ref).toList().flatMap { it.events }.map { it.name }.assert()
            .doesNotContain(ScheduleJobs.JOB_DISABLED)
        stores.ledger.parked(SubscriptionId(SHOP, TimerOptions.PARKED_SUBSCRIPTION), ref).assert().isNull()
        health.close()
        rolledBack.stop()

        // The release with the job returns: the instance ticks again with a newer slot.
        node("restored", backends, listOf(EVERY_SECOND_TENANT), timers = fastTimers).also { it.start() }
        eventually { ticks.any { it.tenantId == "acme" && it.slot > beforeRollback } }
    }

    @Test
    fun `disabling a permanently removed non-sharded job clears it from schedules health`(): Unit = runBlocking {
        val backends = TimedBackends(partitions = 1)
        val acme = ScheduleJobModel.refOf(SHOP, EVERY_SECOND_TENANT.name, "acme")
        val globex = ScheduleJobModel.refOf(SHOP, EVERY_SECOND_TENANT.name, "globex")
        val fastTimers = TimerOptions(
            pollInterval = 20.milliseconds,
            lookahead = 2.seconds,
            claimTtl = 1.seconds,
            retry = RetryPolicy(maxAttempts = 2, initialBackoff = 50.milliseconds, maxBackoff = 100.milliseconds),
        )
        val first = node("first", backends, listOf(EVERY_SECOND_TENANT), timers = fastTimers)
        first.start()
        first.send(acme, EnableJob(EVERY_SECOND_TENANT.name)).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        val enabledGlobex = first.send(globex, EnableJob(EVERY_SECOND_TENANT.name))
        enabledGlobex.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        eventually { first.tickTimer(acme) != null && first.tickTimer(globex) != null }
        first.stop()

        // A node without the job reports it in health until every enabled tenant disables its instance.
        val without = node("without", backends, emptyList(), timers = fastTimers).also { it.start() }
        val health = NodeHealth(without, NodeSampler(without))
        try {
            eventually {
                health.health().component(NodeHealth.SCHEDULES)?.let {
                    it.status == HealthStatus.DEGRADED && it.details["unknownJobs"] == listOf("$SHOP.report")
                } == true
            }
            // Wait until both tenants have been tried at least once so both are tracked in health.
            eventually {
                listOf(acme, globex).all {
                    without.tickTimer(it)?.outcome?.contains(FrameworkCodes.SCHEDULE_JOB_INVALID) == true
                }
            }
            without.send(acme, DisableJob()).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            eventually { without.tickTimer(acme)?.status == TimerStatus.CANCELLED }
            health.health().component(NodeHealth.SCHEDULES)!!.status.assert().isEqualTo(HealthStatus.DEGRADED)

            without.send(globex, DisableJob()).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            eventually {
                health.health().component(NodeHealth.SCHEDULES)?.let {
                    it.status == HealthStatus.UP && it.details.isEmpty()
                } == true
            }
        } finally {
            health.close()
        }
    }

    @Test
    fun `a hanging scheduled job parks after one timeout when maxInPlace matches its attempt timeout (#10337)`(): Unit =
        runBlocking {
            val backends = TimedBackends(partitions = PARTITIONS)
            val attempts = AtomicInteger()
            val hanging = ProcessorBinding.schedule(
                "Jobs",
                "on${EVERY_SECOND_SYSTEM.name}",
                EVERY_SECOND_SYSTEM,
            ) { _, _ ->
                attempts.incrementAndGet()
                delay(5.seconds)
                emptyList()
            }
            val schedules = mapOf(
                EVERY_SECOND_SYSTEM.name to JobOptions(
                    retry = HandlerRetry(
                        maxAttempts = 5,
                        initialBackoff = 1.milliseconds,
                        maxBackoff = 5.milliseconds,
                        timeout = 80.milliseconds,
                        maxInPlace = 80.milliseconds,
                    ),
                ),
            )
            val running = node(
                "n1",
                backends,
                listOf(EVERY_SECOND_SYSTEM),
                schedules = schedules,
                handlers = listOf(hanging),
            )
            running.start()
            val subscriptionId = SubscriptionId(SHOP, "Jobs.on${EVERY_SECOND_SYSTEM.name}")
            val ref = ScheduleJobModel.refOf(SHOP, EVERY_SECOND_SYSTEM.name)
            eventually(timeout = 5.seconds) {
                backends.backends(SHOP).ledger.parked(subscriptionId, ref) != null
            }
            attempts.get().assert().isEqualTo(1)
        }

    /**
     * A timer store that writes the outcome of a sent slot (FIRING to its next slot, PENDING) [OUTCOME_DELAY] late,
     * as a loaded node's firing loop may: the slot's command, and the tick its handler gets, come first.
     */
    private class SlowOutcomes(private val store: TimerStore) : TimerStore by store {
        override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
            if (changes.any { it.loaded.status == TimerStatus.FIRING }) {
                delay(OUTCOME_DELAY)
            }
            return store.settle(changes)
        }
    }

    private companion object {
        val DEFAULT_TIMERS = TimerOptions(pollInterval = 20.milliseconds, lookahead = 2.seconds, claimTtl = 1.seconds)
        val OUTCOME_DELAY = 300.milliseconds
        val EVERY_SECOND_SYSTEM = ScheduleJob("heartbeat", ScheduleRule.Cron("* * * * * *"))
        val EVERY_SECOND_TENANT = ScheduleJob("report", ScheduleRule.Cron("* * * * * *"), JobScope.TENANT)
        val SHARDED = ScheduleJob("shard", ScheduleRule.Cron("* * * * * *"), JobScope.SHARDED)
        val NIGHTLY = ScheduleJob("nightly", ScheduleRule.Cron("0 0 3 * * *"))
        val YEARLY = ScheduleJob("yearly", ScheduleRule.Cron("0 0 0 1 1 *"))

        /** A SHARDED job of a daily rule, which [SWEEP_LATER] moves an hour on: a node of it marks each partition. */
        val SWEEP = ScheduleJob("sweep", ScheduleRule.Cron("0 0 5 * * *"), JobScope.SHARDED)
        val SWEEP_LATER = mapOf("sweep" to JobOptions(cron = "0 0 6 * * *"))
        val SWEEP_LATER_RULE = ScheduleRule.Cron("0 0 6 * * *")

        /** The partitions of [TimedBackends]' logs. */
        const val PARTITIONS = 4
    }
}
