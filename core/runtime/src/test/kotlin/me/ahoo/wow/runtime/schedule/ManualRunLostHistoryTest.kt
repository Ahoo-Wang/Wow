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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.client.toCommandRequest
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.JobTriggerResult
import me.ahoo.wow.runtime.node.RunJobRequest
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.TriggerStatus
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.BASE_NOW
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.ReceiveStock
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.SHOP
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.SHOP_SERVICE
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.manifest
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.orderModel
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.stockModel
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.stockType
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.timer.TimedBackends
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A manual run of a sharded job some of whose instances have a history the log does not hold whole: each of them fails,
 * the answer saying so, and is not run as one never enabled nor disabled; the job's other instances run. A store that
 * is out ends the run, whose answer keeps what the instances before it sent (#10353).
 */
class ManualRunLostHistoryTest {
    /** The log, but for the read of the streams of each of [broken] from [failFrom] on: each twice, or [failure]. */
    private class BreakableLog(private val inner: EventLog) : EventLog by inner {
        @Volatile
        var broken: Set<AggregateRef> = emptySet()

        @Volatile
        var failure: Exception? = null

        @Volatile
        var failFrom: Int = 1

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> {
            if (ref !in broken || fromVersion < failFrom) return inner.read(ref, fromVersion, toVersion)
            return flow {
                failure?.let { throw it }
                inner.read(ref, fromVersion, toVersion).collect { stream ->
                    emit(stream)
                    emit(stream)
                }
            }
        }
    }

    private val nodes = CopyOnWriteArrayList<ServiceNode>()

    /** The partitions whose instance's handler ran, in their order. */
    private val ran = CopyOnWriteArrayList<Int?>()
    private val shards = (0..3).map { ScheduleJobModel.shardRef(SHOP, "sharded", it, 4) }
    private lateinit var log: BreakableLog

    @AfterEach
    fun tearDown(): Unit = runBlocking { nodes.forEach { it.stop() } }

    /** A started node of a job of four instances, each of which receives stock into `p-<its partition>`. */
    private suspend fun started(): ServiceNode {
        val job = ScheduleJob("sharded", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SHARDED)
        val derives = listOf(ReceiveStock::class.java)
        val handler = ProcessorBinding.schedule("Jobs", "sharded", job, derives = derives) { tick, _ ->
            ran += tick.partition
            listOf(ReceiveStock(1).toCommandRequest(stockType.ref(tick.tenantId, "p-${tick.partition}")))
        }
        val timed = TimedBackends(partitions = 4)
        val backends = BackendFactory { context ->
            val base = timed.backends(context)
            log = BreakableLog(base.log)
            // No snapshots: the instance's state is its history.
            ContextBackends(log, base.checkpoints, base.leases, base.ledger, timers = base.timers)
        }
        val channel = LoopbackClusterChannel()
        val node = ServiceNode(
            SHOP_SERVICE,
            "n-lost",
            "n-lost.internal:9090",
            listOf(orderModel(), stockModel()),
            manifest(),
            backends,
            channel,
            clock = Clock.fixed(BASE_NOW, ZoneOffset.UTC),
            options = fastNodeOptions(),
            subscriptions = SubscriptionBindings(mapOf(SHOP to listOf(handler))),
        ).also { nodes += it }
        channel.bind(node.address, node.forwardHandler)
        node.start()
        eventually { shards.all { node.context(SHOP).backends.timers!!.find(it, ScheduleJobs.TICK_KEY) != null } }
        return node
    }

    private suspend fun ServiceNode.run(): JobTriggerResult = schedules.runJob(RunJobRequest(SHOP, "sharded"))

    private fun JobTriggerResult.stock(): List<String> = commands.map { it.ref.id }

    @Test
    fun `instances whose history is not whole fail alone, the answer naming each, and the job's others run`(): Unit =
        runBlocking {
            val node = started()
            log.broken = setOf(shards[1], shards[3])
            val run = node.run()
            run.status.assert().isEqualTo(TriggerStatus.FAILED)
            run.reason.assert()
                .startsWith("2 of 4 instances of job 'sharded' (${shards[1].id}, ${shards[3].id}) failed, the first ")
                .contains(shards[1].toString()).contains("not contiguous")
            ran.assert().containsExactly(0, 2)
            run.stock().assert().containsExactly("p-0", "p-2")
        }

    @Test
    fun `an instance that cannot read the ticks before it fails alone, and the job's others run`(): Unit = runBlocking {
        val node = started()
        log.failure = IllegalStateException("The ticks cannot be read.")
        // Its state is read from version 1 on: only the look for the ticks before it fails.
        log.failFrom = 2
        log.broken = setOf(shards[1])
        val run = node.run()
        run.status.assert().isEqualTo(TriggerStatus.FAILED)
        run.reason.assert().startsWith(
            "1 of 4 instances of job 'sharded' (${shards[1].id}) failed, the first with: " +
                IllegalStateException::class.java.name,
        )
        ran.assert().containsExactly(0, 2, 3)
        run.stock().assert().containsExactly("p-0", "p-2", "p-3")
    }

    @Test
    fun `a store that is out ends the run, which says what was sent before and what was not run, unless nothing was`():
        Unit = runBlocking {
        val node = started()
        log.failure = StorageUnavailableException("The log is unavailable.")
        log.broken = setOf(shards[1])
        val ended = node.run()
        ended.status.assert().isEqualTo(TriggerStatus.FAILED)
        ended.reason.assert().startsWith(
            "3 of 4 instances of job 'sharded' (${shards.drop(1).joinToString { it.id }}) were not run, " +
                "a store being unavailable: ${StorageUnavailableException::class.java.name}",
        )
        ended.stock().assert().containsExactly("p-0")
        ran.assert().containsExactly(0)

        // No instance has run: the failure is the store's.
        log.broken = setOf(shards[0])
        ran.clear()
        assertThrows<StorageUnavailableException> { node.run() }
        ran.assert().isEmpty()

        // Nor when its state was read and the look for the ticks before it fails.
        log.failFrom = 2
        assertThrows<StorageUnavailableException> { node.run() }
        ran.assert().isEmpty()

        log.broken = emptySet()
        node.run().status.assert().isEqualTo(TriggerStatus.EXECUTED)
        ran.assert().containsExactly(0, 1, 2, 3)
    }
}
