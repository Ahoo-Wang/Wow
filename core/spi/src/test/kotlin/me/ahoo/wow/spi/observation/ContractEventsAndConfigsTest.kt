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

package me.ahoo.wow.spi.observation

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.peer.PeerDiscoveryConfig
import me.ahoo.wow.spi.store.StoreConfig
import org.junit.jupiter.api.Test
import java.io.IOException

/** Contracts for [SnapshotRejected], [NodeStepFailed], and observer fields on store/peer configs. */
class ContractEventsAndConfigsTest {
    @Test
    fun `SnapshotRejected should carry aggregate type, store, and closed reason with value semantics`() {
        val cart = AggregateType("shop", "cart")
        val event = SnapshotRejected(cart, "snapshots", SnapshotRejected.Reason.DIVERGED)
        event.type.assert().isEqualTo(cart)
        event.store.assert().isEqualTo("snapshots")
        event.reason.assert().isEqualTo(SnapshotRejected.Reason.DIVERGED)
        event.assert()
            .isEqualTo(SnapshotRejected(cart, "snapshots", SnapshotRejected.Reason.DIVERGED))
            .hasSameHashCodeAs(SnapshotRejected(cart, "snapshots", SnapshotRejected.Reason.DIVERGED))
            .isNotEqualTo(SnapshotRejected(cart, "snapshots", SnapshotRejected.Reason.AHEAD))
            .isNotEqualTo(SnapshotRejected(cart, "other", SnapshotRejected.Reason.DIVERGED))
        event.toString().assert().isEqualTo("SnapshotRejected(type=shop.cart, store=snapshots, reason=DIVERGED)")
        SnapshotRejected.Reason.entries.map { it.value }.assert()
            .containsExactly("undecodable", "diverged", "ahead")
    }

    @Test
    fun `NodeStepFailed should carry closed step, target, and exception class name only`() {
        val failure = IOException("secret-password-in-message")
        val event = NodeStepFailed.of(NodeStepFailed.Step.SERVER_VERSION, "main", failure)
        event.step.assert().isEqualTo(NodeStepFailed.Step.SERVER_VERSION)
        event.target.assert().isEqualTo("main")
        event.error.assert().isEqualTo("java.io.IOException")
        event.toString().assert()
            .contains("SERVER_VERSION", "main", "java.io.IOException")
            .doesNotContain("secret-password-in-message")
        event.assert()
            .isEqualTo(NodeStepFailed(NodeStepFailed.Step.SERVER_VERSION, "main", "java.io.IOException"))
            .hasSameHashCodeAs(NodeStepFailed(NodeStepFailed.Step.SERVER_VERSION, "main", "java.io.IOException"))
            .isNotEqualTo(NodeStepFailed(NodeStepFailed.Step.LOG_CATALOG, "main", "java.io.IOException"))
        NodeStepFailed.Step.entries.map { it.value }.assert().containsExactly(
            "server-version",
            "log-catalog",
            "topic-durability",
            "ledger-topic",
            "fixed-tenants",
            "unmodelled-log-types",
            "partition-step",
            "partition-halt",
            "node-stop",
            "shard-spread",
            "tail-seal",
            "lease-cleanup",
            "peer-discovery",
            "peer-manifest",
        )
    }

    @Test
    fun `StoreConfig and PeerDiscoveryConfig should default observer to Observer NONE and accept a custom observer`() {
        StoreConfig.of("main", "postgres").observer.assert().isSameAs(Observer.NONE)
        PeerDiscoveryConfig.of("dns").observer.assert().isSameAs(Observer.NONE)

        val custom = object : Observer {}
        StoreConfig.of("main", "postgres", observer = custom).observer.assert().isSameAs(custom)
        PeerDiscoveryConfig.of("dns", observer = custom).observer.assert().isSameAs(custom)
    }
}
