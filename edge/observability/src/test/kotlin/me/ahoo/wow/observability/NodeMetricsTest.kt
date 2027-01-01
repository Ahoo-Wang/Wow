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

package me.ahoo.wow.observability

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.NodeSampler
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SubscriptionFactory
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.node.overdueTimers
import me.ahoo.wow.runtime.node.pauses
import me.ahoo.wow.runtime.node.stalled
import me.ahoo.wow.runtime.node.throttled
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.access.ClaimedLog
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.store.CoveringCheckpoints
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The gauges [NodeMetrics] samples: parked entries, where each subscription of the log stands, and overdue timers. */
class NodeMetricsTest {
    private val telemetry = Telemetry()
    private val memory = InMemoryBackends(2)

    /** While set, the sales context's ledger fails to list its entries, as one that is unreachable. */
    @Volatile
    private var broken = false

    /** While set, the sales context's log fails to read its heads, as one that is unreachable. */
    @Volatile
    private var headsDown = false

    /**
     * While set, the log records this walk of another access schema and refuses this node's claim, as it does while a
     * node of that schema is left (a rolling deployment that changes the schema).
     */
    @Volatile
    private var foreign: AccessWalk? = null

    /** While set, the sales context's timers can be read but not claimed, as those of a store that refuses writes. */
    @Volatile
    private var timersReadOnly = false

