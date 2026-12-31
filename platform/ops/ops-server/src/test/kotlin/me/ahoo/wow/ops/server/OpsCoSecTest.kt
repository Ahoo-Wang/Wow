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
import me.ahoo.cosec.testkit.IdentityHeader
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.wait
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.wire.CallHeader
import me.ahoo.wow.api.wire.CallWire
import me.ahoo.wow.api.wire.RequestWire
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.cosec.CoSecCallerResolver
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.ops.api.parked.EntryAggregate
import me.ahoo.wow.ops.api.parked.EntryRetrySpec
import me.ahoo.wow.ops.api.parked.ParkedEntry
import me.ahoo.wow.ops.api.parked.ParkedStatus
import me.ahoo.wow.ops.api.topology.SyncTopology
import me.ahoo.wow.ops.api.topology.TopologyContext
import me.ahoo.wow.ops.api.topology.TopologyStatus
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spring.boot.security.CoSecRouteMapAutoConfiguration
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.autoconfigure.AutoConfiguration

/**
 * The ops service in its production shape, the `cosec` profile, end to end over HTTP: behind the CoSec
 * gateway, which verified each request's credential and forwards the identity it verified in `CoSec-Identity`, CoSec's
 * gateway mode reads it and the operator is its principal. A request without an identity is answered 401; a viewer
 * reads the entries and may not act on them; an operator's retry goes to the owning context under the operator's name.
 */
