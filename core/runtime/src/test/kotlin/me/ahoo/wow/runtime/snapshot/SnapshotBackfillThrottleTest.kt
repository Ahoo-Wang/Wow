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

package me.ahoo.wow.runtime.snapshot

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.access.ModelMembership
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.state.SharedStates
import me.ahoo.wow.runtime.subscription.RetryPolicy
import me.ahoo.wow.runtime.subscription.SubscriptionOptions
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.observation.ObservedEvent.MaintenanceSkipped.Work
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTag
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * End-to-end verification of snapshot backfill throttling across:
 * - dedicated backfill subscriptions (`SnapshotFill.BACKFILL`)
 * - initial brand-new store / query copy backfills (`SnapshotFill.SUBSCRIPTION`)
 * - pre-attempt admission outside handler timeouts and immediate partition stop wakeup (`SubscriptionRuntime`)
 * - mismatch rewrites (`rebuilds.rewrite`).
 */
class SnapshotBackfillThrottleTest {
    data class Add(val amount: Int)
    data class Added(val amount: Int)

    class Counter {
        var total = 0
    }

    private val alphaModel: AggregateModel<Counter> = aggregate<Counter>(CONTEXT, "alpha") {
        initial { Counter() }
        decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(Added(body.amount)) }
        evolve<Added> { total += it.amount }
    }

    private val betaModel: AggregateModel<Counter> = aggregate<Counter>(CONTEXT, "beta") {
        initial { Counter() }
        decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(Added(body.amount)) }
        evolve<Added> { total += it.amount }
    }

    private val log = InMemoryEventLog(PARTITIONS)
    private val codec = EventCodec()
    private val kernel = Kernel(log, codec)
    private val leases = InMemoryLeaseStore()
    private val checkpoints = InMemoryCheckpointStore()
    private val ledger = InMemoryFailureLedger()
    private val alphaType = AggregateType(CONTEXT, "alpha")

    private suspend fun commit(model: AggregateModel<Counter>, id: String): AggregateRef {
        val ref = model.type.ref("tenant", id)
        kernel.execute(model, Command("c-${model.type.name}-$id", "r-${model.type.name}-$id", ref, Add(1)))
        return ref
    }

    private suspend fun checkpointPrimary(targets: SnapshotTargets) {
        val primary = targets.subscriptionOf(SnapshotTargets.DEFAULT_STORE)
        (0 until PARTITIONS).forEach { partition ->
            checkpoints.saveAll(CheckpointGroup.of(GROUP), listOf(Checkpoint.of(primary, partition, 0L)))
        }
    }

    private suspend fun handleEntry(sub: SnapshotSubscription, ref: AggregateRef, retried: Boolean = false) {
        val entry = log.readEntries(ref, 1, 1).toList().single()
        val decoded = sub.subscription.decoder.decode(entry.stream, entry.position, entry.decodedTransport)
        sub.subscription.handle(if (retried) decoded.copy(retried = true) else decoded)
    }

    @Test
    fun `backfillMaxConcurrentWrites should bound concurrent writes across multiple backfilling aggregate types`(): Unit =
        runBlocking {
            val backing = InMemorySnapshotStore()
            val inFlight = AtomicInteger()
            val peak = AtomicInteger()
            val firstEntered = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val calls = AtomicInteger()

            val trackedStore = object : SnapshotStore by backing {
                override val writesInFlight: Int = 4
                override val catchUpWritesInFlight: Int = 16

                override suspend fun saveAll(snapshots: List<SnapshotRecord>): List<SnapshotSaveOutcome> {
                    val current = inFlight.incrementAndGet()
                    peak.accumulateAndGet(current, ::maxOf)
                    try {
                        if (calls.incrementAndGet() == 1) {
                            firstEntered.complete(Unit)
                            releaseFirst.await()
                        }
                        return backing.saveAll(snapshots)
                    } finally {
                        inFlight.decrementAndGet()
                    }
                }
            }

            val alphaRef = commit(alphaModel, "a1")
            val betaRef = commit(betaModel, "b1")
            val targets = SnapshotTargets.single(trackedStore)
            checkpointPrimary(targets)

            val maintenance = snapshotMaintenanceWithMembership(
                CONTEXT,
                GROUP,
                "node-1",
                listOf(alphaModel, betaModel),
                targets,
                kernel,
                codec,
                log,
                leases,
                listOf(LogProgress(GROUP, log, checkpoints, ledger)),
                SnapshotOptions(
                    maintenanceInterval = 1.hours,
                    leaseTtl = 2.hours,
                    memberTtl = 2.hours,
                    writesInFlight = 4,
                    backfillMaxConcurrentWrites = 1,
                ),
            )
            val backfills = maintenance.prepareWithMembership()
            backfills.assert().hasSize(2)
            val alphaSub = backfills.single { it.name.contains("#alpha") }
            val betaSub = backfills.single { it.name.contains("#beta") }

            coroutineScope {
                val alphaJob = async { handleEntry(alphaSub, alphaRef) }
                firstEntered.await()
                val betaJob = async { handleEntry(betaSub, betaRef) }
                yield()
                inFlight.get().assert().isEqualTo(1)
                releaseFirst.complete(Unit)
                listOf(alphaJob, betaJob).awaitAll()
            }

            peak.get().assert().isEqualTo(1)
            backing.load(alphaRef).assert().isNotNull()
            backing.load(betaRef).assert().isNotNull()
        }

    @Test
    fun `throttled backfill through SubscriptionRuntime should never time out or park even with short handler timeout`(): Unit =
        runBlocking {
            val backing = InMemorySnapshotStore()
            val refs = (1..8).map { commit(alphaModel, "rt-$it") }
            val targets = SnapshotTargets.single(backing)
            checkpointPrimary(targets)

            // 10 snapshots/s with writeBatch=1 -> 8 entries take ~700ms, exceeding the 200ms handler timeout by 3.5x.
            // Because admission waits outside AttemptWatch, zero entries time out or park.
            val maintenance = snapshotMaintenanceWithMembership(
                CONTEXT,
                GROUP,
                "node-1",
                listOf(alphaModel),
                targets,
                kernel,
                codec,
                log,
                leases,
                listOf(LogProgress(GROUP, log, checkpoints, ledger)),
                SnapshotOptions(
                    maintenanceInterval = 1.hours,
                    leaseTtl = 2.hours,
                    memberTtl = 2.hours,
                    writeBatch = 1,
                    backfillMaxConcurrentWrites = 1,
                    backfillWriteRate = 10,
                ),
            )
            val backfill = maintenance.prepareWithMembership().single()
            val runtime = SubscriptionRuntime(
                CheckpointGroup.of(GROUP),
                log,
                checkpoints,
                ledger,
                listOf(backfill.subscription),
                options = SubscriptionOptions(
                    retry = RetryPolicy(maxAttempts = 1, timeout = 200.milliseconds, maxInPlace = 200.milliseconds),
                    checkpointInterval = 50.milliseconds,
                    stopTimeout = 1.seconds,
                ),
            )
            runtime.start((0 until PARTITIONS).toSet())
            try {
                withTimeout(5.seconds) {
                    while (refs.any { backing.load(it) == null }) {
                        kotlinx.coroutines.delay(25.milliseconds)
                    }
                }
                // Zero parked aggregates despite total pacing time exceeding handler timeout.
                ledger.count(SubscriptionId(CONTEXT, backfill.name), 10).assert().isEqualTo(0)
            } finally {
                runtime.stop()
            }
        }

    @Test
    fun `partition stop while waiting on backfill throttle should return promptly without waiting for pacing sleep`(): Unit =
        runBlocking {
            val backing = InMemorySnapshotStore()
            val refs = (1..6).map { commit(alphaModel, "stop-$it") }
            val targets = SnapshotTargets.single(backing)
            checkpointPrimary(targets)

            // Very slow rate (1 snapshot/s, writeBatch=1) so queued entries would sleep for seconds if not stop-aware.
            val maintenance = snapshotMaintenanceWithMembership(
                CONTEXT,
                GROUP,
                "node-1",
                listOf(alphaModel),
                targets,
                kernel,
                codec,
                log,
                leases,
                listOf(LogProgress(GROUP, log, checkpoints, ledger)),
                SnapshotOptions(
                    maintenanceInterval = 1.hours,
                    leaseTtl = 2.hours,
                    memberTtl = 2.hours,
                    writeBatch = 1,
                    backfillWriteRate = 1,
                ),
            )
            val backfill = maintenance.prepareWithMembership().single()
            val runtime = SubscriptionRuntime(
                CheckpointGroup.of(GROUP),
                log,
                checkpoints,
                ledger,
                listOf(backfill.subscription),
                options = SubscriptionOptions(stopTimeout = 10.seconds),
            )
            runtime.start((0 until PARTITIONS).toSet())
            // Let the first entry finish (consuming the single burst token) and remaining entries block in admission.
            withTimeout(5.seconds) {
                while (refs.none { backing.load(it) != null }) {
                    kotlinx.coroutines.delay(10.milliseconds)
                }
            }
            val startedStop = TimeSource.Monotonic.markNow()
            (0 until PARTITIONS).forEach { runtime.stopPartition(it) }
            // Must finish far below both the 1s rate interval per queued entry and the 10s stopTimeout.
            startedStop.elapsedNow().assert().isLessThan(1.seconds)
            runtime.stop()
        }

    @Test
    fun `brand-new store initial backfill via store subscription should be throttled until caught up then unthrottled`(): Unit =
        runBlocking {
            val backing = InMemorySnapshotStore()
            val ref1 = commit(alphaModel, "new-1")
            val ref2 = commit(alphaModel, "new-2")
            val targets = SnapshotTargets.single(backing)
            val progress = listOf(LogProgress(GROUP, log, checkpoints, ledger))
            val assembly = SnapshotAssembly(CONTEXT, targets, listOf(alphaModel), kernel, log, codec)
            val options = SnapshotOptions(
                maintenanceInterval = 1.hours,
                leaseTtl = 2.hours,
                memberTtl = 2.hours,
                writeBatch = 1,
                backfillMaxConcurrentWrites = 1,
                backfillWriteRate = 10,
            )
            val views = SharedStates(codec, assembly.readers)
            val ownSub = assembly.subscriptions(views, options, 100).single()
            val membership = ModelMembership(GROUP, "node-1", listOf(alphaModel), leases, options.memberTtl)
            val maintenance = checkNotNull(
                assembly.maintenance(
                    GROUP,
                    "node-1",
                    leases,
                    progress,
                    options,
                    { MaintenanceSkips(CONTEXT, Work.SNAPSHOT_REWRITE, { null }, subscriptionName = it) },
                    membership,
                ),
            )

            // Fresh store with existing log entries: firstFill is SUBSCRIPTION (prepare returns no dedicated backfill).
            maintenance.prepareWithMembership().assert().isEmpty()
            val admission = checkNotNull(ownSub.subscription.admission)
            // After a backfill write incurs rate debt, admission waits while backfilling.
            handleEntry(ownSub, ref1)
            admission.tryEnter(alphaType).assert().isNull()

            // Mark the table caught up via maintenance: live traffic is no longer throttled.
            val table = checkNotNull(backing.table(alphaType))
            backing.replace(alphaType, table, table.filled()).assert().isTrue()
            maintenance.maintain()
            // Live steady-state entries bypass throttle immediately even while prior backfill debt has not elapsed.
            checkNotNull(admission.tryEnter(alphaType)).close()
            checkNotNull(admission.tryEnter(alphaType)).close()
            handleEntry(ownSub, ref2)
            backing.load(ref1).assert().isNotNull()
            backing.load(ref2).assert().isNotNull()
        }

    @Test
    fun `writeRate with large writeBatch should preserve SnapshotWrites batching instead of collapsing to single writes`(): Unit =
        runBlocking {
            val backing = InMemorySnapshotStore()
            val batchSizes = CopyOnWriteArrayList<Int>()
            val batchTrackingStore = object : SnapshotStore by backing {
                override suspend fun saveAll(snapshots: List<SnapshotRecord>): List<SnapshotSaveOutcome> {
                    batchSizes += snapshots.size
                    kotlinx.coroutines.delay(20.milliseconds)
                    return backing.saveAll(snapshots)
                }
            }
            val refs = (1..64).map { commit(alphaModel, "batch-$it") }
            val targets = SnapshotTargets.single(batchTrackingStore)
            checkpointPrimary(targets)

            val maintenance = snapshotMaintenanceWithMembership(
                CONTEXT,
                GROUP,
                "node-1",
                listOf(alphaModel),
                targets,
                kernel,
                codec,
                log,
                leases,
                listOf(LogProgress(GROUP, log, checkpoints, ledger)),
                SnapshotOptions(
                    maintenanceInterval = 1.hours,
                    leaseTtl = 2.hours,
                    memberTtl = 2.hours,
                    writeBatch = 256,
                    backfillMaxConcurrentWrites = 1,
                    backfillWriteRate = 500,
                ),
            )
            val backfill = maintenance.prepareWithMembership().single()
            val runtime = SubscriptionRuntime(
                CheckpointGroup.of(GROUP),
                log,
                checkpoints,
                ledger,
                listOf(backfill.subscription),
                options = SubscriptionOptions(checkpointInterval = 50.milliseconds, stopTimeout = 1.seconds),
            )
            runtime.start((0 until PARTITIONS).toSet())
            try {
                withTimeout(5.seconds) {
                    while (refs.any { backing.load(it) == null }) {
                        kotlinx.coroutines.delay(25.milliseconds)
                    }
                }
            } finally {
                runtime.stop()
            }
            // Must coalesce into batched saveAll calls rather than 64 single-row writes.
            (batchSizes.maxOrNull() ?: 0).assert().isGreaterThan(1)
            batchSizes.size.assert().isLessThan(refs.size)
            batchSizes.sum().assert().isEqualTo(refs.size)
        }

    @Test
    fun `ThrottledBackfillStore should recheck membership after acquiring permit and refuse writes when lapsed`(): Unit =
        runBlocking {
            val backing = InMemorySnapshotStore()
            val held = AtomicBoolean(true)
            val saveCalls = AtomicInteger()
            val store = object : SnapshotStore by backing {
                override suspend fun save(snapshot: SnapshotRecord): SnapshotSaveOutcome {
                    saveCalls.incrementAndGet()
                    return backing.save(snapshot)
                }

                override suspend fun saveAll(snapshots: List<SnapshotRecord>): List<SnapshotSaveOutcome> {
                    saveCalls.incrementAndGet()
                    return backing.saveAll(snapshots)
                }
            }
            val throttle = BackfillThrottle(maxConcurrentWrites = 1, writeRate = 10, writeShare = 0.5)
            val wrapped = ThrottledBackfillStore(store, throttle, membershipHeld = held::get)
            val ref = alphaType.ref("tenant", "m1")
            val record = codec.snapshotOf(
                alphaModel,
                ref,
                Counter(),
                1,
                Scope.NONE,
                1L,
                1L,
                appendId = "append-1",
                epoch = 1,
            )

            held.set(false)
            assertThrows<StorageUnavailableException> { wrapped.save(record) }
            assertThrows<StorageUnavailableException> { wrapped.saveAll(listOf(record)) }
            saveCalls.get().assert().isEqualTo(0)
            // Refused before writing: zero rate/share debt incurred, so admission remains open.
            checkNotNull(throttle.admission { true }.tryEnter(alphaType)).close()
        }

    @Test
    fun `ThrottledBackfillStore should throttle mismatch rebuilds rewrite and bypass empty batches`(): Unit =
        runBlocking {
            val backing = InMemorySnapshotStore()
            val inFlight = AtomicInteger()
            val peak = AtomicInteger()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val trackedRebuilds = object : SnapshotRebuildStore by backing.rebuilds {
                override suspend fun rewrite(snapshot: SnapshotRecord, before: SnapshotTag): Boolean {
                    val current = inFlight.incrementAndGet()
                    peak.accumulateAndGet(current, ::maxOf)
                    try {
                        if (current == 1 && !entered.isCompleted) {
                            entered.complete(Unit)
                            release.await()
                        }
                        return backing.rebuilds.rewrite(snapshot, before)
                    } finally {
                        inFlight.decrementAndGet()
                    }
                }
            }
            val store = object : SnapshotStore by backing {
                override val rebuilds: SnapshotRebuildStore = trackedRebuilds
            }
            val throttle = BackfillThrottle(maxConcurrentWrites = 1, writeRate = 0, writeShare = 1.0)
            val wrapped = ThrottledBackfillStore(store, throttle)

            wrapped.saveAll(emptyList()).assert().isEmpty()
            val ref = alphaType.ref("tenant", "rw-1")
            val record = codec.snapshotOf(
                alphaModel,
                ref,
                Counter(),
                1,
                Scope.NONE,
                1L,
                1L,
                appendId = "append-1",
                epoch = 1,
            )
            wrapped.save(record)
            val tag = checkNotNull(backing.load(ref)).tag

            coroutineScope {
                val first = async { wrapped.rebuilds.rewrite(record, tag) }
                entered.await()
                val second = async { wrapped.rebuilds.rewrite(record, tag) }
                yield()
                inFlight.get().assert().isEqualTo(1)
                release.complete(Unit)
                listOf(first, second).awaitAll()
            }
            peak.get().assert().isEqualTo(1)
        }

    private companion object {
        const val CONTEXT = "shop"
        val GROUP = LeaseGroup.of("service", "shop")
        const val PARTITIONS = 2
    }
}
