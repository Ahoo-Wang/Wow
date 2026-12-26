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

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.wait
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.wire.CallHeader
import me.ahoo.wow.api.wire.CallWire
import me.ahoo.wow.api.wire.RequestWire
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestTree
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
import me.ahoo.wow.ops.server.topology.TopologyReadFailure
import me.ahoo.wow.ops.server.topology.TopologyReader
import me.ahoo.wow.ops.testing.FastTopologyPolling
import me.ahoo.wow.ops.testing.OrderingPeerServer
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.test.server.wowServer
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds

/**
 * Static topology pull from peer Manifests over internal HTTP, in-memory freshness on `GET /ops/topology-reads`,
 * `opsTopology` health transitions, snapshot query authorization, and removal by operators.
 */
@OptIn(InternalWowApi::class)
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

            // Both viewer and operator read the synced topology snapshot and freshness route.
            val listed = ops.post(QUERY_PATH, LIST_ALL, Who.VIEWER).assertOk().json
            val ordering = listed["list"].values().single { it["aggregateId"].asString() == "eshop-ordering" }
            ordering["state"]["service"].asString().assert().isEqualTo("eshop-ordering-service")
            ordering["state"]["status"].asString().assert().isEqualTo(TopologyStatus.ACTIVE)
            ordering["state"]["context"]["aggregates"].values().map { it["name"].asString() }
                .assert().containsExactly("order")
            ops.post(QUERY_PATH, LIST_ALL, Who.OPERATOR).assertOk()
            ops.get(READS_PATH, Who.VIEWER).assertOk()
            ops.get(READS_PATH, Who.OPERATOR).assertOk()

            // Roleless, stranger and outsider callers are denied read access; unauthenticated gets 401.
            listOf(Who.ROLELESS, Who.STRANGER).forEach { reader ->
                val queryDenied = ops.post(QUERY_PATH, LIST_ALL, reader).assertProblem(FORBIDDEN, "wow.auth.forbidden")
                queryDenied.json["detail"].asString().assert().contains("ops.topology").doesNotContain("parked entry")
                val stateDenied = ops.get("/ops/topology/eshop-ordering/state", reader)
                    .assertProblem(FORBIDDEN, "wow.auth.forbidden")
                stateDenied.json["detail"].asString().assert().contains("ops.topology").doesNotContain("parked entry")
                ops.get(READS_PATH, reader).assertProblem(FORBIDDEN, "wow.auth.forbidden")
            }
            ops.post(QUERY_PATH, LIST_ALL, Who.OUTSIDER).assertProblem(FORBIDDEN, "wow.auth.forbidden")
            ops.get("/ops/topology/eshop-ordering/state", Who.OUTSIDER).assertProblem(FORBIDDEN, "wow.auth.forbidden")
            ops.get(READS_PATH, Who.OUTSIDER).assertProblem(FORBIDDEN, "wow.auth.forbidden")
            ops.post(QUERY_PATH, LIST_ALL, Who.NOBODY).assertProblem(UNAUTHORIZED, "wow.auth.unauthenticated")
            ops.get(READS_PATH, Who.NOBODY).assertProblem(UNAUTHORIZED, "wow.auth.unauthenticated")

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

    private fun startManifestPeer(
        peerUp: AtomicBoolean,
        seenServices: MutableList<String>,
        manifestBytes: ByteArray,
    ): HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/wow/manifest") { exchange ->
            exchange.requestHeaders.getFirst(WowHeaders.SERVICE)?.let { seenServices += it }
            if (!peerUp.get()) {
                exchange.sendResponseHeaders(503, -1)
                exchange.close()
            } else {
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(OK, manifestBytes.size.toLong())
                exchange.responseBody.use { it.write(manifestBytes) }
            }
        }
        start()
    }

    @Test
    @OptIn(InternalWowApi::class)
    fun `ops starts while a listed peer is down, reports DEGRADED, and pulls its Manifest once it answers over HTTP`() {
        val peerUp = AtomicBoolean(false)
        val seenServices = CopyOnWriteArrayList<String>()
        val manifestBytes = WowJson.mapper.writeValueAsBytes(ManifestTree.write(orderingManifest("1.0.0")))
        val peer = startManifestPeer(peerUp, seenServices, manifestBytes)
        try {
            startOps(
                "wow.peers.eshop-ordering.contract" to "manifest",
                "wow.peers.eshop-ordering.url" to "http://127.0.0.1:${peer.address.port}",
                "management.endpoint.health.show-details" to "always",
                sources = listOf(FastTopologyPolling::class.java),
            ).use { ops ->
                // Ops started cleanly while the peer was down: readiness stays UP, opsTopology reports DEGRADED.
                eventually("peer failure reported in topology-reads and health") {
                    val reads = ops.get(READS_PATH, Who.VIEWER).assertOk().json["contexts"].values()
                    val ordering = reads.firstOrNull { it["context"].asString() == "eshop-ordering" }
                    val own = reads.firstOrNull { it["context"].asString() == "ops" }
                    ordering != null &&
                        ordering["failure"].asString() == TopologyReadFailure.UNREACHABLE &&
                        ordering["lastReadAt"].isNull &&
                        own != null &&
                        !own["lastReadAt"].isNull
                }
                val degradedHealth = ops.server.http.get("/actuator/health").json
                degradedHealth["components"]["opsTopology"]["status"].asString().assert().isEqualTo("DEGRADED")
                degradedHealth["components"]["opsTopology"]["details"]["failing"].values().map { it.asString() }
                    .assert().containsExactly("eshop-ordering")
                ops.server.http.get("/actuator/health/readiness").assertOk()
                    .json["status"].asString().assert().isEqualTo("UP")

                // Bring the peer up: ops pulls GET /wow/manifest as ops-service and records eshop-ordering with zero push.
                peerUp.set(true)
                eventually("peer topology pulled over HTTP and health recovered") {
                    val stateResp = ops.get("/ops/topology/eshop-ordering/state", Who.VIEWER)
                    val reads = ops.get(READS_PATH, Who.VIEWER).assertOk().json["contexts"].values()
                    val ordering = reads.firstOrNull { it["context"].asString() == "eshop-ordering" }
                    stateResp.status == OK &&
                        stateResp.json["state"]["version"].asString() == "1.0.0" &&
                        ordering != null &&
                        ordering["failure"].isNull &&
                        !ordering["lastReadAt"].isNull
                }
                seenServices.assert().contains("ops-service")
                val recoveredHealth = ops.server.http.get("/actuator/health").json
                recoveredHealth["components"]["opsTopology"]["status"].asString().assert().isEqualTo("UP")
            }
        } finally {
            peer.stop(0)
        }
    }

    @Test
    fun `production opsTopologyReader bean pulls a real started Wow node's Manifest from its internal port`() {
        wowServer(
            OrderingPeerServer::class.java,
            listOf("dev"),
            mapOf("wow.log.partitions" to 2),
        ).use { peer ->
            // Real Wow internal port requires Wow-Service; a request without it is refused with 403.
            peer.internal.get("/wow/manifest").status.assert().isEqualTo(FORBIDDEN)
            startOps(
                "wow.peers.eshop-ordering.contract" to "manifest",
                "wow.peers.eshop-ordering.url" to peer.internal.base.toString(),
                "management.endpoint.health.show-details" to "always",
            ).use { ops ->
                eventually("production opsTopologyReader pulled real Wow peer Manifest") {
                    val stateResp = ops.get("/ops/topology/eshop-ordering/state", Who.VIEWER)
                    val reads = ops.get(READS_PATH, Who.VIEWER).assertOk().json["contexts"].values()
                    val ordering = reads.firstOrNull { it["context"].asString() == "eshop-ordering" }
                    stateResp.status == OK &&
                        stateResp.json["state"]["service"].asString() == "ops-service" &&
                        stateResp.json["state"]["version"].asString() == "1.0.0" &&
                        stateResp.json["state"]["context"]["description"].asString() == "The eShop ordering context" &&
                        ordering != null &&
                        ordering["failure"].isNull &&
                        !ordering["lastReadAt"].isNull
                }
                val health = ops.server.http.get("/actuator/health").json
                health["components"]["opsTopology"]["status"].asString().assert().isEqualTo("UP")
            }
        }
    }

    @Test
    fun `two readers produce one event, a failing peer keeps its last topology, and version rollback restores v1`() {
        startOps().use { ops ->
            val v1Manifest = orderingManifest("1.0.0")
            val v2Manifest = orderingManifest("2.0.0")
            val current = AtomicReference<() -> Manifest> { v1Manifest }
            val caller = Caller.ofService("ops-service", Caller.PLATFORM_TENANT)
            val commands = ops.context.getBean(CommandClient::class.java)

            fun newReader(): TopologyReader = TopologyReader(
                ownManifest = { Manifest(contexts = emptyList()) },
                peerContexts = { setOf("eshop-ordering") },
                readPeer = { current.get().invoke() },
                sync = { context, command ->
                    val result = commands.of(caller).wait(command, context) { wait(WaitPlan.SNAPSHOT) }
                    check(result.status == CommandResult.Status.SUCCEEDED)
                },
                launch = { _, _ -> Job() },
                interval = 0.milliseconds,
                retryInterval = 0.milliseconds,
            )

            val readerA = newReader()
            val readerB = newReader()
            readerA.start()
            readerB.start()
            try {
                // 1. Two ops readers read the same v1 Manifest twice -> single event (version == 1).
                runBlocking {
                    readerA.runRound()
                    readerB.runRound()
                    readerA.runRound()
                }
                val afterDup = ops.get("/ops/topology/eshop-ordering/state", Who.VIEWER).assertOk().json
                afterDup["version"].asInt().assert().isEqualTo(1)
                afterDup["state"]["version"].asString().assert().isEqualTo("1.0.0")
                val firstReadAt = checkNotNull(readerA.reads().contexts.single().lastReadAt)

                // 2. Peer stops answering: topology stays ACTIVE, health reports DEGRADED, lastReadAt is preserved.
                current.set { throw IOException("peer unreachable") }
                runBlocking { readerA.runRound() }
                ops.get("/ops/topology/eshop-ordering/state", Who.VIEWER).assertOk()
                    .json["state"]["status"].asString().assert().isEqualTo(TopologyStatus.ACTIVE)
                readerA.health().status.assert().isEqualTo(TopologyReader.DEGRADED)
                readerA.health().details["failing"].assert().isEqualTo(listOf("eshop-ordering"))
                readerA.reads().contexts.single().let {
                    it.lastReadAt.assert().isEqualTo(firstReadAt)
                    it.failure.assert().isEqualTo(TopologyReadFailure.UNREACHABLE)
                }

                // 3. Operator removes the topology; peer comes back at v1 -> restores ACTIVE and clears failure.
                ops.post("/ops/topology/eshop-ordering/remove-topology", """{"reason":"maintenance"}""", Who.OPERATOR)
                    .assertOk()
                ops.get("/ops/topology/eshop-ordering/state", Who.VIEWER).assertOk()
                    .json["state"]["status"].asString().assert().isEqualTo(TopologyStatus.REMOVED)
                current.set { v1Manifest }
                runBlocking { readerA.runRound() }
                ops.get("/ops/topology/eshop-ordering/state", Who.VIEWER).assertOk()
                    .json["state"]["status"].asString().assert().isEqualTo(TopologyStatus.ACTIVE)
                readerA.health().status.assert().isEqualTo(org.springframework.boot.health.contributor.Status.UP)
                readerA.reads().contexts.single().failure.assert().isNull()

                // 4. Peer upgrades to v2, then rolls back to v1.
                current.set { v2Manifest }
                runBlocking { readerA.runRound() }
                ops.get("/ops/topology/eshop-ordering/state", Who.VIEWER).assertOk()
                    .json["state"]["version"].asString().assert().isEqualTo("2.0.0")
                current.set { v1Manifest }
                runBlocking { readerA.runRound() }
                ops.get("/ops/topology/eshop-ordering/state", Who.VIEWER).assertOk()
                    .json["state"]["version"].asString().assert().isEqualTo("1.0.0")
            } finally {
                readerA.stop()
                readerB.stop()
            }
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
            opsState["context"]["published"].isEmpty.assert().isTrue()
            eventually("ops freshness recorded") {
                val reads = ops.get(READS_PATH, Who.VIEWER).assertOk().json["contexts"].values()
                reads.any { it["context"].asString() == "ops" && !it["lastReadAt"].isNull && it["failure"].isNull }
            }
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
        const val READS_PATH = "/ops/topology-reads"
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
