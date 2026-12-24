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

package me.ahoo.wow.runtime.sink

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.state.SharedStateReader
import me.ahoo.wow.runtime.state.SharedStates
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionOptions
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.SubscriptionStart
import me.ahoo.wow.runtime.subscription.SystemicFailureOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.sink.PreparableSink
import me.ahoo.wow.spi.sink.Sink
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

/**
 * A [PreparableSink]'s subscription never takes an entry or saves a checkpoint above 0 before `prepare()` succeeds on
 * its node (#10433).
 */
class PreparableSinkStartTest {
    data class Created(val note: String)

    class OrderState {
        var note: String = ""
    }

    class OtherState {
        var note: String = ""
    }

    private val orderType = AggregateType("shop", "order")
    private val otherType = AggregateType("shop", "other")
    private val orderModel = aggregate<OrderState>("shop", "order") {
        initial { OrderState() }
        evolve<Created> { note = it.note }
    }
    private val otherModel = aggregate<OtherState>("shop", "other") {
        initial { OtherState() }
        evolve<Created> { note = it.note }
    }
    private val models = listOf(orderModel, otherModel)
    private val codec = EventCodec()

    private class GatedPreparableSink(
        override val maxBatch: Int = 10,
        private val failure: () -> Throwable = { IllegalStateException("table has another shape") },
    ) : Sink,
        PreparableSink {
        val allowPrepare = AtomicBoolean(false)
        val prepareAttempts = AtomicInteger(0)
        val written = CopyOnWriteArrayList<StateEventRecord>()

        override suspend fun prepare() {
            prepareAttempts.incrementAndGet()
            if (!allowPrepare.get()) {
                throw failure()
            }
        }

        override suspend fun write(records: List<StateEventRecord>) {
            written += records
        }
    }

    private fun sinkSubscription(log: InMemoryEventLog, sink: Sink): Subscription {
        val reader = SharedStateReader(
            SINK_SUB,
            models,
            Kernel(log, codec = codec),
            codec,
            SharedStates(codec, mapOf(SINK_SUB to setOf(orderType))),
        )
        return SinkSubscription(SINK_SUB, orderType, sink, reader, masks = null).subscription
    }

    @Test
    fun `failing prepare saves nothing over other aggregates, pauses partition while other subscriptions run, and skips nothing once prepared`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            val checkpoints = InMemoryCheckpointStore()
            val ledger = InMemoryFailureLedger()
            val sink = GatedPreparableSink()
            val otherHandled = CopyOnWriteArrayList<String>()

            val otherSub = Subscription(
                name = OTHER_SUB,
                filter = SubscriptionFilter("shop"),
                startFrom = StartFrom.BEGINNING,
            ) { entry -> otherHandled += "${entry.ref.type.name}:${entry.ref.id}@${entry.version}" }

