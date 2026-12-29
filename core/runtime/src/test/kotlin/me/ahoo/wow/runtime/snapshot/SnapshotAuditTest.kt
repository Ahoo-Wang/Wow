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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.binding.CART
import me.ahoo.wow.runtime.binding.SHOP
import me.ahoo.wow.runtime.binding.SHOP_SERVICE
import me.ahoo.wow.runtime.binding.TENANT
import me.ahoo.wow.runtime.binding.cartModel
import me.ahoo.wow.runtime.binding.orderModel
import me.ahoo.wow.runtime.binding.shopManifest
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.freshness.ReadFreshnessSampler
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.SnapshotRejected
import me.ahoo.wow.spi.snapshot.SnapshotNewest
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Red-before-fix guard suite for Wave 3J [SnapshotAudit]:
 * - apart PG/Mongo stores (`SnapshotNewest.Unsupported`) run a start-time background audit over `committedAfter`,
 *   reporting `FreshnessSignal.UNKNOWN` until the audit pass finishes, then `REBUILDING` while mismatched rows are
 *   repaired via `retract` + confirm (and parking no-stream rows without deleting them);
 * - co-located stores (`!apart`) skip the audit completely with zero `committedAfter` calls;
 * - deferred unreachable Elasticsearch `newest(type)` checks retry in the background, answering `UNKNOWN` until the
 *   cluster responds and auditing/repairing if the cluster returns with ahead rows.
 */
class SnapshotAuditTest {
    private val nodes = ArrayList<ServiceNode>()
    private val samplers = ArrayList<ReadFreshnessSampler>()

    @AfterEach
    fun stop(): Unit = runBlocking {
        samplers.forEach { it.close() }
        nodes.forEach { it.stop() }
    }

    private fun node(
        log: InMemoryEventLog,
        snapshots: SnapshotTargets,
        clock: Clock = Clock.systemUTC(),
        observer: Observer = Observer.NONE,
    ): ServiceNode {
        val base = InMemoryBackends(PARTITIONS).backends(SHOP)
        val contextBackends = base.copyWith(log = log, snapshots = snapshots)
        return ServiceNode(
            SHOP_SERVICE,
            "node-${nodes.size + 1}",
            "node.internal:9090",
            listOf(orderModel(), cartModel()),
            shopManifest(),
            BackendFactory { contextBackends },
            LoopbackClusterChannel(),
            options = fastNodeOptions(),
            clock = clock,
            observer = observer,
        ).also { nodes += it }
    }

    private suspend fun ServiceNode.addItems(id: String, item: String = "apple") = gateway.execute(
        ServerCommandRequest(
            context = SHOP,
            aggregate = "cart",
            command = "AddItems",
            body = CommandBody.of("""{"items":["$item"]}"""),
            caller = Caller(TENANT, Scope(ownerId = "alice")),
            aggregateId = id,
            wait = WaitPlan.SNAPSHOT,
        ),
    )

    private fun unsupported(
        delegate: InMemorySnapshotStore,
        onCommittedAfter: suspend (AggregateType, Long, AggregateRef?, Int) -> List<AggregateRef> = { t, c, a, l ->
            delegate.committedAfter(t, c, a, l)
        },
    ): SnapshotStore = object : SnapshotStore by delegate {
        override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by delegate.rebuilds {
            override suspend fun newest(type: AggregateType): SnapshotNewest = SnapshotNewest.Unsupported
            override suspend fun committedAfter(
                type: AggregateType,
                commitTime: Long,
                after: AggregateRef?,
                limit: Int,
            ): List<AggregateRef> = onCommittedAfter(type, commitTime, after, limit)
        }
    }

    private fun rejectionsTo(rejections: MutableList<SnapshotRejected>): Observer = object : Observer {
        override fun observed(event: ObservedEvent) {
            if (event is SnapshotRejected) rejections += event
        }
    }

