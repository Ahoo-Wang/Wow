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

package me.ahoo.wow.runtime.binding

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.runtime.state.KernelStateReads
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.store.CoveringCheckpoints
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds

/**
 * #10968: a covered snapshot written without waiting for its WAL flush and lost in a server crash is written again
 * while the node keeps running — both when the checkpoint flush notices the ended crash-life and restarts partitions,
 * and when an outage stops and restarts a partition on the same node (emptying `SnapshotSubscription.written`).
 */
class LostSnapshotTest {
    /**
     * Stand-in database modeling PostgreSQL's WAL ordering and `UNLOGGED` crash-life table:
     * - [snapshots] commits `saveAll` asynchronously (unflushed until a durable commit flushes it) and `save` durably.
     * - Any durable commit ([log] append, [checkpoints] save) flushes earlier unflushed snapshots.
     * - [crash] drops unflushed snapshots and empties the crash-life row.
     * - [cleanRestart] flushes unflushed snapshots and keeps the crash-life row unchanged.
     */
    private class CoveredDatabase {
        private val durableSnapshots = ConcurrentHashMap<AggregateRef, SnapshotRecord>()
        private val unflushedSnapshots = ConcurrentHashMap<AggregateRef, SnapshotRecord>()
        private val currentLife = AtomicReference<String?>(null)
        private val backingLog = InMemoryEventLog(1)
        private val backingCheckpoints = InMemoryCheckpointStore()

        @Volatile
        var checkpointSaveGate: CompletableDeferred<Unit>? = null

        val checkpointSaveEntered = AtomicReference<CompletableDeferred<Unit>?>(null)

        /** How many times the life was asked for: once for each start of partitions. */
        val livesRead = AtomicInteger()

        private fun flushWal() {
            synchronized(this) {
                unflushedSnapshots.forEach { (ref, record) ->
                    durableSnapshots.merge(ref, record) { existing, incoming ->
                        if (incoming.version > existing.version) incoming else existing
                    }
                }
                unflushedSnapshots.clear()
            }
        }

        fun crash() {
            synchronized(this) {
                unflushedSnapshots.clear()
                currentLife.set(null)
            }
        }

        fun cleanRestart() {
            synchronized(this) {
                flushWal()
            }
        }

        val log: EventLog = object : EventLog by backingLog {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
                backingLog.append(stream, transport).also { flushWal() }

            override suspend fun appendAll(appends: List<Append>): List<AppendOutcome> =
                backingLog.appendAll(appends).also { flushWal() }
        }

        val snapshots: SnapshotStore = object : SnapshotStore by me.ahoo.wow.kernel.memory.InMemorySnapshotStore() {
            override suspend fun save(snapshot: SnapshotRecord): SnapshotSaveOutcome =
                synchronized(this@CoveredDatabase) {
                    val written = writeTo(durableSnapshots, snapshot)
                    flushWal()
                    SnapshotSaveOutcome.of(written)
                }

            override suspend fun saveAll(snapshots: List<SnapshotRecord>): List<SnapshotSaveOutcome> =
                synchronized(this@CoveredDatabase) {
                    snapshots.map { snapshot ->
                        val current = maxOfVersion(durableSnapshots[snapshot.ref], unflushedSnapshots[snapshot.ref])
                        val written = current == null || current.version < snapshot.version
                        if (written) {
                            unflushedSnapshots[snapshot.ref] = snapshot
                        }
                        SnapshotSaveOutcome.of(written)
                    }
                }

            override suspend fun load(ref: AggregateRef): SnapshotRecord? = synchronized(this@CoveredDatabase) {
                maxOfVersion(durableSnapshots[ref], unflushedSnapshots[ref])
            }

            private fun writeTo(target: ConcurrentHashMap<AggregateRef, SnapshotRecord>, snapshot: SnapshotRecord): Boolean {
                var written = false
                target.compute(snapshot.ref) { _, before ->
                    written = before == null || before.version < snapshot.version
                    if (written) snapshot else before
                }
                return written
            }

            private fun maxOfVersion(first: SnapshotRecord?, second: SnapshotRecord?): SnapshotRecord? = when {
                first == null -> second
                second == null -> first
                second.version > first.version -> second
                else -> first
            }
        }

