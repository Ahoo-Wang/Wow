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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.wire.DevelopmentHeaders
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.cosec.CoSecIdentity
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.caller.PublicCallers
import me.ahoo.wow.http.problem.GlobalErrors
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.viewstore.api.ViewStoreContext
import me.ahoo.wow.viewstore.domain.view.ViewConfigs
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.server.RouterFunctions
import org.springframework.web.server.handler.ExceptionHandlingWebHandler
import tools.jackson.databind.JsonNode
import java.time.Duration

/**
 * Authoritative `GET /view-store/capabilities` endpoint: verifies 1:1 `ViewPermissions` capability derivation across
 * anonymous, viewer/ownerless, member, shared-editor, and platform admin callers, configured HTTP limits, cache
 * headers, and CoSec authentication / platform-role enforcement.
 */
class ViewStoreCapabilitiesTest {
    @Test
    fun `capabilities should reflect anonymous, member, shared-editor, and platform admin roles with private no-cache`() {
        startViewStore().use { store ->
            // Anonymous caller in dev mode (no user/owner, no roles): available but strictly read-only.
            val anonymous = store.get(CAPABILITIES, Who.ANONYMOUS).assertOk()
            anonymous.header(HttpHeaders.CACHE_CONTROL).assert().contains("private").contains("no-cache")
            anonymous.json.assertCapabilities(
                personal = false,
                shared = false,
                system = false,
                changeAudience = false,
                preferences = false,
                datasetWording = false,
            )

            // Signed-in member without writer roles: personal views & own preferences only.
            store.get(CAPABILITIES, Who.user("alice")).assertOk().json.assertCapabilities(
                personal = true,
                shared = false,
                system = false,
                changeAudience = false,
                preferences = true,
                datasetWording = false,
            )

            // Shared editor: personal + shared + changeAudience + preferences + dataset wording.
            store.get(CAPABILITIES, Who.user("carol", null, ViewStoreRoles.SHARED_WRITER)).assertOk().json
                .assertCapabilities(
                    personal = true,
                    shared = true,
                    system = false,
                    changeAudience = true,
                    preferences = true,
                    datasetWording = true,
                )

            // Platform system writer without shared-writer role: personal + system views only.
            store.get(
                CAPABILITIES,
                Who.user("sys", ViewStoreContext.SYSTEM_TENANT_ID, ViewStoreRoles.SYSTEM_WRITER),
            ).assertOk().json.assertCapabilities(
                personal = true,
                shared = false,
                system = true,
                changeAudience = false,
                preferences = true,
                datasetWording = false,
            )

            // Platform admin with both writer roles: every capability enabled.
            val admin = Who.user(
                "admin",
                ViewStoreContext.SYSTEM_TENANT_ID,
                ViewStoreRoles.SHARED_WRITER,
                ViewStoreRoles.SYSTEM_WRITER,
            )
            store.get(CAPABILITIES, admin).assertOk().json.assertCapabilities(
                personal = true,
                shared = true,
                system = true,
                changeAudience = true,
                preferences = true,
                datasetWording = true,
            )
        }
    }

    @Test
    fun `capabilities should restrict ownerless, app-less, cross-tenant platform-role, and reserved-subject callers`() {
        startViewStore().use { store ->
            // Viewer without an owner (tenant-level principal without writer roles) is read-only.
            val ownerlessViewer = Who(
                mapOf(
                    DevelopmentHeaders.USER to "viewer",
                    DevelopmentHeaders.APP to Who.APP,
                ),
            )
            store.get(CAPABILITIES, ownerlessViewer).assertOk().json.assertCapabilities(
                personal = false,
                shared = false,
                system = false,
                changeAudience = false,
                preferences = false,
                datasetWording = false,
                maxPageSize = DEFAULT_MAX_PAGE_SIZE,
            )

            // Caller without an application cannot write anything (every write rejects with APP_REQUIRED).
            store.get(CAPABILITIES, Who.user("alice", null, ViewStoreRoles.SHARED_WRITER).withoutApp)
                .assertOk().json.assertCapabilities(
                    personal = false,
                    shared = false,
                    system = false,
                    changeAudience = false,
                    preferences = false,
                    datasetWording = false,
                    maxPageSize = DEFAULT_MAX_PAGE_SIZE,
                )

            // Non-platform caller holding platform role SYSTEM_WRITER is refused with 403.
            store.get(CAPABILITIES, Who.user("mallory", "t1", ViewStoreRoles.SYSTEM_WRITER))
                .assertProblem(FORBIDDEN, "wow.auth.forbidden")
                .json["detail"].asString().assert().contains(ViewStoreRoles.SYSTEM_WRITER)

            // Reserved subject prefix is refused with 403.
            store.get(CAPABILITIES, Who.user("system:internal"))
                .assertProblem(FORBIDDEN, "wow.auth.forbidden")
        }
    }

