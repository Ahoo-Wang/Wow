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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Decision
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
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.ServiceNodeOptions
import me.ahoo.wow.runtime.snapshot.SnapshotOptions
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies #10343 older-shape snapshot freshness (`SnapshotRebuildStore.outdated` + [SnapshotShapeFreshness]):
 * - `unknown` until the startup shape check answers;
 * - `current` when stored snapshots match the model's fingerprint (including with a `LeftOutFields` suffix);
 * - `behind` (`LAGGING`) when a state gained a field without raising `stateRevision`;
 * - hourly re-check picks up newly appearing older shapes;
 * - failed shape checks report `unknown` and retry promptly;
 * - raising `stateRevision` rebuilds the table (`REBUILDING`) and ends `behind` (`CURRENT`) immediately on seal.
 */
class SnapshotShapeFreshnessTest {
    private val itemType = AggregateType(CONTEXT, "item")

    @Test
    fun `unknown until startup shape check answers, then behind on older shape at same revision`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            val checkpoints = InMemoryCheckpointStore()
            val innerSnap = InMemorySnapshotStore()
            val gate = CompletableDeferred<Unit>()
            val outdatedCalls = AtomicInteger(0)
            val gatedSnap = object : SnapshotStore by innerSnap {
                override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by innerSnap.rebuilds {
                    override suspend fun outdated(type: AggregateType, fingerprint: String): Boolean {
                        outdatedCalls.incrementAndGet()
                        gate.await()
                        return innerSnap.rebuilds.outdated(type, fingerprint)
                    }
                }
            }

            val v1Fp = StateJson.fingerprint(ItemV1State::class.java)
            val v2Fp = StateJson.fingerprint(ItemV2State::class.java)
            v1Fp.assert().isNotEqualTo(v2Fp)

            val ref1 = itemType.ref("t1", "i-1")
            val seq1 = appendOpened(log, ref1, "desk")
            innerSnap.save(snapshotOf(ref1, v1Fp, """{"title":"desk"}"""))

