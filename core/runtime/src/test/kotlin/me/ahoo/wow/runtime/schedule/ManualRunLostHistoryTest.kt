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
import me.ahoo.wow.runtime.node.RunJobRequest
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.TriggerStatus
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.BASE_NOW
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.SHOP
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.SHOP_SERVICE
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.manifest
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.orderModel
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.stockModel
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
 * A manual run of a sharded job one of whose instances has a history the log does not hold whole: the instance fails,
 * saying so, and is not run as one never enabled nor disabled; the job's other instances run.
 */
class ManualRunLostHistoryTest {
    /** The log, but for the read of [broken]'s streams: each twice, or [failure]. */
    private class BreakableLog(private val inner: EventLog) : EventLog by inner {
        @Volatile
        var broken: AggregateRef? = null

        @Volatile
        var failure: Exception? = null

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> {
            if (ref != broken) return inner.read(ref, fromVersion, toVersion)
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

    @AfterEach
    fun tearDown(): Unit = runBlocking { nodes.forEach { it.stop() } }

    @Test
    fun `an instance whose history is not whole fails alone, and the job's other instances run`(): Unit = runBlocking {
        val ran = CopyOnWriteArrayList<Int?>()
        val job = ScheduleJob("sharded", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SHARDED)
        val handler = ProcessorBinding.schedule("Jobs", "sharded", job, derives = emptyList()) { tick, _ ->
            ran += tick.partition
            emptyList()
        }
        val timed = TimedBackends(partitions = 4)
        lateinit var log: BreakableLog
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
        val shards = (0..3).map { ScheduleJobModel.shardRef(SHOP, "sharded", it, 4) }
        eventually { shards.all { node.context(SHOP).backends.timers!!.find(it, ScheduleJobs.TICK_KEY) != null } }

        log.broken = shards[1]
        val run = node.schedules.runJob(RunJobRequest(SHOP, "sharded"))
        run.status.assert().isEqualTo(TriggerStatus.FAILED)
        run.reason.assert().contains(shards[1].toString()).contains("not contiguous")
        ran.assert().containsExactly(0, 2, 3)

        // A store that is out is no instance's own: the run fails as it did.
        log.failure = StorageUnavailableException("The log is unavailable.")
        assertThrows<StorageUnavailableException> { node.schedules.runJob(RunJobRequest(SHOP, "sharded")) }

        log.broken = null
        ran.clear()
        node.schedules.runJob(RunJobRequest(SHOP, "sharded")).status.assert().isEqualTo(TriggerStatus.NO_WORK)
        ran.assert().containsExactly(0, 1, 2, 3)
    }
}