    @Test
    fun `capabilities should expose configured http max-page-size and null when unbounded`() {
        startViewStore("wow.query.budgets.http.max-page-size" to 50).use { store ->
            val limits = store.get(CAPABILITIES, Who.user("alice")).assertOk().json["limits"]
            limits["maxPageSize"].asInt().assert().isEqualTo(50)
            limits["maxViewConfigBytes"].asInt().assert().isEqualTo(ViewConfigs.MAX_CONFIG_BYTES)
        }
        startViewStore("wow.query.budgets.http.max-page-size" to 0).use { store ->
            val limits = store.get(CAPABILITIES, Who.user("alice")).assertOk().json["limits"]
            limits["maxPageSize"].isNull.assert().isTrue()
            limits["maxViewConfigBytes"].asInt().assert().isEqualTo(ViewConfigs.MAX_CONFIG_BYTES)
        }
    }

    @Test
    @OptIn(ExperimentalWowApi::class) // wow-cosec is experimental in 10.0
    fun `capabilities under cosec should reject unauthenticated callers and enforce platform roles and space`() {
        startViewStore(profiles = listOf("cosec")).use { store ->
            store.get(CAPABILITIES, Who(emptyMap())).assertProblem(UNAUTHORIZED, "wow.auth.unauthenticated")
            store.get(CAPABILITIES, cosecWho("alice", listOf("orders-user"))).assertOk().json.assertCapabilities(
                personal = true,
                shared = false,
                system = false,
                changeAudience = false,
                preferences = true,
                datasetWording = false,
            )
            val sharedEditor = cosecWho("carol", listOf("orders-user", ViewStoreRoles.SHARED_WRITER), space = "space-a")
            store.get(CAPABILITIES, sharedEditor).assertOk().json.assertCapabilities(
                personal = true,
                shared = true,
                system = false,
                changeAudience = true,
                preferences = true,
                datasetWording = true,
            )
            store.get(CAPABILITIES, sharedEditor.with("CoSec-Space-Id", "space-b"))
                .assertProblem(FORBIDDEN, "wow.auth.forbidden")
            store.get(CAPABILITIES, cosecWho("mallory", listOf(ViewStoreRoles.SYSTEM_WRITER)))
                .assertProblem(FORBIDDEN, "wow.auth.forbidden")
            val admin = cosecWho(
                "admin",
                listOf(ViewStoreRoles.SHARED_WRITER, ViewStoreRoles.SYSTEM_WRITER),
                tenant = ViewStoreContext.SYSTEM_TENANT_ID,
            )
            store.get(CAPABILITIES, admin).assertOk().json.assertCapabilities(
                personal = true,
                shared = true,
                system = true,
                changeAudience = true,
                preferences = true,
                datasetWording = true,
            )
        }
    }

    @OptIn(ExperimentalWowApi::class)
    private fun cosecWho(
        id: String,
        roles: List<String>,
        tenant: String = Caller.DEFAULT_TENANT,
        space: String = "",
    ): Who = Who(CoSecIdentity(id, roles, tenant, app = Who.APP, space = space).headers())

    @Test
    fun `capabilities should refuse mismatched Wow-Space header in dev mode`() {
        startViewStore().use { store ->
            val alice = Who.user("alice").with(WowHeaders.SPACE, "space-other")
            store.get(CAPABILITIES, alice).assertProblem(FORBIDDEN, "wow.auth.forbidden")
        }
    }

