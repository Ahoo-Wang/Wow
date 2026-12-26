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

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.toCommandRequest
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.CommittedBinding
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.RejectionBinding
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.runtime.binding.DerivedCommands
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cancelledByFatal
import me.ahoo.wow.runtime.carrying
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.command.CommandSender
import me.ahoo.wow.runtime.node.CommandOutcomeStatus
import me.ahoo.wow.runtime.node.ContextNode
import me.ahoo.wow.runtime.node.InstanceOutcome
import me.ahoo.wow.runtime.node.JobTriggerResult
import me.ahoo.wow.runtime.node.RunJobRequest
import me.ahoo.wow.runtime.node.ScheduleOps
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.TriggerStatus
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.node.ownOutcome
import me.ahoo.wow.runtime.node.runInstances
import me.ahoo.wow.runtime.overflown
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.ReceiveStock
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.SHOP
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.SHOP_SERVICE
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.billingContracts
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.manifest
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.orderModel
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.stockModel
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.stockType
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.timer.ManualClaimLostException
import me.ahoo.wow.runtime.timer.TimedBackends
import me.ahoo.wow.runtime.timer.TimerOptions
import me.ahoo.wow.runtime.timer.TogglingZone
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TopicProducer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * #11233: a fatal error is never an operator's answer, wherever a failure of the run holds it: `run-job` and the
 * detailed sends of the commands it derives throw it, and report any other failure as `FAILED`.
 */
class ManualRunNestedFatalsTest {
    private val channel = LoopbackClusterChannel()
    private val nodes = CopyOnWriteArrayList<ServiceNode>()
    private val handled = AtomicInteger()
    private val handler: ProcessorBinding<*> =
        ProcessorBinding.schedule("Jobs", "nested", JOB, derives = listOf(ReceiveStock::class.java)) { tick, _ ->
            handled.incrementAndGet()
            listOf(ReceiveStock(1).toCommandRequest(stockType.ref(tick.tenantId, "nested-item")))
        }

    @AfterEach
    fun tearDown(): Unit = runBlocking {
        TogglingZone.failures.clear()
        nodes.forEach { it.stop() }
    }

    private suspend fun startedNode(): ServiceNode {
        val node = ServiceNode(
            SHOP_SERVICE,
            "n-nested",
            "n-nested.internal:9090",
            listOf(orderModel(), stockModel()),
            manifest(),
            TimedBackends(),
            channel,
            clock = CLOCK,
            options = fastNodeOptions().copyWith(
                timers = TimerOptions(pollInterval = 20.milliseconds, lookahead = 2.seconds, claimTtl = 5.seconds),
            ),
            subscriptions = SubscriptionBindings(mapOf(SHOP to listOf(handler))),
        )
        nodes += node
        channel.bind(node.address, node.forwardHandler)
        node.start()
        eventually { node.timers().find(JOB_REF, ScheduleJobs.TICK_KEY) != null }
        return node
    }

    private fun ServiceNode.timers() = context(SHOP).backends.timers!!

    /** Schedules the job's tick anew at [version], its slot due and its send an hour away: only a run sends it. */
    private suspend fun ServiceNode.due(version: Int, timeZone: String = "UTC") {
        val due = timers().find(JOB_REF, ScheduleJobs.TICK_KEY)!!.copyWith(
            id = "$JOB_REF#${ScheduleJobs.TICK_KEY}@$version",
            version = version,
            rule = ScheduleRule.Cron("0 0 6 * * *", timeZone = timeZone),
            slot = 1L,
            slotDueAt = SLOT_DUE,
            dueAt = SLOT_DUE + 3_600_000,
        )
        timers().put(due).assert().isTrue()
    }

    private fun opsOver(context: ContextNode) = ScheduleOps(
        contexts = { mapOf(SHOP to context) },
        handlers = { listOf(handler) },
        jobOptions = emptyMap(),
        clock = CLOCK,
    )

