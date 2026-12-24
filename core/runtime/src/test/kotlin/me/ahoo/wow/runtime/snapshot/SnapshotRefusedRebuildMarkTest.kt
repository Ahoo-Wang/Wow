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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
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
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours

/**
 * Closing the rolling-upgrade crash window (#8938): when an older node's snapshot save is refused because the table
 * is claimed at a higher state revision (marking the stored snapshot stale), [SnapshotWrites] marks the table
 * rebuilding before returning so the subscription's checkpoint advances only once the rebuild mark is durable.
 */
class SnapshotRefusedRebuildMarkTest {
    data class Add(val amount: Int)
    data class Added(val amount: Int)

    class Counter {
        var total = 0
    }

    private fun model(revision: Int): AggregateModel<Counter> = aggregate<Counter>(CONTEXT, "counter") {
        stateRevision(revision)
        initial { Counter() }
        decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(Added(body.amount)) }
        evolve<Added> { total += it.amount }
    }

    private val type = AggregateType(CONTEXT, "counter")

    private fun snapshot(id: String, version: Int, revision: Int): SnapshotRecord = SnapshotRecord.of(
        ref = type.ref("tenant", id),
        version = version,
        schemaFingerprint = "rev-$revision",
        state = """{"total":$version}""",
        firstEventTime = 1L,
        lastEventTime = version.toLong(),
        stateRevision = revision,
    )

    @Test
    fun `an older-revision refused save marks the higher-revision table rebuilding before returning`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(2)
            val codec = EventCodec()
            val kernel = Kernel(log, codec)
            val store = InMemorySnapshotStore()
            val leases = InMemoryLeaseStore()
            val checkpoints = InMemoryCheckpointStore()
            val newMaintenance = SnapshotMaintenance(
                CONTEXT,
                GROUP,
                "new-node",
                listOf(model(2)),
                SnapshotTargets.single(store),
                kernel,
                codec,
                log,
                leases,
                listOf(LogProgress(GROUP, log, checkpoints, InMemoryFailureLedger())),
                SnapshotOptions(maintenanceInterval = 1.hours, leaseTtl = 2.hours, memberTtl = 2.hours),
            )

            // Commit v1, claim at revision 2 and finish rebuilding so table.rebuilding becomes false.
            val ref = type.ref("tenant", "a")
            kernel.execute(model(1), Command("c-1", "r-1", ref, Add(1)))
            store.save(snapshot("a", version = 1, revision = 1)).assert().isTrue()
            newMaintenance.prepare()
            newMaintenance.maintain()
            store.table(type)!!.let {
                it.revision.assert().isEqualTo(2)
                it.rebuilding.assert().isFalse()
            }
            store.load(ref)!!.stateRevision.assert().isEqualTo(2)

            // Commit v2; an older node (revision 1) tries to save v2 via SnapshotWrites, is refused (marking v1 stale),
            // and immediately crashes before any maintenance tick or graceful stop runs.
            kernel.execute(model(1), Command("c-2", "r-2", ref, Add(2)))
            val oldWrites = SnapshotWrites(store, maxBatch = 8)
            oldWrites.save(snapshot("a", version = 2, revision = 1)).assert().isFalse()

            // Even though the older node never ran SnapshotMaintenance.maintain() or stop(), the table is already
            // marked rebuilding, so the newer node's next maintenance round rebuilds the stale snapshot to v2.
            store.table(type)!!.rebuilding.assert().isTrue()
            store.pending(type, revision = 2, limit = 10).assert().containsExactly(ref)

            newMaintenance.maintain()
            store.load(ref)!!.let {
                it.version.assert().isEqualTo(2)
                it.stateRevision.assert().isEqualTo(2)
                it.state.assert().contains("\"total\":3")
            }
            store.table(type)!!.rebuilding.assert().isFalse()
            newMaintenance.stop()
        }

    @Test
    fun `a failed rebuild mark fails the refused write so the checkpoint does not advance`(): Unit = runBlocking {
        val memory = InMemorySnapshotStore()
        memory.claim(type, revision = 2, fill = SnapshotFill.SUBSCRIPTION)
        memory.mark(type, revision = 2, rebuilding = false)
        memory.save(snapshot("a", version = 1, revision = 2)).assert().isTrue()

        val unavailable = StorageUnavailableException("mark failed")
        val failingMarkStore = object : SnapshotStore by memory {
            override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by memory {
                override suspend fun mark(
                    type: AggregateType,
                    revision: Int,
                    rebuilding: Boolean?,
                    backfilled: Boolean?,
                ): SnapshotTable? = throw unavailable
            }
        }

        val writes = SnapshotWrites(failingMarkStore, maxBatch = 8)
        assertThrows<StorageUnavailableException> {
            writes.save(snapshot("a", version = 2, revision = 1))
        }.message.assert().isEqualTo("mark failed")
        // The snapshot was marked stale in the store, while the write failed so the subscription keeps its checkpoint.
        memory.pending(type, revision = 2, limit = 10).assert().containsExactly(type.ref("tenant", "a"))

        // In a mixed batch, a written sibling still succeeds while only the refused write whose mark failed fails.
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val gatedStore = object : SnapshotStore by failingMarkStore {
            private val calls = AtomicInteger()
            override suspend fun saveAll(
                snapshots: List<SnapshotRecord>
            ): List<SnapshotSaveOutcome> {
                if (calls.incrementAndGet() == 1) {
                    entered.complete(Unit)
                    release.await()
                }
                return failingMarkStore.saveAll(snapshots)
            }
        }
        val batched = SnapshotWrites(gatedStore, maxBatch = 8, committers = 1)
        coroutineScope {
            val blocker = async(Dispatchers.Default) {
                batched.save(snapshot("blocker", version = 1, revision = 1))
            }
            entered.await()
            val refused = async(Dispatchers.Default) {
                runCatching { batched.save(snapshot("a", version = 3, revision = 1)) }
            }
            val written = async(Dispatchers.Default) {
                batched.save(snapshot("fresh", version = 1, revision = 1))
            }
            eventually { batched.waiting == 2 }
            release.complete(Unit)
            blocker.await().assert().isTrue()
            written.await().assert().isTrue()
            refused.await().exceptionOrNull().assert().isInstanceOf(StorageUnavailableException::class.java)
        }
    }

    @Test
    fun `a save alone in a batch is saved by itself, each ends as its own, and a refused one marks the rebuild`(): Unit =
        runBlocking {
            val memory = InMemorySnapshotStore()
            memory.claim(type, revision = 2, fill = SnapshotFill.SUBSCRIPTION)
            memory.mark(type, revision = 2, rebuilding = false)
            memory.save(snapshot("parked", version = 1, revision = 2)).assert().isTrue()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val calls = CopyOnWriteArrayList<String>()
            val store = object : SnapshotStore by memory {
                override suspend fun save(snapshot: SnapshotRecord): Boolean {
                    calls += "save ${snapshot.ref.id}"
                    return memory.save(snapshot)
                }

                override suspend fun saveAll(snapshots: List<SnapshotRecord>): List<SnapshotSaveOutcome> {
                    calls += "saveAll ${snapshots.map { it.ref.id }}"
                    if (entered.complete(Unit)) release.await()
                    return memory.saveAll(snapshots)
                }
            }
            val writes = SnapshotWrites(store, maxBatch = 8, committers = 1)
            coroutineScope {
                // The one writer is held in its first call, so the next three wait together and are one batch.
                val blocker = async(Dispatchers.Default) { writes.save(snapshot("blocker", 1, 2)) }
                entered.await()
                val before = async(Dispatchers.Default) { writes.save(snapshot("before", 1, 2)) }
                eventually { writes.waiting == 1 }
                val parked = async(Dispatchers.Default) { writes.save(snapshot("parked", 2, 1), alone = true) }
                eventually { writes.waiting == 2 }
                val after = async(Dispatchers.Default) { writes.save(snapshot("after", 1, 2)) }
                eventually { writes.waiting == 3 }
                release.complete(Unit)
                blocker.await().assert().isTrue()
                before.await().assert().isTrue()
                parked.await().assert().isFalse()
                after.await().assert().isTrue()
            }
            calls.assert().containsExactly("saveAll [blocker]", "saveAll [before, after]", "save parked")
            memory.table(type)!!.rebuilding.assert().isTrue()

            // A batch of saves alone makes no call for the others.
            calls.clear()
            writes.save(snapshot("single", 1, 2), alone = true).assert().isTrue()
            calls.assert().containsExactly("save single")
        }

    @Test
    fun `same-revision refusals, removed tables, and stores without rebuilds do not mark rebuilding`(): Unit =
        runBlocking {
            val memory = InMemorySnapshotStore()
            val markCalls = AtomicInteger()
            val countedStore = object : SnapshotStore by memory {
                override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by memory {
                    override suspend fun mark(
                        type: AggregateType,
                        revision: Int,
                        rebuilding: Boolean?,
                        backfilled: Boolean?,
                    ): SnapshotTable? {
                        markCalls.incrementAndGet()
                        return memory.mark(type, revision, rebuilding, backfilled)
                    }
                }
            }

            // Same-revision version-guard refusal: table is at revision 1, snapshot is at revision 1.
            memory.claim(type, revision = 1, fill = SnapshotFill.SUBSCRIPTION)
            memory.save(snapshot("a", version = 2, revision = 1)).assert().isTrue()
            val writes = SnapshotWrites(countedStore, maxBatch = 8)
            writes.save(snapshot("a", version = 1, revision = 1)).assert().isFalse()
            markCalls.get().assert().isZero()

            // Store without rebuild control plane: refused save returns false cleanly without touching rebuilds.
            val noRebuildsStore = object : SnapshotStore by memory {
                override val rebuilds: SnapshotRebuildStore? = null
            }
            SnapshotWrites(noRebuildsStore, maxBatch = 8).save(snapshot("a", version = 1, revision = 1))
                .assert().isFalse()

            // Removed table claimed at higher revision: never marked rebuilding.
            val removedStore = object : SnapshotStore by memory {
                override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by memory {
                    override suspend fun table(type: AggregateType): SnapshotTable =
                        SnapshotTable.of(
                            revision = 2,
                            rebuilding = false,
                            fill = SnapshotFill.SUBSCRIPTION,
                            removed = true
                        )

                    override suspend fun mark(
                        type: AggregateType,
                        revision: Int,
                        rebuilding: Boolean?,
                        backfilled: Boolean?,
                    ): SnapshotTable? {
                        markCalls.incrementAndGet()
                        return null
                    }
                }
            }
            SnapshotWrites(removedStore, maxBatch = 8).save(snapshot("a", version = 1, revision = 1))
                .assert().isFalse()
            markCalls.get().assert().isZero()
        }

    private companion object {
        const val CONTEXT = "shop"
        val GROUP = LeaseGroup.of("svc", "shop")
    }
}
