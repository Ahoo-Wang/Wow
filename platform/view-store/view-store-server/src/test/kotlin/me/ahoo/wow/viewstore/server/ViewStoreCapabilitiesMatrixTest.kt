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
import me.ahoo.wow.api.wire.DevelopmentHeaders
import me.ahoo.wow.viewstore.api.ViewStoreContext
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import java.util.UUID

/**
 * Capability-vs-command matrix for `GET /view-store/capabilities` (#10493): for each caller kind, every reported
 * boolean agrees with whether the service admits the corresponding HTTP command under [ViewStoreAuthorizer] and the
 * domain's application rule, pinning the existing divergences (reserved-owner preferences and `claim-view`, plus
 * ownerless shared writer `claim-view`) explicitly.
 */
class ViewStoreCapabilitiesMatrixTest {
    private data class CallerCase(
        val name: String,
        val who: Who,
        val isPlatformTenant: Boolean = false,
        val isReservedOwner: Boolean = false,
        val preferencesDiffer: Boolean = false,
        val claimDiffers: Boolean = false,
    )

    @Test
    fun `reported capabilities should match command admission for every caller kind`() {
        startViewStore().use { store ->
            val sharedWriter = Who.user("carol", null, ViewStoreRoles.SHARED_WRITER)
            val platformAdmin = Who.user(
                "admin",
                ViewStoreContext.SYSTEM_TENANT_ID,
                ViewStoreRoles.SHARED_WRITER,
                ViewStoreRoles.SYSTEM_WRITER,
            )
            for (case in callerCases(sharedWriter, platformAdmin)) {
                val caps = store.get(CAPABILITIES, case.who).assertOk().json
                val sharedSeeder = if (case.isPlatformTenant) platformAdmin.shared else sharedWriter.shared
                verifyPersonal(store, case, caps)
                verifyShared(store, case, caps, sharedSeeder)
                verifySystem(store, case, caps, platformAdmin.system)
                verifyChangeAudience(store, case, caps, sharedSeeder)
                verifyPreferencesAndWording(store, case, caps)
            }
        }
    }

    private fun callerCases(sharedWriter: Who, platformAdmin: Who): List<CallerCase> {
        val platform = ViewStoreContext.SYSTEM_TENANT_ID
        val shared = ViewStoreRoles.SHARED_WRITER
        val system = ViewStoreRoles.SYSTEM_WRITER
        val owner = DevelopmentHeaders.OWNER
        return listOf(
            CallerCase("anonymous", Who.ANONYMOUS),
            CallerCase(
                "ownerless viewer",
                Who(mapOf(DevelopmentHeaders.USER to "viewer", DevelopmentHeaders.APP to Who.APP)),
            ),
            CallerCase(
                "ownerless shared writer",
                Who(
                    mapOf(
                        DevelopmentHeaders.USER to "viewer-shared",
                        DevelopmentHeaders.APP to Who.APP,
                        DevelopmentHeaders.ROLES to shared,
                    ),
                ),
                claimDiffers = true,
            ),
            CallerCase("app-less member", Who.user("alice").withoutApp),
            CallerCase("app-less shared writer", sharedWriter.withoutApp),
            CallerCase("member", Who.user("alice")),
            CallerCase("shared writer", sharedWriter),
            CallerCase("platform reader", Who.user("reader", platform), isPlatformTenant = true),
            CallerCase("system writer", Who.user("sys", platform, system), isPlatformTenant = true),
            CallerCase("platform admin", platformAdmin, isPlatformTenant = true),
            CallerCase(
                "shared writer acting as (shared)",
                Who.user("carol-shared", null, shared).with(owner, ViewStoreContext.SHARED_OWNER_ID),
                isReservedOwner = true,
                preferencesDiffer = true,
                claimDiffers = true,
            ),
            CallerCase(
                "system writer acting as (system)",
                Who.user("sys-owner", platform, system).with(owner, ViewStoreContext.SYSTEM_OWNER_ID),
                isPlatformTenant = true,
                isReservedOwner = true,
                preferencesDiffer = true,
            ),
            CallerCase(
                "platform admin acting as (system)",
                Who.user("admin-sys", platform, shared, system).with(owner, ViewStoreContext.SYSTEM_OWNER_ID),
                isPlatformTenant = true,
                isReservedOwner = true,
                preferencesDiffer = true,
                claimDiffers = true,
            ),
        )
    }