    @Test
    @OptIn(InternalWowApi::class)
    fun `capabilities should refuse service identities and derive read-only for null or reserved-owner callers`() {
        val limits = ViewStoreCapabilityLimits(maxPageSize = DEFAULT_MAX_PAGE_SIZE)
        val nullCaps = ViewStoreCapabilities.of(null, limits)
        nullCaps.available.assert().isTrue()
        nullCaps.audiences.personal.assert().isEqualTo(AudienceCapabilities.all(false))
        nullCaps.audiences.shared.assert().isEqualTo(AudienceCapabilities.all(false))
        nullCaps.audiences.system.edit.assert().isFalse()
        nullCaps.changeAudience.assert().isFalse()
        nullCaps.preferences.assert().isEqualTo(PreferenceCapabilities(reorder = false, setDefault = false))
        nullCaps.datasetWording.edit.assert().isFalse()
        nullCaps.limits.assert().isEqualTo(limits)

        // Reserved (shared) owner with SHARED_WRITER can edit shared/wording but not personal views or audience moves.
        val sharedOwner = Caller.of(
            tenantId = Caller.DEFAULT_TENANT,
            scope = Scope(ownerId = ViewStoreContext.SHARED_OWNER_ID),
            subject = "carol",
            attributes = mapOf(
                Caller.APP to listOf(Who.APP),
                Caller.ROLES to listOf(ViewStoreRoles.SHARED_WRITER),
            ),
        )
        val sharedCaps = ViewStoreCapabilities.of(sharedOwner, limits)
        sharedCaps.audiences.personal.assert().isEqualTo(AudienceCapabilities.all(false))
        sharedCaps.audiences.shared.assert().isEqualTo(AudienceCapabilities.all(true))
        sharedCaps.changeAudience.assert().isFalse()
        sharedCaps.preferences.assert().isEqualTo(PreferenceCapabilities(reorder = false, setDefault = false))
        sharedCaps.datasetWording.edit.assert().isTrue()

        // Non-platform caller holding SYSTEM_WRITER gets system.edit = false even if evaluated directly.
        val nonPlatformSystemWriter = Caller.of(
            tenantId = "t1",
            scope = Scope(ownerId = "mallory"),
            subject = "mallory",
            attributes = mapOf(
                Caller.APP to listOf(Who.APP),
                Caller.ROLES to listOf(ViewStoreRoles.SYSTEM_WRITER),
            ),
        )
        ViewStoreCapabilities.of(nonPlatformSystemWriter, limits).audiences.system.edit.assert().isFalse()

        // Service identity is refused with 403 on the public capabilities route.
        val serviceCaller = Caller.ofService("analytics-catalog")
        startViewStore().use { store ->
            val options = store.context.getBean(WowHttpOptions::class.java)
            val callers = PublicCallers({ CallerResolver { serviceCaller } }, { options }, { Manifest() })
            val routes = ViewStoreCapabilitiesRoutes.router(callers, limits)
            val handler = ExceptionHandlingWebHandler(
                RouterFunctions.toWebHandler(routes),
                listOf(GlobalErrors(Manifest(), options)),
            )
            val body = WebTestClient.bindToWebHandler(handler).configureClient()
                .responseTimeout(Duration.ofSeconds(30)).build().get().uri(CAPABILITIES).exchange()
                .expectStatus().isForbidden.expectBody(ByteArray::class.java).returnResult().responseBody!!
            WowJson.mapper.readTree(body)["code"].asString().assert().isEqualTo("wow.auth.forbidden")
        }
    }

    private fun JsonNode.assertCapabilities(
        personal: Boolean,
        shared: Boolean,
        system: Boolean,
        changeAudience: Boolean,
        preferences: Boolean,
        datasetWording: Boolean,
        maxPageSize: Int = DEFAULT_MAX_PAGE_SIZE,
    ) {
        this["available"].asBoolean().assert().isTrue()
        this["audiences"]["personal"].let { p ->
            p["create"].asBoolean().assert().isEqualTo(personal)
            p["save"].asBoolean().assert().isEqualTo(personal)
            p["rename"].asBoolean().assert().isEqualTo(personal)
            p["delete"].asBoolean().assert().isEqualTo(personal)
        }
        this["audiences"]["shared"].let { s ->
            s["create"].asBoolean().assert().isEqualTo(shared)
            s["save"].asBoolean().assert().isEqualTo(shared)
            s["rename"].asBoolean().assert().isEqualTo(shared)
            s["delete"].asBoolean().assert().isEqualTo(shared)
        }
        this["audiences"]["system"]["edit"].asBoolean().assert().isEqualTo(system)
        this["changeAudience"].asBoolean().assert().isEqualTo(changeAudience)
        this["preferences"]["reorder"].asBoolean().assert().isEqualTo(preferences)
        this["preferences"]["setDefault"].asBoolean().assert().isEqualTo(preferences)
        this["datasetWording"]["edit"].asBoolean().assert().isEqualTo(datasetWording)
        this["limits"]["maxPageSize"].asInt().assert().isEqualTo(maxPageSize)
        this["limits"]["maxViewConfigBytes"].asInt().assert().isEqualTo(ViewConfigs.MAX_CONFIG_BYTES)
    }

    private companion object {
        const val CAPABILITIES = "/view-store/capabilities"
        const val DEFAULT_MAX_PAGE_SIZE = 100
        const val UNAUTHORIZED = 401
        const val FORBIDDEN = 403
    }
}