    private suspend fun ScheduleOps.triggered(now: Instant? = null): Result<JobTriggerResult> =
        runCatching { runJob(RunJobRequest(SHOP, JOB.name, now = now)) }

    private fun Result<*>.assertFatal(failure: Throwable) {
        exceptionOrNull().assert().describedAs(failure.toString())
            .isInstanceOf(OutOfMemoryError::class.java).hasMessage("heap")
    }

    @Test
    fun `below what reading the rule of a due slot failed with`(): Unit = runBlocking {
        val node = startedNode()
        suspend fun run(version: Int, failure: Throwable): Result<JobTriggerResult> {
            node.due(version, TogglingZone.ID)
            TogglingZone.failures += failure
            return node.schedules.triggered()
        }
        carrying(OutOfMemoryError("heap")).forEachIndexed { index, failure ->
            run(10 + index, failure).assertFatal(failure)
        }
        listOf(overflown(), cancelledByFatal()).forEachIndexed { index, failure ->
            val unreadable = run(20 + index, failure).getOrThrow()
            unreadable.status.assert().describedAs(failure.toString()).isEqualTo(TriggerStatus.FAILED)
            unreadable.reason!!.assert().contains("cannot be read")
        }
        handled.get().assert().isZero()
    }

    @Test
    fun `below what sending the tick of a due slot failed with`(): Unit = runBlocking {
        val node = startedNode()
        val failing = mockk<WaitCoordinator>()
        val shop = spyk(node.context(SHOP))
        every { shop.coordinator } returns failing
        val ops = opsOver(shop)
        node.due(10)
        carrying(OutOfMemoryError("heap")).forEach { failure ->
            coEvery { failing.forward(any(), any(), any()) } throws failure
            ops.triggered().assertFatal(failure)
            val released = node.timers().find(JOB_REF, ScheduleJobs.TICK_KEY)!!
            released.status.assert().isEqualTo(TimerStatus.PENDING)
            released.outcome.assert().isNull()
        }
        coEvery { failing.forward(any(), any(), any()) } throws overflown()
        ops.triggered().getOrThrow().status.assert().isEqualTo(TriggerStatus.FAILED)
        node.timers().find(JOB_REF, ScheduleJobs.TICK_KEY)!!.outcome.assert().isNotNull()
        handled.get().assert().isZero()
    }

    @Test
    fun `below what making the tick of an in-process run failed with`() =
        inProcess { shop, failure -> every { shop.ids } throws failure }

    @Test
    fun `below what a handler of an in-process run failed with`() =
        inProcess { shop, failure -> every { shop.caller } throws failure }

    /** Runs the job with a `now` of its own, so in-process, over a context [failing] with each failure in turn. */
    private fun inProcess(failing: (ContextNode, Throwable) -> Unit): Unit = runBlocking {
        val shop = spyk(startedNode().context(SHOP))
        val ops = opsOver(shop)
        carrying(OutOfMemoryError("heap")).forEach { failure ->
            failing(shop, failure)
            ops.triggered(CLOCK.instant()).assertFatal(failure)
        }
        failing(shop, overflown())
        ops.triggered(CLOCK.instant()).getOrThrow().status.assert().isEqualTo(TriggerStatus.FAILED)
        handled.get().assert().isZero()
    }

    @Test
    fun `below what a derived command to another context failed with`(): Unit = runBlocking {
        val invoice = AggregateType("billing", "invoice").ref("t1", "inv-1")
        val context = startedNode().context(SHOP)
        suspend fun sent(failure: Throwable) = runCatching {
            context.derivedOver { throw failure }
                .executeDetailed(listOf(Command("c-sent", "req-sent", invoice, ReceiveStock(1))), acting = "t1")
                .commands.single()
        }
        (carrying(OutOfMemoryError("heap")) + OutOfMemoryError("heap")).forEach { sent(it).assertFatal(it) }
        listOf(overflown(), cancelledByFatal()).forEach { failure ->
            val reported = sent(failure).getOrThrow()
            reported.status.assert().describedAs(failure.toString()).isEqualTo(CommandOutcomeStatus.FAILED)
            reported.error.assert().isNotNull()
        }
    }

