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
import me.ahoo.wow.api.read.ReadFreshness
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
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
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
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies [ReadFreshnessSampler] across every rule of #10343:
 * - missing/failed samples -> UNKNOWN; empty log -> CURRENT;
 * - first-minute window (caught-up -> CURRENT, behind -> UNKNOWN) and post-60 s lag -> LAGGING (`behind`);
 * - multi-partition lag across partitions owned by another node;
 * - parked entries (subscription, backfill, rewrite ledger, snapshot copy, unrelated type isolation, and
 *   `parkedSubscriptions` returning a row that parks nothing);
 * - precedence (`HELD` beats `REBUILDING`; `REBUILDING` beats `LAGGING`);
 * - replica probes with 60 s sticky window for multi-host pools;
 * - standby nodes sampling reads cleanly.
 */
class ReadFreshnessSamplerTest {
    private val cartType = AggregateType(CONTEXT, "cart")
    private val orderType = AggregateType(CONTEXT, "order")

    @Test
    fun `first minute, lag past 60s, multi-partition lag, and recovery`(): Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 2)
        val checkpoints = InMemoryCheckpointStore()
        val ledger = InMemoryFailureLedger()
        val clockNanos = AtomicLong(0L)
        val node = testNode(log, checkpoints, ledger)
        val sampler = ReadFreshnessSampler(node, nanos = clockNanos::get)
        try {
            node.start(standby = true)
            // Before any sample, snapshots report REBUILDING (unsealed) or UNKNOWN for subscriptions.
            sampler.subscription(orderType, SINK_SUB).assert().isEqualTo(FreshnessSignal.UNKNOWN)

            // Empty log: caught up immediately after first sample.
            val samplerWithSink = ReadFreshnessSampler(
                node,
                extraSubscriptions = { type -> if (type == orderType) listOf(SINK_SUB) else emptyList() },
                nanos = clockNanos::get,
            )
            samplerWithSink.sample()
            samplerWithSink.subscription(orderType, SINK_SUB).assert().isEqualTo(FreshnessSignal.CURRENT)
            samplerWithSink.logEvents(orderType).assert().isEqualTo(FreshnessSignal.CURRENT)

            // Commit to partition 0 and partition 1; catch up partition 0 only.
            val seq0 = append(log, orderType, "o-p0", partitionHint = 0)
            val seq1 = append(log, orderType, "o-p1", partitionHint = 1)
            val group = CheckpointGroup.of(node.contexts.getValue(CONTEXT).group)
            checkpoints.saveAll(group, listOf(Checkpoint.of(SINK_SUB, seq0.first, seq0.second)))

            // Still inside the first 60s window with oldest head = 0: checkpoint on p1 is 0 >= 0 -> CURRENT.
            clockNanos.addAndGet(10.seconds.inWholeNanoseconds)
            samplerWithSink.sample()
            samplerWithSink.subscription(orderType, SINK_SUB).assert().isEqualTo(FreshnessSignal.CURRENT)

            // Advance 61s past the commit sample: now reference head includes seq1, p1 checkpoint is 0 < seq1 -> LAGGING.
            clockNanos.addAndGet(61.seconds.inWholeNanoseconds)
            samplerWithSink.sample()
            samplerWithSink.subscription(orderType, SINK_SUB).assert().isEqualTo(FreshnessSignal.LAGGING)
            samplerWithSink.subscription(orderType, SINK_SUB).freshness.assert().isEqualTo(ReadFreshness.BEHIND)

            // Catch up partition 1 -> returns to CURRENT immediately on next sample.
            checkpoints.saveAll(group, listOf(Checkpoint.of(SINK_SUB, seq1.first, seq1.second)))
            clockNanos.addAndGet(10.seconds.inWholeNanoseconds)
            samplerWithSink.sample()
            samplerWithSink.subscription(orderType, SINK_SUB).assert().isEqualTo(FreshnessSignal.CURRENT)
        } finally {
            node.stop()
        }
    }

    @Test
    fun `first minute behind oldest sampled head answers UNKNOWN until caught up or past 60s`(): Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        val checkpoints = InMemoryCheckpointStore()
        val ledger = InMemoryFailureLedger()
        append(log, orderType, "o-1", partitionHint = 0)
        val clockNanos = AtomicLong(0L)
        val node = testNode(log, checkpoints, ledger)
        val sampler = ReadFreshnessSampler(
            node,
            extraSubscriptions = { type -> if (type == orderType) listOf(SINK_SUB) else emptyList() },
            nanos = clockNanos::get,
        )
        try {
            node.start(standby = true)
            // First sample sees head=1, checkpoint=0 -> within first minute -> UNKNOWN (not behind yet, not current).
            sampler.sample()
            sampler.subscription(orderType, SINK_SUB).assert().isEqualTo(FreshnessSignal.UNKNOWN)

            // At 30s still behind oldest head -> still UNKNOWN.
            clockNanos.addAndGet(30.seconds.inWholeNanoseconds)
            sampler.sample()
            sampler.subscription(orderType, SINK_SUB).assert().isEqualTo(FreshnessSignal.UNKNOWN)

            // At 60s -> now LAGGING (`behind`).
            clockNanos.addAndGet(30.seconds.inWholeNanoseconds)
            sampler.sample()
            sampler.subscription(orderType, SINK_SUB).assert().isEqualTo(FreshnessSignal.LAGGING)
        } finally {
            node.stop()
        }
    }

    @Test
    fun `parked entries isolate per type, beat rebuilding, ignore non-parked rows, and follow snapshot copy`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            val checkpoints = InMemoryCheckpointStore()
            val innerLedger = InMemoryFailureLedger()
            val reportFalsePositiveSub = AtomicBoolean(false)
            val ledger = object : FailureLedger by innerLedger {
                override suspend fun parkedSubscriptions(
                    subscriptions: Collection<SubscriptionId>,
                ): Set<SubscriptionId> {
                    val actual = innerLedger.parkedSubscriptions(subscriptions)
                    return if (reportFalsePositiveSub.get()) {
                        actual + SubscriptionId(CONTEXT, SystemSubscriptions.SNAPSHOT)
                    } else {
                        actual
                    }
                }
            }
            val targets = SnapshotTargets(
                default = "primary",
                stores = mapOf("primary" to InMemorySnapshotStore(), "search" to InMemorySnapshotStore()),
                placements = mapOf(
                    cartType to SnapshotPlacement("primary"),
                    orderType to SnapshotPlacement("primary", copy = "search"),
                ),
            )
            val node = testNode(log, checkpoints, ledger, targets = targets)
            val sampler = ReadFreshnessSampler(node)
            try {
                node.start(standby = false)
                awaitSealed(node, cartType, orderType)
                sampler.sample()
                sampler.snapshots(cartType).assert().isEqualTo(FreshnessSignal.CURRENT)
                sampler.snapshots(orderType).assert().isEqualTo(FreshnessSignal.CURRENT)

                reportFalsePositiveSub.set(true)
                sampler.sample()
                sampler.snapshots(cartType).assert().isEqualTo(FreshnessSignal.CURRENT)
                reportFalsePositiveSub.set(false)

                assertParkedIsolation(sampler, innerLedger, targets)
            } finally {
                node.stop()
            }
        }

    private suspend fun assertParkedIsolation(
        sampler: ReadFreshnessSampler,
        innerLedger: InMemoryFailureLedger,
        targets: SnapshotTargets,
    ) {
        park(innerLedger, SystemSubscriptions.SNAPSHOT, orderType.ref("t1", "o-1"))
        sampler.sample()
        sampler.snapshots(cartType).assert().isEqualTo(FreshnessSignal.CURRENT)
        sampler.snapshots(orderType).assert().isEqualTo(FreshnessSignal.CURRENT)

        val cartParked = park(innerLedger, SystemSubscriptions.SNAPSHOT, cartType.ref("t1", "c-1"))
        sampler.sample()
        sampler.snapshots(cartType).assert().isEqualTo(FreshnessSignal.HELD)
        sampler.snapshots(orderType).assert().isEqualTo(FreshnessSignal.CURRENT)
        innerLedger.replace(cartParked, null)

        val copyParked = park(innerLedger, "${SystemSubscriptions.SNAPSHOT}:search", orderType.ref("t1", "o-2"))
        sampler.sample()
        sampler.snapshots(orderType).assert().isEqualTo(FreshnessSignal.HELD)
        sampler.snapshots(cartType).assert().isEqualTo(FreshnessSignal.CURRENT)
        innerLedger.replace(copyParked, null)

        val rewriteParked =
            park(innerLedger, MaintenanceSkips.snapshotRewriteOf("search", "primary"), orderType.ref("t1", "o-3"))
        sampler.sample()
        sampler.snapshots(orderType).assert().isEqualTo(FreshnessSignal.HELD)
        innerLedger.replace(rewriteParked, null)

        val backfillParked =
            park(innerLedger, targets.backfillNameOf("primary", cartType, 1), cartType.ref("t1", "c-2"))
        sampler.sample()
        sampler.snapshots(cartType).assert().isEqualTo(FreshnessSignal.HELD)
        innerLedger.replace(backfillParked, null)
        sampler.sample()
        sampler.snapshots(cartType).assert().isEqualTo(FreshnessSignal.CURRENT)
    }

    @Test
    fun `rebuilding beats lag while parked beats rebuilding`(): Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        val checkpoints = InMemoryCheckpointStore()
        val ledger = InMemoryFailureLedger()
        val clockNanos = AtomicLong(0L)
        val node = testNode(log, checkpoints, ledger)
        val sampler = ReadFreshnessSampler(node, nanos = clockNanos::get)
        try {
            // Append before standby start so prepare() leaves the snapshot table unsealed (rebuilding = true).
            append(log, cartType, "c-1", partitionHint = 0)
            node.start(standby = true)
            sampler.sample()
            clockNanos.addAndGet(65.seconds.inWholeNanoseconds)
            sampler.sample()
            // Subscription is lagging past 60s AND table is rebuilding -> REBUILDING wins over LAGGING!
            sampler.snapshots(cartType).assert().isEqualTo(FreshnessSignal.REBUILDING)

            // Now park a cart entry -> HELD wins over REBUILDING (`behind`)!
            park(ledger, SystemSubscriptions.SNAPSHOT, cartType.ref("t1", "c-1"))
            sampler.sample()
            sampler.snapshots(cartType).assert().isEqualTo(FreshnessSignal.HELD)
            sampler.snapshots(cartType).freshness.assert().isEqualTo(ReadFreshness.BEHIND)
        } finally {
            node.stop()
        }
    }

    @Test
    fun `failed reads degrade to UNKNOWN and recover, and replica probe keeps 60s sticky window`(): Unit =
        runBlocking {
            val innerLog = InMemoryEventLog(partitions = 1)
            val failHeads = AtomicBoolean(false)
            val log = object : EventLog by innerLog {
                override suspend fun heads(partitions: Collection<Int>): Map<Int, Long?> {
                    if (failHeads.get()) throw StorageUnavailableException("log down")
                    return innerLog.heads(partitions)
                }
            }
            val innerCheckpoints = InMemoryCheckpointStore()
            val failCheckpoints = AtomicBoolean(false)
            val checkpoints = object : CheckpointStore by innerCheckpoints {
                override suspend fun list(group: CheckpointGroup): List<Checkpoint> {
                    if (failCheckpoints.get()) throw StorageUnavailableException("checkpoints down")
                    return innerCheckpoints.list(group)
                }
            }
            val ledger = InMemoryFailureLedger()
            val isReplica = AtomicBoolean(false)
            val failReplica = AtomicBoolean(false)
            val clockNanos = AtomicLong(0L)
            val node = testNode(log, checkpoints, ledger)
            val sampler = ReadFreshnessSampler(
                node,
                extraSubscriptions = { type -> if (type == orderType) listOf(SINK_SUB) else emptyList() },
                replicaProbes = mapOf(
                    ContextBackends.DEFAULT_STORE to {
                        if (failReplica.get()) throw StorageUnavailableException("probe failed")
                        isReplica.get()
                    },
                ),
                nanos = clockNanos::get,
            )
            try {
                node.start(standby = true)
                // Before first probe, replica store is UNKNOWN.
                sampler.logEvents(orderType).assert().isEqualTo(FreshnessSignal.UNKNOWN)

                // Clean sample -> CURRENT.
                sampler.sample()
                sampler.logEvents(orderType).assert().isEqualTo(FreshnessSignal.CURRENT)
                sampler.subscription(orderType, SINK_SUB).assert().isEqualTo(FreshnessSignal.CURRENT)

                // Failing heads -> subscription UNKNOWN; recovery restores CURRENT.
                failHeads.set(true)
                sampler.sample()
                sampler.subscription(orderType, SINK_SUB).assert().isEqualTo(FreshnessSignal.UNKNOWN)
                failHeads.set(false)
                failCheckpoints.set(true)
                sampler.sample()
                sampler.subscription(orderType, SINK_SUB).assert().isEqualTo(FreshnessSignal.UNKNOWN)
                failCheckpoints.set(false)
                sampler.sample()
                sampler.subscription(orderType, SINK_SUB).assert().isEqualTo(FreshnessSignal.CURRENT)

                // Failing replica probe -> UNKNOWN; recovery restores CURRENT; replica sticky window lasts 60s.
                assertReplicaStickyWindow(sampler, failReplica, isReplica, clockNanos)
            } finally {
                node.stop()
            }
        }

    private suspend fun assertReplicaStickyWindow(
        sampler: ReadFreshnessSampler,
        failReplica: AtomicBoolean,
        isReplica: AtomicBoolean,
        clockNanos: AtomicLong,
    ) {
        failReplica.set(true)
        sampler.sample()
        sampler.logEvents(orderType).assert().isEqualTo(FreshnessSignal.UNKNOWN)
        failReplica.set(false)
        sampler.sample()
        sampler.logEvents(orderType).assert().isEqualTo(FreshnessSignal.CURRENT)

        clockNanos.addAndGet(10.seconds.inWholeNanoseconds)
        isReplica.set(true)
        sampler.sample()
        sampler.logEvents(orderType).assert().isEqualTo(FreshnessSignal.UNKNOWN)

        isReplica.set(false)
        clockNanos.addAndGet(30.seconds.inWholeNanoseconds)
        sampler.sample()
        sampler.logEvents(orderType).assert().isEqualTo(FreshnessSignal.UNKNOWN)

        clockNanos.addAndGet(31.seconds.inWholeNanoseconds)
        sampler.sample()
        sampler.logEvents(orderType).assert().isEqualTo(FreshnessSignal.CURRENT)
    }

    @Test
    fun `start and close run the periodic loop cleanly`(): Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        val checkpoints = InMemoryCheckpointStore()
        val ledger = InMemoryFailureLedger()
        val node = testNode(log, checkpoints, ledger)
        val sampler = ReadFreshnessSampler(
            node,
            extraSubscriptions = { type -> if (type == orderType) listOf(SINK_SUB) else emptyList() },
            interval = kotlin.time.Duration.parse("50ms"),
        )
        try {
            node.start(standby = true)
            sampler.start()
            sampler.start()
            val deadline = System.nanoTime() + 5.seconds.inWholeNanoseconds
            while (System.nanoTime() < deadline && sampler.subscription(orderType, SINK_SUB) != FreshnessSignal.CURRENT) {
                delay(25)
            }
            sampler.subscription(orderType, SINK_SUB).assert().isEqualTo(FreshnessSignal.CURRENT)
        } finally {
            sampler.close()
            node.stop()
        }
    }

    @Test
    fun `edge cases cover unknown lookups, stopped node, timeouts, repeated failures, and ledger errors`(): Unit =
        runBlocking {
            val innerLog = InMemoryEventLog(partitions = 1)
            val stallHeads = AtomicBoolean(false)
            val log = object : EventLog by innerLog {
                override suspend fun heads(partitions: Collection<Int>): Map<Int, Long?> {
                    if (stallHeads.get()) delay(200)
                    return innerLog.heads(partitions)
                }
            }
            val checkpoints = InMemoryCheckpointStore()
            val innerLedger = InMemoryFailureLedger()
            val ledgerMode = AtomicInteger(0)
            val ledger = faultyLedger(innerLedger, ledgerMode)
            val node = testNode(log, checkpoints, ledger)
            assertThrows<IllegalArgumentException> { ReadFreshnessSampler(node, interval = 0.seconds) }
            assertThrows<IllegalArgumentException> { ReadFreshnessSampler(node, lagWindow = 0.seconds) }
            val sampler = ReadFreshnessSampler(
                node,
                extraSubscriptions = { type -> if (type == orderType) listOf(SINK_SUB) else emptyList() },
                readTimeout = 20.milliseconds,
            )
            // Unstarted node returns early; unknown context/type/subscription answer UNKNOWN.
            sampler.sample()
            sampler.snapshots(AggregateType("missing", "cart")).assert().isEqualTo(FreshnessSignal.UNKNOWN)
            sampler.snapshots(AggregateType(CONTEXT, "missing")).assert().isEqualTo(FreshnessSignal.UNKNOWN)
            sampler.logEvents(AggregateType("missing", "cart")).assert().isEqualTo(FreshnessSignal.UNKNOWN)
            sampler.logEvents(AggregateType(CONTEXT, "missing")).assert().isEqualTo(FreshnessSignal.UNKNOWN)
            sampler.subscription(orderType, "unwatched").assert().isEqualTo(FreshnessSignal.UNKNOWN)

            try {
                node.start(standby = true)
                assertTimeoutAndLedgerErrors(sampler, innerLedger, stallHeads, ledgerMode)
            } finally {
                node.stop()
            }
            // Stopped node returns early without throwing.
            sampler.sample()
        }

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
            interval = 20.milliseconds,
            readTimeout = 10.milliseconds,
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

            // Advance clock past TTL (3 * 20ms + 10ms = 70ms): hung group A expires to UNKNOWN while still blocked!
            clockNanos.addAndGet(100.milliseconds.inWholeNanoseconds)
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
    fun `standby node refreshes snapshot tables read-only and degrades to UNKNOWN when table read fails`(): Unit =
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
            val seq = append(log, cartType, "c-1", partitionHint = 0)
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
            } finally {
                node.stop()
            }
        }

    private suspend fun awaitSignal(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5.seconds.inWholeNanoseconds
        while (System.nanoTime() < deadline) {
            if (condition()) return
            delay(15)
        }
        condition().assert().isTrue()
    }

    private fun twoGroupNode(logA: EventLog, logB: EventLog, ledgerB: FailureLedger): ServiceNode {
        val cartModel = aggregate<CartState>(CONTEXT, "cart") {
            initial { CartState() }
            decide<OpenCart>(Creation.REQUIRED) { _, _ -> Decision.events(CartOpened()) }
            evolve<CartOpened> { }
        }
        val orderModel = aggregate<OrderState>(CONTEXT, "order") {
            initial { OrderState() }
            decide<OpenOrder>(Creation.REQUIRED) { _, _ -> Decision.events(OrderOpened()) }
            evolve<OrderOpened> { }
        }
        return ServiceNode(
            service = "shop-service",
            node = "n1",
            address = "127.0.0.1:9090",
            models = listOf(cartModel, orderModel),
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
    }

    private suspend fun assertTimeoutAndLedgerErrors(
        sampler: ReadFreshnessSampler,
        innerLedger: InMemoryFailureLedger,
        stallHeads: AtomicBoolean,
        ledgerMode: AtomicInteger,
    ) {
        // Two consecutive timeouts hit WARN then DEBUG branches; recovery restores CURRENT.
        stallHeads.set(true)
        sampler.sample()
        sampler.sample()
        sampler.subscription(orderType, SINK_SUB).assert().isEqualTo(FreshnessSignal.UNKNOWN)
        stallHeads.set(false)
        sampler.sample()
        sampler.subscription(orderType, SINK_SUB).assert().isEqualTo(FreshnessSignal.CURRENT)

        // Park both cart and order under wow.snapshot to exercise multi-type seek + early exit.
        val cartParked = park(innerLedger, SystemSubscriptions.SNAPSHOT, cartType.ref("t1", "c-1"))
        val orderParked = park(innerLedger, SystemSubscriptions.SNAPSHOT, orderType.ref("t1", "o-1"))
        sampler.sample()
        sampler.snapshots(cartType).assert().isEqualTo(FreshnessSignal.HELD)
        sampler.snapshots(orderType).assert().isEqualTo(FreshnessSignal.HELD)

        // Mode 1: parkedSubscriptions throws -> UNKNOWN; Mode 2: list throws -> UNKNOWN; Mode 3: non-monotonic -> UNKNOWN.
        listOf(1, 2, 3).forEach { mode ->
            ledgerMode.set(mode)
            sampler.sample()
            sampler.subscription(orderType, SINK_SUB).assert().isEqualTo(FreshnessSignal.UNKNOWN)
        }
        ledgerMode.set(0)
        innerLedger.replace(cartParked, null)
        innerLedger.replace(orderParked, null)
        sampler.sample()
        sampler.subscription(orderType, SINK_SUB).assert().isEqualTo(FreshnessSignal.CURRENT)
    }

    private fun faultyLedger(inner: InMemoryFailureLedger, mode: AtomicInteger): FailureLedger =
        object : FailureLedger by inner {
            override suspend fun parkedSubscriptions(subscriptions: Collection<SubscriptionId>): Set<SubscriptionId> =
                if (mode.get() == 1) {
                    throw StorageUnavailableException("parked down")
                } else {
                    inner.parkedSubscriptions(subscriptions)
                }

            override suspend fun list(
                subscription: SubscriptionId,
                after: AggregateRef?,
                limit: Int,
                tenantId: String?,
            ): List<ParkedAggregate> = when (mode.get()) {
                2 -> throw StorageUnavailableException("list down")
                3 -> inner.list(subscription, after = null, limit = limit, tenantId = tenantId)
                else -> inner.list(subscription, after = after, limit = limit, tenantId = tenantId)
            }
        }

    private suspend fun awaitSealed(node: ServiceNode, vararg types: AggregateType) {
        val deadline = System.nanoTime() + 5.seconds.inWholeNanoseconds
        while (System.nanoTime() < deadline) {
            if (types.none { node.snapshotStatus.rebuilding(it) }) return
            kotlinx.coroutines.delay(25)
        }
        types.forEach { node.snapshotStatus.rebuilding(it).assert().describedAs("sealed $it").isFalse() }
    }

    private suspend fun append(log: InMemoryEventLog, type: AggregateType, id: String, partitionHint: Int): Pair<Int, Long> {
        var attempt = 0
        while (true) {
            val candidateId = if (attempt == 0) id else "$id-$attempt"
            val ref = type.ref("t1", candidateId)
            val partition = Partitioner.partitionOf(ref, log.partitions)
            if (partition == partitionHint) {
                val stream = EventStreamRecord(
                    ref = ref,
                    version = 1,
                    commandId = "cmd-$candidateId",
                    requestId = "req-$candidateId",
                    commandType = "Open",
                    commitTime = 1_000L,
                    scope = Scope.NONE,
                    events = listOf(EventRecord("Opened", 1, "{}")),
                )
                val outcome = log.append(stream)
                check(outcome is me.ahoo.wow.spi.log.AppendOutcome.Committed)
                return partition to outcome.position.sequence
            }
            attempt++
        }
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
    ): ServiceNode {
        val cartModel = aggregate<CartState>(CONTEXT, "cart") {
            initial { CartState() }
            decide<OpenCart>(Creation.REQUIRED) { _, _ -> Decision.events(CartOpened()) }
            evolve<CartOpened> { }
        }
        val orderModel = aggregate<OrderState>(CONTEXT, "order") {
            initial { OrderState() }
            decide<OpenOrder>(Creation.REQUIRED) { _, _ -> Decision.events(OrderOpened()) }
            evolve<OrderOpened> { }
        }
        return ServiceNode(
            service = "shop-service",
            node = "n1",
            address = "127.0.0.1:9090",
            models = listOf(cartModel, orderModel),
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
    }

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

    class CartState
    class OrderState
    class OpenCart
    class OpenOrder
    class CartOpened
    class OrderOpened

    private companion object {
        const val CONTEXT = "shop"
        const val SINK_SUB = "wow.clickhouse-sink@2.order"
        const val CART_SINK = "wow.clickhouse-sink@2.cart"
    }
}
