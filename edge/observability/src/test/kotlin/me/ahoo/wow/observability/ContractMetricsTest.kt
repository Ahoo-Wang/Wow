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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.SnapshotRejected
import org.junit.jupiter.api.Test

/** Metrics for [SnapshotRejected] (`wow.snapshot.rejections`) and [NodeStepFailed] (`wow.node.step.failures`). */
class ContractMetricsTest {
    private val telemetry = Telemetry()
    private val observer = OtelObserver(telemetry.sdk, telemetry.meters)

    @Test
    fun `SnapshotRejected should increment wow snapshot rejections with context, aggregate, store, and reason only`() {
        SnapshotRejected.Reason.entries.forEach { reason ->
            observer.observed(SnapshotRejected(ORDER, "snapshots", reason))
        }
        val counters = telemetry.meters.find(WowMetrics.SNAPSHOT_REJECTIONS.name).counters()
        counters.size.assert().isEqualTo(SnapshotRejected.Reason.entries.size)
        WowMetrics.SNAPSHOT_REJECTIONS.name.assert().isEqualTo("wow.snapshot.rejections")
        WowMetrics.SNAPSHOT_REJECTIONS.tags.assert().containsExactly(
            WowMetrics.CONTEXT,
            WowMetrics.AGGREGATE,
            WowMetrics.STORE,
            WowMetrics.REASON,
        )
        counters.forEach { counter ->
            counter.count().assert().isEqualTo(1.0)
            counter.id.getTag(WowMetrics.CONTEXT).assert().isEqualTo(SALES)
            counter.id.getTag(WowMetrics.AGGREGATE).assert().isEqualTo("order")
            counter.id.getTag(WowMetrics.STORE).assert().isEqualTo("snapshots")
            counter.id.tags.map { it.key }.intersect(WowMetrics.IDENTIFIERS).assert().isEmpty()
        }
        counters.mapNotNull { it.id.getTag(WowMetrics.REASON) }.toSortedSet().assert()
            .containsExactly("ahead", "diverged", "undecodable")
    }

    @Test
    fun `NodeStepFailed should increment wow node step failures with step and error type only`() {
        NodeStepFailed.Step.entries.forEach { step ->
            observer.observed(NodeStepFailed(step, "target-1", "java.io.IOException"))
        }
        val counters = telemetry.meters.find(WowMetrics.NODE_STEP_FAILURES.name).counters()
        counters.size.assert().isEqualTo(NodeStepFailed.Step.entries.size)
        WowMetrics.NODE_STEP_FAILURES.name.assert().isEqualTo("wow.node.step.failures")
        WowMetrics.NODE_STEP_FAILURES.tags.assert().containsExactly(
            WowMetrics.STEP,
            WowMetrics.ERROR_TYPE,
        )
        counters.forEach { counter ->
            counter.count().assert().isEqualTo(1.0)
            counter.id.getTag(WowMetrics.ERROR_TYPE).assert().isEqualTo("java.io.IOException")
            counter.id.tags.map { it.key }.intersect(WowMetrics.IDENTIFIERS).assert().isEmpty()
        }
        counters.mapNotNull { it.id.getTag(WowMetrics.STEP) }.toSortedSet().assert().containsExactly(
            "fixed-tenants",
            "lease-cleanup",
            "ledger-topic",
            "log-catalog",
            "node-stop",
            "partition-halt",
            "partition-step",
            "peer-discovery",
            "peer-manifest",
            "server-version",
            "shard-spread",
            "tail-seal",
            "topic-durability",
            "unmodelled-log-types",
        )
    }
}