    private fun verifyPersonal(store: ViewStoreNode, case: CallerCase, caps: JsonNode) {
        val personal = caps["audiences"]["personal"]
        if (case.isReservedOwner) {
            // A caller whose own owner is (shared) or (system) has no personal audience; bare writes target that
            // reserved owner and are verified by verifyShared / verifySystem.
            personal["create"].asBoolean().assert().describedAs("${case.name}: personal.create").isFalse()
            personal["save"].asBoolean().assert().describedAs("${case.name}: personal.save").isFalse()
            personal["rename"].asBoolean().assert().describedAs("${case.name}: personal.rename").isFalse()
            personal["delete"].asBoolean().assert().describedAs("${case.name}: personal.delete").isFalse()
            return
        }
        val created = store.post(VIEWS, createBody(), case.who)
        (created.status == OK).assert()
            .describedAs("${case.name}: personal.create (${created.status} ${created.text})")
            .isEqualTo(personal["create"].asBoolean())
        if (personal["create"].asBoolean()) {
            val id = created.id
            (store.post("/view-store/view/$id/save-view", """{"config":$RECORD}""", case.who).status == OK)
                .assert().describedAs("${case.name}: personal.save").isEqualTo(personal["save"].asBoolean())
            (store.post("/view-store/view/$id/rename-view", """{"title":"Renamed"}""", case.who).status == OK)
                .assert().describedAs("${case.name}: personal.rename").isEqualTo(personal["rename"].asBoolean())
            (store.delete("/view-store/view/$id", case.who).status == OK)
                .assert().describedAs("${case.name}: personal.delete").isEqualTo(personal["delete"].asBoolean())
        }
    }

    private fun verifyShared(store: ViewStoreNode, case: CallerCase, caps: JsonNode, seeder: Who) {
        val shared = caps["audiences"]["shared"]
        val actor = case.who.shared
        val created = store.post(VIEWS, createBody(), actor)
        (created.status == OK).assert()
            .describedAs("${case.name}: shared.create (${created.status} ${created.text})")
            .isEqualTo(shared["create"].asBoolean())
        val existingId = store.post(VIEWS, createBody(), seeder).assertOk().id
        (store.post("/view-store/view/$existingId/save-view", """{"config":$RECORD}""", actor).status == OK)
            .assert().describedAs("${case.name}: shared.save").isEqualTo(shared["save"].asBoolean())
        (store.post("/view-store/view/$existingId/rename-view", """{"title":"Team"}""", actor).status == OK)
            .assert().describedAs("${case.name}: shared.rename").isEqualTo(shared["rename"].asBoolean())
        (store.delete("/view-store/view/$existingId", actor).status == OK)
            .assert().describedAs("${case.name}: shared.delete").isEqualTo(shared["delete"].asBoolean())
    }

    private fun verifySystem(store: ViewStoreNode, case: CallerCase, caps: JsonNode, seeder: Who) {
        val canEditSystem = caps["audiences"]["system"]["edit"].asBoolean()
        val actor = case.who.system
        val created = store.post(VIEWS, createBody(), actor)
        (created.status == OK).assert()
            .describedAs("${case.name}: system.edit create (${created.status} ${created.text})")
            .isEqualTo(canEditSystem)
        val existingId = store.post(VIEWS, createBody(), seeder).assertOk().id
        (store.post("/view-store/view/$existingId/save-view", """{"config":$RECORD}""", actor).status == OK)
            .assert().describedAs("${case.name}: system.edit save").isEqualTo(canEditSystem)
        (store.post("/view-store/view/$existingId/rename-view", """{"title":"Sys"}""", actor).status == OK)
            .assert().describedAs("${case.name}: system.edit rename").isEqualTo(canEditSystem)
        (store.delete("/view-store/view/$existingId", actor).status == OK)
            .assert().describedAs("${case.name}: system.edit delete").isEqualTo(canEditSystem)
    }

