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
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.ScheduleTick
import me.ahoo.wow.api.schedule.TickOrigin
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.node.RunJobRequest
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.TriggerStatus
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.timer.SHOP
import me.ahoo.wow.runtime.timer.SHOP_SERVICE
import me.ahoo.wow.runtime.timer.TimedBackends
import me.ahoo.wow.runtime.timer.TimerOptions
import me.ahoo.wow.runtime.timer.orderModel
import me.ahoo.wow.runtime.timer.shopManifest
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Verifies [TickOrigin] derivation across live, replayed (parked retry & restart catch-up), and manual runs (#9485). */
class TickOriginNodeTest {
    private val channel = LoopbackClusterChannel()
    private val nodes = CopyOnWriteArrayList<ServiceNode>()

    @AfterEach
    fun stop(): Unit = runBlocking {
        nodes.forEach { it.stop() }
    }

    private fun node(
        name: String,
        backends: TimedBackends,
        handlers: List<ProcessorBinding<*>>,
        clock: Clock = Clock.systemUTC(),
    ): ServiceNode = ServiceNode(
        SHOP_SERVICE,
        name,
        "$name.internal:9090",
        listOf(orderModel()),
        shopManifest(),
        backends,
        channel,
        clock = clock,
        options = fastNodeOptions().copyWith(
            timers = TimerOptions(pollInterval = 20.milliseconds, lookahead = 2.seconds, claimTtl = 5.seconds),
        ),
        subscriptions = SubscriptionBindings(mapOf(SHOP to handlers)),
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
    }

    @Test
    fun `live tick has LIVE origin and parked retry replays it with REPLAYED origin`(): Unit = runBlocking {
        val seen = CopyOnWriteArrayList<ScheduleTick>()
        val failNext = AtomicBoolean(true)
        val job = ScheduleJob.of("pulse", ScheduleRule.Cron("* * * * * *"), JobScope.SYSTEM)
        val handler = ProcessorBinding.schedule(
            "Jobs",
            "onPulse",
            job,
            retry = HandlerRetry(maxAttempts = 1),
        ) { tick, _ ->
            seen += tick
            if (failNext.compareAndSet(true, false)) {
                error("transient failure to park job")
            }
            emptyList()
        }
        val backends = TimedBackends()
        val n = node("origin-live-replay", backends, listOf(handler))
        n.start()

        val subId = SubscriptionId(SHOP, "Jobs.onPulse")
        val ref = ScheduleJobModel.refOf(SHOP, "pulse")
        eventually { n.parked.list(subId).entries.any { it.entry.ref == ref } }

        // First live attempt saw LIVE.
        seen.first().origin.assert().isEqualTo(TickOrigin.LIVE)
        seen.first().isReplayed.assert().isFalse()

        // Retry parked entry -> replayed delivery sees REPLAYED.
        val beforeRetry = seen.size
        n.context(SHOP).subscriptions.retry("Jobs.onPulse", ref).assert().isEqualTo(RetryOutcome.RESOLVED)
        eventually { seen.size > beforeRetry }

        val replayed = seen[beforeRetry]
        replayed.origin.assert().isEqualTo(TickOrigin.REPLAYED)
        replayed.isReplayed.assert().isTrue()
        replayed.isManual.assert().isFalse()
    }

    @Test
    fun `manual run-job produces MANUAL origin for both synthetic historical now and due-slot commits`(): Unit =
        runBlocking {
            val seen = CopyOnWriteArrayList<ScheduleTick>()
            val job = ScheduleJob.of("nightly", ScheduleRule.Cron("0 0 3 * * *"), JobScope.SYSTEM)
            val handler = ProcessorBinding.schedule("Jobs", "onNightly", job) { tick, _ ->
                seen += tick
                emptyList()
            }
            val nowMillis = AtomicLong(Instant.parse("2026-01-02T03:00:05Z").toEpochMilli())
            val clock = MutableClock(nowMillis)
            val backends = TimedBackends()
            val n = node("origin-manual", backends, listOf(handler), clock = clock)
            n.start()

            val instanceRef = ScheduleJobModel.refOf(SHOP, "nightly")
            val timers = backends.backends(SHOP).timers!!
            eventually { timers.find(instanceRef, "tick")?.status == TimerStatus.PENDING }

            // 1. In-process synthetic manual run with a historical `now` (24 hours earlier): MANUAL and not stale!
            val historicalNow = Instant.parse("2026-01-01T03:00:00Z")
            val syntheticResult = n.schedules.runJob(
                RunJobRequest(
                    context = SHOP,
                    job = "nightly",
                    tenantId = Caller.DEFAULT_TENANT,
                    now = historicalNow,
                ),
            )
            syntheticResult.status.assert().isEqualTo(TriggerStatus.NO_WORK)
            seen.size.assert().isEqualTo(1)
            val manualSynthetic = seen.single()
            manualSynthetic.origin.assert().isEqualTo(TickOrigin.MANUAL)
            manualSynthetic.isManual.assert().isTrue()
            manualSynthetic.due.assert().isEqualTo(historicalNow.toEpochMilli())
            manualSynthetic.isStale(5.minutes, now = nowMillis.get()).assert().isFalse()
            manualSynthetic.isStale(5.minutes, now = nowMillis.get(), includeManual = true).assert().isTrue()

            // 2. Due-slot manual run (commits real TickJob -> subscription delivers it): MANUAL!
            val pending = timers.find(instanceRef, "tick")!!
            val slotDueAt = nowMillis.get() - 2_000L
            timers.settle(
                listOf(
                    TimerChange(
                        pending,
                        pending.copyWith(
                            status = TimerStatus.PENDING,
                            slot = 1,
                            slotDueAt = slotDueAt,
                            dueAt = slotDueAt + 60_000L,
                        ),
                    ),
                ),
            ).single().assert().isTrue()

            val dueResult = n.schedules.runJob(
                RunJobRequest(
                    context = SHOP,
                    job = "nightly",
                ),
            )
            dueResult.status.assert().isEqualTo(TriggerStatus.DISPATCHED)
            eventually { seen.size >= 2 }
            val manualDue = seen[1]
            manualDue.origin.assert().isEqualTo(TickOrigin.MANUAL)
            manualDue.isManual.assert().isTrue()
        }

    @Test
    fun `historical ticks committed before a node opens are delivered with REPLAYED origin`(): Unit = runBlocking {
        val seen = CopyOnWriteArrayList<ScheduleTick>()
        val job = ScheduleJob.of("pulse", ScheduleRule.Cron("* * * * * *"), JobScope.SYSTEM)
        val nowMillis = AtomicLong(System.currentTimeMillis())
        val clock = MutableClock(nowMillis)
        val backends = TimedBackends()

        // First node enables the job and commits a due tick at T0, then stops before the second subscription opens.
        val firstSeen = CopyOnWriteArrayList<ScheduleTick>()
        val firstHandler = ProcessorBinding.schedule("Jobs", "onFirst", job) { tick, _ ->
            firstSeen += tick
            emptyList()
        }
        val first = node("origin-catchup-1", backends, listOf(firstHandler), clock = clock)
        first.start()
        val ref = ScheduleJobModel.refOf(SHOP, "pulse")
        val timers = backends.backends(SHOP).timers!!
        eventually { timers.find(ref, "tick")?.status == TimerStatus.PENDING }
        val pending = timers.find(ref, "tick")!!
        timers.settle(
            listOf(
                TimerChange(
                    pending,
                    pending.copyWith(
                        status = TimerStatus.PENDING,
                        slot = 1,
                        slotDueAt = nowMillis.get(),
                        dueAt = nowMillis.get() + 60_000L
                    ),
                ),
            ),
        ).single().assert().isTrue()
        first.schedules.runJob(
            RunJobRequest(context = SHOP, job = "pulse")
        ).status.assert().isEqualTo(TriggerStatus.DISPATCHED)
        eventually { firstSeen.isNotEmpty() }
        first.stop()

        // Advance clock by 10 minutes and start a subscription whose checkpoint is at 0 over the same log:
        // the historical tick committed at T0 is now delivered as REPLAYED and stale.
        nowMillis.addAndGet(10.minutes.inWholeMilliseconds)
        val partition = Partitioner.partitionOf(ref, backends.backends(SHOP).log.partitions)
        backends.backends(SHOP).checkpoints.saveAll(
            CheckpointGroup.of(LeaseGroup.of(SHOP_SERVICE, SHOP)),
            listOf(Checkpoint.of("Jobs.onReplay", partition, 0L)),
        )
        val replayHandler = ProcessorBinding.schedule("Jobs", "onReplay", job) { tick, _ ->
            seen += tick
            emptyList()
        }
        val second = node("origin-catchup-2", backends, listOf(replayHandler), clock = clock)
        second.start()
        eventually { seen.isNotEmpty() }
        val replayed = seen.first()
        replayed.origin.assert().isEqualTo(TickOrigin.REPLAYED)
        replayed.isReplayed.assert().isTrue()
        replayed.isStale(5.minutes, now = nowMillis.get()).assert().isTrue()
    }

    private class MutableClock(private val millis: AtomicLong) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = Instant.ofEpochMilli(millis.get())
        override fun millis(): Long = millis.get()
    }
}