        val checkpoints: CheckpointStore = object : CheckpointStore by backingCheckpoints {
            override suspend fun saveAll(group: CheckpointGroup, checkpoints: List<Checkpoint>) {
                val gate = checkpointSaveGate
                if (gate != null && checkpoints.any { it.position > 0L }) {
                    checkpointSaveEntered.get()?.complete(Unit)
                    gate.await()
                }
                synchronized(this@CoveredDatabase) { flushWal() }
                backingCheckpoints.saveAll(group, checkpoints)
            }
        }

        val covering: CoveringCheckpoints = object : CoveringCheckpoints {
            override suspend fun life(): String = synchronized(this@CoveredDatabase) {
                livesRead.incrementAndGet()
                currentLife.get() ?: UUID.randomUUID().toString().also { currentLife.set(it) }
            }

            override suspend fun saveAll(
                life: String,
                group: CheckpointGroup,
                checkpoints: List<Checkpoint>,
            ): Boolean {
                val gate = checkpointSaveGate
                if (gate != null && checkpoints.any { it.position > 0L }) {
                    checkpointSaveEntered.get()?.complete(Unit)
                    gate.await()
                }
                val ok = synchronized(this@CoveredDatabase) {
                    if (currentLife.get() != life) {
                        false
                    } else {
                        flushWal()
                        true
                    }
                }
                if (!ok) {
                    return false
                }
                backingCheckpoints.saveAll(group, checkpoints)
                return true
            }
        }

        val leases = InMemoryLeaseStore()
    }

    private fun node(db: CoveredDatabase, name: String) = ServiceNode(
        SHOP_SERVICE,
        name,
        "$name.internal:9090",
        listOf(orderModel(), cartModel()),
        shopManifest(),
        BackendFactory {
            ContextBackends(
                log = db.log,
                checkpoints = db.checkpoints,
                leases = db.leases,
                ledger = InMemoryFailureLedger(),
                snapshots = SnapshotTargets.single(db.snapshots),
                reservations = InMemoryReservationStore(),
                covering = db.covering,
            )
        },
        LoopbackClusterChannel(),
        options = fastNodeOptions(),
    )