    private fun verifyChangeAudience(store: ViewStoreNode, case: CallerCase, caps: JsonNode, seeder: Who) {
        val reported = caps["changeAudience"].asBoolean()
        // Share a personal view (only possible when the caller can create a personal view).
        if (caps["audiences"]["personal"]["create"].asBoolean()) {
            val personalId = store.post(VIEWS, createBody(), case.who).assertOk().id
            (store.post("/view-store/view/$personalId/share-view", "{}", case.who).status == OK)
                .assert().describedAs("${case.name}: share-view").isEqualTo(reported)
        }
        // Claim a shared view.
        val sharedId = store.post(VIEWS, createBody(), seeder).assertOk().id
        val claimAccepted = store.post("/view-store/view/$sharedId/claim-view", "{}", case.who.shared).status == OK
        if (case.claimDiffers) {
            // Documented reserved-owner difference (#10493): changeAudience is false while claim-view is accepted.
            reported.assert().describedAs("${case.name}: changeAudience reported false").isFalse()
            claimAccepted.assert().describedAs("${case.name}: claim-view accepted").isTrue()
        } else {
            claimAccepted.assert().describedAs("${case.name}: claim-view").isEqualTo(reported)
        }
    }

    private fun verifyPreferencesAndWording(store: ViewStoreNode, case: CallerCase, caps: JsonNode) {
        val prefsBody = """{"definitionId":"def-${UUID.randomUUID()}","order":["v1"],"defaultInstanceId":"v1"}"""
        val prefsAccepted = store.post(PREFERENCES, prefsBody, case.who).status == OK
        val reportedReorder = caps["preferences"]["reorder"].asBoolean()
        val reportedDefault = caps["preferences"]["setDefault"].asBoolean()
        if (case.preferencesDiffer) {
            // Documented reserved-owner difference (#10493): preferences reported false while service accepts them.
            reportedReorder.assert().describedAs("${case.name}: preferences.reorder reported false").isFalse()
            reportedDefault.assert().describedAs("${case.name}: preferences.setDefault reported false").isFalse()
            prefsAccepted.assert().describedAs("${case.name}: preferences accepted").isTrue()
        } else {
            prefsAccepted.assert().describedAs("${case.name}: preferences.reorder").isEqualTo(reportedReorder)
            prefsAccepted.assert().describedAs("${case.name}: preferences.setDefault").isEqualTo(reportedDefault)
        }

        val wordingBody = """{"dataset":"ds-${UUID.randomUUID()}","title":"Orders"}"""
        val wordingAccepted = store.post(WORDING, wordingBody, case.who).status == OK
        wordingAccepted.assert()
            .describedAs("${case.name}: datasetWording.edit")
            .isEqualTo(caps["datasetWording"]["edit"].asBoolean())
    }

    private fun createBody(): String = """{"definitionId":"def-${UUID.randomUUID()}","title":"V","config":$RECORD}"""

    private companion object {
        const val OK = 200
        const val CAPABILITIES = "/view-store/capabilities"
        const val VIEWS = "/view-store/view/create-view"
        const val PREFERENCES = "/view-store/view_preferences/set-view-preferences"
        const val WORDING = "/view-store/dataset_wording/set-dataset-wording"
        const val RECORD =
            """{"kind":"record","filter":{"op":"and","children":[]},"sort":[],"table":{"columns":[{"field":"id"}]},"card":{"title":"id","fields":[]}}"""
    }
}
