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

package me.ahoo.wow.ops.server

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.wait
import me.ahoo.wow.api.wire.CallHeader
import me.ahoo.wow.api.wire.CallWire
import me.ahoo.wow.api.wire.RequestWire
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.ops.api.topology.SyncTopology
import me.ahoo.wow.ops.api.topology.TopologyAggregate
import me.ahoo.wow.ops.api.topology.TopologyCommand
import me.ahoo.wow.ops.api.topology.TopologyContext
import me.ahoo.wow.ops.api.topology.TopologyEvent
import me.ahoo.wow.ops.api.topology.TopologyPublished
import me.ahoo.wow.ops.api.topology.TopologySource
import me.ahoo.wow.ops.api.topology.TopologyStatus
import me.ahoo.wow.ops.api.topology.TopologySubscription
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spring.boot.node.TopologySyncer
import org.junit.jupiter.api.Test
import java.net.http.HttpClient
import java.time.Duration

/** Static topology sync over the internal port, snapshot query by viewers/operators, and removal by operators. */
class OpsTopologyTest {
    @Test
    fun `a service syncs its context topology over the internal port, unauthorized callers are refused, and operators remove it`() {
        startOps().use { ops ->
            val sync = SyncTopology(
                service = "eshop-ordering-service",
                version = "1.0.0",
                digest = "sha256:ordering-v1",
                syncedAt = 1_700_000_000_000L,
                context = ORDERING_CONTEXT,
            )
            val itself = ops.peerCommands(Caller.ofService(OpsNode.PEER_SERVICE, Caller.PLATFORM_TENANT))
            runBlocking { itself.wait(sync, "eshop-ordering") }

            // The public port never exposes SyncTopology (@InternalCommand).
            ops.post("/ops/topology/eshop-ordering/sync-topology", "{}", Who.OPERATOR)
                .status.assert().isEqualTo(NOT_FOUND)

            // Non-service callers on the internal port are denied (403); a relayed caller request for @InternalCommand is 404.
            val syncJson = WowJson.mapper.writeValueAsString(sync)
            ops.server.internal.post("/ops/topology/eshop-ordering/sync-topology", syncJson, Who.OPERATOR.headers)
                .assertProblem(FORBIDDEN, "wow.auth.forbidden")
            val operatorCaller = Caller.of(
                tenantId = Caller.PLATFORM_TENANT,
                subject = "alice",
                attributes = mapOf(Caller.ROLES to listOf(OpsRoles.OPERATOR)),
            )
            ops.server.internal.post(
                "/ops/topology/eshop-ordering/sync-topology",
                syncJson,
                relayedCallerHeaders(operatorCaller),
            ).status.assert().isEqualTo(NOT_FOUND)

            // Both viewer and operator read the synced topology snapshot.
            val listed = ops.post(QUERY_PATH, LIST_ALL, Who.VIEWER).assertOk().json
            val ordering = listed["list"].values().single { it["aggregateId"].asString() == "eshop-ordering" }
            ordering["state"]["service"].asString().assert().isEqualTo("eshop-ordering-service")
            ordering["state"]["status"].asString().assert().isEqualTo(TopologyStatus.ACTIVE)
            ordering["state"]["context"]["aggregates"].values().map { it["name"].asString() }
                .assert().containsExactly("order")
            ops.post(QUERY_PATH, LIST_ALL, Who.OPERATOR).assertOk()

            // Roleless, stranger and outsider callers are denied read access; unauthenticated gets 401.
            listOf(Who.ROLELESS, Who.STRANGER).forEach { reader ->
                val queryDenied = ops.post(QUERY_PATH, LIST_ALL, reader).assertProblem(FORBIDDEN, "wow.auth.forbidden")
                queryDenied.json["detail"].asString().assert().contains("ops.topology").doesNotContain("parked entry")
                val stateDenied = ops.get("/ops/topology/eshop-ordering/state", reader)
                    .assertProblem(FORBIDDEN, "wow.auth.forbidden")
                stateDenied.json["detail"].asString().assert().contains("ops.topology").doesNotContain("parked entry")
            }
            ops.post(QUERY_PATH, LIST_ALL, Who.OUTSIDER).assertProblem(FORBIDDEN, "wow.auth.forbidden")
            ops.get("/ops/topology/eshop-ordering/state", Who.OUTSIDER).assertProblem(FORBIDDEN, "wow.auth.forbidden")
            ops.post(QUERY_PATH, LIST_ALL, Who.NOBODY).assertProblem(UNAUTHORIZED, "wow.auth.unauthenticated")

            // Viewer may not remove a topology; operator may.
            ops.post("/ops/topology/eshop-ordering/remove-topology", """{"reason":"retired"}""", Who.VIEWER)
                .assertProblem(FORBIDDEN, "wow.auth.forbidden")
            ops.post("/ops/topology/eshop-ordering/remove-topology", """{"reason":"retired"}""", Who.OPERATOR)
                .assertOk()

            val state = ops.get("/ops/topology/eshop-ordering/state", Who.VIEWER).assertOk().json["state"]
            state["status"].asString().assert().isEqualTo(TopologyStatus.REMOVED)
            state["removedReason"].asString().assert().isEqualTo("retired")
        }
    }