    private val backends = BackendFactory { context ->
        val opened = memory.backends(context)
        val ledger = opened.ledger
        val log = opened.log
        val timers = checkNotNull(opened.timers)
        // Still the log whose aggregates the node walks: a log that is not leaves the access walk undone.
        val walks = checkNotNull(log.accessWalks)
        opened.copyWith(
            log = object : EventLog by log {
                override suspend fun heads(partitions: Collection<Int>): Map<Int, Long?> {
                    check(!headsDown) { "The log is unreachable." }
                    return log.heads(partitions)
                }

                override val accessWalks: AccessWalks = object : AccessWalks by walks {
                    override suspend fun walk(type: AggregateType): AccessWalk? = foreign ?: walks.walk(type)

                    override suspend fun replace(
                        type: AggregateType,
                        before: AccessWalk?,
                        after: AccessWalk,
                    ): Boolean = foreign == null && walks.replace(type, before, after)

                    override suspend fun <T> afterClaim(type: AggregateType, block: suspend (ClaimedLog) -> T): T =
                        block(ClaimedLog.of(log, this, type, walk(type)))
                }
            },
            ledger = object : FailureLedger by ledger {
                override suspend fun list(
                    subscription: SubscriptionId,
                    after: AggregateRef?,
                    limit: Int,
                    tenantId: String?,
                ): List<ParkedAggregate> {
                    check(!broken) { "The ledger is unreachable." }
                    return ledger.list(subscription, after, limit, tenantId)
                }

                override suspend fun count(subscription: SubscriptionId, max: Int): Int {
                    check(!broken) { "The ledger is unreachable." }
                    return ledger.count(subscription, max)
                }
            },
            timers = object : TimerStore by timers {
                override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
                    if (timersReadOnly) throw StorageUnavailableException("The timers cannot be written.")
                    return timers.settle(changes)
                }
            },
        )
    }

    /** While set, the board's view store is unavailable: the board pauses its partitions (decision D243). */
    @Volatile
    private var down = false

    /** While set, the board's downstream pushes back: the board throttles its partitions (decision D263). */
    @Volatile
    private var pushingBack = false

    /** While set, the board's handler waits for it to complete: the board stalls in the order's partition (#8425). */
    @Volatile
    private var hanging: CompletableDeferred<Unit>? = null

    /** A projection of the orders that fails on the orders whose id starts with `bad`, which it parks at once. */
    private val board = SubscriptionFactory {
        listOf(
            Subscription(BOARD, SubscriptionFilter(SALES)) { entry ->
                hanging?.await()
                if (down) {
                    throw StorageUnavailableException("The board's view store is unavailable; retry later.")
                }
                if (pushingBack) {
                    throw WowProblemException(
                        "wow.wait.timeout",
                        504,
                        RetryAdvice.SAME_REQUEST,
                        null,
                        "The board's downstream timed out.",
                    )
                }
                check(!entry.ref.id.startsWith("bad")) { "The board cannot show ${entry.ref}." }
            },
        )
    }

    private val node = ServiceNode(
        SALES_SERVICE,
        "sales-1",
        "sales-1.internal:9090",
        listOf(orderModel()),
        salesManifest(),
        backends,
        LoopbackClusterChannel(),
        // A board's attempt past 300 ms stalls its partition, well before its 5-minute timeout.
        options = fastNodeOptions(maxAttempts = 1).let {
            it.copyWith(subscription = it.subscription.copyWith(stalledAfter = 300.milliseconds))
        },
        subscriptions = board,
    )

    @AfterEach
    fun stop(): Unit = runBlocking {
        node.stop()
    }

    private suspend fun place(id: String) {
        val result = node.gateway.execute(
            ServerCommandRequest(SALES, "order", "PlaceOrder", CommandBody.of("""{"quantity":1}"""), aggregateId = id),
        )
        result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    private fun gauge(name: String, vararg tags: String): List<Double> =
        telemetry.meters.find(name).tags(*tags).gauges().map { it.value() }

    @Test
    fun `a sample should gauge the parked entries and where each subscription stands`(): Unit = runBlocking {
        node.start()
        listOf("good-1", "good-2", "bad-1", "bad-2").forEach { place(it) }
        eventually { node.parked.list(SubscriptionId(SALES, BOARD)).entries.size == 2 }
        val runtime = node.context(SALES).logGroups.single().subscriptions
        val heads = (0 until 2).associateWith { node.context(SALES).backends.log.head(it) ?: 0L }
        eventually { runtime.positions().filter { it.subscription == BOARD }.all { it.watermark == heads[it.partition] } }
        // The node walks every type of its context on its own, once.
        eventually { node.context(SALES).accessWalking?.walks()?.get(ORDER)?.completed == true }
        val metrics = NodeMetrics(node, telemetry.meters, NodeSampler(node))
        metrics.sample()
        gauge(WowMetrics.ACCESS_WALK_PENDING.name, WowMetrics.CONTEXT, SALES, WowMetrics.AGGREGATE, ORDER.name)
            .assert().containsExactly(0.0)
        val walked = node.context(SALES).accessWalking!!.walks().getValue(ORDER).walked.toDouble()
        gauge(WowMetrics.ACCESS_WALK_WALKED.name, WowMetrics.CONTEXT, SALES, WowMetrics.AGGREGATE, ORDER.name)
            .assert().containsExactly(walked)
        gauge(WowMetrics.PARKED_AGGREGATES.name, WowMetrics.SUBSCRIPTION, BOARD).assert().containsExactly(2.0)
        val board = arrayOf(*groupOf(runtime.group), WowMetrics.SUBSCRIPTION, BOARD)
        gauge(WowMetrics.POSITION.name, *board).sum().assert().isEqualTo(heads.values.sum().toDouble())
        gauge(WowMetrics.BACKLOG.name, *board).assert().containsOnly(0.0)
        gauge(WowMetrics.PROGRESS.name, *board).assert().containsOnly(1.0)
        // Nothing in flight once the commands settled (review A5-11).
        listOf(
            WowMetrics.EXECUTOR_IN_FLIGHT.name,
            WowMetrics.EXECUTOR_LANES.name,
            WowMetrics.APPEND_QUEUE_DEPTH.name
        ).forEach {
            gauge(it, WowMetrics.CONTEXT, SALES).assert().containsExactly(0.0)
        }
        // Counted up to the bound, a page at a time.
        val capped = Telemetry()
        NodeMetrics(node, capped.meters, NodeSampler(node, maxParked = 1)).sample()
        capped.meters.find(WowMetrics.PARKED_AGGREGATES.name).tags(WowMetrics.SUBSCRIPTION, BOARD).gauge()!!.value()
            .assert().isEqualTo(1.0)
    }

    @Test
    fun `another schema's walk the log records, completed, leaves this node's pending with nothing walked`(): Unit =
        runBlocking {
            foreign = AccessWalk("department:integer", epoch = 1, heads = emptyMap(), walked = 7, completed = true)
            node.start()
            place("good-1")
            val walking = checkNotNull(node.context(SALES).accessWalking)
            eventually { walking.walks()[ORDER] == foreign }
            walking.ownWalk(ORDER).assert().isNull()
            val metrics = NodeMetrics(node, telemetry.meters, NodeSampler(node))
            metrics.sample()
            val tags = arrayOf(WowMetrics.CONTEXT, SALES, WowMetrics.AGGREGATE, ORDER.name)
            gauge(WowMetrics.ACCESS_WALK_PENDING.name, *tags).assert().containsExactly(1.0)
            gauge(WowMetrics.ACCESS_WALK_WALKED.name, *tags).assert().containsExactly(0.0)
            // No node of that schema is left: this node claims its own, and walks it.
            foreign = null
            eventually { walking.ownWalk(ORDER)?.completed == true }
            metrics.sample()
            gauge(WowMetrics.ACCESS_WALK_PENDING.name, *tags).assert().containsExactly(0.0)
            gauge(WowMetrics.ACCESS_WALK_WALKED.name, *tags)
                .assert().containsExactly(walking.ownWalk(ORDER)!!.walked.toDouble())
        }

    @Test
    fun `a sample should gauge the partitions paused on a systemic failure, and none once resumed`(): Unit =
        runBlocking {
            node.start()
            down = true
            place("good-1")
            eventually { node.pauses.paused().isNotEmpty() }
            val paused = node.pauses.paused().single()
            paused.subscription.assert().isEqualTo(BOARD)
            val metrics = NodeMetrics(node, telemetry.meters, NodeSampler(node))
            metrics.sample()
            val board = arrayOf(*groupOf(paused.group), WowMetrics.SUBSCRIPTION, BOARD)
            // One series per subscription, counting its paused partitions.
            gauge(WowMetrics.PAUSED_PARTITIONS.name, *board).assert().containsExactly(1.0)
            down = false
            eventually { node.pauses.paused().isEmpty() }
            metrics.sample()
            gauge(WowMetrics.PAUSED_PARTITIONS.name, *board).assert().containsOnly(0.0)
            node.parked.list(SubscriptionId(SALES, BOARD)).entries.assert().isEmpty()
        }

    @Test
    fun `a sample should gauge how long a partition has stalled, and 0 once its attempt ends`(): Unit = runBlocking {
        node.start()
        val gate = CompletableDeferred<Unit>().also { hanging = it }
        place("good-1")
        eventually { node.stalled.isNotEmpty() }
        val stalled = node.stalled.single()
        val metrics = NodeMetrics(node, telemetry.meters, NodeSampler(node))
        metrics.sample()
        val partition = arrayOf(
            *groupOf(stalled.group),
            WowMetrics.SUBSCRIPTION,
            BOARD,
            WowMetrics.PARTITION,
            stalled.partition.toString(),
        )
        gauge(WowMetrics.STALLED.name, *partition).single().assert().isGreaterThanOrEqualTo(0.3)
        // Every other partition the board runs here reads 0: nothing waits there.
        telemetry.meters.find(WowMetrics.STALLED.name).tags(WowMetrics.SUBSCRIPTION, BOARD).gauges()
            .filterNot { it.id.getTag(WowMetrics.PARTITION) == stalled.partition.toString() }
            .map { it.value() }.assert().isNotEmpty().containsOnly(0.0)
        hanging = null
        gate.complete(Unit)
        eventually { node.stalled.isEmpty() }
        metrics.sample()
        gauge(WowMetrics.STALLED.name, *partition).assert().containsOnly(0.0)
    }

    @Test
    fun `a sample should gauge the partitions throttled on backpressure, and none once they recover`(): Unit =
        runBlocking {
            node.start()
            pushingBack = true
            place("good-1")
            eventually { node.throttled.isNotEmpty() }
            val throttled = node.throttled.single()
            val metrics = NodeMetrics(node, telemetry.meters, NodeSampler(node))
            metrics.sample()
            val board = arrayOf(*groupOf(throttled.group), WowMetrics.SUBSCRIPTION, BOARD)
            gauge(WowMetrics.THROTTLED_PARTITIONS.name, *board).assert().containsExactly(1.0)
            gauge(WowMetrics.PAUSED_PARTITIONS.name, *board).assert().containsExactly(0.0)
            pushingBack = false
            eventually { node.throttled.isEmpty() }
            metrics.sample()
            gauge(WowMetrics.THROTTLED_PARTITIONS.name, *board).assert().containsOnly(0.0)
            node.parked.list(SubscriptionId(SALES, BOARD)).entries.assert().isEmpty()
        }

    @Test
    fun `a sample should gauge how long the oldest due timer waits, 0 once sent, and nothing without partitions`(): Unit =
        runBlocking {
            val metrics = NodeMetrics(node, telemetry.meters, NodeSampler(node))
            val sales = arrayOf(WowMetrics.CONTEXT, SALES)
            metrics.sample()
            gauge(WowMetrics.TIMER_OVERDUE.name, *sales).assert().isEmpty()

            node.start()
            eventually { node.overdueTimers.isNotEmpty() }
            metrics.sample()
            gauge(WowMetrics.TIMER_OVERDUE.name, *sales).assert().containsExactly(0.0)

            // The store answers every read, its health probe's too, but takes no claim: the timer is never sent.
            timersReadOnly = true
            cancelSince(30.seconds)
            eventually { node.overdueTimers[SALES]?.isPositive() == true }
            metrics.sample()
            gauge(WowMetrics.TIMER_OVERDUE.name, *sales).single().assert().isGreaterThanOrEqualTo(30.0)

            timersReadOnly = false
            eventually { node.overdueTimers[SALES] == Duration.ZERO }
            metrics.sample()
            gauge(WowMetrics.TIMER_OVERDUE.name, *sales).assert().containsExactly(0.0)

            node.stop()
            metrics.sample()
            gauge(WowMetrics.TIMER_OVERDUE.name, *sales).assert().isEmpty()
        }

    /** Schedules a cancellation of an order, which was due [ago]. */
    private suspend fun cancelSince(ago: Duration) {
        val order = ORDER.ref("t", "o-1")
        val due = System.currentTimeMillis() - ago.inWholeMilliseconds
        checkNotNull(node.context(SALES).backends.timers).put(
            Timer(
                id = "$order#cancel@1",
                owner = order,
                key = "cancel",
                version = 1,
                partition = 0,
                rule = ScheduleRule.At(due),
                dueAt = due,
                target = order,
                commandType = orderModel().commandTypes.first { it.type == CancelOrder::class.java }.name,
                body = "{}",
                sourceRequestId = "req-1",
                sourceAppendId = "append-1",
            ),
        )
    }

    @Test
    fun `a node that no longer runs a partition removes its gauges, and the parked count with partition 0`(): Unit =
        runBlocking {
            // Review A3-13: a partition handed off leaves no stale gauge, and one node reports the service's ledger.
            node.start()
            listOf("good-1", "bad-1").forEach { place(it) }
            eventually { node.parked.list(SubscriptionId(SALES, BOARD)).entries.size == 1 }
            val metrics = NodeMetrics(node, telemetry.meters, NodeSampler(node))
            metrics.reportsParked().assert().isTrue()
            metrics.sample()
            gauge(WowMetrics.PARKED_AGGREGATES.name, WowMetrics.SUBSCRIPTION, BOARD).assert().containsExactly(1.0)
            gauge(WowMetrics.POSITION.name, WowMetrics.SUBSCRIPTION, BOARD).assert().isNotEmpty()

            node.stop()
            metrics.reportsParked().assert().isFalse()
            metrics.sample()
            telemetry.meters.find(WowMetrics.PARKED_AGGREGATES.name).gauges().assert().isEmpty()
            telemetry.meters.find(WowMetrics.POSITION.name).gauges().assert().isEmpty()
            telemetry.meters.find(WowMetrics.BACKLOG.name).gauges().assert().isEmpty()
            telemetry.meters.find(WowMetrics.PROGRESS.name).gauges().assert().isEmpty()
        }

    @Test
    fun `a gauge should keep its last value while a sample cannot read its subject, then follow it (#6858)`(): Unit =
        runBlocking {
            node.start()
            listOf("good-1", "bad-1", "bad-2").forEach { place(it) }
            eventually { node.parked.list(SubscriptionId(SALES, BOARD)).entries.size == 2 }
            val runtime = node.context(SALES).logGroups.single().subscriptions
            val heads = (0 until 2).associateWith { node.context(SALES).backends.log.head(it) ?: 0L }
            eventually {
                runtime.positions().filter { it.subscription == BOARD }.all { it.watermark == heads[it.partition] }
            }
            val metrics = NodeMetrics(node, telemetry.meters, NodeSampler(node))
            metrics.sample()
            val board = arrayOf(*groupOf(runtime.group), WowMetrics.SUBSCRIPTION, BOARD)
            gauge(WowMetrics.PARKED_AGGREGATES.name, WowMetrics.SUBSCRIPTION, BOARD).assert().containsExactly(2.0)
            val backlog = gauge(WowMetrics.BACKLOG.name, *board)
            val progress = gauge(WowMetrics.PROGRESS.name, *board)
            backlog.assert().isNotEmpty()

            // The ledger and the log cannot be read for a sample: the two entries are still parked, and an alert on
            // the gauges holds, neither cleared nor fired.
            broken = true
            headsDown = true
            metrics.sample()
            gauge(WowMetrics.PARKED_AGGREGATES.name, WowMetrics.SUBSCRIPTION, BOARD).assert().containsExactly(2.0)
            gauge(WowMetrics.BACKLOG.name, *board).assert().isEqualTo(backlog)
            gauge(WowMetrics.PROGRESS.name, *board).assert().isEqualTo(progress)

            broken = false
            headsDown = false
            place("bad-3")
            eventually { node.parked.list(SubscriptionId(SALES, BOARD)).entries.size == 3 }
            metrics.sample()
            gauge(WowMetrics.PARKED_AGGREGATES.name, WowMetrics.SUBSCRIPTION, BOARD).assert().containsExactly(3.0)
            gauge(WowMetrics.BACKLOG.name, *board).assert().hasSameSizeAs(backlog)
        }

    @Test
    fun `sampling should go on every interval, past a sample that fails, until it is closed`(): Unit = runBlocking {
        node.start()
        place("good-1")
        val sampler = NodeSampler(node, interval = 20.milliseconds)
        NodeMetrics(node, telemetry.meters, sampler)
        broken = true
        sampler.start()
        sampler.start()
        // While the ledger is down, every sample fails before it gauges anything.
        kotlinx.coroutines.delay(100.milliseconds)
        telemetry.meters.find(WowMetrics.PARKED_AGGREGATES.name).gauges().assert().isEmpty()
        broken = false
        eventually(
            5.seconds
        ) { gauge(WowMetrics.PARKED_AGGREGATES.name, WowMetrics.SUBSCRIPTION, BOARD) == listOf(0.0) }
        sampler.close()
    }

    @Test
    fun `a sample should gauge failing partitions even while all partitions are restarting without positions`(): Unit =
        runBlocking {
            val single = InMemoryBackends(1)
            val currentLife = java.util.concurrent.atomic.AtomicReference("life-1")
            val failCheckpointLoads = java.util.concurrent.atomic.AtomicBoolean(false)
            val restartNode = ServiceNode(
                SALES_SERVICE,
                "sales-restart",
                "sales-restart.internal:9090",
                listOf(orderModel()),
                salesManifest(),
                BackendFactory { context ->
                    val opened = single.backends(context)
                    val base = opened.checkpoints
                    opened.copyWith(
                        checkpoints = object : CheckpointStore by base {
                            override suspend fun loadCheckpoint(
                                group: CheckpointGroup,
                                subscription: String,
                                partition: Int,
                            ): Checkpoint? {
                                if (failCheckpointLoads.get()) {
                                    throw StorageUnavailableException("checkpoint store unavailable")
                                }
                                return base.loadCheckpoint(group, subscription, partition)
                            }
                        },
                        covering = object : CoveringCheckpoints {
                            override suspend fun life(): String = currentLife.get()

                            override suspend fun saveAll(
                                life: String,
                                group: CheckpointGroup,
                                checkpoints: List<Checkpoint>,
                            ): Boolean {
                                if (life != currentLife.get()) {
                                    return false
                                }
                                base.saveAll(group, checkpoints)
                                return true
                            }
                        },
                    )
                },
                LoopbackClusterChannel(),
                options = fastNodeOptions(),
                subscriptions = SubscriptionFactory {
                    listOf(Subscription(BOARD, SubscriptionFilter(SALES)) {})
                },
            )
            try {
                restartNode.start()
                val metrics = NodeMetrics(restartNode, telemetry.meters, NodeSampler(restartNode))
                val group = restartNode.context(SALES).logGroups.first().subscriptions.shown()
                val board = arrayOf(*groupOf(group), WowMetrics.SUBSCRIPTION, BOARD)
                metrics.sample()
                gauge(WowMetrics.FAILING_PARTITIONS.name, *board).assert().containsExactly(0.0)

                // Advance once so checkpoint saves under life-1, then end crash-life and block restart checkpoint loads.
                // Use WaitPlan.COMMITTED so the trigger commit never waits on wow.snapshot while partition 0 restarts.
                suspend fun commit(id: String) {
                    val result = restartNode.gateway.execute(
                        ServerCommandRequest(
                            SALES,
                            "order",
                            "PlaceOrder",
                            CommandBody.of("""{"quantity":1}"""),
                            aggregateId = id,
                            wait = WaitPlan.COMMITTED,
                        ),
                    )
                    result.status.assert().describedAs("commit($id): error=${result.error}")
                        .isEqualTo(CommandResult.Status.SUCCEEDED)
                }
                val baseCheckpoints = single.backends(SALES).checkpoints
                commit("first-1")
                eventually {
                    (baseCheckpoints.loadCheckpoint(group, BOARD, 0)?.position ?: 0L) >= 1L
                }
                currentLife.set("life-2")
                failCheckpointLoads.set(true)
                commit("first-2")

                // While partition 0 is restarting, the runtime has NO positions, yet failing.partitions is 1.
                eventually {
                    metrics.sample()
                    restartNode.context(SALES).logGroups.first().subscriptions.positions().isEmpty() &&
                        gauge(WowMetrics.FAILING_PARTITIONS.name, *board) == listOf(1.0)
                }

                failCheckpointLoads.set(false)
                eventually {
                    metrics.sample()
                    gauge(WowMetrics.FAILING_PARTITIONS.name, *board) == listOf(0.0)
                }
            } finally {
                failCheckpointLoads.set(false)
                restartNode.stop()
            }
        }

    @Test
    fun `progress should be the share of the log handled, all of an empty log`() {
        NodeMetrics.progress(0, 0).assert().isEqualTo(1.0)
        NodeMetrics.progress(5, 20).assert().isEqualTo(0.25)
        NodeMetrics.progress(30, 20).assert().isEqualTo(1.0)
        assertThrows<IllegalArgumentException> { NodeSampler(node, interval = 0.seconds) }
        assertThrows<IllegalArgumentException> { NodeSampler(node, maxParked = 0) }
    }

    private companion object {
        const val BOARD = "board"
    }

    /** The tags a subscription's metrics name [group] by: its name, and the incarnation it reads, empty for none. */
    private fun groupOf(group: CheckpointGroup): Array<String> =
        arrayOf(WowMetrics.GROUP, group.group.name, WowMetrics.INCARNATION, group.incarnation)
}
