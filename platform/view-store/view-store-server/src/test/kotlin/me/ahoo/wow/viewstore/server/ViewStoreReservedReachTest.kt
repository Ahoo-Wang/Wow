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

package me.ahoo.wow.viewstore.server

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.wire.DevelopmentHeaders.OWNER
import me.ahoo.wow.api.wire.DevelopmentHeaders.ROLES
import me.ahoo.wow.api.wire.DevelopmentHeaders.TENANT
import me.ahoo.wow.api.wire.DevelopmentHeaders.USER
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.ops.OpsPaths
import me.ahoo.wow.http.ops.parkedRoutes
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionOptions
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spring.boot.security.DevelopmentCallerResolver
import me.ahoo.wow.viewstore.api.ViewStoreContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import tools.jackson.databind.json.JsonMapper
import java.time.Duration

/**
 * A caller that names a reserved owner (`Wow-Scope`) names a target the view store reserves, and reaches nothing more
 * (#7333): the operator's routes read no `Wow-Scope` and refuse one (#10442). The view store's callers in development,
 * behind its reserved owners, before the parked routes and the view store's authorizer, as the node wires them.
 */
@OptIn(ExperimentalWowApi::class, InternalWowApi::class, WowSpi::class)
class ViewStoreReservedReachTest {
    private val ledger = InMemoryFailureLedger()
    private val failing = Subscription(NAME, SubscriptionFilter(ViewStoreContext.NAME)) { error("${it.ref.id} fails") }
    private val owner = SubscriptionRuntime(
        CheckpointGroup.of(LeaseGroup.of("", "group")),
        InMemoryEventLog(partitions = 2),
        InMemoryCheckpointStore(),
        ledger,
        listOf(failing),
        // Disable automatic parked retries so parkedScan cannot resolve and remove test entries against the empty log.
        SubscriptionOptions(parked = ParkedRetryOptions(ParkedRetrySpec.of(maxRetries = 0))),
    )
    private val client = WebTestClient.bindToRouterFunction(
        parkedRoutes(
            ParkedOps.of(listOf(owner)),
            Manifest(service = ServiceInfo("view-store-service")),
            ViewStoreAuthorizer(),
            ReservedScopeCallers(DevelopmentCallerResolver()),
        ) { _, _ -> null },
    ).configureClient().responseTimeout(Duration.ofSeconds(30)).build()

    @AfterEach
    fun stop(): Unit = runBlocking { owner.stop() }

    private fun park(tenant: String, id: String): Unit = runBlocking {
        val subscription = SubscriptionId(ViewStoreContext.NAME, NAME)
        ParkedAggregates(ledger).park(ParkedAggregate(subscription, VIEW.ref(tenant, id), 0, 1, "failed", 1L))
    }

    private fun post(action: String, body: String, caller: Map<String, String> = SYSTEM_WRITER) = client.post()
        .uri("${OpsPaths.PARKED}/$action")
        .headers { headers -> caller.forEach { (name, value) -> headers.add(name, value) } }
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(body)
        .exchange()
        .expectBody(String::class.java)
        .returnResult()

    private fun entry(tenant: String, id: String) =
        """{"subscription":"${ViewStoreContext.NAME}.$NAME","context":"${ViewStoreContext.NAME}","aggregate":"view",""" +
            """"tenantId":"$tenant","id":"$id"}"""

    @Test
    fun `a system writer should list and act on the entries of its own tenant alone, naming the system views or not`() {
        park(Caller.PLATFORM_TENANT, "v-platform")
        park("acme", "v-acme")
        runBlocking { owner.start(setOf(0, 1)) }
        val listed = post(OpsPaths.LIST, """{"subscription":"${ViewStoreContext.NAME}.$NAME"}""")
        listed.status.value().assert().describedAs(listed.responseBody).isEqualTo(200)
        val entries = JsonMapper.builder().build().readTree(listed.responseBody)["entries"].values()
        entries.map { it["aggregate"]["tenantId"].asString() }.assert().containsExactly(Caller.PLATFORM_TENANT)
        // Another tenant's entry is one it does not see: as any caller of its tenant, it is told none is parked.
        post(OpsPaths.RETRY, entry("acme", "v-acme")).status.value().assert().isEqualTo(404)
        post(OpsPaths.ENTRY, entry(Caller.PLATFORM_TENANT, "v-platform")).status.value().assert().isEqualTo(200)
        listOf(
            OpsPaths.LIST to "{}",
            OpsPaths.RETRY to entry("acme", "v-acme"),
            OpsPaths.ENTRY to entry(Caller.PLATFORM_TENANT, "v-platform"),
        ).forEach { (action, body) ->
            val refused = post(action, body, SYSTEM_WRITER + SYSTEM_VIEWS)
            refused.status.value().assert().describedAs(action).isEqualTo(400)
            refused.responseBody.assert().contains("wow.request.malformed")
        }
    }

    @Test
    fun `a caller of one tenant should not read the node's subscriptions, naming a reserved owner or not`() {
        startViewStore("wow.http.ops.enabled" to true).use { store ->
            val alice = Who.user("alice")
            store.get(OpsPaths.SUBSCRIPTIONS, alice.shared).assertProblem(400, "wow.request.malformed")
            store.get(OpsPaths.SUBSCRIPTIONS, alice).assertProblem(403, "wow.auth.forbidden")
            val admin = Who.user("admin", Caller.PLATFORM_TENANT, ViewStoreRoles.SYSTEM_WRITER)
            store.get(OpsPaths.SUBSCRIPTIONS, admin.system).assertProblem(400, "wow.request.malformed")
            store.get(OpsPaths.SUBSCRIPTIONS, admin).assertProblem(403, "wow.auth.forbidden")
        }
    }

    @Test
    fun `a caller of another tenant naming the system views should read none of the platform's dataset wording`() {
        // The dataset wording is its tenant's: the reserved system target names the owner (system), which a type of
        // its tenant checks nothing of, so it opens none of (platform)'s wording to a caller of another (#8059, #8454).
        startViewStore().use { store ->
            val alice = Who.user("alice", "acme")
            store.post(WORDING_QUERY, LIST, alice.system).assertProblem(403, "wow.auth.forbidden")
            store.get(WORDING_STATE, alice.system).assertProblem(403, "wow.auth.forbidden")
            // A caller of the platform tenant reads its own tenant's wording under the same target.
            store.post(WORDING_QUERY, LIST, Who.user("admin", Caller.PLATFORM_TENANT).system).assertOk()
        }
    }

    private companion object {
        const val NAME = "ViewAudienceSaga.onAudienceChanged"
        const val WORDING_QUERY = "/view-store/dataset_wording/snapshot/query"
        const val WORDING_STATE = "/view-store/dataset_wording/w-1/state"
        const val LIST = """{"kind":"list","filter":{"op":"match-all"}}"""
        val VIEW = AggregateType(ViewStoreContext.NAME, "view")

        /** The platform's system writer. */
        val SYSTEM_WRITER = mapOf(
            USER to "admin",
            OWNER to "admin",
            TENANT to Caller.PLATFORM_TENANT,
            ROLES to ViewStoreRoles.SYSTEM_WRITER,
        )

        /** What names the system views, as the view store's console does. */
        val SYSTEM_VIEWS = mapOf(
            WowHeaders.SCOPE to """tenant="${Caller.PLATFORM_TENANT}", owner="${ViewStoreContext.SYSTEM_OWNER_ID}"""",
        )
    }
}
