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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.client.toCommandRequest
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.CommittedBinding
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.RejectionBinding
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.runtime.admission.CommandValidator
import me.ahoo.wow.runtime.binding.DerivedCommands
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.command.CommandSender
import me.ahoo.wow.runtime.node.AdmissionPlugins
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.CommandOutcomeStatus
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.JobTriggerResult
import me.ahoo.wow.runtime.node.RunJobRequest
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.TriggerStatus
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.BASE_NOW
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.PlaceOrder
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.ReceiveStock
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.SHOP
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.SHOP_SERVICE
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.billingContracts
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.manifest
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.orderModel
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.orderType
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.stockModel
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.stockType
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.timer.TimedBackends
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TopicProducer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Failure isolation for manual job runs (#10562, #10514): a handler's own timeout, a non-fatal [Error], or a failure
 * looking up a derived command's id never drops commands already committed or stops the job's other instances, while
 * the caller's own cancellation and fatal JVM errors still pass.
 */
class ManualRunFailureIsolationTest {
    /** An [EventLog] that signals when [watchedId] appends and delegates [findByRequestId] to [onLookup]. */
    private class LookupHookLog(private val inner: EventLog) : EventLog by inner {
        @Volatile
        var watchedId: String? = null

        @Volatile
        var watchedCommitted: CompletableDeferred<Unit> = CompletableDeferred()

        @Volatile
        var onLookup: (suspend (AggregateType) -> RequestLookup?)? = null

        @Volatile
        var onRefLookup: (suspend (AggregateRef, String) -> RequestLookup?)? = null

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
            val outcome = inner.append(stream, transport)
            if (stream.ref.id == watchedId) {
                watchedCommitted.complete(Unit)
            }
            return outcome
        }

        override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
            val outcomes = inner.appendAll(streams)
            if (streams.any { it.stream.ref.id == watchedId }) {
                watchedCommitted.complete(Unit)
            }
            return outcomes
        }

        override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? {
            onRefLookup?.invoke(ref, requestId)?.let { return it }
            if (ref.type == orderType) {
                onLookup?.let { return it(ref.type) }
            }
            return inner.findByRequestId(ref, requestId)
        }

        override suspend fun findByRequestId(
            type: AggregateType,
            tenantId: String,
            requestId: String,
        ): RequestLookup? {
            if (type == orderType) {
                onLookup?.let { return it(type) }
            }
            return inner.findByRequestId(type, tenantId, requestId)
        }
    }

    private val nodes = CopyOnWriteArrayList<ServiceNode>()
    private val shards = (0..3).map { ScheduleJobModel.shardRef(SHOP, "sharded", it, 4) }
    private lateinit var log: LookupHookLog

    @AfterEach
    fun tearDown(): Unit = runBlocking { nodes.forEach { it.stop() } }

    private suspend fun started(
        handlers: List<ProcessorBinding<*>>,
        clock: Clock = Clock.fixed(BASE_NOW, ZoneOffset.UTC),
        admission: AdmissionPlugins = AdmissionPlugins(),
    ): ServiceNode {
        val timed = TimedBackends(partitions = 4)
        val backends = BackendFactory { context ->
            val base = timed.backends(context)
            log = LookupHookLog(base.log)
            ContextBackends(log, base.checkpoints, base.leases, base.ledger, timers = base.timers)
        }
        val channel = LoopbackClusterChannel()
        val node = ServiceNode(
            SHOP_SERVICE,
            "n-iso",
            "n-iso.internal:9090",
            listOf(orderModel(), stockModel()),
            manifest(),
            backends,
            channel,
            clock = clock,
            options = fastNodeOptions(),
            subscriptions = SubscriptionBindings(mapOf(SHOP to handlers)),
            admission = admission,
        ).also { nodes += it }
        channel.bind(node.address, node.forwardHandler)
        node.start()
        if (handlers.isNotEmpty()) {
            eventually { shards.all { node.context(SHOP).backends.timers!!.find(it, ScheduleJobs.TICK_KEY) != null } }
        }
        return node
    }

    private suspend fun ServiceNode.run(): JobTriggerResult = schedules.runJob(RunJobRequest(SHOP, "sharded"))

    private fun shardedHandler(
        name: String = "sharded",
        block: suspend (Int?, String) -> List<me.ahoo.wow.api.client.CommandRequest<*>>,
    ): ProcessorBinding<*> {
        val job = ScheduleJob("sharded", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SHARDED)
        return ProcessorBinding.schedule(
            "Jobs",
            name,
            job,
            derives = listOf(ReceiveStock::class.java, PlaceOrder::class.java),
        ) { tick, _ -> block(tick.partition, tick.tenantId) }
    }

    @Test
    fun `a lookup failure on an id-less derived command keeps sibling committed commands in the answer (#10562)`():
        Unit = runBlocking {
        val node = started(
            listOf(
                shardedHandler { partition, tenant ->
                    if (partition == 1) {
                        listOf(
                            ReceiveStock(1).toCommandRequest(stockType.ref(tenant, "p-1")),
                            PlaceOrder(10).toCommandRequest(orderType.unassigned(tenant)),
                        )
                    } else {
                        listOf(ReceiveStock(1).toCommandRequest(stockType.ref(tenant, "p-$partition")))
                    }
                },
            ),
        )
        log.watchedId = "p-1"
        log.onLookup = {
            log.watchedCommitted.await()
            throw StorageUnavailableException("The log is unavailable.")
        }

        val answer = node.run()

        answer.status.assert().isEqualTo(TriggerStatus.FAILED)
        answer.commands.filter { it.status == CommandOutcomeStatus.COMMITTED }.map { it.ref.id }.assert()
            .containsExactly("p-0", "p-1", "p-2", "p-3")
        val failedOrder = answer.commands.single { it.status == CommandOutcomeStatus.FAILED }
        failedOrder.ref.type.assert().isEqualTo(orderType)
        failedOrder.error!!.code.assert().isEqualTo(FrameworkCodes.STORAGE_UNAVAILABLE)

        // A non-fatal Error during the id lookup likewise becomes only that command's FAILED outcome.
        log.watchedCommitted = CompletableDeferred()
        log.onLookup = {
            log.watchedCommitted.await()
            throw NotImplementedError("id lookup not implemented")
        }
        val errorAnswer = node.run()
        errorAnswer.status.assert().isEqualTo(TriggerStatus.FAILED)
        errorAnswer.commands.filter { it.status == CommandOutcomeStatus.COMMITTED }.map { it.ref.id }.assert()
            .containsExactly("p-0", "p-1", "p-2", "p-3")
        errorAnswer.commands.single { it.status == CommandOutcomeStatus.FAILED }.error!!.code.assert()
            .isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)

        // A local TimeoutCancellationException during the id lookup likewise becomes only that command's FAILED outcome.
        log.watchedCommitted = CompletableDeferred()
        log.onLookup = {
            log.watchedCommitted.await()
            withTimeout(20.milliseconds) { delay(5.seconds) }
            null
        }
        val timeoutAnswer = node.run()
        timeoutAnswer.status.assert().isEqualTo(TriggerStatus.FAILED)
        timeoutAnswer.commands.filter { it.status == CommandOutcomeStatus.COMMITTED }.map { it.ref.id }.assert()
            .containsExactly("p-0", "p-1", "p-2", "p-3")
        timeoutAnswer.commands.single { it.status == CommandOutcomeStatus.FAILED }.error!!.code.assert()
            .isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)

        // A fatal JVM error during the id lookup propagates out of executeDetailed.
        log.watchedCommitted = CompletableDeferred()
        log.onLookup = {
            log.watchedCommitted.await()
            throw OutOfMemoryError("fatal lookup")
        }
        assertThrows<OutOfMemoryError> { node.run() }
    }

    @Test
    fun `a handler hitting its own timeout fails only its instance, keeps earlier commands, and runs the rest (#10514)`():
        Unit = runBlocking {
        val ran = CopyOnWriteArrayList<Int?>()
        val node = started(
            listOf(
                shardedHandler { partition, tenant ->
                    ran += partition
                    if (partition == 1) {
                        withTimeout(20.milliseconds) { delay(5.seconds) }
                    }
                    listOf(ReceiveStock(1).toCommandRequest(stockType.ref(tenant, "p-$partition")))
                },
            ),
        )

        val answer = node.run()

        answer.status.assert().isEqualTo(TriggerStatus.FAILED)
        answer.reason.assert().contains(shards[1].id).contains(TimeoutCancellationException::class.java.name)
        ran.assert().containsExactly(0, 1, 2, 3)
        answer.commands.map { it.ref.id }.assert().containsExactly("p-0", "p-2", "p-3")
    }

    @Test
    fun `a handler throwing a non-fatal Error fails only its instance, keeps earlier commands, and runs the rest (#10514)`():
        Unit = runBlocking {
        val ran = CopyOnWriteArrayList<Int?>()
        val node = started(
            listOf(
                shardedHandler { partition, tenant ->
                    ran += partition
                    if (partition == 1) {
                        throw NotImplementedError("handler not implemented")
                    }
                    listOf(ReceiveStock(1).toCommandRequest(stockType.ref(tenant, "p-$partition")))
                },
            ),
        )

        val answer = node.run()

        answer.status.assert().isEqualTo(TriggerStatus.FAILED)
        answer.reason.assert().contains(shards[1].id).contains(NotImplementedError::class.java.name)
        ran.assert().containsExactly(0, 1, 2, 3)
        answer.commands.map { it.ref.id }.assert().containsExactly("p-0", "p-2", "p-3")
    }

    @Test
    fun `a handler timeout or non-fatal Error on one handler still preserves earlier handlers and runs later ones (#10514)`():
        Unit = runBlocking {
        val node = started(
            listOf(
                shardedHandler("first") { partition, tenant ->
                    if (partition == 0) {
                        listOf(ReceiveStock(1).toCommandRequest(stockType.ref(tenant, "h1")))
                    } else {
                        emptyList()
                    }
                },
                shardedHandler("second") { partition, _ ->
                    if (partition == 0) throw NotImplementedError("second handler") else emptyList()
                },
                shardedHandler("third") { partition, tenant ->
                    if (partition == 0) {
                        listOf(ReceiveStock(1).toCommandRequest(stockType.ref(tenant, "h3")))
                    } else {
                        emptyList()
                    }
                },
            ),
        )

        val answer = node.schedules.runJob(RunJobRequest(SHOP, "sharded", partition = 0))

        answer.status.assert().isEqualTo(TriggerStatus.FAILED)
        answer.reason.assert().contains("second").contains(NotImplementedError::class.java.name)
        answer.commands.map { it.ref.id }.assert().containsExactly("h1", "h3")
    }

    @Test
    fun `a cancelled caller still ends the run and a fatal JVM error still propagates (#10514)`(): Unit = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Unit>()
        val ran = CopyOnWriteArrayList<Int?>()
        val throwFatal = AtomicBoolean(false)
        val node = started(
            listOf(
                shardedHandler { partition, tenant ->
                    ran += partition
                    if (partition == 1) {
                        if (throwFatal.get()) {
                            throw OutOfMemoryError("simulated fatal")
                        }
                        entered.complete(Unit)
                        hold.await()
                    }
                    listOf(ReceiveStock(1).toCommandRequest(stockType.ref(tenant, "p-$partition")))
                },
            ),
        )

        var caughtCancel: CancellationException? = null
        val job = launch {
            try {
                node.run()
            } catch (cancelled: CancellationException) {
                caughtCancel = cancelled
                throw cancelled
            }
        }
        entered.await()
        job.cancelAndJoin()
        caughtCancel.assert().isNotNull()
        ran.assert().containsExactly(0, 1)

        ran.clear()
        throwFatal.set(true)
        assertThrows<OutOfMemoryError> { node.run() }
        ran.assert().containsExactly(0, 1)
    }

    @Test
    fun `failing OnCommitted and OnRejected hooks preserve commands, name the hook, and run remaining hooks (#10514)`():
        Unit = runBlocking {
        val fatalReceipt = AtomicBoolean(false)
        val hooksSeen = CopyOnWriteArrayList<String>()
        val job = ScheduleJob("sharded", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SHARDED)
        val handler = ProcessorBinding.schedule(
            "Jobs",
            "withReceiptHooks",
            job,
            derives = listOf(ReceiveStock::class.java),
            commits = listOf(
                CommittedBinding.of("Jobs", "onCommitted", ReceiveStock::class.java) { receipt, _ ->
                    hooksSeen += "committed:${receipt.ref.id}"
                    if (receipt.ref.id == "p-1a") {
                        if (fatalReceipt.get()) throw OutOfMemoryError("fatal receipt hook")
                        throw NotImplementedError("first commit hook failed")
                    }
                    emptyList()
                },
            ),
            rejections = listOf(
                RejectionBinding.of("Jobs", "onRejected", ReceiveStock::class.java) { receipt, _ ->
                    hooksSeen += "rejected:${receipt.ref.id}"
                    if (receipt.ref.id == "p-2a") {
                        throw NotImplementedError("first reject hook failed")
                    }
                    emptyList()
                },
            ),
        ) { tick, _ ->
            when (tick.partition) {
                1 -> listOf(
                    ReceiveStock(1).toCommandRequest(stockType.ref(tick.tenantId, "p-1a")),
                    ReceiveStock(1).toCommandRequest(stockType.ref(tick.tenantId, "p-1b")),
                )

                2 -> listOf(
                    ReceiveStock(-1).toCommandRequest(stockType.ref(tick.tenantId, "p-2a")),
                    ReceiveStock(-1).toCommandRequest(stockType.ref(tick.tenantId, "p-2b")),
                )

                else -> listOf(ReceiveStock(1).toCommandRequest(stockType.ref(tick.tenantId, "p-${tick.partition}")))
            }
        }
        val node = started(listOf(handler))

        val answer = node.run()

        answer.status.assert().isEqualTo(TriggerStatus.FAILED)
        answer.reason.assert().contains(shards[1].id).contains("@OnCommitted")
            .contains(NotImplementedError::class.java.name)
        answer.commands.filter { it.status == CommandOutcomeStatus.COMMITTED }.map { it.ref.id }.assert()
            .containsExactly("p-0", "p-1a", "p-1b", "p-3")
        answer.commands.filter { it.status == CommandOutcomeStatus.REJECTED }.map { it.ref.id }.assert()
            .containsExactly("p-2a", "p-2b")
        // Second hooks on both shards 1 and 2 still ran despite the first hooks throwing.
        hooksSeen.assert().contains("committed:p-1b", "rejected:p-2b")

        fatalReceipt.set(true)
        assertThrows<OutOfMemoryError> { node.run() }
        Unit
    }

    @Test
    fun `executeDetailed isolates pre-send failures across local and remote commands (#10562)`(): Unit = runBlocking {
        val node = started(emptyList())
        val ctx = node.context(SHOP)
        val topics = InMemoryTopics()
        val sender = CommandSender(billingContracts(), SourceTopics(topics, producer = topics))
        val derived = DerivedCommands(ctx.models, ctx.coordinator, sender = sender, admission = ctx.admission)

        val validRemote = Command(
            "c-rem-ok",
            "r-rem-ok",
            AggregateType("billing", "invoice").ref("t1", "inv-ok"),
            ReceiveStock(1),
        )
        val unknownRemote = Command(
            "c-rem-bad",
            "r-rem-bad",
            AggregateType("other", "widget").ref("t1", "w-bad"),
            ReceiveStock(1),
        )
        val missingOwnType = Command(
            "c-own-missing",
            "r-own-missing",
            AggregateType(SHOP, "missing").ref("t1", "m-1"),
            ReceiveStock(1),
        )
        val wrongLocalBody = Command("c-wrong", "r-wrong", stockType.ref("t1", "s-wrong"), PlaceOrder(10))
        val siblingLocal = Command("c-sib", "r-sib", stockType.ref("t1", "s-sib"), ReceiveStock(2))

        val mixed = derived.executeDetailed(
            listOf(validRemote, unknownRemote, missingOwnType, siblingLocal, wrongLocalBody),
            acting = "t1",
        )
        mixed.commands.map { it.status }.assert().containsExactly(
            CommandOutcomeStatus.SENT,
            CommandOutcomeStatus.FAILED,
            CommandOutcomeStatus.FAILED,
            CommandOutcomeStatus.COMMITTED,
            CommandOutcomeStatus.FAILED,
        )
        mixed.commands[1].error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_FAILED)
        mixed.commands[2].error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_FAILED)
        mixed.commands[4].error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_FAILED)
    }

    @Test
    fun `executeDetailed propagates fatals and caller cancellation on remote sends and treats local timeout as unknown (#10562)`():
        Unit = runBlocking {
        val node = started(emptyList())
        val ctx = node.context(SHOP)
        val topics = InMemoryTopics()
        val validRemote = Command(
            "c-rem-ok",
            "r-rem-ok",
            AggregateType("billing", "invoice").ref("t1", "inv-ok"),
            ReceiveStock(1),
        )
        fun derivedWith(producer: TopicProducer) = DerivedCommands(
            ctx.models,
            ctx.coordinator,
            sender = CommandSender(billingContracts(), SourceTopics(topics, producer = producer)),
            admission = ctx.admission,
        )

        val fatalProducer = object : TopicProducer {
            override suspend fun send(topic: String, messages: List<TopicMessage>) {
                throw OutOfMemoryError("fatal producer")
            }
        }
        assertThrows<OutOfMemoryError> {
            runBlocking { derivedWith(fatalProducer).executeDetailed(listOf(validRemote), acting = "t1") }
        }

        val entered = CompletableDeferred<Unit>()
        val blockingProducer = object : TopicProducer {
            override suspend fun send(topic: String, messages: List<TopicMessage>) {
                entered.complete(Unit)
                delay(5.seconds)
            }
        }
        var cancelled: CancellationException? = null
        val job = launch {
            try {
                derivedWith(blockingProducer).executeDetailed(listOf(validRemote), acting = "t1")
            } catch (ex: CancellationException) {
                cancelled = ex
                throw ex
            }
        }
        entered.await()
        job.cancelAndJoin()
        cancelled.assert().isNotNull()

        val timeoutProducer = object : TopicProducer {
            override suspend fun send(topic: String, messages: List<TopicMessage>) {
                withTimeout(10.milliseconds) { delay(5.seconds) }
            }
        }
        val timedOut = derivedWith(timeoutProducer).executeDetailed(listOf(validRemote), acting = "t1")
        timedOut.commands.single().status.assert().isEqualTo(CommandOutcomeStatus.FAILED)
        timedOut.commands.single().error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
    }

    @Test
    fun `a due-slot tick meeting a non-fatal Error fails only its shard and puts its timer back (#10514)`(): Unit =
        runBlocking {
            val shard1 = shards[1]
            val clock = Clock.fixed(Instant.parse("2020-01-02T06:00:05Z"), ZoneOffset.UTC)
            val failTick = AtomicBoolean(false)
            val fatalTick = AtomicBoolean(false)
            val node = started(
                listOf(
                    shardedHandler { partition, tenant ->
                        listOf(ReceiveStock(1).toCommandRequest(stockType.ref(tenant, "p-$partition")))
                    },
                ),
                clock = clock,
                admission = AdmissionPlugins(
                    validators = listOf(
                        CommandValidator { candidate ->
                            if (failTick.get() && candidate.ref == shard1) {
                                if (fatalTick.get()) throw OutOfMemoryError("fatal due tick validator")
                                throw NotImplementedError("due tick validator failed")
                            }
                            emptyList()
                        },
                    ),
                ),
            )
            val timers = node.context(SHOP).backends.timers!!
            val dueAt = Instant.parse("2020-01-02T06:00:00Z").toEpochMilli()
            shards.forEach { shard ->
                val timer = timers.find(shard, ScheduleJobs.TICK_KEY)!!
                timers.settle(
                    listOf(
                        TimerChange(
                            timer,
                            timer.copyWith(
                                status = TimerStatus.PENDING,
                                slot = 1,
                                slotDueAt = dueAt,
                                dueAt = dueAt + 60_000,
                            ),
                        ),
                    ),
                ).single().assert().isTrue()
            }
            failTick.set(true)

            val answer = node.run()

            answer.status.assert().isEqualTo(TriggerStatus.FAILED)
            answer.reason.assert().contains(shard1.id).contains(NotImplementedError::class.java.name)
            answer.commands.filter { it.status == CommandOutcomeStatus.COMMITTED }.map { it.ref }.assert()
                .containsExactly(shards[0], shards[2], shards[3])
            val putBack = timers.find(shard1, ScheduleJobs.TICK_KEY)!!
            putBack.status.assert().isEqualTo(TimerStatus.PENDING)
            putBack.outcome.assert().isNotNull().contains(NotImplementedError::class.java.name)

            // Reset shard1 outcome and verify a fatal JVM error on due-slot tick propagates.
            timers.settle(listOf(TimerChange(putBack, putBack.copyWith(outcome = null)))).single().assert().isTrue()
            fatalTick.set(true)
            assertThrows<OutOfMemoryError> {
                node.schedules.runJob(RunJobRequest(SHOP, "sharded", partition = 1))
            }
            Unit
        }
}