@OptIn(InternalWowApi::class) // reads the ledger's commands on their topic (CommandWire)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OpsCoSecTest {
    private val ops: OpsNode = startOps(
        profiles = listOf("cosec"),
    )

    @AfterAll
    fun closeOps() {
        ops.close()
    }

    /**
     * [id] of [tenant], CoSec's platform tenant by default, with [roles], as the CoSec gateway forwards it after
     * verifying its credential: the service holds no secret and verifies nothing, it believes the header.
     */
    private fun signedIn(id: String, vararg roles: String, tenant: String = Caller.PLATFORM_TENANT): Who =
        Who(mapOf(IdentityHeader.NAME to IdentityHeader.forSubject(id, tenant = tenant, roles = roles.toSet())))

    private fun entry(context: String, id: String): ParkedEntry = WowJson.mapper.convertValue(
        // A ledger entry is a wire record whose constructor is Wow's own (decision D216): read it from its JSON.
        mapOf(
            "service" to "$context-service",
            "context" to context,
            "subscription" to SAGA,
            "aggregate" to EntryAggregate(context, "payment", Caller.DEFAULT_TENANT, id),
            "parkingId" to OpsContract.PARKING,
            "fromVersion" to 2,
            "fromPosition" to null,
            "reason" to "The gateway is unreachable.",
            "failedAt" to FAILED_AT,
            "retries" to 3,
            "retrySpec" to EntryRetrySpec(3, "PT1M", "PT2M"),
            "status" to ParkedStatus.EXHAUSTED,
            "recordedAt" to FAILED_AT + 1,
        ),
        ParkedEntry::class.java,
    )

    @Test
    @OptIn(ExperimentalWowApi::class) // wow-cosec is experimental in 10.0
    fun `the caller should be CoSec's`() {
        ops.context.getBean(CallerResolver::class.java).assert().isInstanceOf(CoSecCallerResolver::class.java)
    }

    @Test
    @OptIn(ExperimentalWowApi::class) // wow-cosec is experimental in 10.0
    fun `the Manifest's route map should be ordered before configurations CoSec's starter has`() {
        // The host names CoSec's pipeline configuration by its class name, which a CoSec release may move: a name of
        // no class orders nothing, and CoSec's own empty route map would win where CoSec decides itself.
        val order = CoSecRouteMapAutoConfiguration::class.java.getAnnotation(AutoConfiguration::class.java)
        order.beforeName.assert().isNotEmpty()
        order.beforeName.forEach { name -> Class.forName(name).name.assert().isEqualTo(name) }
    }

    @Test
    fun `the deployment's probes should answer without an identity (R3-H)`() {
        eventually("ready") { ops.get("/actuator/health/readiness", Who.NOBODY).status == OK }
        ops.get("/actuator/health/liveness", Who.NOBODY).status.assert().isEqualTo(OK)
    }

    /**
     * CoSec's gateway mode, which the host sets from `wow.cosec.mode`, raises the server's header limit to 16 KB, room
     * for the identity the gateway forwards (`IDN-43`, CoSec 8.0.0-rc.1), and the refusal past it names that limit.
     */
    @Test
    fun `headers past Spring Boot's 8 KB should be served, as CoSec derives 16 KB here, and a 431 names that limit`() {
        ops.get("/actuator/health/liveness", Who(mapOf("X-Pad" to "a".repeat(12_000)))).status.assert().isEqualTo(OK)
        val past = ops.get("/actuator/health/liveness", Who(mapOf("X-Pad" to "a".repeat(17_000))))
        past.status.assert().isEqualTo(HEADERS_TOO_LARGE)
        past.json["detail"].asString().assert().contains("16384 bytes (server.max-http-request-header-size)")
    }

    @Test
    fun `a signed-in operator should read an entry and retry it, which goes to the owning context in its name`() {
        val id = ops.publish(entry("shop-retry", "p-1"))
        val operator = signedIn("alice", OpsRoles.OPERATOR)
        eventually("$id recorded") { ops.get("/ops/parked/$id/state", operator).status == OK }
        ops.get("/ops/parked/$id/state", operator).assertOk().json["state"]["status"].asString().assert()
            .isEqualTo(ParkedStatus.EXHAUSTED)

        ops.post("/ops/parked/$id/retry", """{"reason":"The gateway is back."}""", operator).assertOk()
        eventually("the retry sent to shop-retry") { ops.ledgerCommands("shop-retry").isNotEmpty() }
        val retry = ops.ledgerCommands("shop-retry").single()
        retry.type.assert().isEqualTo(Ledger.RETRY_PARKED)
        retry.operator!!.id.assert().isEqualTo("alice")
    }

    @Test
    fun `a viewer should read the entries and may not act on them`() {
        val id = ops.publish(entry("shop-viewer", "p-1"))
        val viewer = signedIn("victor", OpsRoles.VIEWER)
        eventually("$id recorded") { ops.get("/ops/parked/$id/state", viewer).status == OK }
        ops.post("/ops/parked/$id/skip", OpsContract.NAMED, viewer).assertProblem(FORBIDDEN, "wow.auth.forbidden")
    }

    @Test
    fun `a principal with neither ops role should read nothing, refused as forbidden (UI-1)`() {
        val id = ops.publish(entry("shop-roleless", "p-1"))
        val operator = signedIn("alice", OpsRoles.OPERATOR)
        eventually("$id recorded") { ops.get("/ops/parked/$id/state", operator).status == OK }
        val everything = """{"op":"match-all"}"""
        val history = """{"kind":"list","filter":{"op":"eq","field":"aggregateId","value":"$id"}}"""
        // A principal with no role, and one with a role of another service: owner-level callers, whose owner does not
        // restrict an entry of their tenant (the entries are the tenant's, Ownership.TENANT).
        listOf(signedIn("nobody"), signedIn("stranger", "someone.else")).forEach { reader ->
            ops.post(QUERY, """{"kind":"count","filter":$everything}""", reader)
                .assertProblem(FORBIDDEN, "wow.auth.forbidden")
            ops.post(QUERY, """{"kind":"list","filter":$everything}""", reader)
                .assertProblem(FORBIDDEN, "wow.auth.forbidden")
            ops.post("/ops/parked/events/query", history, reader).assertProblem(FORBIDDEN, "wow.auth.forbidden")
            ops.get("/ops/parked/$id/state", reader).assertProblem(FORBIDDEN, "wow.auth.forbidden")
            ops.get("/ops/parked/$id/state/trace", reader).assertProblem(FORBIDDEN, "wow.auth.forbidden")
        }
        // A viewer reads them, as the operator did.
        ops.post(QUERY, """{"kind":"count","filter":$everything}""", signedIn("victor", OpsRoles.VIEWER)).assertOk()
        ops.get("/ops/parked/$id/state", signedIn("victor", OpsRoles.VIEWER)).assertOk()
    }

    @Test
    fun `an ops role held in another tenant than the platform's should be refused before anything is read (#7510)`() {
        val id = ops.publish(entry("shop-tenant-roles", "p-1"))
        val operator = signedIn("alice", OpsRoles.OPERATOR)
        eventually("$id recorded") { ops.get("/ops/parked/$id/state", operator).status == OK }
        // A role administrator of CoSec's default tenant gave its principals the ops roles: platform roles, which count
        // only for a caller of the platform's tenant, where every tenant's entries are.
        listOf(
            signedIn("olga", OpsRoles.OPERATOR, tenant = Caller.DEFAULT_TENANT),
            signedIn("vera", OpsRoles.VIEWER, tenant = Caller.DEFAULT_TENANT),
        ).forEach { outsider ->
            ops.post(QUERY, """{"kind":"count","filter":{"op":"match-all"}}""", outsider)
                .assertProblem(FORBIDDEN, "wow.auth.forbidden")
            ops.get("/ops/parked/$id/state", outsider).assertProblem(FORBIDDEN, "wow.auth.forbidden")
            ops.post("/ops/parked/$id/retry", "{}", outsider).assertProblem(FORBIDDEN, "wow.auth.forbidden")
        }
        ops.ledgerCommands("shop-tenant-roles").assert().isEmpty()
    }

    @Test
    fun `a request without an identity should be answered 401`() {
        val id = ops.publish(entry("shop-anonymous", "p-1"))
        val operator = signedIn("alice", OpsRoles.OPERATOR)
        eventually("$id recorded") { ops.get("/ops/parked/$id/state", operator).status == OK }
        ops.get("/ops/parked/$id/state", Who.NOBODY).assertProblem(UNAUTHORIZED, "wow.auth.unauthenticated")
        ops.post("/ops/parked/$id/retry", "{}", Who.NOBODY).assertProblem(UNAUTHORIZED, "wow.auth.unauthenticated")
        // Nor do the identity headers of a local run name anyone here.
        ops.post("/ops/parked/$id/retry", "{}", Who.OPERATOR).assertProblem(UNAUTHORIZED, "wow.auth.unauthenticated")
        ops.ledgerCommands("shop-anonymous").assert().isEmpty()
    }

    @Test
    fun `a service syncs topology over the internal port while viewers read and operators remove under cosec`() {
        val contextName = "shop-cosec-topology"
        val sync = SyncTopology(
            service = "shop-service",
            version = "1.0.0",
            digest = "sha256:cosec-v1",
            syncedAt = FAILED_AT,
            context = TopologyContext(name = contextName),
        )
        val serviceClient = ops.peerCommands(Caller.ofService(OpsNode.PEER_SERVICE, Caller.PLATFORM_TENANT))
        runBlocking { serviceClient.wait(sync, contextName) }

        // A non-service caller on the internal port is refused (403); a relayed caller request for @InternalCommand is 404.
        val viewer = signedIn("victor", OpsRoles.VIEWER)
        val operator = signedIn("alice", OpsRoles.OPERATOR)
        val syncJson = WowJson.mapper.writeValueAsString(sync)
        ops.server.internal.post("/ops/topology/$contextName/sync-topology", syncJson, operator.headers)
            .assertProblem(FORBIDDEN, "wow.auth.forbidden")
        val relayedWire = CallWire(
            commandId = "cmd-cosec-relayed-caller",
            tenantId = Caller.PLATFORM_TENANT,
            causation = null,
            operator = Caller.of(
                tenantId = Caller.PLATFORM_TENANT,
                subject = "alice",
                attributes = mapOf(Caller.ROLES to listOf(OpsRoles.OPERATOR)),
            ).toOperator(),
            request = RequestWire(),
        )
        ops.server.internal.post(
            "/ops/topology/$contextName/sync-topology",
            syncJson,
            mapOf(
                WowHeaders.SERVICE to OpsNode.PEER_SERVICE,
                WowHeaders.CALL to CallHeader.encode(WowJson.mapper.writeValueAsBytes(relayedWire)),
            ),
        ).status.assert().isEqualTo(NOT_FOUND)
        val listAll = """{"kind":"list","filter":{"op":"match-all"}}"""

        // Viewer and operator read topology snapshots and state.
        ops.post(TOPOLOGY_QUERY, listAll, viewer).assertOk().ids.assert().contains(contextName)
        ops.get("/ops/topology/$contextName/state", viewer).assertOk().json["state"]["status"].asString()
            .assert().isEqualTo(TopologyStatus.ACTIVE)
        ops.post(TOPOLOGY_QUERY, listAll, operator).assertOk()

        // Roleless, stranger and outsider callers are denied; unauthenticated gets 401.
        listOf(
            signedIn("nobody"),
            signedIn("stranger", "someone.else"),
            signedIn("olga", OpsRoles.OPERATOR, tenant = Caller.DEFAULT_TENANT),
        ).forEach { outsider ->
            ops.post(TOPOLOGY_QUERY, listAll, outsider).assertProblem(FORBIDDEN, "wow.auth.forbidden")
            ops.get("/ops/topology/$contextName/state", outsider).assertProblem(FORBIDDEN, "wow.auth.forbidden")
        }
        ops.post(TOPOLOGY_QUERY, listAll, Who.NOBODY).assertProblem(UNAUTHORIZED, "wow.auth.unauthenticated")

        // Viewer may not remove topology; operator may.
        ops.post("/ops/topology/$contextName/remove-topology", """{"reason":"retired"}""", viewer)
            .assertProblem(FORBIDDEN, "wow.auth.forbidden")
        ops.post("/ops/topology/$contextName/remove-topology", """{"reason":"retired"}""", operator).assertOk()
        ops.get("/ops/topology/$contextName/state", viewer).assertOk().json["state"]["status"].asString()
            .assert().isEqualTo(TopologyStatus.REMOVED)
    }

    @Test
    fun `ops viewer and operator read subscriptions under cosec while non-ops cross-scope callers are refused`() {
        val viewer = signedIn("victor", OpsRoles.VIEWER)
        val operator = signedIn("alice", OpsRoles.OPERATOR)
        ops.get("/wow/ops/subscriptions", viewer).assertOk()
        ops.get("/wow/ops/subscriptions", operator).assertOk()

        // Unauthenticated, roleless, stranger, and cross-tenant ops roles are refused.
        ops.get("/wow/ops/subscriptions", Who.NOBODY).assertProblem(UNAUTHORIZED, "wow.auth.unauthenticated")
        listOf(
            signedIn("nobody"),
            signedIn("stranger", "someone.else"),
            signedIn("olga", OpsRoles.OPERATOR, tenant = Caller.DEFAULT_TENANT),
        ).forEach { caller ->
            ops.get("/wow/ops/subscriptions", caller).assertProblem(FORBIDDEN, "wow.auth.forbidden")
        }

        // Cross-scope on ops.viewer does not grant operator-only whole-service actions: the edge lets the viewer past, and
        // the role refuses it. The operator gets as far as the job, which there is none of.
        val runJob = """{"context":"ops","job":"NoSuchJob"}"""
        val fireTimer = """{"context":"ops","aggregate":"parked","id":"p-1","key":"none"}"""
        mapOf("run-job" to runJob, "fire-timer" to fireTimer).forEach { (action, body) ->
            ops.post("/wow/ops/schedules/$action", body, viewer).assertProblem(FORBIDDEN, "wow.auth.forbidden")
                .json["detail"].asString().assert().describedAs(action).contains("it needs ${OpsRoles.OPERATOR}")
        }
        ops.post("/wow/ops/schedules/run-job", runJob, operator).status.assert().isEqualTo(NOT_FOUND)

        // A non-ops cross-scope caller must still be refused on GET /wow/ops/subscriptions.
        startOps(
            "wow.cosec.cross-scope.roles" to "ops.operator, ops.viewer, auditor",
            profiles = listOf("cosec"),
        ).use { extraCrossScopeOps ->
            extraCrossScopeOps.get("/wow/ops/subscriptions", signedIn("auditor-1", "auditor"))
                .assertProblem(FORBIDDEN, "wow.auth.forbidden")
            extraCrossScopeOps.get("/wow/ops/subscriptions", viewer).assertOk()
        }
    }

    private companion object {
        const val QUERY = "/ops/parked/snapshot/query"
        const val TOPOLOGY_QUERY = "/ops/topology/snapshot/query"
        const val SAGA = "PaymentSaga.onOrderPlaced"
        const val FAILED_AT = 1_700_000_000_000L
        const val OK = 200
        const val UNAUTHORIZED = 401
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        const val HEADERS_TOO_LARGE = 431
    }
}
