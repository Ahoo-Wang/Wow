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

package me.ahoo.wow.ops.server.topology

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.ops.server.Who
import me.ahoo.wow.ops.server.assertOk
import me.ahoo.wow.ops.server.assertProblem
import me.ahoo.wow.ops.server.json
import me.ahoo.wow.ops.server.startOps
import org.junit.jupiter.api.Test

/**
 * `GET /ops/topology/manifests` on the ops server as its `application.yaml` configures it, through the edge and the
 * node's own `WowClient`: the edge mounts it under the ops context and asks no role of it, so the route's own check
 * is what refuses a caller with neither reader role.
 */
class TopologyServerTest {
    @Test
    fun `the topology relays the node's own Manifest and says why each other context is unavailable`() {
        startOps(
            "wow.ops.topology.contexts" to "ops,stock,shop",
            // Registered as a Manifest peer at an address nothing listens on.
            "wow.peers.shop.contract" to "manifest",
            "wow.peers.shop.url" to "http://127.0.0.1:1",
            "wow.ops.topology.read-timeout" to "10s",
            "wow.http.manifest.enabled" to true,
        ).use { ops ->
            val answer = ops.get(PATH, Who.VIEWER).assertOk().json
            val reads = answer["contexts"].values().map { read ->
                listOf("context", "status", "service", "reason").map { read[it]?.takeUnless { it.isNull }?.asString() }
            }
            reads.assert().containsExactly(
                listOf("ops", "read", "ops-service", null),
                // Not listed as a Manifest peer: the node's client refuses it before any request.
                listOf("stock", "unavailable", null, "unreadable"),
                listOf("shop", "unavailable", null, FrameworkCodes.PEER_UNAVAILABLE),
            )
            answer["manifests"].propertyNames().toList().assert().containsExactly("ops-service")
            // In the form the node's own `GET /wow/manifest` serves it.
            answer["manifests"]["ops-service"].assert().isEqualTo(ops.get("/wow/manifest", Who.VIEWER).assertOk().json)
        }
    }

    @Test
    fun `a caller with neither reader role is refused 403, an operator reads`() {
        startOps("wow.ops.topology.contexts" to "ops").use { ops ->
            ops.get(PATH, Who.ROLELESS).assertProblem(FORBIDDEN, FrameworkCodes.AUTH_FORBIDDEN)
            ops.get(PATH, Who.STRANGER).assertProblem(FORBIDDEN, FrameworkCodes.AUTH_FORBIDDEN)
            // A reader's role given by another tenant than the platform's: the edge refuses it before the route.
            ops.get(PATH, Who.OUTSIDER).assertProblem(FORBIDDEN, FrameworkCodes.AUTH_FORBIDDEN)
            ops.get(PATH, Who.OPERATOR).assertOk().json["contexts"].values().single()["status"].asString()
                .assert().isEqualTo("read")
        }
    }

    private companion object {
        const val PATH = "/ops/topology/manifests"
        const val FORBIDDEN = 403
    }
}