            val node = nodeOf(log, checkpoints, InMemoryFailureLedger(), gatedSnap, stateRevision = 1)
            advanceCheckpoint(checkpoints, node, ref1, log.partitions, seq1)
            val sampler = ReadFreshnessSampler(
                node = node,
                interval = 50.milliseconds,
                lagWindow = 5.seconds,
                shapeCheckInterval = 1.hours,
            )
            try {
                node.start()
                awaitCondition { !node.snapshotStatus.rebuilding(itemType) }
                sampler.start()
                awaitCondition { outdatedCalls.get() >= 1 }
                sampler.snapshots(itemType).assert().isEqualTo(FreshnessSignal.UNKNOWN)

                gate.complete(Unit)
                awaitCondition { sampler.snapshots(itemType) == FreshnessSignal.LAGGING }
                sampler.snapshots(itemType).freshness.assert().isEqualTo(ReadFreshness.BEHIND)
            } finally {
                sampler.close()
                node.stop()
            }
        }

    @Test
    fun `LeftOutFields suffix stays current, hourly re-check catches older shape, and failure reports unknown`(): Unit =
        runBlocking {
            val v1Fp = StateJson.fingerprint(ItemV1State::class.java)
            val v2Fp = StateJson.fingerprint(ItemV2State::class.java)
            val cleanSnap = InMemorySnapshotStore()
            val failClean = AtomicBoolean(false)
            val wrappedClean = object : SnapshotStore by cleanSnap {
                override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by cleanSnap.rebuilds {
                    override suspend fun outdated(type: AggregateType, fingerprint: String): Boolean {
                        if (failClean.get()) throw StorageUnavailableException("shape probe down")
                        return cleanSnap.rebuilds.outdated(type, fingerprint)
                    }
                }
            }
            val log2 = InMemoryEventLog(partitions = 1)
            val checkpoints2 = InMemoryCheckpointStore()
            val ref2a = itemType.ref("t1", "i-1")
            val seq2a = appendOpened(log2, ref2a, "desk")
            cleanSnap.save(
                snapshotOf(
                    ref2a,
                    "$v2Fp without ItemOpened:x.ItemOpened.extra",
                    """{"title":"desk","category":"office"}""",
                ),
            )
            val node2 = nodeOf(log2, checkpoints2, InMemoryFailureLedger(), wrappedClean, stateRevision = 1)
            advanceCheckpoint(checkpoints2, node2, ref2a, log2.partitions, seq2a)
            val clock2 = AtomicLong(0L)
            val sampler2 = ReadFreshnessSampler(node2, shapeCheckInterval = 1.hours, nanos = clock2::get)
            try {
                node2.start()
                awaitCondition { !node2.snapshotStatus.rebuilding(itemType) }
                sampler2.sample()
                sampler2.snapshots(itemType).assert().isEqualTo(FreshnessSignal.CURRENT)

                // Save an older-shape snapshot; before 1 hour elapses, cached shape check still holds CURRENT.
                cleanSnap.save(snapshotOf(itemType.ref("t1", "i-2"), v1Fp, """{"title":"chair"}"""))
                clock2.addAndGet(30.seconds.inWholeNanoseconds)
                sampler2.sample()
                sampler2.snapshots(itemType).assert().isEqualTo(FreshnessSignal.CURRENT)

                // Advance past the 1-hour shape check interval: re-probe fails -> UNKNOWN, then succeeds -> BEHIND.
                clock2.addAndGet(1.hours.inWholeNanoseconds)
                failClean.set(true)
                sampler2.sample()
                sampler2.snapshots(itemType).assert().isEqualTo(FreshnessSignal.UNKNOWN)

                failClean.set(false)
                sampler2.sample()
                sampler2.snapshots(itemType).assert().isEqualTo(FreshnessSignal.LAGGING)
            } finally {
                node2.stop()
            }
        }

    @Test
    fun `raising stateRevision rebuilds older-shape snapshots and ends behind immediately on seal`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            val checkpoints = InMemoryCheckpointStore()
            val ledger = InMemoryFailureLedger()
            val snapshots = InMemorySnapshotStore()
            val ref = itemType.ref("t1", "i-1")
            val seq = appendOpened(log, ref, "desk")
            val v1Fp = StateJson.fingerprint(ItemV1State::class.java)
            val v2Fp = StateJson.fingerprint(ItemV2State::class.java)

            snapshots.save(snapshotOf(ref, v1Fp, """{"title":"desk"}"""))
            val tableV1 = SnapshotTable.of(
                revision = 1,
                accessSchema = "",
                epoch = 1,
                rebuilding = false,
                backfilled = true,
                fill = me.ahoo.wow.spi.snapshot.SnapshotFill.SUBSCRIPTION,
            )
            snapshots.rebuilds.replace(itemType, null, tableV1).assert().isTrue()

            // Node 1 at stateRevision = 1 with ItemV2State (added field without bumping revision): BEHIND.
            val node1 = nodeOf(log, checkpoints, ledger, snapshots, stateRevision = 1)
            advanceCheckpoint(checkpoints, node1, ref, log.partitions, seq)
            val sampler1 = ReadFreshnessSampler(node1, shapeCheckInterval = 1.hours)
            try {
                node1.start()
                awaitCondition { !node1.snapshotStatus.rebuilding(itemType) }
                sampler1.sample()
                sampler1.snapshots(itemType).assert().isEqualTo(FreshnessSignal.LAGGING)
                sampler1.snapshots(itemType).freshness.assert().isEqualTo(ReadFreshness.BEHIND)
            } finally {
                node1.stop()
            }

            // Node 2 raises stateRevision to 2: rebuilds the table and ends BEHIND immediately after seal.
            val node2 = nodeOf(log, checkpoints, ledger, snapshots, stateRevision = 2)
            val sampler2 = ReadFreshnessSampler(node2, interval = 50.milliseconds, shapeCheckInterval = 1.hours)
            try {
                node2.start()
                sampler2.start()
                awaitCondition { !node2.snapshotStatus.rebuilding(itemType) }
                checkNotNull(snapshots.load(ref)).schemaFingerprint.assert().isEqualTo(v2Fp)
                awaitCondition { sampler2.snapshots(itemType) == FreshnessSignal.CURRENT }
                sampler2.snapshots(itemType).freshness.assert().isEqualTo(ReadFreshness.CURRENT)
            } finally {
                sampler2.close()
                node2.stop()
            }
        }

    @Test
    fun `shape signal merges with rebuilding, held, and removed table precedence`(): Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        val checkpoints = InMemoryCheckpointStore()
        val ledger = InMemoryFailureLedger()
        val snapshots = InMemorySnapshotStore()
        val ref = itemType.ref("t1", "i-1")
        val seq = appendOpened(log, ref, "desk")
        val v1Fp = StateJson.fingerprint(ItemV1State::class.java)
        snapshots.save(snapshotOf(ref, v1Fp, """{"title":"desk"}"""))
        val node = nodeOf(log, checkpoints, ledger, snapshots, stateRevision = 1)
        advanceCheckpoint(checkpoints, node, ref, log.partitions, seq)
        val sampler = ReadFreshnessSampler(node, shapeCheckInterval = 1.hours)
        try {
            node.start()
            awaitCondition { !node.snapshotStatus.rebuilding(itemType) }
            sampler.sample()
            sampler.snapshots(itemType).assert().isEqualTo(FreshnessSignal.LAGGING)

            // Parked entry (HELD) outranks shape LAGGING.
            val parked = me.ahoo.wow.spi.ledger.ParkedAggregate.of(
                subscription = me.ahoo.wow.spi.subscription.SubscriptionId(CONTEXT, SystemSubscriptions.SNAPSHOT),
                ref = ref,
                partition = 0,
                fromVersion = 1,
                reason = "boom",
                failedAt = 1_000L,
                recoverable = me.ahoo.wow.api.ledger.Recoverable.RECOVERABLE,
            )
            ledger.replace(null, parked).assert().isTrue()
            sampler.sample()
            sampler.snapshots(itemType).assert().isEqualTo(FreshnessSignal.HELD)

            // Unparking falls back to shape LAGGING.
            ledger.replace(parked, null).assert().isTrue()
            sampler.sample()
            sampler.snapshots(itemType).assert().isEqualTo(FreshnessSignal.LAGGING)

            // Removing the table causes InMemorySnapshotStore.outdated to answer false.
            val currentTable = checkNotNull(snapshots.rebuilds.table(itemType))
            snapshots.rebuilds.replace(itemType, currentTable, currentTable.copyWith(removed = true)).assert().isTrue()
            snapshots.rebuilds.outdated(itemType, StateJson.fingerprint(ItemV2State::class.java)).assert().isFalse()
        } finally {
            node.stop()
        }
    }

    @Test
    fun `background loop retries on failure, expires stale samples, and wakes on table removal`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            val checkpoints = InMemoryCheckpointStore()
            val snapshots = InMemorySnapshotStore()
            val ref = itemType.ref("t1", "i-1")
            val seq = appendOpened(log, ref, "desk")
            val v1Fp = StateJson.fingerprint(ItemV1State::class.java)
            snapshots.save(snapshotOf(ref, v1Fp, """{"title":"desk"}"""))

            val fail = AtomicBoolean(true)
            val calls = AtomicInteger(0)
            val flaky = object : SnapshotStore by snapshots {
                override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by snapshots.rebuilds {
                    override suspend fun outdated(type: AggregateType, fingerprint: String): Boolean {
                        calls.incrementAndGet()
                        if (fail.get()) throw StorageUnavailableException("shape probe down")
                        return snapshots.rebuilds.outdated(type, fingerprint)
                    }
                }
            }
            val clock = AtomicLong(0L)
            val node = nodeOf(log, checkpoints, InMemoryFailureLedger(), flaky, stateRevision = 1)
            advanceCheckpoint(checkpoints, node, ref, log.partitions, seq)
            val sampler = ReadFreshnessSampler(
                node = node,
                interval = 25.milliseconds,
                shapeCheckInterval = 60.milliseconds,
                shapeReadTimeout = 500.milliseconds,
                nanos = clock::get,
            )
            sampler.snapshots(itemType).assert().isEqualTo(FreshnessSignal.REBUILDING)

            try {
                node.start()
                awaitCondition { !node.snapshotStatus.rebuilding(itemType) }
                sampler.start()
                awaitCondition { calls.get() >= 2 }
                sampler.snapshots(itemType).assert().isEqualTo(FreshnessSignal.UNKNOWN)
                fail.set(false)
                awaitCondition { sampler.snapshots(itemType) == FreshnessSignal.LAGGING }

                // Advance past sampleTtl: expired shape sample degrades to UNKNOWN until refreshed.
                clock.addAndGet(5.seconds.inWholeNanoseconds)
                sampler.snapshots(itemType).assert().isEqualTo(FreshnessSignal.UNKNOWN)

                // Marking table removed ends outdated via signal() / notifyIfEnded() -> CURRENT.
                val maintenance = checkNotNull(node.contexts.getValue(CONTEXT).snapshotMaintenance)
                val before = checkNotNull(snapshots.rebuilds.table(itemType))
                snapshots.rebuilds.replace(itemType, before, before.copyWith(removed = true)).assert().isTrue()
                maintenance.refreshTables(ContextBackends.DEFAULT_STORE)
                awaitCondition { sampler.snapshots(itemType) == FreshnessSignal.CURRENT }
            } finally {
                sampler.close()
                node.stop()
            }
        }

    @Test
    fun `shape sampler options and router delegation hold`(): Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        val checkpoints = InMemoryCheckpointStore()
        val snapshots = InMemorySnapshotStore()
        val ref = itemType.ref("t1", "i-1")
        val v1Fp = StateJson.fingerprint(ItemV1State::class.java)
        val v2Fp = StateJson.fingerprint(ItemV2State::class.java)
        snapshots.save(snapshotOf(ref, v1Fp, """{"title":"desk"}"""))
        val node = nodeOf(log, checkpoints, InMemoryFailureLedger(), snapshots, stateRevision = 1)

        me.ahoo.test.asserts.assertThrownBy<IllegalArgumentException> {
            ReadFreshnessSampler(node, shapeCheckInterval = 0.seconds)
        }
        me.ahoo.test.asserts.assertThrownBy<IllegalArgumentException> {
            ReadFreshnessSampler(node, shapeReadTimeout = 0.seconds)
        }
        val router = me.ahoo.wow.runtime.snapshot.SnapshotStoreRouter(
            default = InMemorySnapshotStore(),
            stores = mapOf(itemType to snapshots),
        )
        router.rebuilds.outdated(itemType, v2Fp).assert().isTrue()
        router.rebuilds.outdated(itemType, v1Fp).assert().isFalse()
    }

    @Test
    fun `shape tracker table transition and stopped guards hold`(): Unit = runBlocking {
        val snapshots = InMemorySnapshotStore()
        val node = nodeOf(
            InMemoryEventLog(partitions = 1),
            InMemoryCheckpointStore(),
            InMemoryFailureLedger(),
            snapshots,
            stateRevision = 1,
        )
        val clock = AtomicLong(0L)
        val stopped = AtomicBoolean(false)
        val probe = AtomicBoolean(true)
        val tracker = SnapshotShapeFreshness(
            checkInterval = 1.hours,
            retryInterval = 10.seconds,
            readTimeout = 30.seconds,
            nanos = clock::get,
            isStopped = stopped::get,
            read = { _, _, _ -> probe.get() },
        )
        val maintenance = checkNotNull(node.contexts.getValue(CONTEXT).snapshotMaintenance)
        tracker.sampleDue(maintenance, ContextBackends.DEFAULT_STORE)
        tracker.signal(CONTEXT, itemType, ContextBackends.DEFAULT_STORE, null).assert()
            .isEqualTo(FreshnessSignal.LAGGING)
        val catchingUp = SnapshotTable.of(
            revision = 1,
            epoch = 1,
            rebuilding = true,
            backfilled = false,
            fill = me.ahoo.wow.spi.snapshot.SnapshotFill.SUBSCRIPTION,
        )
        tracker.signal(CONTEXT, itemType, ContextBackends.DEFAULT_STORE, catchingUp).assert()
            .isEqualTo(FreshnessSignal.LAGGING)
        val settledV1 = SnapshotTable.of(
            revision = 1,
            epoch = 1,
            rebuilding = false,
            backfilled = true,
            fill = me.ahoo.wow.spi.snapshot.SnapshotFill.SUBSCRIPTION,
        )
        tracker.signal(CONTEXT, itemType, ContextBackends.DEFAULT_STORE, settledV1).assert()
            .isEqualTo(FreshnessSignal.UNKNOWN)

        snapshots.rebuilds.replace(itemType, null, settledV1).assert().isTrue()
        maintenance.refreshTables(ContextBackends.DEFAULT_STORE)
        tracker.sampleDue(maintenance, ContextBackends.DEFAULT_STORE)
        tracker.signal(CONTEXT, itemType, ContextBackends.DEFAULT_STORE, settledV1).assert()
            .isEqualTo(FreshnessSignal.LAGGING)
        tracker.signal(CONTEXT, itemType, ContextBackends.DEFAULT_STORE, settledV1.copyWith(epoch = 2)).assert()
            .isEqualTo(FreshnessSignal.UNKNOWN)

        stopped.set(true)
        probe.set(false)
        tracker.sampleDue(maintenance, ContextBackends.DEFAULT_STORE)
        tracker.signal(CONTEXT, itemType, ContextBackends.DEFAULT_STORE, settledV1).assert()
            .isEqualTo(FreshnessSignal.LAGGING)
    }

    private fun snapshotOf(
        ref: me.ahoo.wow.api.aggregate.AggregateRef,
        schemaFingerprint: String,
        state: String,
    ): SnapshotRecord = SnapshotRecord.of(
        ref = ref,
        version = 1,
        schemaFingerprint = schemaFingerprint,
        state = state,
        firstEventTime = 1_000L,
        lastEventTime = 1_000L,
        stateRevision = 1,
        epoch = 1,
    )

    private suspend fun advanceCheckpoint(
        checkpoints: InMemoryCheckpointStore,
        node: ServiceNode,
        ref: me.ahoo.wow.api.aggregate.AggregateRef,
        partitions: Int,
        sequence: Long,
    ) {
        val group = CheckpointGroup.of(node.contexts.getValue(CONTEXT).group)
        val partition = Partitioner.partitionOf(ref, partitions)
        checkpoints.saveAll(group, listOf(Checkpoint.of(SystemSubscriptions.SNAPSHOT, partition, sequence)))
    }

    private suspend fun appendOpened(
        log: InMemoryEventLog,
        ref: me.ahoo.wow.api.aggregate.AggregateRef,
        title: String,
    ): Long {
        val outcome = log.append(
            EventStreamRecord(
                ref = ref,
                version = 1,
                commandId = "cmd-${ref.id}",
                requestId = "req-${ref.id}",
                commandType = "$CONTEXT.item.OpenItem",
                commitTime = 1_000L,
                scope = Scope.NONE,
                events = listOf(
                    EventRecord(
                        name = "$CONTEXT.item.ItemOpened",
                        revision = 1,
                        body = """{"title":"$title"}""",
                    ),
                ),
            ),
        )
        check(outcome is me.ahoo.wow.spi.log.AppendOutcome.Committed)
        return outcome.position.sequence
    }

    private suspend fun awaitCondition(predicate: suspend () -> Boolean) {
        val deadline = System.nanoTime() + 10.seconds.inWholeNanoseconds
        while (System.nanoTime() < deadline) {
            if (predicate()) return
            delay(20.milliseconds)
        }
        predicate().assert().isTrue()
    }

    private fun nodeOf(
        log: EventLog,
        checkpoints: CheckpointStore,
        ledger: InMemoryFailureLedger,
        snapshots: SnapshotStore,
        stateRevision: Int,
        leases: InMemoryLeaseStore = InMemoryLeaseStore(),
    ): ServiceNode {
        val model = aggregate<ItemV2State>(CONTEXT, "item") {
            stateRevision(stateRevision)
            initial { ItemV2State() }
            decide<OpenItem>(Creation.REQUIRED) { _, cmd -> Decision.events(ItemOpened(cmd.title)) }
            evolve<ItemOpened> { event ->
                title = event.title
                category = "default"
            }
        }
        return ServiceNode(
            service = "shop-service",
            node = "n-$stateRevision",
            address = "127.0.0.1:909$stateRevision",
            models = listOf(model),
            manifest = itemManifest(),
            backends = {
                ContextBackends(
                    log = log,
                    checkpoints = checkpoints,
                    leases = leases,
                    ledger = ledger,
                    snapshots = SnapshotTargets.single(snapshots, ContextBackends.DEFAULT_STORE),
                )
            },
            channel = LoopbackClusterChannel(),
            options = ServiceNodeOptions(snapshots = SnapshotOptions(maintenanceInterval = 100.milliseconds)),
        )
    }

    private fun itemManifest(): Manifest = Manifest(
        service = ServiceInfo("shop-service"),
        contexts = listOf(
            ContextManifest(
                CONTEXT,
                aggregates = listOf(
                    AggregateManifest(
                        name = "item",
                        state = StateManifest(Manifest.schemaRef("ItemV2State")),
                        commands = listOf(
                            CommandManifest(
                                name = "OpenItem",
                                schema = Manifest.schemaRef("OpenItem"),
                                creation = Creation.REQUIRED,
                            ),
                        ) + Lifecycle.COMMANDS.keys.map { SystemCommands.lifecycle(CONTEXT, "item", it) },
                        events = listOf(EventManifest("ItemOpened", schema = Manifest.schemaRef("ItemOpened"))),
                    ),
                ),
            ),
        ),
        defs = listOf("ItemV2State", "OpenItem", "ItemOpened").associateWith { mapOf("type" to "object") } +
            LIFECYCLE_BODIES,
    )

    class ItemV1State {
        var title: String = ""
    }

    class ItemV2State {
        var title: String = ""
        var category: String = "default"
    }

    data class OpenItem(val title: String)
    data class ItemOpened(val title: String)

    private companion object {
        const val CONTEXT = "shop"
    }
}
