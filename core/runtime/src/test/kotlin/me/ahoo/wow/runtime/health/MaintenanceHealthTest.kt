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

package me.ahoo.wow.runtime.health

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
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
import me.ahoo.wow.runtime.clockOf
import me.ahoo.wow.runtime.cluster.LIFECYCLE_BODIES
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.NODE_SERVICE
import me.ahoo.wow.runtime.node.NodeSampler
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.snapshot.LeftAloneTable
import me.ahoo.wow.runtime.snapshot.LogProgress
import me.ahoo.wow.runtime.snapshot.RebuildWaits
import me.ahoo.wow.runtime.snapshot.RebuiltSnapshots
import me.ahoo.wow.runtime.snapshot.SnapshotOptions
import me.ahoo.wow.runtime.snapshot.SnapshotTableMarks
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.runtime.snapshot.prepareWithMembership
import me.ahoo.wow.runtime.snapshot.snapshotMaintenanceWithMembership
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * The `maintenance` component of a node's health ([MaintenanceHealth]): stays `UP` during normal short rolling-upgrade
 * windows below [RebuildWaits.LONGEST], turns `DEGRADED` once stuck for at least [RebuildWaits.LONGEST] even when
 * interim tries rewrite rows (resetting backoff to 1m), never turns `DOWN`, never affects readiness, collapses >128
 * field lists to `"many"`, and clears once sealed.
 */
class MaintenanceHealthTest {
    data class Placed(val amount: Int)
    data class Discounted(val amount: Int, val discount: Int = 0)
    data class Place(val amount: Int, val discount: Int = 0)

    class Order {
        var total: Int = 0
    }

    private val type = AggregateType("shop", "order")
    private val older: AggregateModel<Order> = aggregate<Order>(type.context, type.name) {
        initial { Order() }
        decide<Place>(Creation.ALLOWED) { _, body -> Decision.events(Placed(body.amount)) }
        evolve<Placed>(PLACED) { total += it.amount }
    }
    private val newer: AggregateModel<Order> = aggregate<Order>(type.context, type.name) {
        initial { Order() }
        decide<Place>(Creation.ALLOWED) { _, body -> Decision.events(Discounted(body.amount, body.discount)) }
        evolve<Discounted>(PLACED) { total += it.amount - it.discount }
    }

