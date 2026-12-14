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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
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
import me.ahoo.wow.runtime.node.CommandOutcomeStatus
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.RunJobRequest
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.TriggerStatus
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.ReceiveStock
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.SHOP
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.SHOP_SERVICE
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.manifest
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.orderModel
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.stockModel
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.stockType
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.timer.TimedBackends
import me.ahoo.wow.runtime.timer.TimerOptions
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.timer.TimerStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that store failures during claim release or failed-tick put-back in [me.ahoo.wow.runtime.node.ScheduleOps]
 * do not escape `finally` and replace the run's computed outcome (#9414).
 */
class ManualRunReleaseFailureTest {
    private val channel = LoopbackClusterChannel()
    private val nodes = CopyOnWriteArrayList<ServiceNode>()

    @AfterEach
    fun tearDown(): Unit = runBlocking {
        nodes.forEach { it.stop() }
    }

    private fun startableNode(failReleaseWrite: AtomicBoolean): ServiceNode {
        val job = ScheduleJob("release-down", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
        val handler = ProcessorBinding.schedule(
            "Jobs",
            "releaseDown",
            job,
            derives = listOf(ReceiveStock::class.java),
        ) { tick, _ ->
            listOf(ReceiveStock(1).toCommandRequest(stockType.ref(tick.tenantId, "s-rel-down")))
        }
        val timed = TimedBackends(partitions = 2)
        val backends = BackendFactory { context ->
            val base = timed.backends(context)
            val delegate = base.timers!!
            val faultyTimers = object : TimerStore by delegate {
                override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
                    if (changes.single().loaded.status == TimerStatus.FIRING && failReleaseWrite.getAndSet(false)) {
                        throw StorageUnavailableException("The timer store is unavailable; retry later.")
                    }
                    return delegate.settle(changes)
                }
            }
            ContextBackends(
                log = base.log,
                checkpoints = base.checkpoints,
                leases = base.leases,
                ledger = base.ledger,
                snapshots = base.snapshots,
                timers = faultyTimers,
            )
        }
        val clock = Clock.fixed(Instant.parse("2020-01-02T06:00:05Z"), ZoneOffset.UTC)
        return ServiceNode(
            SHOP_SERVICE,
            "n-release-down",
            "n-release-down.internal:9090",
            listOf(orderModel(), stockModel()),
            manifest(),
            backends,
            channel,
            clock = clock,
            options = fastNodeOptions().copyWith(
                timers = TimerOptions(pollInterval = 20.milliseconds, lookahead = 2.seconds, claimTtl = 5.seconds),
            ),
            subscriptions = SubscriptionBindings(mapOf(SHOP to listOf(handler))),
        ).also {
            nodes += it
            channel.bind(it.address, it.forwardHandler)
        }
    }

    @Test
    fun `runJob should return computed outcome when release or failed-tick put-back store write fails (#9414)`(): Unit =
        runBlocking {
            val failReleaseWrite = AtomicBoolean()
            val n = startableNode(failReleaseWrite)
            n.start()
            val instanceRef = ScheduleJobModel.refOf(SHOP, "release-down")
            eventually { n.context(SHOP).backends.timers!!.find(instanceRef, ScheduleJobs.TICK_KEY) != null }

            // 1. In-process manual run: release write throws, yet runJob answers EXECUTED with its executed command.
            failReleaseWrite.set(true)
            val executed = n.schedules.runJob(RunJobRequest(SHOP, "release-down", tenantId = "t1"))
            executed.status.assert().isEqualTo(TriggerStatus.EXECUTED)
            executed.commands.single().status.assert().isEqualTo(CommandOutcomeStatus.COMMITTED)
            executed.commands.single().ref.id.assert().isEqualTo("s-rel-down")
            n.context(SHOP).backends.timers!!.find(instanceRef, ScheduleJobs.TICK_KEY)!!
                .status.assert().isEqualTo(TimerStatus.FIRING)

            // 2. Due-slot manual run whose TickJob send fails AND putBackFailedTick write throws:
            //    runJob still returns its computed FAILED outcome rather than leaking StorageUnavailableException.
            val current = n.context(SHOP).backends.timers!!.find(instanceRef, ScheduleJobs.TICK_KEY)!!
            val dueBroken = current.copyWith(
                id = "$instanceRef#${ScheduleJobs.TICK_KEY}@99",
                version = 99,
                status = TimerStatus.PENDING,
                slot = 1,
                slotDueAt = Instant.parse("2020-01-02T06:00:00Z").toEpochMilli(),
                dueAt = Instant.parse("2020-01-02T06:01:00Z").toEpochMilli(),
                body = "{not-json",
            )
            n.context(SHOP).backends.timers!!.put(dueBroken)
            failReleaseWrite.set(true)
            val failed = n.schedules.runJob(RunJobRequest(SHOP, "release-down"))
            failed.status.assert().isEqualTo(TriggerStatus.FAILED)
            failed.reason.assert().isNotNull()
            n.context(SHOP).backends.timers!!.find(instanceRef, ScheduleJobs.TICK_KEY)!!
                .status.assert().isEqualTo(TimerStatus.FIRING)
        }
}
