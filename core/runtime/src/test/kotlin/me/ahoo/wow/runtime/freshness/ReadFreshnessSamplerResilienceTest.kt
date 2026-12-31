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

package me.ahoo.wow.runtime.freshness

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.runtime.cluster.LIFECYCLE_BODIES
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.LogGroupBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.ServiceNodeOptions
import me.ahoo.wow.runtime.snapshot.SnapshotOptions
import me.ahoo.wow.runtime.snapshot.SnapshotPlacement
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Covers resilience and standby sampling rules of [ReadFreshnessSampler] (#10343):
 * - Hung blocking store expires via sample TTL while healthy groups keep sampling independently.
 * - Standby nodes refresh snapshot tables read-only per store, isolate store failures, degrade to UNKNOWN on error,
 *   and hand off cleanly on standby activation.
 * - Sampling outage gaps never answer false CURRENT while checkpoints trail post-gap writes.
 */
class ReadFreshnessSamplerResilienceTest {
    private val cartType = AggregateType(CONTEXT, "cart")
    private val orderType = AggregateType(CONTEXT, "order")

    @Test
    fun `hung blocking store expires to UNKNOWN while healthy second group keeps sampling`(): Unit = runBlocking {
        val logA = InMemoryEventLog(partitions = 1)
        val blockA = AtomicBoolean(false)
        val enteredBlock = CountDownLatch(1)
        val releaseBlock = CountDownLatch(1)
        val blockingLogA = object : EventLog by logA {
            override suspend fun heads(partitions: Collection<Int>): Map<Int, Long?> {
                if (blockA.get()) {
                    enteredBlock.countDown()
                    releaseBlock.await(10, TimeUnit.SECONDS)
                }
                return logA.heads(partitions)
            }
        }
        val ledgerB = InMemoryFailureLedger()
        val clockNanos = AtomicLong(0L)
        val node = twoGroupNode(blockingLogA, InMemoryEventLog(partitions = 1), ledgerB)
        val sampler = ReadFreshnessSampler(
            node,
            extraSubscriptions = { type -> if (type == cartType) listOf(CART_SINK) else listOf(SINK_SUB) },
            interval = 500.milliseconds,
            readTimeout = 500.milliseconds,
            nanos = clockNanos::get,
        )
        try {
            node.start(standby = true)
            sampler.sample()
            sampler.subscription(cartType, CART_SINK).assert().isEqualTo(FreshnessSignal.CURRENT)
            sampler.subscription(orderType, SINK_SUB).assert().isEqualTo(FreshnessSignal.CURRENT)

            // Block group A on a non-cancellable blocking call while starting isolated loops.
            blockA.set(true)
            sampler.start()
            enteredBlock.await(5, TimeUnit.SECONDS).assert().isTrue()

            // Advance fake clock past TTL (3 * 500ms + 500ms = 2s): hung group A expires to UNKNOWN while blocked!
            clockNanos.addAndGet(3.seconds.inWholeNanoseconds)
            sampler.subscription(cartType, CART_SINK).assert().isEqualTo(FreshnessSignal.UNKNOWN)

            // Healthy group B continues sampling independently and observes a parked order immediately!
            val parked = park(ledgerB, SINK_SUB, orderType.ref("t1", "o-hung"))
            awaitSignal { sampler.subscription(orderType, SINK_SUB) == FreshnessSignal.HELD }
            ledgerB.replace(parked, null)
            awaitSignal { sampler.subscription(orderType, SINK_SUB) == FreshnessSignal.CURRENT }
            // Group A is still hung -> still UNKNOWN.
            sampler.subscription(cartType, CART_SINK).assert().isEqualTo(FreshnessSignal.UNKNOWN)
        } finally {
            releaseBlock.countDown()
            sampler.close()
            node.stop()
        }
    }

    @Test
    fun `standby node refreshes snapshot tables read-only, degrades on error, and hands off on activate`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            val checkpoints = InMemoryCheckpointStore()
            val ledger = InMemoryFailureLedger()
            val innerSnap = InMemorySnapshotStore()
            val failTableRead = AtomicBoolean(false)
            val snapStore = object : SnapshotStore by innerSnap {
                override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by innerSnap.rebuilds {
                    override suspend fun table(type: AggregateType): SnapshotTable? {
                        if (failTableRead.get()) throw StorageUnavailableException("table down")
                        return innerSnap.rebuilds.table(type)
                    }
                }
            }
            val seq = append(log, cartType, "c-1")
            val targets = SnapshotTargets.single(snapStore, ContextBackends.DEFAULT_STORE)
            val node = testNode(log, checkpoints, ledger, targets)
            val sampler = ReadFreshnessSampler(node)
            try {
                node.start(standby = true)
                sampler.sample()
                sampler.snapshots(cartType).assert().isEqualTo(FreshnessSignal.REBUILDING)

                // Simulate active node finishing backfill + seal + advancing checkpoint; standby refreshes -> CURRENT.
                val current = checkNotNull(innerSnap.rebuilds.table(cartType))
                innerSnap.rebuilds.replace(cartType, current, current.filled().finished()).assert().isTrue()
                val group = CheckpointGroup.of(node.contexts.getValue(CONTEXT).group)
                checkpoints.saveAll(group, listOf(Checkpoint.of(SystemSubscriptions.SNAPSHOT, seq.first, seq.second)))
                sampler.sample()
                sampler.snapshots(cartType).assert().isEqualTo(FreshnessSignal.CURRENT)

                // Failing table read on standby degrades snapshots to UNKNOWN rather than serving stale CURRENT.
                failTableRead.set(true)
                sampler.sample()
                sampler.snapshots(cartType).assert().isEqualTo(FreshnessSignal.UNKNOWN)

                // Activating from standby hands table tracking back to active SnapshotMaintenance.
                failTableRead.set(false)
                node.activate(by = "ops")
                node.standby.assert().isFalse()
                awaitSignal { !node.snapshotStatus.rebuilding(cartType) }
                sampler.sample()
                sampler.snapshots(cartType).assert().isEqualTo(FreshnessSignal.CURRENT)
            } finally {
                node.stop()
            }
        }

    @Test
    fun `standby table refresh isolates failures per snapshot store`(): Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        val checkpoints = InMemoryCheckpointStore()
        val ledger = InMemoryFailureLedger()
        val primarySnap = InMemorySnapshotStore()
        val copySnap = InMemorySnapshotStore()
        val failCopy = AtomicBoolean(false)
        val failingCopy = object : SnapshotStore by copySnap {
            override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by copySnap.rebuilds {
                override suspend fun table(type: AggregateType): SnapshotTable? {
                    if (failCopy.get()) throw StorageUnavailableException("copy down")
                    return copySnap.rebuilds.table(type)
                }
            }
        }
        val targets = SnapshotTargets(
            default = "primary",
            stores = mapOf("primary" to primarySnap, "search" to failingCopy),
            placements = mapOf(
                cartType to SnapshotPlacement("primary"),
                orderType to SnapshotPlacement("primary", copy = "search"),
            ),
        )
        val node = testNode(log, checkpoints, ledger, targets)
        val sampler = ReadFreshnessSampler(node)
        try {
            node.start(standby = true)
            sampler.sample()
            sampler.snapshots(cartType).assert().isEqualTo(FreshnessSignal.CURRENT)
            // No configuration tells the copy's database, and nothing checked a copy apart from its log on standby.
            sampler.snapshots(orderType).assert().isEqualTo(FreshnessSignal.UNKNOWN)
            val copied = checkNotNull(copySnap.table(orderType))
            copySnap.replace(orderType, copied, copied.marked()).assert().isTrue()
            sampler.sample()
            sampler.snapshots(orderType).assert().isEqualTo(FreshnessSignal.REBUILDING)
            sampler.snapshots(cartType).assert().isEqualTo(FreshnessSignal.CURRENT)

            // Copy store table read fails -> only order (reading search) degrades to UNKNOWN; cart stays CURRENT!
            failCopy.set(true)
            sampler.sample()
            sampler.snapshots(orderType).assert().isEqualTo(FreshnessSignal.UNKNOWN)
            sampler.snapshots(cartType).assert().isEqualTo(FreshnessSignal.CURRENT)
        } finally {
            node.stop()
        }
    }

    @Test
    fun `sampling outage gap does not answer false CURRENT before checkpoints catch up past gap`(): Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        val innerCheckpoints = InMemoryCheckpointStore()
        val failCheckpoints = AtomicBoolean(false)
        val checkpoints = object : CheckpointStore by innerCheckpoints {
            override suspend fun list(group: CheckpointGroup): List<Checkpoint> {
                if (failCheckpoints.get()) throw StorageUnavailableException("cp down")
                return innerCheckpoints.list(group)
            }
        }
        val ledger = InMemoryFailureLedger()
        val clockNanos = AtomicLong(0L)
        val node = testNode(log, checkpoints, ledger)
        val sampler = ReadFreshnessSampler(
            node,
            extraSubscriptions = { type -> if (type == orderType) listOf(SINK_SUB) else emptyList() },
            nanos = clockNanos::get,
        )
        try {
            node.start(standby = true)
            val group = CheckpointGroup.of(node.contexts.getValue(CONTEXT).group)
            val seq1 = append(log, orderType, "o-1")
            innerCheckpoints.saveAll(group, listOf(Checkpoint.of(SINK_SUB, seq1.first, seq1.second)))
            sampler.sample()
            sampler.subscription(orderType, SINK_SUB).assert().isEqualTo(FreshnessSignal.CURRENT)

            // 5-minute outage while a new event lands and the sink stays stuck at seq1.
            val seq2 = append(log, orderType, "o-2")
            clockNanos.addAndGet(300.seconds.inWholeNanoseconds)
            sampler.sample()
            // Must NOT answer CURRENT after a sampling gap while checkpoint < post-gap head!
            sampler.subscription(orderType, SINK_SUB).assert().isEqualTo(FreshnessSignal.UNKNOWN)

            // Checkpoint-only failure still records heads (t=330s with seq3) without opening a new head gap.
            val seq3 = append(log, orderType, "o-3")
            failCheckpoints.set(true)
            clockNanos.addAndGet(30.seconds.inWholeNanoseconds)
            sampler.sample()
            sampler.subscription(orderType, SINK_SUB).assert().isEqualTo(FreshnessSignal.UNKNOWN)
            failCheckpoints.set(false)

            // At t=360s (60s after t=300s), sink still at seq1 -> LAGGING (`behind`).
            clockNanos.addAndGet(30.seconds.inWholeNanoseconds)
            sampler.sample()
            sampler.subscription(orderType, SINK_SUB).assert().isEqualTo(FreshnessSignal.LAGGING)

            // Catching up to seq2 restores CURRENT at t=370s (seq3 at t=330s is only 40s old; t=330s was recorded,
            // so there is no gap between t=300s and t=330s -> CURRENT, not UNKNOWN).
            innerCheckpoints.saveAll(group, listOf(Checkpoint.of(SINK_SUB, seq2.first, seq2.second)))
            clockNanos.addAndGet(10.seconds.inWholeNanoseconds)
            sampler.sample()
            sampler.subscription(orderType, SINK_SUB).assert().isEqualTo(FreshnessSignal.CURRENT)

            // At t=395s (65s after t=330s), still at seq2 < seq3 -> LAGGING (proves t=330s head was recorded!).
            clockNanos.addAndGet(25.seconds.inWholeNanoseconds)
            sampler.sample()
            sampler.subscription(orderType, SINK_SUB).assert().isEqualTo(FreshnessSignal.LAGGING)

            // Catching up to seq3 restores CURRENT.
            innerCheckpoints.saveAll(group, listOf(Checkpoint.of(SINK_SUB, seq3.first, seq3.second)))
            clockNanos.addAndGet(5.seconds.inWholeNanoseconds)
            sampler.sample()
            sampler.subscription(orderType, SINK_SUB).assert().isEqualTo(FreshnessSignal.CURRENT)
        } finally {
            node.stop()
        }
    }

    @Test
    fun `failing shape check stays reported in loops health when a sibling type wakes and succeeds`(): Unit =
        runBlocking {
            val innerSnap = InMemorySnapshotStore()
            val failCart = AtomicBoolean(true)
            val orderCalls = AtomicInteger(0)
            val flakySnap = object : SnapshotStore by innerSnap {
                override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by innerSnap.rebuilds {
                    override suspend fun outdated(type: AggregateType, fingerprint: String): Boolean {
                        if (type == cartType && failCart.get()) throw StorageUnavailableException("cart shape down")
                        if (type == orderType) {
                            orderCalls.incrementAndGet()
                            return true
                        }
                        return innerSnap.rebuilds.outdated(type, fingerprint)
                    }
                }
            }
            val clock = AtomicLong(0L)
            val targets = SnapshotTargets.single(flakySnap, ContextBackends.DEFAULT_STORE)
            val node = testNode(
                InMemoryEventLog(partitions = 1),
                InMemoryCheckpointStore(),
                InMemoryFailureLedger(),
                targets,
            )
            val sampler = ReadFreshnessSampler(
                node = node,
                interval = 10.seconds,
                shapeCheckInterval = 1.hours,
                nanos = clock::get,
            )
            val shapeLoop = "node/freshness/freshness:shape:$CONTEXT:${ContextBackends.DEFAULT_STORE}"
            try {
                node.start()
                awaitSignal { !node.snapshotStatus.rebuilding(cartType) && !node.snapshotStatus.rebuilding(orderType) }
                sampler.start()
                awaitSignal { node.fatals.failingLoops.any { it.name == shapeLoop } && orderCalls.get() == 1 }

                // Order's table settles and wakes the loop while cart is still in retry backoff -> loop stays failing!
                val maintenance = checkNotNull(node.contexts.getValue(CONTEXT).snapshotMaintenance)
                bumpEpoch(innerSnap, orderType, maintenance)
                sampler.snapshots(orderType)
                awaitSignal { orderCalls.get() >= 2 }
                node.fatals.failingLoops.map { it.name }.assert().contains(shapeLoop)

                // Once cart recovers and its retry backoff elapses, waking clears the failing loop.
                failCart.set(false)
                clock.addAndGet(15.seconds.inWholeNanoseconds)
                bumpEpoch(innerSnap, orderType, maintenance)
                sampler.snapshots(orderType)
                awaitSignal { node.fatals.failingLoops.none { it.name == shapeLoop } }
            } finally {
                sampler.close()
                node.stop()
            }
        }

    private suspend fun bumpEpoch(
        innerSnap: InMemorySnapshotStore,
        type: AggregateType,
        maintenance: me.ahoo.wow.runtime.snapshot.SnapshotMaintenance,
    ) {
        val current = checkNotNull(innerSnap.rebuilds.table(type))
        innerSnap.rebuilds.replace(type, current, current.copyWith(epoch = current.epoch + 1)).assert().isTrue()
        maintenance.refreshTables(ContextBackends.DEFAULT_STORE)
    }

    private suspend fun awaitSignal(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5.seconds.inWholeNanoseconds
        while (System.nanoTime() < deadline) {
            if (condition()) return
            delay(15)
        }
        condition().assert().isTrue()
    }

    private suspend fun append(log: InMemoryEventLog, type: AggregateType, id: String): Pair<Int, Long> {
        val ref = type.ref("t1", id)
        val partition = Partitioner.partitionOf(ref, log.partitions)
        val outcome = log.append(
            EventStreamRecord(
                ref = ref,
                version = 1,
                commandId = "cmd-$id",
                requestId = "req-$id",
                commandType = "Open",
                commitTime = 1_000L,
                scope = Scope.NONE,
                events = listOf(EventRecord("Opened", 1, "{}")),
                appendId = "append-$id",
            ),
        )
        check(outcome is AppendOutcome.Committed)
        return partition to outcome.position.sequence
    }

    private suspend fun park(ledger: FailureLedger, subscription: String, ref: AggregateRef): ParkedAggregate {
        val entry = ParkedAggregate.of(
            subscription = SubscriptionId(CONTEXT, subscription),
            ref = ref,
            partition = 0,
            fromVersion = 1,
            reason = "boom",
            failedAt = 1_000L,
            recoverable = Recoverable.RECOVERABLE,
        )
        ledger.replace(null, entry).assert().isTrue()
        return entry
    }

    private fun testNode(
        log: EventLog,
        checkpoints: CheckpointStore,
        ledger: FailureLedger,
        targets: SnapshotTargets = SnapshotTargets.single(InMemorySnapshotStore(), ContextBackends.DEFAULT_STORE),
    ): ServiceNode = ServiceNode(
        service = "shop-service",
        node = "n1",
        address = "127.0.0.1:9090",
        models = shopModels(),
        manifest = shopManifest(),
        backends = {
            ContextBackends(
                log = log,
                checkpoints = checkpoints,
                leases = InMemoryLeaseStore(),
                ledger = ledger,
                snapshots = targets,
            )
        },
        channel = LoopbackClusterChannel(),
        options = ServiceNodeOptions(snapshots = SnapshotOptions(maintenanceInterval = 1.seconds)),
    )

    private fun twoGroupNode(logA: EventLog, logB: EventLog, ledgerB: FailureLedger): ServiceNode = ServiceNode(
        service = "shop-service",
        node = "n1",
        address = "127.0.0.1:9090",
        models = shopModels(),
        manifest = shopManifest(),
        backends = {
            ContextBackends(
                log = logA,
                checkpoints = InMemoryCheckpointStore(),
                leases = InMemoryLeaseStore(),
                ledger = InMemoryFailureLedger(),
                snapshots = SnapshotTargets.single(InMemorySnapshotStore(), ContextBackends.DEFAULT_STORE),
                store = "store-a",
                groups = listOf(
                    LogGroupBackends(
                        store = "store-b",
                        types = setOf(orderType),
                        log = logB,
                        checkpoints = InMemoryCheckpointStore(),
                        ledger = ledgerB,
                    ),
                ),
            )
        },
        channel = LoopbackClusterChannel(),
        options = ServiceNodeOptions(snapshots = SnapshotOptions(maintenanceInterval = 1.seconds)),
    )

    private fun shopModels() = listOf(
        aggregate<ReadFreshnessSamplerTest.CartState>(CONTEXT, "cart") {
            initial { ReadFreshnessSamplerTest.CartState() }
            decide<ReadFreshnessSamplerTest.OpenCart>(Creation.REQUIRED) { _, _ ->
                Decision.events(ReadFreshnessSamplerTest.CartOpened())
            }
            evolve<ReadFreshnessSamplerTest.CartOpened> { }
        },
        aggregate<ReadFreshnessSamplerTest.OrderState>(CONTEXT, "order") {
            initial { ReadFreshnessSamplerTest.OrderState() }
            decide<ReadFreshnessSamplerTest.OpenOrder>(Creation.REQUIRED) { _, _ ->
                Decision.events(ReadFreshnessSamplerTest.OrderOpened())
            }
            evolve<ReadFreshnessSamplerTest.OrderOpened> { }
        },
    )

    private fun shopManifest(): Manifest = Manifest(
        service = ServiceInfo("shop-service"),
        contexts = listOf(
            ContextManifest(
                CONTEXT,
                aggregates = listOf(
                    aggregateManifest("cart", "CartState", "OpenCart", "CartOpened"),
                    aggregateManifest("order", "OrderState", "OpenOrder", "OrderOpened"),
                ),
            ),
        ),
        defs = listOf("CartState", "OrderState", "OpenCart", "OpenOrder", "CartOpened", "OrderOpened")
            .associateWith { mapOf("type" to "object") } + LIFECYCLE_BODIES,
    )

    private fun aggregateManifest(name: String, state: String, command: String, event: String): AggregateManifest =
        AggregateManifest(
            name = name,
            state = StateManifest(Manifest.schemaRef(state)),
            commands = listOf(
                CommandManifest(name = command, schema = Manifest.schemaRef(command), creation = Creation.REQUIRED),
            ) + Lifecycle.COMMANDS.keys.map { SystemCommands.lifecycle(CONTEXT, name, it) },
            events = listOf(EventManifest(event, schema = Manifest.schemaRef(event))),
        )

    private companion object {
        const val CONTEXT = ReadFreshnessSamplerTest.CONTEXT
        const val SINK_SUB = ReadFreshnessSamplerTest.SINK_SUB
        const val CART_SINK = ReadFreshnessSamplerTest.CART_SINK
    }
}