    private fun manifest(): Manifest = Manifest(
        service = ServiceInfo(NODE_SERVICE),
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "order",
                        state = StateManifest(Manifest.schemaRef("Order")),
                        commands = listOf(
                            CommandManifest(
                                "Place",
                                schema = Manifest.schemaRef("Place"),
                                creation = Creation.ALLOWED,
                            ),
                        ) + Lifecycle.COMMANDS.keys.map { SystemCommands.lifecycle("shop", "order", it) },
                        events = listOf(EventManifest("OrderPlaced", schema = Manifest.schemaRef("OrderPlaced"))),
                    ),
                ),
            ),
        ),
        defs = listOf("Order", "Place", "OrderPlaced").associateWith { mapOf("type" to "object") } + LIFECYCLE_BODIES,
    )

    private inner class MaintenanceHarness {
        val time = TestTimeSource()
        private val started = time.markNow()
        val codec = EventCodec()
        val log = InMemoryEventLog(partitions = 1)
        val snapshots = InMemorySnapshotStore()
        val leases = InMemoryLeaseStore(clockOf { started.elapsedNow().inWholeMilliseconds })
        val ledger = InMemoryFailureLedger()
        val maintenance = snapshotMaintenanceWithMembership(
            type.context,
            LeaseGroup.of(NODE_SERVICE, type.context),
            "node-old",
            listOf(older),
            SnapshotTargets.single(snapshots),
            Kernel(log, codec),
            codec,
            log,
            leases,
            listOf(LogProgress(LeaseGroup.of(NODE_SERVICE, type.context), log, InMemoryCheckpointStore(), ledger)),
            time = time,
        )

        suspend fun seedIncomplete(id: String) {
            val ref = type.ref("t", id)
            Kernel(log, codec).execute(newer, Command("c-$id", "r-$id", ref, Place(10, 3)))
            val incomplete = checkNotNull(RebuiltSnapshots(Kernel(log, codec), codec, log).recordOf(older, ref))
            val epoch = snapshots.table(type)?.epoch ?: 1
            snapshots.save(incomplete.copyWith(epoch = epoch)).written.assert().isTrue()
            snapshots.markStale(ref).assert().isTrue()
            SnapshotTableMarks.markTable(snapshots, type).assert().isNotNull()
        }

        suspend fun advanceToLongest() {
            listOf(1.minutes, 2.minutes, 4.minutes, 8.minutes).forEach { wait ->
                MaintenanceHealth.of(maintenance.leftAlone()).status.assert().isEqualTo(HealthStatus.UP)
                time += wait + 1.seconds
                maintenance.maintain()
            }
        }
    }

    @Test
    fun `node health wires maintenance as UP below LONGEST and excludes it from readiness`(): Unit = runBlocking {
        val codec = EventCodec()
        val log = InMemoryEventLog(partitions = 1)
        val snapshots = InMemorySnapshotStore()
        val backends = BackendFactory {
            ContextBackends(
                log = log,
                checkpoints = InMemoryCheckpointStore(),
                leases = InMemoryLeaseStore(),
                ledger = InMemoryFailureLedger(),
                snapshots = SnapshotTargets.single(snapshots),
            )
        }
        val options = fastNodeOptions().copyWith(
            snapshots = SnapshotOptions(maintenanceInterval = 1.hours, leaseTtl = 2.hours),
        )
        val node = ServiceNode(
            NODE_SERVICE,
            "node-health",
            "node-health.internal:9090",
            listOf(older),
            manifest(),
            backends,
            LoopbackClusterChannel(),
            options = options,
        )
        val sampler = NodeSampler(node)
        val health = NodeHealth(node, sampler)
        try {
            node.start()
            val ref = type.ref("t", "o-1")
            Kernel(log, codec).execute(newer, Command("c-1", "r-1", ref, Place(10, 3)))
            // Wait for the node's live snapshot subscription to persist the incomplete snapshot and mark the table.
            eventually {
                val stored = snapshots.load(ref)
                stored != null && stored.version == 1 && stored.incomplete && stored.staleVersion == 1 &&
                    snapshots.table(type)?.rebuilding == true
            }
            val maintenance = checkNotNull(node.context("shop").snapshotMaintenance)

            maintenance.maintain()
            maintenance.leftAlone().single().wait.assert().isEqualTo(RebuildWaits.FIRST)
            health.health().component(NodeHealth.MAINTENANCE)!!.status.assert().isEqualTo(HealthStatus.UP)
            health.readiness().component(NodeHealth.MAINTENANCE).assert().isNull()
            health.readiness().status.assert().isEqualTo(HealthStatus.UP)
        } finally {
            health.close()
            sampler.close()
            node.stop()
        }
    }

    @Test
    fun `maintenance turns DEGRADED at LONGEST, stays DEGRADED when a fixable row rewrites, and recovers on seal`():
        Unit = runBlocking {
        val h = MaintenanceHarness()
        h.maintenance.prepareWithMembership()
        h.seedIncomplete("o-1")
        val ref = type.ref("t", "o-1")
        val epoch = h.snapshots.table(type)?.epoch ?: 1

        h.maintenance.maintain()
        h.advanceToLongest()

        val maintHealth = MaintenanceHealth.of(h.maintenance.leftAlone())
        maintHealth.status.assert().isEqualTo(HealthStatus.DEGRADED)
        val entry = maintHealth.component("${SnapshotTargets.DEFAULT_STORE}/${type.context}.${type.name}")!!
        entry.details["store"].assert().isEqualTo(SnapshotTargets.DEFAULT_STORE)
        entry.details["type"].assert().isEqualTo("shop.order")
        entry.details["incomplete"].assert().isEqualTo(1)
        entry.details["fields"].assert().isEqualTo(listOf("OrderPlaced:${Placed::class.java.name}.discount"))
        (entry.details["stuckMillis"] as Long).assert().isGreaterThanOrEqualTo(RebuildWaits.LONGEST.inWholeMilliseconds)
        entry.details["waitMillis"].assert().isEqualTo(RebuildWaits.LONGEST.inWholeMilliseconds)

        // Marking a fixable row stale causes scan.rewrote=true (resetting wait to 1m), yet health stays DEGRADED.
        val fixable = type.ref("t", "fixable")
        Kernel(h.log, h.codec).execute(older, Command("c-fix", "r-fix", fixable, Place(10, 0)))
        val fixSnap = checkNotNull(RebuiltSnapshots(Kernel(h.log, h.codec), h.codec, h.log).recordOf(older, fixable))
            .copyWith(epoch = epoch)
        h.snapshots.save(fixSnap).written.assert().isTrue()
        h.snapshots.markStale(fixable).assert().isTrue()
        h.time += RebuildWaits.LONGEST + 1.seconds
        h.maintenance.maintain()
        h.maintenance.leftAlone().single().wait.assert().isEqualTo(RebuildWaits.FIRST)
        MaintenanceHealth.of(h.maintenance.leftAlone()).status.assert().isEqualTo(HealthStatus.DEGRADED)

        // Seal the table with a whole snapshot and verify health returns to UP.
        val whole = checkNotNull(RebuiltSnapshots(Kernel(h.log, h.codec), h.codec, h.log).recordOf(newer, ref))
            .copyWith(epoch = epoch)
        val current = checkNotNull(h.snapshots.table(type))
        h.snapshots.rewrite(whole, h.snapshots.load(ref)!!.tag).assert().isTrue()
        h.snapshots.replace(type, current, current.finished()).assert().isTrue()

        h.maintenance.maintain()
        MaintenanceHealth.of(h.maintenance.leftAlone()).status.assert().isEqualTo(HealthStatus.UP)
    }

    @Test
    fun `maintenance still reaches DEGRADED when an incomplete row lags behind the log on every try`(): Unit =
        runBlocking {
            val h = MaintenanceHarness()
            h.maintenance.prepareWithMembership()
            h.seedIncomplete("o-lag")
            val ref = type.ref("t", "o-lag")

            h.maintenance.maintain()
            // Every minute, commit a new event so the incomplete row rewrites (WRITTEN_INCOMPLETE -> wait stays 1m).
            repeat(15) { i ->
                Kernel(h.log, h.codec).execute(newer, Command("c-lag-$i", "r-lag-$i", ref, Place(10, 3)))
                h.time += RebuildWaits.FIRST + 1.seconds
                h.maintenance.maintain()
                h.maintenance.leftAlone().single().wait.assert().isEqualTo(RebuildWaits.FIRST)
            }

            val maintHealth = MaintenanceHealth.of(h.maintenance.leftAlone())
            maintHealth.status.assert().isEqualTo(HealthStatus.DEGRADED)
            val entry = maintHealth.components.single()
            entry.details["waitMillis"].assert().isEqualTo(RebuildWaits.FIRST.inWholeMilliseconds)
            (entry.details["stuckMillis"] as Long).assert()
                .isGreaterThanOrEqualTo(RebuildWaits.LONGEST.inWholeMilliseconds)
        }

    @Test
    fun `maintenance health reports sorted fields and collapses more than 128 fields to many`(): Unit =
        runBlocking {
            val unsorted = LeftAloneTable(
                SnapshotTargets.DEFAULT_STORE,
                type,
                2,
                linkedSetOf("E:C.z", "E:C.a"),
                RebuildWaits.FIRST,
                RebuildWaits.LONGEST,
            )
            MaintenanceHealth.of(listOf(unsorted)).components.single().details["fields"]
                .assert().isEqualTo(listOf("E:C.a", "E:C.z"))

            val h = MaintenanceHarness()
            h.maintenance.prepareWithMembership()
            val epoch = h.snapshots.table(type)?.epoch ?: 1
            repeat(3) { batch ->
                val ref = type.ref("t", "m-$batch")
                Kernel(h.log, h.codec).execute(older, Command("c-init-$batch", "r-init-$batch", ref, Place(10, 0)))
                val first = h.log.read(ref).toList().last()
                val extras = (1..50).joinToString(",") { "\"k_${batch}_$it\":$it" }
                h.log.append(
                    first.copyWith(
                        version = first.version + 1,
                        commandId = "c-many-$batch",
                        requestId = "r-many-$batch",
                        events = listOf(EventRecord(PLACED, 1, """{"amount":5,$extras}""")),
                    ),
                )
                val snap = checkNotNull(RebuiltSnapshots(Kernel(h.log, h.codec), h.codec, h.log).recordOf(older, ref))
                    .copyWith(epoch = epoch)
                h.snapshots.save(snap).written.assert().isTrue()
                h.snapshots.markStale(ref).assert().isTrue()
            }
            SnapshotTableMarks.markTable(h.snapshots, type).assert().isNotNull()

            h.maintenance.maintain()
            h.advanceToLongest()

            val maintHealth = MaintenanceHealth.of(h.maintenance.leftAlone())
            maintHealth.status.assert().isEqualTo(HealthStatus.DEGRADED)
            val entry = maintHealth.component("${SnapshotTargets.DEFAULT_STORE}/${type.context}.${type.name}")!!
            entry.details["fields"].assert().isEqualTo("many")
        }

    private companion object {
        const val PLACED = "shop.order.OrderPlaced"
    }
}
