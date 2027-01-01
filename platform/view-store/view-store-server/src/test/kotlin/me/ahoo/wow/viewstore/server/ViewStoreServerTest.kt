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
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.viewstore.api.ViewStoreContext
import me.ahoo.wow.viewstore.api.ViewStoreContract
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode
import java.io.File

/** The view store service as its `application.yaml` configures it, on random ports. */
class ViewStoreServerTest {
    @Test
    fun `the server should run one node of the view store context on the memory backend`() {
        startViewStore().use { store ->
            val node = store.context.getBean(ServiceNode::class.java)
            node.service.assert().isEqualTo("view-store-service")
            node.isReady.assert().isTrue()
            node.hostedContexts.assert().containsExactly(ViewStoreContext.NAME)
            val manifest = store.context.getBean(Manifest::class.java)
            manifest.contexts.single().aggregates.map { it.name }.assert().containsExactlyInAnyOrder(
                ViewStoreContract.View.NAME,
                ViewStoreContract.ViewPreferences.NAME,
                ViewStoreContract.DatasetWording.NAME,
            )
            // The in-memory query backend serves its snapshot queries: a claim knows of every shared dashboard.
            store.post(
                "/view-store/view/snapshot/query",
                """{"kind":"list","filter":{"op":"match-all"}}""",
                Who.user("a")
            ).assertOk().ids.assert().isEmpty()
            val references = QueriedBoardReferences { store.context.getBean(NodeQueryApi::class.java) }
            runBlocking { references.referencingBoards("(0)", "app", "view-1", null) }.isEmpty.assert().isTrue()
            store.get("/view-store/system-views", Who.user("a")).assertOk().json["views"].values()
                .map { it["id"].asString() }.assert().isEmpty()
            store.get("/view-store/views/v-1", Who.user("a")).status.assert().isEqualTo(NOT_FOUND)
        }
    }

    @Test
    @OptIn(WowSpi::class)
    fun `a view store without snapshot queries should not start`() {
        val refused = assertThrows<WowConfigurationException> {
            startViewStore("wow.query.memory.enabled" to false).close()
        }
        refused.key.assert().isEqualTo("wow.query.memory.enabled")
    }

    @Test
    fun `in development the callers are the host's, behind the reserved owners`() {
        startViewStore().use { store ->
            store.context.getBean(me.ahoo.wow.http.caller.CallerResolver::class.java).assert()
                .isInstanceOf(ReservedScopeCallers::class.java)
            store.get("/view-store/view/v-1/state", Who.ANONYMOUS).status.assert().isEqualTo(NOT_FOUND)
        }
    }

    @Test
    fun `the Manifest baseline should list every command route and service route the server serves`() {
        // The public port serves the Manifest only when told to.
        startViewStore("wow.http.manifest.enabled" to true).use { store ->
            val manifest = store.get("/wow/manifest", Who.user("a")).assertOk().json
            val baseline = WowJson.mapper.readTree(File("manifest/baseline.json"))
            val served = commandRoutes(manifest)
            served.assert().contains("POST /view-store/dataset_wording/clear-dataset-wording")
            commandRoutes(baseline).assert().isEqualTo(served)
            serviceRoutes(manifest).assert().containsExactlyInAnyOrder(
                "systemViews GET /view-store/system-views",
                "view GET /view-store/views/{id}",
                "capabilities GET /view-store/capabilities",
            )
            serviceRoutes(baseline).assert().isEqualTo(serviceRoutes(manifest))
            val openapi = store.get("/wow/openapi", Who.user("a")).assertOk().json
            openapi["paths"].has("/view-store/capabilities").assert().isTrue()
        }
    }

    /** The service routes of [manifest], a Manifest tree, as `name METHOD path`. */
    private fun serviceRoutes(manifest: JsonNode): Set<String> = manifest["contexts"].values().flatMap { context ->
        context["routes"].values().map {
            "${it["name"].asString()} ${it["route"]["method"].asString()} ${it["route"]["path"].asString()}"
        }
    }.toSet()

    /** The command routes of [manifest], a Manifest tree, as `METHOD path`. */
    private fun commandRoutes(manifest: JsonNode): Set<String> = manifest["contexts"].values().flatMap { context ->
        context["aggregates"].values().flatMap { aggregate ->
            aggregate["commands"].values().flatMap { command ->
                command["routes"].values().map { "${it["method"].asString()} ${it["path"].asString()}" }
            }
        }
    }.toSet()

    @Test
    fun `the configured system views should be served beside no stored one`() {
        startViewStore(
            "wow.view-store.system-views[0].id" to "all",
            "wow.view-store.system-views[0].definition-id" to "orders",
            "wow.view-store.system-views[0].title" to "All",
            "wow.view-store.system-views[0].config" to
                """{"kind":"analysis","filter":{"op":"and","children":[]},"groups":[],"metrics":[],"sort":[],"table":{"columns":[]},"chart":{}}""",
        ).use { store ->
            store.get("/view-store/system-views", Who.user("a")).assertOk().json["views"].values()
                .map { it["id"].asString() }.assert().containsExactly("all")
            // A blank definition is none.
            store.get("/view-store/system-views?definitionId=", Who.user("a")).assertOk().json["views"].size().assert()
                .isEqualTo(1)
            store.get("/view-store/views/all", Who.user("a")).assertOk().json.let { view ->
                view["kind"].asString().assert().isEqualTo("analysis")
                view["scope"].asString().assert().isEqualTo("system")
                view["source"].asString().assert().isEqualTo("configured")
            }
        }
    }

    @Test
    fun `ClearDatasetWording without app_id should answer 400 view-store app-required like SetDatasetWording (#9368)`() {
        startViewStore().use { store ->
            val noApp = Who.user("admin", null, ViewStoreRoles.SHARED_WRITER).withoutApp
            store.post(
                "/view-store/dataset_wording/set-dataset-wording",
                """{"dataset":"orders","title":"Orders"}""",
                noApp,
            ).assertProblem(400, "view-store.app-required")

            store.post(
                "/view-store/dataset_wording/clear-dataset-wording",
                """{"dataset":"orders"}""",
                noApp,
            ).assertProblem(400, "view-store.app-required")

            store.post(
                "/view-store/dataset_wording/clear-dataset-wording",
                """{"dataset":"orders"}""",
                noApp.inApp(" "),
            ).assertProblem(400, "view-store.app-required")
        }
    }

    private companion object {
        const val NOT_FOUND = 404
    }
}
