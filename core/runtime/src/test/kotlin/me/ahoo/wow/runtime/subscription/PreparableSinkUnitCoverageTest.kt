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

package me.ahoo.wow.runtime.subscription

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.sink.PreparableSink
import me.ahoo.wow.spi.subscription.FailureClass
import me.ahoo.wow.spi.transport.PartitionOffsets
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

class PreparableSinkUnitCoverageTest {
    private val orderType = AggregateType("shop", "order")

    @Test
    fun `SinkPreparation serializes concurrent callers, short-circuits once done, and clears needsPreparation`(): Unit =
        runBlocking {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val calls = AtomicInteger(0)
            val sink = object : PreparableSink {
                override suspend fun prepare() {
                    calls.incrementAndGet()
                    entered.complete(Unit)
                    release.await()
                }
            }
            val preparation = SinkPreparation(sink)
            val sub = preparableSub("sink-sub", preparation) {}
            val plain = Subscription("plain", SubscriptionFilter("shop"), StartFrom.BEGINNING) {}

            sub.needsPreparation.assert().isTrue()
            plain.needsPreparation.assert().isFalse()

            val first = async { preparation.ensure() }
            entered.await()
            val second = async { preparation.ensure() }
            yield()
            release.complete(Unit)
            first.await()
            second.await()

            // Fast path once done.
            preparation.ensure()
            calls.get().assert().isEqualTo(1)
            sub.needsPreparation.assert().isFalse()
        }