            val group = testGroup("shop")
            val runtime = SubscriptionRuntime(
                group,
                log,
                checkpoints,
                ledger,
                listOf(sinkSubscription(log, sink), otherSub),
                options(),
            )
            runtime.start(setOf(0))
            try {
                append(log, otherType, "other-1", 1)
                append(log, otherType, "other-2", 1)
                append(log, orderType, "order-1", 1)

                // Other subscription goes on normally while the sink's partition is paused on prepare().
                eventually { otherHandled.size == 3 }
                eventually { runtime.paused().any { it.subscription == SINK_SUB && it.partition == 0 } }
                runtime.paused().single { it.subscription == SINK_SUB }.failure.assert()
                    .isEqualTo(IllegalStateException::class.java.name)

                // Let several checkpoint flush intervals pass: sink saves nothing and parks nothing.
                delay(80)
                checkpoints.loadCheckpoint(group, SINK_SUB, 0).assert().isNull()
                sink.written.assert().isEmpty()
                ledger.parked(SubscriptionId("shop", SINK_SUB), AggregateRef(orderType, "t1", "order-1"))
                    .assert()
                    .isNull()

                // Preparation succeeds: pause clears, order-1 is written, and a later commit is written too.
                sink.allowPrepare.set(true)
                eventually { sink.written.map { it.ref.id } == listOf("order-1") }
                eventually { runtime.paused().none { it.subscription == SINK_SUB } }
                append(log, orderType, "order-2", 1)
                eventually { sink.written.map { it.ref.id } == listOf("order-1", "order-2") }
                eventually { (checkpoints.loadCheckpoint(group, SINK_SUB, 0)?.position ?: 0L) >= 4L }
            } finally {
                runtime.stop()
            }
        }

    @Test
    fun `start end works out its start anew after a restart while prepare fails and skips no entry after the start`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            val checkpoints = InMemoryCheckpointStore()
            val ledger = InMemoryFailureLedger()
            append(log, orderType, "before-start-1", 1)
            append(log, otherType, "before-start-other", 1)

            val group = testGroup("shop")
            val startEndOptions = options(
                starts = mapOf(SubscriptionId("shop", SINK_SUB) to SubscriptionStart.End),
            )

            // First node: prepare() keeps failing; stops before tables exist -> saves nothing above 0.
            val sink1 = GatedPreparableSink()
            val runtime1 = SubscriptionRuntime(
                group,
                log,
                checkpoints,
                ledger,
                listOf(sinkSubscription(log, sink1)),
                startEndOptions,
            )
            runtime1.start(setOf(0))
            eventually { runtime1.paused().any { it.subscription == SINK_SUB } }
            append(log, orderType, "during-down", 1)
            delay(60)
            runtime1.stop()
            checkpoints.loadCheckpoint(group, SINK_SUB, 0).assert().isNull()
            sink1.written.assert().isEmpty()

            // Second node restarts: still no saved checkpoint, so start: end moves to current frontier (3).
            val sink2 = GatedPreparableSink()
            val runtime2 = SubscriptionRuntime(
                group,
                log,
                checkpoints,
                ledger,
                listOf(sinkSubscription(log, sink2)),
                startEndOptions,
            )
            runtime2.start(setOf(0))
            try {
                eventually { runtime2.paused().any { it.subscription == SINK_SUB } }
                checkpoints.loadCheckpoint(group, SINK_SUB, 0).assert().isNull()
                sink2.allowPrepare.set(true)
                eventually { checkpoints.loadCheckpoint(group, SINK_SUB, 0)?.position == 3L }
                append(log, orderType, "after-start-1", 1)
                append(log, orderType, "after-start-2", 1)
                eventually { sink2.written.size == 2 }
                sink2.written.map { it.ref.id }.assert().containsExactlyInAnyOrder("after-start-1", "after-start-2")
            } finally {
                runtime2.stop()
            }
        }

    @Test
    fun `two nodes save nothing above 0 until each node's prepare succeeds and skip nothing afterwards`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 2)
            val checkpoints = InMemoryCheckpointStore()
            val ledger = InMemoryFailureLedger()
            val group = testGroup("shop")

            val sinkA = GatedPreparableSink()
            val sinkB = GatedPreparableSink()
            val runtimeA = sinkRuntime(group, log, checkpoints, ledger, sinkA)
            val runtimeB = sinkRuntime(group, log, checkpoints, ledger, sinkB)

            runtimeA.start(setOf(0))
            runtimeB.start(setOf(1))
            try {
                // Commit entries of both aggregate types across both partitions.
                val p0Orders = ArrayList<String>()
                val p1Orders = ArrayList<String>()
                var n = 0
                while (p0Orders.isEmpty() || p1Orders.isEmpty()) {
                    append(log, otherType, "other-${n++}", 1)
                    val orderId = "order-$n"
                    if (append(log, orderType, orderId, 1) == 0) p0Orders += orderId else p1Orders += orderId
                }

                eventually {
                    runtimeA.paused().any { it.subscription == SINK_SUB && it.partition == 0 } &&
                        runtimeB.paused().any { it.subscription == SINK_SUB && it.partition == 1 }
                }
                delay(60)
                checkpoints.loadCheckpoint(group, SINK_SUB, 0).assert().isNull()
                checkpoints.loadCheckpoint(group, SINK_SUB, 1).assert().isNull()

                // Node A prepares first: partition 0 writes while partition 1 stays paused and unsaved.
                sinkA.allowPrepare.set(true)
                eventually { sinkA.written.size == p0Orders.size }
                sinkA.written.map { it.ref.id }.assert().containsExactlyInAnyOrderElementsOf(p0Orders)
                checkpoints.loadCheckpoint(group, SINK_SUB, 1).assert().isNull()
                sinkB.written.assert().isEmpty()

                // Node B prepares next: partition 1 writes every entry without skipping.
                sinkB.allowPrepare.set(true)
                eventually { sinkB.written.size == p1Orders.size }
                sinkB.written.map { it.ref.id }.assert().containsExactlyInAnyOrderElementsOf(p1Orders)
                eventually {
                    (checkpoints.loadCheckpoint(group, SINK_SUB, 0)?.position ?: 0L) > 0L &&
                        (checkpoints.loadCheckpoint(group, SINK_SUB, 1)?.position ?: 0L) > 0L
                }
            } finally {
                runtimeA.stop()
                runtimeB.stop()
            }
        }

    @Test
    fun `start end does not skip commits made while prepare fails without a restart`(): Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        val checkpoints = InMemoryCheckpointStore()
        val ledger = InMemoryFailureLedger()
        append(log, orderType, "before-start", 1)

        val group = testGroup("shop")
        val sink = GatedPreparableSink()
        val runtime = SubscriptionRuntime(
            group,
            log,
            checkpoints,
            ledger,
            listOf(sinkSubscription(log, sink)),
            options(starts = mapOf(SubscriptionId("shop", SINK_SUB) to SubscriptionStart.End)),
        )
        runtime.start(setOf(0))
        try {
            eventually { runtime.paused().any { it.subscription == SINK_SUB } }
            checkpoints.loadCheckpoint(group, SINK_SUB, 0).assert().isNull()

            // Commits arrive while prepare() is still failing (no restart).
            append(log, orderType, "during-outage-1", 1)
            append(log, orderType, "during-outage-2", 1)
            delay(60)
            checkpoints.loadCheckpoint(group, SINK_SUB, 0).assert().isNull()
            sink.written.assert().isEmpty()

            // Once prepare() succeeds, the start computed when the partition started (1) is persisted and both
            // commits made during the outage are written without being skipped.
            sink.allowPrepare.set(true)
            eventually { sink.written.size == 2 }
            sink.written.map { it.ref.id }.assert().containsExactlyInAnyOrder("during-outage-1", "during-outage-2")
            eventually { checkpoints.loadCheckpoint(group, SINK_SUB, 0)?.position == 3L }
        } finally {
            runtime.stop()
        }
    }

    @Test
    fun `re-entering catchUp for an already prepared sink does not clear an active write pause`(): Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        val checkpoints = InMemoryCheckpointStore()
        val ledger = InMemoryFailureLedger()
        val failWrites = AtomicBoolean(true)
        val writeAttempts = AtomicInteger(0)
        val written = CopyOnWriteArrayList<StateEventRecord>()
        val sink = object : Sink, PreparableSink {
            override val maxBatch: Int = 1

            override suspend fun prepare() = Unit

            override suspend fun write(records: List<StateEventRecord>) {
                writeAttempts.incrementAndGet()
                if (failWrites.get()) {
                    throw StorageUnavailableException("warehouse unavailable")
                }
                written += records
            }
        }
        val group = testGroup("shop")
        val runtime = SubscriptionRuntime(
            group,
            log,
            checkpoints,
            ledger,
            listOf(sinkSubscription(log, sink)),
            SubscriptionOptions(
                maxInFlight = 2,
                checkpointInterval = 20.milliseconds,
                systemic = SystemicFailureOptions(initialBackoff = 500.milliseconds, maxBackoff = 1_000.milliseconds),
            ),
        )
        runtime.start(setOf(0))
        try {
            // Wait until the prepared sink has saved its initial checkpoint (0) and joined the shared tail.
            eventually { checkpoints.loadCheckpoint(group, SINK_SUB, 0)?.position == 0L }

            // Trigger a systemic write pause on order-1, then overflow maxInFlight=2 so fanOut detaches the worker
            // and launches catchUp while the partition is already paused on writes.
            append(log, orderType, "order-1", 1)
            eventually {
                runtime.paused().any {
                    it.subscription == SINK_SUB && it.failure == StorageUnavailableException::class.java.name
                }
            }
            repeat(4) { i -> append(log, orderType, "overflow-$i", 1) }
            delay(100)

            // The active write pause must stay intact (not cleared by prepare() seeing preparation.done == true).
            runtime.paused().single { it.subscription == SINK_SUB }.failure.assert()
                .isEqualTo(StorageUnavailableException::class.java.name)
            writeAttempts.get().assert().isLessThanOrEqualTo(2)

            // Once writes recover, every entry is written and the pause clears.
            failWrites.set(false)
            eventually { written.size == 5 }
            eventually { runtime.paused().none { it.subscription == SINK_SUB } }
        } finally {
            runtime.stop()
        }
    }

    private fun sinkRuntime(
        group: CheckpointGroup,
        log: InMemoryEventLog,
        checkpoints: InMemoryCheckpointStore,
        ledger: InMemoryFailureLedger,
        sink: Sink,
    ): SubscriptionRuntime = SubscriptionRuntime(
        group,
        log,
        checkpoints,
        ledger,
        listOf(sinkSubscription(log, sink)),
        options(),
    )

    private fun options(starts: Map<SubscriptionId, SubscriptionStart> = emptyMap()) = SubscriptionOptions(
        checkpointInterval = 20.milliseconds,
        systemic = SystemicFailureOptions(initialBackoff = 15.milliseconds, maxBackoff = 30.milliseconds),
        starts = starts,
    )

    private suspend fun append(log: InMemoryEventLog, type: AggregateType, id: String, version: Int): Int {
        val ref = AggregateRef(type, "t1", id)
        val record = EventStreamRecord(
            ref = ref,
            version = version,
            commandId = "cmd-$id-$version",
            requestId = "req-$id-$version",
            commandType = "Create",
            commitTime = 1000L,
            scope = Scope.NONE,
            events = listOf(EventRecord("${type.context}.${type.name}.Created", 1, """{"note":"$id"}""")),
        )
        return (log.append(record) as AppendOutcome.Committed).position.partition
    }

    private companion object {
        const val SINK_SUB = "wow.test-sink.order"
        const val OTHER_SUB = "shop.other-projection"
    }
}
