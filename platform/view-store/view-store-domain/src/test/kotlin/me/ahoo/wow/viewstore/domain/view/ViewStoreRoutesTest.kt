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

package me.ahoo.wow.viewstore.domain.view

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.route.RouteRefusal
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.test.routeCall
import me.ahoo.wow.viewstore.api.SystemView
import me.ahoo.wow.viewstore.api.SystemViewSource
import me.ahoo.wow.viewstore.api.ViewAudience
import me.ahoo.wow.viewstore.api.ViewEntry
import me.ahoo.wow.viewstore.api.ViewKind
import me.ahoo.wow.viewstore.api.ViewStoreContext
import me.ahoo.wow.viewstore.domain.ViewApps
import me.ahoo.wow.viewstore.domain.ViewStoreRejections
import org.junit.jupiter.api.Test

/** The view store's own reads: in the caller's application, a view by id read personal first, then shared, then system. */
class ViewStoreRoutesTest {
    /** A call of [owner] in [app]: the view store's reads send no command and run no query of the node. */
    private fun call(owner: String?, app: String? = APP, tenant: String = TENANT, space: String? = null) = routeCall(
        caller = Caller.of(
            tenantId = tenant,
            scope = Scope(ownerId = owner, spaceId = space),
            attributes = app?.let { mapOf(Caller.APP to listOf(it)) }.orEmpty(),
        ),
        requestId = "r1",
    )

    /** Reads over [saved], by owner, and [system]: what each read was asked is kept in [asked]. */
    private class Reads(
        private val saved: Map<String, ViewEntry> = emptyMap(),
        private val system: List<SystemView> = emptyList(),
    ) : ViewReads {
        val asked = mutableListOf<String>()

        override suspend fun systemViews(tenantId: String, appId: String, definitionId: String?): List<SystemView> {
            asked += "systemViews($tenantId, $appId, $definitionId)"
            return system.filter { definitionId == null || it.definitionId == definitionId }
        }

        override suspend fun systemView(tenantId: String, appId: String, id: String): SystemView? =
            system.firstOrNull { it.id == id }

        override suspend fun savedViews(
            tenantId: String,
            appId: String,
            id: String,
            owners: Set<String>,
            spaceId: String?,
        ): List<ViewEntry> {
            asked += "savedViews($tenantId, $appId, $id, $owners, $spaceId)"
            return saved.filterKeys { it in owners }.values.filter { it.id == id }
        }
    }

    private fun saved(scope: ViewAudience, title: String) = ViewEntry.of(
        id = ID,
        definitionId = "orders",
        title = title,
        kind = ViewKind.RECORD,
        scope = scope,
        revision = "1",
        config = mapOf("kind" to "record"),
        version = 1,
    )

    private val system = SystemView.of(
        id = ID,
        definitionId = "orders",
        title = "System",
        kind = ViewKind.ANALYSIS,
        revision = "0123456789abcdef",
        config = mapOf("kind" to "analysis"),
        source = SystemViewSource.STORED,
        version = 3,
    )

    private val personal = saved(ViewAudience.PERSONAL, "Personal")
    private val shared = saved(ViewAudience.SHARED, "Shared")

    @Test
    fun `a view should be read personal first, then shared, then system`() = runBlocking<Unit> {
        val all = ViewStoreRoutes(
            Reads(mapOf("alice" to personal, ViewStoreContext.SHARED_OWNER_ID to shared), listOf(system)),
        )
        all.view(call("alice"), ID).assert().isEqualTo(personal)
        all.view(call("bob"), ID).assert().isEqualTo(shared)
        ViewStoreRoutes(Reads(system = listOf(system))).view(call("alice"), ID).assert().isEqualTo(
            ViewEntry.of(
                id = ID,
                definitionId = "orders",
                title = "System",
                kind = ViewKind.ANALYSIS,
                scope = ViewAudience.SYSTEM,
                revision = "0123456789abcdef",
                config = mapOf("kind" to "analysis"),
                version = 3,
                source = SystemViewSource.STORED,
            ),
        )
    }

    @Test
    fun `a caller without an owner or acting as a reserved one should read no personal view`() = runBlocking<Unit> {
        val reads = Reads(mapOf(ViewStoreContext.SHARED_OWNER_ID to shared))
        val routes = ViewStoreRoutes(reads)
        routes.view(call(null), ID).assert().isEqualTo(shared)
        routes.view(call(ViewStoreContext.SHARED_OWNER_ID), ID).assert().isEqualTo(shared)
        reads.asked.assert().containsExactly(
            "savedViews($TENANT, $APP, $ID, [(shared)], null)",
            "savedViews($TENANT, $APP, $ID, [(shared)], null)",
        )
    }

    @Test
    fun `a view by id should forward the caller's spaceId to savedViews`() = runBlocking<Unit> {
        val reads = Reads(mapOf("alice" to personal))
        val routes = ViewStoreRoutes(reads)
        routes.view(call("alice", space = "space-a"), ID).assert().isEqualTo(personal)
        reads.asked.assert().containsExactly(
            "savedViews($TENANT, $APP, $ID, [alice, (shared)], space-a)",
        )
    }