    @Test
    fun `PartitionPause prepared is a no-op when clean or unpaused and resumes after failedPreparation`() {
        val observed = CopyOnWriteArrayList<ObservedEvent>()
        val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                observed += event
            }
        }
        val pause = PartitionPause(
            testGroup("shop"),
            "sink-sub",
            0,
            SystemicFailureOptions(
                failingAggregates = 3,
                initialBackoff = 10.milliseconds,
                maxBackoff = 20.milliseconds,
            ),
            Clock.systemUTC(),
            observer,
        )

        // Clean no-op.
        pause.prepared()
        observed.assert().isEmpty()

        // Dirty (one recoverable failure below threshold) but not paused: prepared() resets cleanly without resuming.
        val ref = AggregateRef(orderType, "t1", "o-1")
        pause.failed(ref, FailureClass.RECOVERABLE, IllegalStateException("transient"), probing = false)
            .assert().isFalse()
        pause.prepared()
        observed.assert().isEmpty()

        // Paused by failedPreparation (twice -> probe count rises), then resumed by prepared().
        pause.failedPreparation(IllegalStateException("missing table"))
        pause.failedPreparation(IllegalStateException("still missing"))
        pause.state.assert().isNotNull()
        pause.prepared()
        pause.state.assert().isNull()
        observed.map { it::class }.assert().containsExactly(
            ObservedEvent.PartitionPaused::class,
            ObservedEvent.PartitionResumed::class,
        )
    }

    @Test
    fun `PartitionRunner retries spurious CancellationException from prepare and propagates fatal VirtualMachineError`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            val checkpoints = InMemoryCheckpointStore()
            val ledger = InMemoryFailureLedger()
            val group = testGroup("shop")
            val attempts = AtomicInteger(0)
            val handled = CopyOnWriteArrayList<String>()
            val sink = object : PreparableSink {
                override suspend fun prepare() {
                    if (attempts.incrementAndGet() == 1) {
                        throw CancellationException("downstream client cancelled")
                    }
                }
            }
            val sub = preparableSub("sink-cancel", SinkPreparation(sink)) { handled += it.ref.id }
            val runtime = SubscriptionRuntime(
                group,
                log,
                checkpoints,
                ledger,
                listOf(sub),
                SubscriptionOptions(
                    checkpointInterval = 20.milliseconds,
                    systemic = SystemicFailureOptions(initialBackoff = 10.milliseconds, maxBackoff = 20.milliseconds),
                ),
            )
            runtime.start(setOf(0))
            try {
                append(log, "o-1")
                eventually { handled == listOf("o-1") }
                attempts.get().assert().isEqualTo(2)
            } finally {
                runtime.stop()
            }

            // Fatal VirtualMachineError escapes prepare() and is recorded in NodeFatals instead of pausing forever.
            val fatals = NodeFatals("node-1")
            val fatalSink = object : PreparableSink {
                override suspend fun prepare(): Unit = throw InternalError("simulated fatal")
            }
            val fatalSub = preparableSub("sink-fatal", SinkPreparation(fatalSink)) {}
            val fatalRuntime = SubscriptionRuntime(
                testGroup("fatal"),
                InMemoryEventLog(partitions = 1),
                InMemoryCheckpointStore(),
                InMemoryFailureLedger(),
                listOf(fatalSub),
                SubscriptionOptions(checkpointInterval = 20.milliseconds),
                fatals = fatals,
            )
            fatalRuntime.start(setOf(0))
            try {
                eventually { fatals.isFatal }
            } finally {
                fatalRuntime.stop()
            }
        }

    @Test
    fun `unavailable start checkpoint defers both partition placement and preparable sink placement until source answers`(): Unit =
        runBlocking {
            val checkpoints = InMemoryCheckpointStore()
            val ledger = InMemoryFailureLedger()
            val group = testGroup("shop")
            val allowTold = AtomicBoolean(false)
            val allowPrepare = AtomicBoolean(false)
            val plainHandled = CopyOnWriteArrayList<String>()
            val sinkHandled = CopyOnWriteArrayList<String>()
            val source = gatedSource(allowTold)

            val sink = object : PreparableSink {
                override suspend fun prepare() {
                    if (!allowPrepare.get()) throw IllegalStateException("table not ready")
                }
            }
            val sinkSub = preparableSub("sink-sub", SinkPreparation(sink)) { sinkHandled += it.ref.id }
            val plainSub = Subscription(
                name = "plain-sub",
                filter = SubscriptionFilter("shop"),
                startFrom = StartFrom.BEGINNING,
            ) { plainHandled += it.ref.id }

            val runtime = SubscriptionRuntime(
                group,
                source,
                checkpoints,
                ledger,
                listOf(sinkSub, plainSub),
                SubscriptionOptions(
                    checkpointInterval = 20.milliseconds,
                    systemic = SystemicFailureOptions(initialBackoff = 10.milliseconds, maxBackoff = 20.milliseconds),
                ),
            )
            runtime.start(setOf(0))
            try {
                allowTold.set(true)
                eventually { plainHandled == listOf("o-1") }
                eventually { runtime.paused().any { it.subscription == "sink-sub" } }
                checkpoints.loadCheckpoint(group, "sink-sub", 0).assert().isNull()

                allowPrepare.set(true)
                eventually { sinkHandled == listOf("o-1") }
                eventually { (checkpoints.loadCheckpoint(group, "sink-sub", 0)?.position ?: 0L) >= 1L }
            } finally {
                runtime.stop()
            }
        }

    private fun gatedSource(allowTold: AtomicBoolean): EntrySource {
        val ref = AggregateRef(orderType, "t1", "o-1")
        val entry = SourcedEntry(
            position = LogPosition(0, 1L),
            stream = EventStreamRecord(
                ref = ref,
                version = 1,
                commandId = "cmd-1",
                requestId = "req-1",
                commandType = "Create",
                commitTime = 1000L,
                scope = Scope.NONE,
                events = listOf(EventRecord("shop.order.Created", 1, """{}""")),
            ),
            transport = null,
        )
        return object : EntrySource {
            override val name: String = "topic wow.shop.order.state"
            override val topic: String = "wow.shop.order.state"
            override fun requirePartition(partition: Int) = require(partition == 0)
            override fun tail(partition: Int, after: Long?): Flow<SourcedEntry> = flow {
                if ((after ?: 0L) < 1L) emit(entry)
                awaitCancellation()
            }

            override suspend fun checkpointOf(start: SubscriptionStart, partition: Int): Long {
                if (!allowTold.get()) throw TransportUnavailableException("leader unavailable")
                return 0L
            }

            override suspend fun retainedFrom(start: SubscriptionStart.At, found: Long, partition: Int): Long = found

            override suspend fun headOf(partition: Int): Long = 1L
            override suspend fun offsetsOf(partitions: Collection<Int>): Map<Int, PartitionOffsets> =
                mapOf(0 to PartitionOffsets.of(0, 1L))

            override suspend fun partitionOf(ref: AggregateRef): Int = 0
            override fun sourcePosition(entry: SourcedEntry): Long = 0L
            override suspend fun retryEntries(parked: ParkedAggregate): Flow<SourcedEntry> = emptyFlow()
            override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? = null
        }
    }

    private fun preparableSub(
        name: String,
        preparation: SinkPreparation,
        handler: suspend (SubscribedEntry) -> Unit,
    ): Subscription = Subscription.sink(
        name = name,
        filter = SubscriptionFilter("shop"),
        startFrom = StartFrom.BEGINNING,
        decoder = EntryDecoder.RECORDS,
        takesEventless = false,
        externalSink = ExternalSink(preparation = preparation),
        handler = handler,
    )

    private suspend fun append(log: InMemoryEventLog, id: String) {
        val ref = AggregateRef(orderType, "t1", id)
        val record = EventStreamRecord(
            ref = ref,
            version = 1,
            commandId = "cmd-$id",
            requestId = "req-$id",
            commandType = "Create",
            commitTime = 1000L,
            scope = Scope.NONE,
            events = listOf(EventRecord("shop.order.Created", 1, """{}""")),
        )
        (log.append(record) as AppendOutcome.Committed).position
    }
}