    @Test
    fun `the caller's own cancellation of a send to another context is thrown, not reported`(): Unit = runBlocking {
        val invoice = AggregateType("billing", "invoice").ref("t1", "inv-1")
        val context = startedNode().context(SHOP)
        val sending = CompletableDeferred<Unit>()
        val reported = AtomicInteger()
        val derived = context.derivedOver {
            sending.complete(Unit)
            awaitCancellation()
        }
        val run = launch {
            derived.executeDetailed(listOf(Command("c-cut", "req-cut", invoice, ReceiveStock(1))), acting = "t1")
            reported.incrementAndGet()
        }
        sending.await()
        run.cancelAndJoin()
        run.isCancelled.assert().isTrue()
        reported.get().assert().isZero()
    }

    @Test
    fun `below what a derived command to the context's own aggregate failed with`(): Unit = runBlocking {
        val context = startedNode().context(SHOP)
        val failing = mockk<WaitCoordinator>()
        val derived = DerivedCommands(context.models, failing, admission = context.admission)
        suspend fun executed(failure: Throwable) = runCatching {
            coEvery { failing.forward(any(), any(), any()) } throws failure
            val command = Command("c-own", "req-own", stockType.ref("t1", "own"), ReceiveStock(1))
            derived.executeDetailed(listOf(command), acting = "t1").commands.single()
        }
        carrying(OutOfMemoryError("heap")).forEach { executed(it).assertFatal(it) }
        listOf(overflown(), cancelledByFatal()).forEach { failure ->
            executed(failure).getOrThrow().status.assert().describedAs(failure.toString())
                .isEqualTo(CommandOutcomeStatus.FAILED)
        }
    }

    @Test
    fun `below a CommandRejectedException in an in-process manual run`(): Unit = runBlocking {
        val compensated = AtomicInteger()
        var failure: CommandRejectedException? = null
        val rejecting = ProcessorBinding.schedule(
            "Jobs",
            "nested",
            JOB,
            rejections = listOf(
                RejectionBinding.of("Jobs", "onRejected", ReceiveStock::class.java) { _, _ ->
                    compensated.incrementAndGet()
                    emptyList()
                },
            ),
        ) { _, _ -> throw failure!! }
        val context = startedNode().context(SHOP)
        val ops = ScheduleOps(
            contexts = { mapOf(SHOP to context) },
            handlers = { listOf(rejecting) },
            jobOptions = emptyMap(),
            clock = CLOCK,
        )
        val result = mockk<CommandResult>(relaxed = true) {
            every { status } returns CommandResult.Status.REJECTED
            every { error } returns ErrorInfo("shop.denied", "denied")
        }
        val fatalRejected = CommandRejectedException(result).apply { addSuppressed(OutOfMemoryError("heap")) }
        failure = fatalRejected
        ops.triggered(CLOCK.instant()).assertFatal(fatalRejected)
        compensated.get().assert().isZero()

        failure = CommandRejectedException(result)
        ops.triggered(CLOCK.instant()).getOrThrow().status.assert().isEqualTo(TriggerStatus.FAILED)
    }

    @Test
    fun `below a ManualClaimLostException in both due-slot and in-process manual runs`(): Unit = runBlocking {
        val node = startedNode()
        val failing = mockk<WaitCoordinator>()
        val shop = spyk(node.context(SHOP))
        every { shop.coordinator } returns failing
        val ops = opsOver(shop)
        node.due(10)
        val fatalLost = ManualClaimLostException("t-1").apply { addSuppressed(OutOfMemoryError("heap")) }
        coEvery { failing.forward(any(), any(), any()) } throws fatalLost
        ops.triggered().assertFatal(fatalLost)

        every { shop.ids } throws fatalLost
        ops.triggered(CLOCK.instant()).assertFatal(fatalLost)

        every { shop.ids } throws ManualClaimLostException("t-1")
        ops.triggered(CLOCK.instant()).getOrThrow().status.assert().isEqualTo(TriggerStatus.FAILED)
    }