    /**
     * The reserved target `(platform)` with the owner `(system)`, which any caller names, is granted for what it names
     * alone (#7333): the system views, never the platform tenant's shared views (#7511).
     */
    @Test
    fun `a caller acting as the system owner should read the system view and no shared view`() = runBlocking<Unit> {
        val acting = call(ViewStoreContext.SYSTEM_OWNER_ID, tenant = ViewStoreContext.SYSTEM_TENANT_ID)
        val reads = Reads(mapOf(ViewStoreContext.SHARED_OWNER_ID to shared))
        refusal { ViewStoreRoutes(reads).view(acting, ID) }.assert().isEqualTo(ViewStoreRejections.NOT_FOUND)
        reads.asked.assert().isEmpty()
        ViewStoreRoutes(Reads(mapOf(ViewStoreContext.SHARED_OWNER_ID to shared), listOf(system)))
            .view(acting, ID).scope.assert().isEqualTo(ViewAudience.SYSTEM)
    }

    /** A cross-scope or development caller may act as a reserved owner in any tenant: it reads no shared view there. */
    @Test
    fun `a caller acting as another reserved owner in any tenant should read no shared view`() = runBlocking<Unit> {
        listOf(ViewStoreContext.SYSTEM_OWNER_ID, "(x)").forEach { owner ->
            val reads = Reads(mapOf(ViewStoreContext.SHARED_OWNER_ID to shared, owner to personal))
            refusal { ViewStoreRoutes(reads).view(call(owner), ID) }.assert().isEqualTo(ViewStoreRejections.NOT_FOUND)
            reads.asked.assert().isEmpty()
            // The system view of its tenant is still what it reads.
            ViewStoreRoutes(Reads(mapOf(ViewStoreContext.SHARED_OWNER_ID to shared), listOf(system)))
                .view(call(owner), ID).scope.assert().isEqualTo(ViewAudience.SYSTEM)
        }
    }

    /** A stored system view is a saved row under `(system)`: it is answered as a system view, never in that form. */
    @Test
    fun `a stored system view should be answered in its system form alone`() = runBlocking<Unit> {
        val acting = call(ViewStoreContext.SYSTEM_OWNER_ID, tenant = ViewStoreContext.SYSTEM_TENANT_ID)
        val stored = mapOf(ViewStoreContext.SYSTEM_OWNER_ID to saved(ViewAudience.SYSTEM, "Stored"))
        refusal { ViewStoreRoutes(Reads(stored)).view(acting, ID) }.assert().isEqualTo(ViewStoreRejections.NOT_FOUND)
        ViewStoreRoutes(Reads(stored, listOf(system))).view(acting, ID).source.assert()
            .isEqualTo(SystemViewSource.STORED)
    }

    @Test
    fun `no view, or no application, should be refused with its code`() {
        val routes = ViewStoreRoutes(Reads())
        refusal { routes.view(call("alice"), ID) }.assert().isEqualTo(ViewStoreRejections.NOT_FOUND)
        listOf(null, "", "   ", "\t\n").forEach { blankApp ->
            refusal { routes.view(call("alice", app = blankApp), ID) }
                .assert().isEqualTo(ViewStoreRejections.APP_REQUIRED)
            refusal { routes.systemViews(call("alice", app = blankApp), null) }
                .assert().isEqualTo(ViewStoreRejections.APP_REQUIRED)
            ViewApps.normalize(blankApp).assert().isNull()
        }
        ViewApps.appOf(call("alice", app = "  $APP  ").caller).assert().isEqualTo(APP)
    }

    /** The code of the refusal [read] throws. */
    private fun refusal(read: suspend () -> Any?): String? =
        (runCatching { runBlocking { read() } }.exceptionOrNull() as? RouteRefusal)?.code

    @Test
    fun `the system views should be every definition's when the definition is absent or blank`() = runBlocking<Unit> {
        val reads = Reads(system = listOf(system))
        val routes = ViewStoreRoutes(reads)
        routes.systemViews(call("alice"), null).views.assert().containsExactly(system)
        routes.systemViews(call("alice"), " ").views.assert().containsExactly(system)
        routes.systemViews(call("alice"), "other").views.assert().isEmpty()
        reads.asked.assert().containsExactly(
            "systemViews($TENANT, $APP, null)",
            "systemViews($TENANT, $APP, null)",
            "systemViews($TENANT, $APP, other)",
        )
    }

    @Test
    fun `the model provider should bind both routes to the host's instance`() = runBlocking<Unit> {
        val provider = ModelProvider.load().single()
        val routes = provider.routes(Dependencies.of(ViewStoreRoutes(Reads(system = listOf(system)))))
        routes.map { "${it.context}.${it.name}" }.assert()
            .containsExactlyInAnyOrder("view-store.systemViews", "view-store.view")
    }

    private companion object {
        const val TENANT = "t1"
        const val APP = "orders-console"
        const val ID = "v1"
    }
}
