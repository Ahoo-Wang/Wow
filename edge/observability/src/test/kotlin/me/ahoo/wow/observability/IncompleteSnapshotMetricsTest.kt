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

package me.ahoo.wow.observability

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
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
import me.ahoo.wow.kernel.replay
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.NodeSampler
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.snapshot.SnapshotOptions
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.hours

/**
 * [NodeMetrics] exposes [WowMetrics.SNAPSHOT_INCOMPLETE] tagged strictly by context, aggregate, and store (never
 * field names), and removes the gauge once the snapshot table seals.
 */
class IncompleteSnapshotMetricsTest {
    data class NewerOrderPlaced(val quantity: Int, val note: String = "")
    data class PlaceWithNote(val quantity: Int, val note: String = "")

    private val newerModel: AggregateModel<OrderState> = aggregate<OrderState>(SALES, "order") {
        initial { OrderState() }
        decide<PlaceWithNote>(Creation.ALLOWED) { _, body ->
            Decision.events(NewerOrderPlaced(body.quantity, body.note))
        }
        evolve<NewerOrderPlaced>("$SALES.order.OrderPlaced") { quantity = it.quantity }
    }

    private suspend fun snapshotFor(
        log: InMemoryEventLog,
        codec: EventCodec,
        model: AggregateModel<OrderState>,
        ref: AggregateRef,
        epoch: Int,
    ): SnapshotRecord {
        val replayed = checkNotNull(Kernel(log, codec).replay(model, ref, log.read(ref)))
        return codec.snapshotOf(
            model,
            ref,
            codec.stateText(replayed.state.state),
            replayed.last.version,
            replayed.state.scope,
            replayed.first.commitTime,
            replayed.last.commitTime,
            appendId = replayed.last.appendId,
            replayed.state.deleted,
            replayed.last.operator,
            replayed.first.operator,
            replayed.state.schedules,
            emptyMap(),
            replayed.state.leftOut,
            epoch,
        )
    }

    private fun nodeFor(
        log: InMemoryEventLog,
        snapshots: InMemorySnapshotStore,
        model: AggregateModel<OrderState>,
    ): ServiceNode = ServiceNode(
        SALES_SERVICE,
        "sales-old",
        "sales-old.internal:9090",
        listOf(model),
        salesManifest(),
        BackendFactory {
            ContextBackends(
                log = log,
                checkpoints = InMemoryCheckpointStore(),
                leases = InMemoryLeaseStore(),
                ledger = InMemoryFailureLedger(),
                snapshots = SnapshotTargets.single(snapshots),
            )
        },
        LoopbackClusterChannel(),
        options = fastNodeOptions().copyWith(
            snapshots = SnapshotOptions(maintenanceInterval = 1.hours, leaseTtl = 2.hours),
        ),
    )

    @Test
    fun `wow snapshot incomplete gauge should track left-alone incomplete snapshots per store and clear on seal`():
        Unit = runBlocking {
        val telemetry = Telemetry()
        val codec = EventCodec()
        val log = InMemoryEventLog(partitions = 1)
        val snapshots = InMemorySnapshotStore()
        val olderModel = orderModel()
        val node = nodeFor(log, snapshots, olderModel)
        val sampler = NodeSampler(node)
        val metrics = NodeMetrics(node, telemetry.meters, sampler)
        try {
            node.start()
            val ref = ORDER.ref("t", "o-1")
            Kernel(log, codec).execute(newerModel, Command("c-1", "r-1", ref, PlaceWithNote(3, "vip")))
            val maintenance = checkNotNull(node.context(SALES).snapshotMaintenance)
            // Wait for the node's live snapshot subscription to persist the incomplete snapshot and mark the table.
            eventually {
                val stored = snapshots.load(ref)
                stored != null && stored.version == 1 && stored.incomplete && stored.staleVersion == 1 &&
                    snapshots.table(ORDER)?.rebuilding == true
            }

            maintenance.maintain()
            metrics.sample()

            val meter = telemetry.meters.find(WowMetrics.SNAPSHOT_INCOMPLETE.name)
                .tags(
                    WowMetrics.CONTEXT,
                    SALES,
                    WowMetrics.AGGREGATE,
                    ORDER.name,
                    WowMetrics.STORE,
                    SnapshotTargets.DEFAULT_STORE,
                )
                .gauge()
            meter.assert().isNotNull()
            meter!!.value().assert().isEqualTo(1.0)
            meter.id.tags.map { it.key }.assert().containsExactlyInAnyOrder(
                WowMetrics.CONTEXT,
                WowMetrics.AGGREGATE,
                WowMetrics.STORE,
            )

            // Once sealed, the gauge is removed on the next sample.
            val current = checkNotNull(snapshots.table(ORDER))
            snapshots.rewrite(snapshotFor(log, codec, newerModel, ref, current.epoch), snapshots.load(ref)!!.tag)
                .assert().isTrue()
            snapshots.replace(ORDER, current, current.finished()).assert().isTrue()

            maintenance.maintain()
            metrics.sample()

            telemetry.meters.find(WowMetrics.SNAPSHOT_INCOMPLETE.name).gauges().assert().isEmpty()
        } finally {
            sampler.close()
            node.stop()
        }
    }

    @Test
    fun `wow snapshot incomplete gauge should be removed when the node stops`(): Unit = runBlocking {
        val telemetry = Telemetry()
        val codec = EventCodec()
        val log = InMemoryEventLog(partitions = 1)
        val snapshots = InMemorySnapshotStore()
        val olderModel = orderModel()
        val node = nodeFor(log, snapshots, olderModel)
        val sampler = NodeSampler(node)
        val metrics = NodeMetrics(node, telemetry.meters, sampler)
        try {
            node.start()
            val ref = ORDER.ref("t", "o-stop")
            Kernel(log, codec).execute(newerModel, Command("c-stop", "r-stop", ref, PlaceWithNote(3, "vip")))
            val maintenance = checkNotNull(node.context(SALES).snapshotMaintenance)
            // Wait for the node's live snapshot subscription to persist the incomplete snapshot and mark the table.
            eventually {
                val stored = snapshots.load(ref)
                stored != null && stored.version == 1 && stored.incomplete && stored.staleVersion == 1 &&
                    snapshots.table(ORDER)?.rebuilding == true
            }

            maintenance.maintain()
            metrics.sample()
            telemetry.meters.find(WowMetrics.SNAPSHOT_INCOMPLETE.name).gauges().assert().hasSize(1)

            node.stop()
            metrics.sample()
            telemetry.meters.find(WowMetrics.SNAPSHOT_INCOMPLETE.name).gauges().assert().isEmpty()
        } finally {
            sampler.close()
            node.stop()
        }
    }
}