    @Test
    @OptIn(InternalWowApi::class, WowSpi::class)
    fun `restarting a service restores a removed topology and version rollback updates back to v1 over HTTP`() {
        startOps().use { ops ->
            val v1Manifest = orderingManifest("1.0.0")
            val v2Manifest = orderingManifest("2.0.0")

            fun runSyncerOnce(manifest: Manifest, expectedStatus: String, expectedVersion: String) {
                val syncer = TopologySyncer(
                    service = "eshop-ordering-service",
                    manifest = manifest,
                    enabled = true,
                    automatic = false,
                    resolveTargets = { listOf(ops.server.internal.base) },
                    opsContext = "ops",
                    httpClient = HttpClient.newHttpClient(),
                    timeout = Duration.ofSeconds(5),
                    initialBackoff = Duration.ofMillis(50),
                    maxBackoff = Duration.ofMillis(200),
                )
                syncer.start()
                try {
                    eventually("topology $expectedStatus $expectedVersion") {
                        val answer = ops.get("/ops/topology/eshop-ordering/state", Who.VIEWER)
                        answer.status == OK &&
                            answer.json["state"]["status"].asString() == expectedStatus &&
                            answer.json["state"]["version"].asString() == expectedVersion
                    }
                } finally {
                    syncer.stop()
                }
            }

            // 1. Initial sync at v1.
            runSyncerOnce(v1Manifest, TopologyStatus.ACTIVE, "1.0.0")

            // 2. Operator removes the topology.
            ops.post("/ops/topology/eshop-ordering/remove-topology", """{"reason":"maintenance"}""", Who.OPERATOR)
                .assertOk()
            ops.get("/ops/topology/eshop-ordering/state", Who.VIEWER).assertOk().json["state"]["status"].asString()
                .assert().isEqualTo(TopologyStatus.REMOVED)

            // 3. Service restarts with the exact same v1 manifest: fresh requestId restores it to ACTIVE.
            runSyncerOnce(v1Manifest, TopologyStatus.ACTIVE, "1.0.0")

            // 4. Service upgrades to v2, then rolls back to the exact original v1 manifest.
            runSyncerOnce(v2Manifest, TopologyStatus.ACTIVE, "2.0.0")
            runSyncerOnce(v1Manifest, TopologyStatus.ACTIVE, "1.0.0")
        }
    }

    @Test
    fun `the ops server automatically syncs its own ops context topology on startup`() {
        startOps().use { ops ->
            eventually("ops context topology synced") {
                val listed = ops.post(QUERY_PATH, LIST_ALL, Who.VIEWER).assertOk().json
                listed["list"].values().any { it["aggregateId"].asString() == "ops" }
            }
            val opsState = ops.get("/ops/topology/ops/state", Who.VIEWER).assertOk().json["state"]
            opsState["service"].asString().assert().isEqualTo("ops-service")
            opsState["context"]["aggregates"].values().map { it["name"].asString() }
                .assert().containsExactly("parked", "topology")
        }
    }

    @OptIn(InternalWowApi::class)
    private fun relayedCallerHeaders(caller: Caller): Map<String, String> {
        val wire = CallWire(
            commandId = "cmd-relayed-caller",
            tenantId = Caller.PLATFORM_TENANT,
            causation = null,
            operator = caller.toOperator(),
            request = RequestWire(),
        )
        return mapOf(
            WowHeaders.SERVICE to OpsNode.PEER_SERVICE,
            WowHeaders.CALL to CallHeader.encode(WowJson.mapper.writeValueAsBytes(wire)),
        )
    }

    @OptIn(InternalWowApi::class)
    private fun orderingManifest(version: String): Manifest = Manifest(
        service = ServiceInfo("eshop-ordering-service", version),
        contexts = listOf(
            ContextManifest(
                name = "eshop-ordering",
                description = "The eShop ordering context",
                aggregates = listOf(
                    AggregateManifest(
                        name = "order",
                        state = StateManifest("#/\$defs/OrderState"),
                        commands = listOf(
                            CommandManifest(
                                name = "SubmitOrder",
                                schema = "#/\$defs/SubmitOrder",
                                creation = Creation.REQUIRED,
                                produces = listOf("OrderSubmitted"),
                                routes = listOf(RouteManifest("POST", "/eshop-ordering/order/submit-order")),
                            ),
                        ),
                        events = listOf(
                            EventManifest(name = "OrderSubmitted", revision = 1, schema = "#/\$defs/OrderSubmitted"),
                        ),
                    ),
                ),
            ),
        ),
    )

    private companion object {
        const val OK = 200
        const val UNAUTHORIZED = 401
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        const val QUERY_PATH = "/ops/topology/snapshot/query"
        const val LIST_ALL = """{"kind":"list","filter":{"op":"match-all"}}"""
        val ORDERING_CONTEXT = TopologyContext(
            name = "eshop-ordering",
            description = "The eShop ordering context",
            aggregates = listOf(
                TopologyAggregate(
                    name = "order",
                    commands = listOf(
                        TopologyCommand(
                            name = "SubmitOrder",
                            creation = "required",
                            produces = listOf("OrderSubmitted"),
                        ),
                    ),
                    events = listOf(TopologyEvent("OrderSubmitted", 1)),
                    queries = listOf("snapshot", "events"),
                ),
            ),
            subscriptions = listOf(
                TopologySubscription(
                    name = "OrderProcessSaga.onOrderSubmitted",
                    kind = "saga",
                    processor = "OrderProcessSaga",
                    function = "onOrderSubmitted",
                    source = TopologySource("eshop-ordering", listOf("order"), listOf("OrderSubmitted")),
                    derives = listOf("eshop-inventory.stock.ReserveStock"),
                ),
            ),
            published = listOf(TopologyPublished("order", "wow.eshop-ordering.order.state")),
        )
    }
}