    @Test
    fun `ownOutcome and runInstances rethrow nested fatals from IOException and StorageUnavailableException`(): Unit =
        runBlocking {
            val targets = listOf(JOB_REF to 0, stockType.ref("t1", "s2") to 1)
            fun failing(failure: Throwable): InstanceOutcome = throw failure
            val ioFatal = IOException("io", OutOfMemoryError("heap"))
            assertThrows<OutOfMemoryError> {
                runBlocking { ownOutcome(JOB, JOB_REF, FailureClassification.DEFAULT) { failing(ioFatal) } }
            }.message.assert().isEqualTo("heap")

            val unavailableFatal = StorageUnavailableException("down", OutOfMemoryError("heap"))
            assertThrows<OutOfMemoryError> {
                runBlocking {
                    runInstances(JOB, targets, FailureClassification.DEFAULT) { ref, _ ->
                        if (ref == JOB_REF) InstanceOutcome(TriggerStatus.NO_WORK) else failing(unavailableFatal)
                    }
                }
            }.message.assert().isEqualTo("heap")

            val plainUnavailable = runInstances(JOB, targets, FailureClassification.DEFAULT) { ref, _ ->
                if (ref == JOB_REF) {
                    InstanceOutcome(TriggerStatus.NO_WORK)
                } else {
                    failing(StorageUnavailableException("down"))
                }
            }
            plainUnavailable.unavailable.assert().isNotNull()
        }

    @Test
    fun `below what a receipt hook of an in-process manual run failed with`(): Unit = runBlocking {
        var hookFailure: Throwable? = null
        val hookBinding = ProcessorBinding.schedule(
            "Jobs",
            "nested-hook",
            JOB,
            derives = listOf(ReceiveStock::class.java),
            commits = listOf(
                CommittedBinding.of("Jobs", "onCommitted", ReceiveStock::class.java) { _, _ ->
                    throw hookFailure!!
                },
            ),
        ) { tick, _ -> listOf(ReceiveStock(1).toCommandRequest(stockType.ref(tick.tenantId, "hook-item"))) }
        val context = startedNode().context(SHOP)
        val ops = ScheduleOps(
            contexts = { mapOf(SHOP to context) },
            handlers = { listOf(hookBinding) },
            jobOptions = emptyMap(),
            clock = CLOCK,
        )
        carrying(OutOfMemoryError("heap")).forEach { failure ->
            hookFailure = failure
            ops.triggered(CLOCK.instant()).assertFatal(failure)
        }
        hookFailure = overflown()
        val isolated = ops.triggered(CLOCK.instant()).getOrThrow()
        isolated.status.assert().isEqualTo(TriggerStatus.FAILED)
        isolated.reason!!.assert().contains("@OnCommitted")
    }

    /** The derived commands of this context, whose sends to another one do what [onSend] does. */
    private fun ContextNode.derivedOver(onSend: suspend () -> Unit): DerivedCommands {
        val producer = object : TopicProducer {
            override suspend fun send(topic: String, messages: List<TopicMessage>) = onSend()
        }
        val sender = CommandSender(billingContracts(), SourceTopics(InMemoryTopics(), producer = producer))
        return DerivedCommands(models, coordinator, sender = sender, admission = admission)
    }

    private companion object {
        val SLOT_DUE: Long = Instant.parse("2020-01-02T06:00:00Z").toEpochMilli()
        val CLOCK: Clock = Clock.fixed(Instant.ofEpochMilli(SLOT_DUE + 5_000), ZoneOffset.UTC)
        val JOB = ScheduleJob("nested", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
        val JOB_REF = ScheduleJobModel.refOf(SHOP, JOB.name)
    }
}