    private suspend fun ServiceNode.add(item: String) {
        val request = ServerCommandRequest(
            context = SHOP,
            aggregate = "cart",
            command = "AddItems",
            body = CommandBody.of("""{"items":["$item"]}"""),
            caller = Caller(TENANT, Scope.NONE),
            aggregateId = "c-1",
            wait = WaitPlan.SNAPSHOT,
        )
        gateway.execute(request).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    @Test
    fun `a snapshot lost in a crash while the node keeps running is written again without a new command`(): Unit =
        runBlocking {
            val db = CoveredDatabase()
            val cart = CART.ref(TENANT, "c-1")
            val reads = KernelStateReads(
                ModelRegistry(listOf(orderModel(), cartModel())),
                mapOf(SHOP to KernelStateReads.ContextReads(Kernel(db.log), db.snapshots)),
            )
            val node = node(db, "node-1")
            node.start()
            try {
                // Version 1 is committed and its checkpoint saved durably.
                node.add("apple")
                eventually { db.checkpoints.loadCheckpoint(node.context(SHOP).subscriptions.group, "wow.snapshot", 0)?.position == 1L }
                // Hold the next checkpoint save, commit version 2 (its snapshot is unflushed), then crash.
                val gate = CompletableDeferred<Unit>()
                db.checkpointSaveGate = gate
                node.add("pear")
                db.snapshots.load(cart)!!.version.assert().isEqualTo(2)
                db.crash()
                // Prove the crash lost snapshot version 2 (reverted to durable version 1).
                db.snapshots.load(cart)!!.version.assert().isEqualTo(1)
                // Release checkpoint saves: the node must refuse the stale watermark, restart partitions, and rebuild v2.
                db.checkpointSaveGate = null
                gate.complete(Unit)
                withTimeout(5.seconds) {
                    eventually { db.snapshots.load(cart)?.version == 2 }
                }
                reads.latest(cart)!!.version.assert().isEqualTo(2)
            } finally {
                node.stop()
            }
        }

    @Test
    fun `a snapshot lost while a partition stops and restarts on the same node is written again`(): Unit =
        runBlocking {
            val db = CoveredDatabase()
            val cart = CART.ref(TENANT, "c-1")
            val node = node(db, "node-1")
            node.start()
            try {
                node.add("apple")
                eventually { db.checkpoints.loadCheckpoint(node.context(SHOP).subscriptions.group, "wow.snapshot", 0)?.position == 1L }
                val gate = CompletableDeferred<Unit>()
                db.checkpointSaveGate = gate
                node.add("pear")
                db.snapshots.load(cart)!!.version.assert().isEqualTo(2)
                db.crash()
                db.snapshots.load(cart)!!.version.assert().isEqualTo(1)
                // An outage stops the partition and starts it again on the same node. The checkpoint saves are held
                // until the stop has taken the partition out of the run: a save refused after that finds none to
                // restart, so only this stop can have the subscription forget what it wrote.
                val runtime = node.context(SHOP).subscriptions
                val lives = db.livesRead.get()
                val stopping = async(Dispatchers.Default) { runtime.stopPartition(0) }
                eventually { runtime.partitions.isEmpty() }
                db.checkpointSaveGate = null
                gate.complete(Unit)
                stopping.await()
                db.livesRead.get().assert().isEqualTo(lives)
                runtime.startPartition(0)
                // SnapshotSubscription.written must have been emptied when partition 0 stopped so v2 is rewritten.
                withTimeout(5.seconds) {
                    eventually { db.snapshots.load(cart)?.version == 2 }
                }
            } finally {
                node.stop()
            }
        }

    @Test
    fun `a clean restart of the database loses nothing, and starts no partition again`(): Unit = runBlocking {
        val db = CoveredDatabase()
        val cart = CART.ref(TENANT, "c-1")
        val node = node(db, "node-1")
        node.start()
        try {
            node.add("apple")
            val group = node.context(SHOP).subscriptions.group
            eventually { db.checkpoints.loadCheckpoint(group, "wow.snapshot", 0)?.position == 1L }
            val lives = db.livesRead.get()
            val gate = CompletableDeferred<Unit>()
            db.checkpointSaveGate = gate
            node.add("pear")
            db.cleanRestart()
            db.snapshots.load(cart)!!.version.assert().isEqualTo(2)
            db.checkpointSaveGate = null
            gate.complete(Unit)
            // The checkpoint past version 2 is saved in the life the partition started in: nothing was refused.
            eventually { db.checkpoints.loadCheckpoint(group, "wow.snapshot", 0)?.position == 2L }
            db.livesRead.get().assert().isEqualTo(lives)
            // A crash now loses nothing either: the checkpoint's own flush carried the snapshot.
            db.crash()
            db.snapshots.load(cart)!!.version.assert().isEqualTo(2)
        } finally {
            node.stop()
        }
    }

    @Test
    fun `control - a new node starting from the older checkpoint writes the lost snapshot`(): Unit = runBlocking {
        val db = CoveredDatabase()
        val cart = CART.ref(TENANT, "c-1")
        val first = node(db, "node-1")
        first.start()
        first.add("apple")
        eventually { db.checkpoints.loadCheckpoint(first.context(SHOP).subscriptions.group, "wow.snapshot", 0)?.position == 1L }
        val gate = CompletableDeferred<Unit>()
        db.checkpointSaveGate = gate
        first.add("pear")
        db.crash()
        db.snapshots.load(cart)!!.version.assert().isEqualTo(1)
        // What the crash left on disk, copied while the first node's checkpoint save is still held, so that nothing it
        // does later is in it: the log up to 2, the snapshot at 1 and the checkpoint at 1.
        val group = first.context(SHOP).subscriptions.group
        val checkpoint = db.checkpoints.loadCheckpoint(group, "wow.snapshot", 0)?.position!!
        checkpoint.assert().isEqualTo(1L)
        val secondDb = CoveredDatabase()
        db.log.read(cart, 1, 2).toList().forEach { secondDb.log.append(it) }
        secondDb.snapshots.save(db.snapshots.load(cart)!!)
        secondDb.checkpoints.saveAll(group, listOf(Checkpoint.of("wow.snapshot", 0, checkpoint)))
        db.checkpointSaveGate = null
        gate.complete(Unit)
        first.stop()
        val second = node(secondDb, "node-2")
        second.start()
        try {
            withTimeout(5.seconds) {
                eventually { secondDb.snapshots.load(cart)?.version == 2 }
            }
        } finally {
            second.stop()
        }
    }
}