    @Test
    fun `apart unsupported store audits committedAfter, reports unknown then rebuilding, and repairs ahead rows`():
        Unit = runBlocking {
        val t1 = Instant.ofEpochMilli(1_000_000L)
        val t2 = Instant.ofEpochMilli(2_000_000L)
        val liveLog = InMemoryEventLog(PARTITIONS)
        val apartStore = InMemorySnapshotStore()
        val first = node(
            liveLog,
            SnapshotTargets("apart", mapOf("apart" to unsupported(apartStore)), apart = { true }),
            clock = Clock.fixed(t1, ZoneOffset.UTC),
        )
        first.start()
        first.addItems("c-1", "apple")
        eventually { apartStore.load(CART.ref(TENANT, "c-1"))?.version == 1 }
        first.stop()

        // PITR backup of liveLog at t1 (holds only c-1@v1).
        val backupLog = InMemoryEventLog(PARTITIONS)
        liveLog.read(CART.ref(TENANT, "c-1"), 1, 1).toList().forEach { backupLog.append(it) }

        // Advance liveLog at t2: c-1 -> v2 (ahead), c-2 -> v1 (no stream in backupLog).
        val second = node(
            liveLog,
            SnapshotTargets("apart", mapOf("apart" to unsupported(apartStore)), apart = { true }),
            clock = Clock.fixed(t2, ZoneOffset.UTC),
        )
        second.start()
        second.addItems("c-1", "banana")
        second.addItems("c-2", "cherry")
        eventually {
            apartStore.load(CART.ref(TENANT, "c-1"))?.version == 2 &&
                apartStore.load(CART.ref(TENANT, "c-2"))?.version == 1
        }
        second.stop()

        // Gate committedAfter so we can observe FreshnessSignal.UNKNOWN while the start-time audit is pending.
        val releaseAudit = CompletableDeferred<Unit>()
        val auditEntered = CompletableDeferred<Unit>()
        val gatedStore = unsupported(apartStore) { type, commitTime, after, limit ->
            if (type == CART) {
                auditEntered.complete(Unit)
                releaseAudit.await()
            }
            apartStore.committedAfter(type, commitTime, after, limit)
        }
        val rejections = CopyOnWriteArrayList<SnapshotRejected>()
        val recovered = node(
            backupLog,
            SnapshotTargets("apart", mapOf("apart" to gatedStore), apart = { true }),
            clock = Clock.fixed(t2.plusSeconds(10), ZoneOffset.UTC),
            observer = rejectionsTo(rejections),
        )
        val nanos = AtomicLong(0L)
        val sampler = ReadFreshnessSampler(recovered, nanos = nanos::get).also { samplers += it }
        recovered.start()
        auditEntered.await()
        sampler.sample()
        // Before the audit finishes, snapshot queries MUST NOT report CURRENT (must be UNKNOWN or REBUILDING).
        sampler.snapshots(CART).assert().isEqualTo(FreshnessSignal.UNKNOWN)

        // Release audit -> marks c-1 & c-2 stale, rebuild retracts & confirms c-1 to v1 and parks c-2!
        releaseAudit.complete(Unit)
        eventually { apartStore.load(CART.ref(TENANT, "c-1"))?.let { it.version == 1 && it.staleVersion == null } == true }
        apartStore.load(CART.ref(TENANT, "c-1"))!!.state.assert().contains("apple").doesNotContain("banana")
        // c-2 is NOT auto-deleted; it is parked in the failure ledger.
        apartStore.load(CART.ref(TENANT, "c-2")).assert().isNotNull()
        eventually {
            rejections.any { it.type == CART && it.store == "apart" && it.reason == SnapshotRejected.Reason.AHEAD }
        }
    }

    @Test
    fun `single co-located unsupported store skips snapshot audit with zero committedAfter calls`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(PARTITIONS)
            val backing = InMemorySnapshotStore()
            val committedAfterCalls = AtomicInteger()
            val tracked = unsupported(backing) { type, commitTime, after, limit ->
                committedAfterCalls.incrementAndGet()
                backing.committedAfter(type, commitTime, after, limit)
            }
            val first = node(log, SnapshotTargets.single(tracked))
            first.start()
            first.addItems("c-1")
            eventually { backing.load(CART.ref(TENANT, "c-1")) != null }
            first.stop()

            committedAfterCalls.set(0)
            val restarted = node(log, SnapshotTargets.single(tracked))
            restarted.start()
            restarted.context(SHOP).snapshotMaintenance!!.maintain()
            committedAfterCalls.get().assert().isZero()
        }

    @Test
    fun `unreachable newest check defers to background audit, reports unknown until answered, and repairs ahead rows`():
        Unit = runBlocking {
        val t1 = Instant.ofEpochMilli(1_000_000L)
        val t2 = Instant.ofEpochMilli(2_000_000L)
        val liveLog = InMemoryEventLog(PARTITIONS)
        val search = InMemorySnapshotStore()
        val first = node(
            liveLog,
            SnapshotTargets("search", mapOf("search" to search), apart = { true }),
            clock = Clock.fixed(t1, ZoneOffset.UTC),
        )
        first.start()
        first.addItems("c-1", "apple")
        eventually { search.load(CART.ref(TENANT, "c-1"))?.version == 1 }
        first.stop()

        val backupLog = InMemoryEventLog(PARTITIONS)
        liveLog.read(CART.ref(TENANT, "c-1"), 1, 1).toList().forEach { backupLog.append(it) }

        val second = node(
            liveLog,
            SnapshotTargets("search", mapOf("search" to search), apart = { true }),
            clock = Clock.fixed(t2, ZoneOffset.UTC),
        )
        second.start()
        second.addItems("c-1", "banana")
        eventually { search.load(CART.ref(TENANT, "c-1"))?.version == 2 }
        second.stop()

        val clusterDown = AtomicBoolean(true)
        val flakySearch = object : SnapshotStore by search {
            override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by search.rebuilds {
                override suspend fun newest(type: AggregateType): SnapshotNewest {
                    if (clusterDown.get()) throw StorageUnavailableException("ES cluster temporarily unreachable.")
                    return search.newest(type)
                }
            }
        }
        val recovered = node(
            backupLog,
            SnapshotTargets("search", mapOf("search" to flakySearch), apart = { true }),
            clock = Clock.fixed(t2.plusSeconds(10), ZoneOffset.UTC),
        )
        val sampler = ReadFreshnessSampler(recovered).also { samplers += it }
        // Starts even though ES was down at startup, answering UNKNOWN until the deferred check answers.
        recovered.start()
        sampler.sample()
        sampler.snapshots(CART).assert().isEqualTo(FreshnessSignal.UNKNOWN)

        // ES comes back -> audit discovers ahead c-1@v2, marks it stale, and rebuild retracts & confirms back to v1!
        clusterDown.set(false)
        eventually {
            val row = search.load(CART.ref(TENANT, "c-1"))
            row != null && row.version == 1 && row.staleVersion == null
        }
        search.load(CART.ref(TENANT, "c-1"))!!.state.assert().contains("apple").doesNotContain("banana")
    }

    private companion object {
        const val PARTITIONS = 2
    }
}
