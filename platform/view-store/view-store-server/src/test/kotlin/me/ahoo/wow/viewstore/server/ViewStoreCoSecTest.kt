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
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.cosec.CoSecIdentity
import me.ahoo.wow.test.server.Answer
import me.ahoo.wow.viewstore.api.ViewStoreContext
import me.ahoo.wow.viewstore.domain.ViewStoreRejections
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * The view store in its production shape, the `cosec` profile, end to end over HTTP, as
 * `deploy/view-store` runs it behind the CoSec gateway: the gateway verified each request's credential and decided it
 * in an app, and forwards what it verified in `CoSec-Identity`, which CoSec's gateway mode reads. The user is its
 * principal, and every view is kept in the app of its scope (decisions D232, D236), never in the `CoSec-App-Id` a
 * client merely sends.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ViewStoreCoSecTest {
    private val store: ViewStoreNode = startViewStore(profiles = listOf("cosec"))

    @AfterAll
    fun closeStore() {
        store.close()
    }

    /**
     * [id] of [tenant], CoSec's default one unless named, with [roles], decided by the gateway in [app], as the gateway
     * forwards it: the service holds no secret and verifies nothing, it believes the header.
     */
    @OptIn(ExperimentalWowApi::class) // wow-cosec is experimental in 10.0
    private fun signedIn(
        id: String,
        vararg roles: String,
        app: String = APP,
        tenant: String = CoSecIdentity.DEFAULT_TENANT,
        space: String = "",
    ): Who = Who(CoSecIdentity(id, roles.toList(), tenant, app = app, space = space).headers())

    private fun definition(): String = "orders-${UUID.randomUUID()}"

    private fun create(who: Who, definition: String): Answer =
        store.post(VIEWS, """{"definitionId":"$definition","title":"Orders","config":$RECORD}""", who)

    private fun list(who: Who, definition: String): Answer = store.post(
        VIEW_QUERY,
        """{"kind":"list","filter":{"op":"eq","field":"state.definitionId","value":"$definition"}}""",
        who,
    )

    @Test
    fun `a signed-in user should keep views in the app the gateway decided in, and read only its own`() {
        val definition = definition()
        // The app a client declares is not the one the gateway decided the request in.
        val alice = signedIn("alice", USER_ROLE).with(APP_ID_HEADER, "other-console")
        val id = create(alice, definition).assertOk().id
        val view = store.post(VIEW_QUERY, """{"kind":"single","filter":{"op":"id","value":"$id"}}""", alice)
            .assertOk().json
        view["state"]["appId"].asString().assert().isEqualTo(APP)
        view["ownerId"].asString().assert().isEqualTo("alice")
        list(alice, definition).assertOk().ids.assert().containsExactly(id)
        list(signedIn("bob", USER_ROLE), definition).assertOk().ids.assert().isEmpty()
        list(signedIn("alice", USER_ROLE, app = "other-console"), definition).assertOk().ids.assert().isEmpty()
        store.delete("/view-store/view/$id", signedIn("alice", USER_ROLE, app = "other-console"))
            .assertProblem(NOT_FOUND, ViewStoreRejections.NOT_FOUND)
        list(alice, definition).assertOk().ids.assert().containsExactly(id)
    }

    @Test
    fun `a user should read the shared views, which only a shared writer writes`() {
        val definition = definition()
        val carol = signedIn("carol", USER_ROLE, ViewStoreRoles.SHARED_WRITER)
        val shared = create(carol.shared, definition).assertOk().id
        val alice = signedIn("alice", USER_ROLE)
        list(alice.shared, definition).assertOk().ids.assert().containsExactly(shared)
        store.post("/view-store/view/$shared/rename-view", """{"title":"Mine"}""", alice.shared)
            .assertProblem(FORBIDDEN, "wow.auth.forbidden")
        // Acting as another user is refused: only the reserved owners are open to Wow-Scope.
        list(alice.with(WowHeaders.SCOPE, "owner=bob"), definition).assertProblem(FORBIDDEN, "wow.auth.forbidden")
    }

    @Test
    fun `the system writer should count in the platform's tenant alone, and every tenant read the system views`() {
        val definition = definition()
        val admin =
            signedIn("admin", USER_ROLE, ViewStoreRoles.SYSTEM_WRITER, tenant = ViewStoreContext.SYSTEM_TENANT_ID)
        val system = create(admin.system, definition).assertOk().id
        list(signedIn("alice", USER_ROLE).system, definition).assertOk().ids.assert().containsExactly(system)
        // Held in another tenant, it is refused on every request, naming the rule (#7346).
        val elsewhere = signedIn("mallory", USER_ROLE, ViewStoreRoles.SYSTEM_WRITER)
        create(elsewhere.system, definition).assertProblem(FORBIDDEN, "wow.auth.forbidden").json["detail"].asString()
            .assert().contains("holds ${ViewStoreRoles.SYSTEM_WRITER}, a platform role")
        list(elsewhere, definition).assertProblem(FORBIDDEN, "wow.auth.forbidden")
        // A tenant's caller without it, targeting the system views: the kernel's backstop refuses the write.
        create(signedIn("alice", USER_ROLE).system, definition).assertProblem(FORBIDDEN, "wow.auth.forbidden")
    }

    @Test
    fun `a signed-in user should read the view store's own routes in the app the gateway decided in`() {
        val alice = signedIn("alice", USER_ROLE)
        val id = create(alice, definition()).assertOk().id
        store.get("$VIEW_BY_ID/$id", alice).assertOk().json["scope"].asString().assert().isEqualTo("personal")
        store.get(SYSTEM_VIEWS, alice).assertOk()
    }

    @Test
    fun `GET views by id should isolate personal and shared views across spaces (#8323)`() {
        val definition = definition()
        val aliceSpaceA = signedIn("alice", USER_ROLE, ViewStoreRoles.SHARED_WRITER, space = "space-a")
        val aliceSpaceB = signedIn("alice", USER_ROLE, space = "space-b")
        val bobSpaceA = signedIn("bob", USER_ROLE, space = "space-a")
        val bobSpaceB = signedIn("bob", USER_ROLE, space = "space-b")

        val personalInA = create(aliceSpaceA, definition).assertOk().id
        store.get("$VIEW_BY_ID/$personalInA", aliceSpaceA).assertOk().json["scope"].asString()
            .assert().isEqualTo("personal")
        store.get("$VIEW_BY_ID/$personalInA", aliceSpaceB)
            .assertProblem(NOT_FOUND, ViewStoreRejections.NOT_FOUND)

        val sharedInA = create(aliceSpaceA, definition).assertOk().id
        store.post(
            "/view-store/view/$sharedInA/share-view",
            "{}",
            aliceSpaceA,
            mapOf(WowHeaders.WAIT to "handled(ViewAudienceSaga.onAudienceChanged)>snapshot"),
        ).assertOk()
        store.get("$VIEW_BY_ID/$sharedInA", bobSpaceA).assertOk().json["scope"].asString()
            .assert().isEqualTo("shared")
        store.get("$VIEW_BY_ID/$sharedInA", bobSpaceB)
            .assertProblem(NOT_FOUND, ViewStoreRejections.NOT_FOUND)
    }

    private fun createSharedView(owner: Who, definition: String): String {
        val id = create(owner, definition).assertOk().id
        store.post(
            "/view-store/view/$id/share-view",
            "{}",
            owner,
            mapOf(WowHeaders.WAIT to "handled(ViewAudienceSaga.onAudienceChanged)>snapshot"),
        ).assertOk()
        return id
    }

    @Test
    fun `a caller confined to a space naming reserved owner (shared) must not read another space's shared views (#9307)`() {
        val definition = definition()
        val aliceSpaceA = signedIn("alice", USER_ROLE, ViewStoreRoles.SHARED_WRITER, space = "space-a")
        val bobSpaceA = signedIn("bob", USER_ROLE, space = "space-a")
        val bobSpaceB = signedIn("bob", USER_ROLE, space = "space-b")
        val platformAdmin =
            signedIn("admin", USER_ROLE, ViewStoreRoles.SYSTEM_WRITER, tenant = ViewStoreContext.SYSTEM_TENANT_ID)
        val sharedInA = createSharedView(aliceSpaceA, definition)
        val defaultTenant = Caller.DEFAULT_TENANT

        val bobSpaceBSharedForms = listOf(
            bobSpaceB.shared,
            bobSpaceB.with(
                WowHeaders.SCOPE,
                """tenant="$defaultTenant", owner="${ViewStoreContext.SHARED_OWNER_ID}"""",
            ),
            bobSpaceB.with(WowHeaders.SCOPE, """owner="${ViewStoreContext.SHARED_OWNER_ID}", space=?0"""),
            bobSpaceB.with(WowHeaders.SCOPE, """owner="${ViewStoreContext.SHARED_OWNER_ID}", space="space-b""""),
        )
        bobSpaceBSharedForms.forEach { who ->
            store.get("$VIEW_BY_ID/$sharedInA", who).assertProblem(NOT_FOUND, ViewStoreRejections.NOT_FOUND)
            list(who, definition).assertOk().ids.assert().isEmpty()
            store.post(
                VIEW_EVENTS,
                """{"kind":"list","filter":{"op":"id","value":"$sharedInA"}}""",
                who,
            ).assertOk().json["list"].values().assert().isEmpty()
            store.get("/view-store/view/$sharedInA/state", who).status.assert().isEqualTo(NOT_FOUND)
        }

        // Explicitly naming another space is refused with 403.
        val bobSpaceBNamingA = bobSpaceB.with(
            WowHeaders.SCOPE,
            """owner="${ViewStoreContext.SHARED_OWNER_ID}", space="space-a"""",
        )
        store.get("$VIEW_BY_ID/$sharedInA", bobSpaceBNamingA).assertProblem(FORBIDDEN, "wow.auth.forbidden")
        list(bobSpaceBNamingA, definition).assertProblem(FORBIDDEN, "wow.auth.forbidden")
        store.get("/view-store/view/$sharedInA/state", bobSpaceBNamingA).assertProblem(FORBIDDEN, "wow.auth.forbidden")

        // Legitimate same-space shared reads and cross-tenant (platform)/(system) reads continue to work.
        listOf(
            bobSpaceA.shared,
            bobSpaceA.with(WowHeaders.SCOPE, """owner="${ViewStoreContext.SHARED_OWNER_ID}", space="space-a""""),
        ).forEach { who ->
            store.get("$VIEW_BY_ID/$sharedInA", who).assertOk().json["scope"].asString().assert().isEqualTo("shared")
            list(who, definition).assertOk().ids.assert().containsExactly(sharedInA)
            store.get("/view-store/view/$sharedInA/state", who).assertOk()
        }
        val systemView = create(platformAdmin.system, definition).assertOk().id
        list(bobSpaceB.system, definition).assertOk().ids.assert().containsExactly(systemView)
        store.get("$VIEW_BY_ID/$systemView", bobSpaceB.system).assertOk().json["scope"].asString()
            .assert().isEqualTo("system")
    }

    @Test
    fun `a shared-writer confined to a space naming reserved owner (shared) must not mutate another space's shared views (#9307)`() {
        val definition = definition()
        val aliceSpaceA = signedIn("alice", USER_ROLE, ViewStoreRoles.SHARED_WRITER, space = "space-a")
        val bobSpaceA = signedIn("bob", USER_ROLE, space = "space-a")
        val bobSpaceB = signedIn("bob", USER_ROLE, space = "space-b")
        val mallorySpaceB = signedIn("mallory", USER_ROLE, ViewStoreRoles.SHARED_WRITER, space = "space-b")
        val sharedInA = createSharedView(aliceSpaceA, definition)

        // Cross-space writes by a shared-writer in space-b cannot rename, save, claim, or delete space-a's shared view.
        store.post("/view-store/view/$sharedInA/rename-view", """{"title":"Tampered"}""", mallorySpaceB.shared)
            .status.assert().isEqualTo(NOT_FOUND)
        store.post("/view-store/view/$sharedInA/save-view", """{"config":$RECORD}""", mallorySpaceB.shared)
            .status.assert().isEqualTo(NOT_FOUND)
        store.post("/view-store/view/$sharedInA/claim-view", "{}", mallorySpaceB.shared)
            .status.assert().isEqualTo(NOT_FOUND)
        store.delete("/view-store/view/$sharedInA", mallorySpaceB.shared)
            .status.assert().isEqualTo(NOT_FOUND)
        store.post(
            "/view-store/view/$sharedInA/rename-view",
            """{"title":"Tampered"}""",
            mallorySpaceB.with(WowHeaders.SCOPE, """owner="${ViewStoreContext.SHARED_OWNER_ID}", space="space-a""""),
        ).assertProblem(FORBIDDEN, "wow.auth.forbidden")

        // Same-space non-writer still cannot mutate shared view; same-space shared-writer can create and rename.
        store.post("/view-store/view/$sharedInA/rename-view", """{"title":"Forbidden"}""", bobSpaceA.shared)
            .assertProblem(FORBIDDEN, "wow.auth.forbidden")
        store.post("/view-store/view/$sharedInA/rename-view", """{"title":"Space A Renamed"}""", aliceSpaceA.shared)
            .assertOk()
        val createdSharedInA = create(aliceSpaceA.shared, definition).assertOk().id
        list(bobSpaceA.shared, definition).assertOk().ids.assert()
            .containsExactlyInAnyOrder(sharedInA, createdSharedInA)
        list(bobSpaceB.shared, definition).assertOk().ids.assert().isEmpty()
    }

    @Test
    fun `a caller confined to a space naming reserved owner (shared) must not read or mutate no-space wording or shared preferences (#9307)`() {
        val definition = definition()
        val dataset = "sales-${UUID.randomUUID()}"
        val noSpaceAdmin = signedIn("admin", USER_ROLE, ViewStoreRoles.SHARED_WRITER)
        val aliceSpaceA = signedIn("alice", USER_ROLE, ViewStoreRoles.SHARED_WRITER, space = "space-a")
        val bobSpaceB = signedIn("bob", USER_ROLE, ViewStoreRoles.SHARED_WRITER, space = "space-b")

        // No-space dataset wording stays isolated when a spaced shared-writer sends Wow-Scope: owner="(shared)".
        setWording(noSpaceAdmin, dataset, "NoSpaceTitle").assertOk()
        wordingTitles(aliceSpaceA.shared, dataset).assert().isEmpty()
        clearWording(aliceSpaceA.shared, dataset).assertProblem(NOT_FOUND, "wow.aggregate.not-found")
        wordingTitles(noSpaceAdmin, dataset).assert().containsExactly("NoSpaceTitle")
        setWording(aliceSpaceA.shared, dataset, "SpaceATitle").assertOk()
        wordingTitles(noSpaceAdmin, dataset).assert().containsExactly("NoSpaceTitle")
        wordingTitles(aliceSpaceA.shared, dataset).assert().containsExactly("SpaceATitle")
        wordingTitles(bobSpaceB.shared, dataset).assert().isEmpty()

        // No-space (shared) preferences stay isolated when a spaced shared-writer sends Wow-Scope: owner="(shared)".
        setPreferences(noSpaceAdmin.shared, definition, "no-space-shared").assertOk()
        preferencesOrders(aliceSpaceA.shared, definition).assert().isEmpty()
        setPreferences(aliceSpaceA.shared, definition, "space-a-shared").assertOk()
        preferencesOrders(noSpaceAdmin.shared, definition).assert().containsExactly("no-space-shared")
        preferencesOrders(aliceSpaceA.shared, definition).assert().containsExactly("space-a-shared")
        preferencesOrders(bobSpaceB.shared, definition).assert().isEmpty()
    }

    private fun setPreferences(who: Who, definition: String, order: String): Answer =
        store.post(PREFERENCES, """{"definitionId":"$definition","order":["$order"]}""", who)

    /** The orders of the preferences of [definition] [who] reads, one per stream it sees. */
    private fun preferencesOrders(who: Who, definition: String): List<String> = store.post(
        PREFERENCES_QUERY,
        """{"kind":"list","filter":{"op":"eq","field":"state.definitionId","value":"$definition"}}""",
        who,
    ).assertOk().json["list"].values().map { it["state"]["order"].values().joinToString { order -> order.asString() } }

    private fun setWording(who: Who, dataset: String, title: String): Answer =
        store.post(WORDING, """{"dataset":"$dataset","title":"$title"}""", who)

    private fun clearWording(who: Who, dataset: String): Answer =
        store.post(WORDING_CLEAR, """{"dataset":"$dataset"}""", who)

    /** The titles of the wordings of [dataset] [who] reads, one per stream it sees; a cleared one's is `null`. */
    private fun wordingTitles(who: Who, dataset: String): List<String> = store.post(
        WORDING_QUERY,
        """{"kind":"list","filter":{"op":"eq","field":"state.dataset","value":"$dataset"}}""",
        who,
    ).assertOk().json["list"].values().map { it["state"]["title"] }.map { if (it.isNull) "null" else it.asString() }

    @Test
    fun `a caller's preferences and a dataset's wording should be one per space (#8976)`() {
        val definition = definition()
        val dataset = "sales-${UUID.randomUUID()}"
        val inA = signedIn("alice", USER_ROLE, ViewStoreRoles.SHARED_WRITER, space = "space-a")
        val inB = signedIn("alice", USER_ROLE, ViewStoreRoles.SHARED_WRITER, space = "space-b")

        val preferencesInA = setPreferences(inA, definition, "a").assertOk().id
        setPreferences(inB, definition, "b").assertOk().id.assert().isNotEqualTo(preferencesInA)
        preferencesOrders(inA, definition).assert().containsExactly("a")
        preferencesOrders(inB, definition).assert().containsExactly("b")

        val wordingInA = setWording(inA, dataset, "A").assertOk().id
        setWording(inB, dataset, "B").assertOk().id.assert().isNotEqualTo(wordingInA)
        wordingTitles(inA, dataset).assert().containsExactly("A")
        wordingTitles(inB, dataset).assert().containsExactly("B")
        clearWording(inB, dataset).assertOk()
        wordingTitles(inB, dataset).assert().containsExactly("null")
        wordingTitles(inA, dataset).assert().containsExactly("A")
        clearWording(inA, dataset).assertOk()
        wordingTitles(inA, dataset).assert().containsExactly("null")
    }

    @Test
    fun `a caller given a space later should start empty in it, its own no-space ones kept apart (#8976)`() {
        val definition = definition()
        val dataset = "sales-${UUID.randomUUID()}"
        val none = signedIn("alice", USER_ROLE, ViewStoreRoles.SHARED_WRITER)
        val inA = signedIn("alice", USER_ROLE, ViewStoreRoles.SHARED_WRITER, space = "space-a")

        setPreferences(none, definition, "none").assertOk()
        preferencesOrders(inA, definition).assert().isEmpty()
        setPreferences(inA, definition, "a").assertOk()
        preferencesOrders(none, definition).assert().containsExactly("none")
        preferencesOrders(inA, definition).assert().containsExactly("a")

        setWording(none, dataset, "none").assertOk()
        wordingTitles(inA, dataset).assert().isEmpty()
        setWording(inA, dataset, "A").assertOk()
        wordingTitles(none, dataset).assert().containsExactly("none")
        wordingTitles(inA, dataset).assert().containsExactly("A")
        clearWording(inA, dataset).assertOk()
        wordingTitles(none, dataset).assert().containsExactly("none")
        clearWording(none, dataset).assertOk()
        wordingTitles(inA, dataset).assert().containsExactly("null")
    }

    /**
     * Worse than `main`, as decided on #8976: there a caller with no space wrote into, read and cleared the preferences
     * and wording a caller in a space created, one stream under one id.
     */
    @Test
    fun `a caller with no space should no longer read, clear or overwrite what a caller in a space wrote (#8976)`() {
        val definition = definition()
        val dataset = "sales-${UUID.randomUUID()}"
        val inA = signedIn("alice", USER_ROLE, ViewStoreRoles.SHARED_WRITER, space = "space-a")
        val none = signedIn("alice", USER_ROLE, ViewStoreRoles.SHARED_WRITER)

        val preferencesInA = setPreferences(inA, definition, "a").assertOk().id
        preferencesOrders(none, definition).assert().isEmpty()
        setPreferences(none, definition, "none").assertOk().id.assert().isNotEqualTo(preferencesInA)
        preferencesOrders(inA, definition).assert().containsExactly("a")

        val wordingInA = setWording(inA, dataset, "A").assertOk().id
        wordingTitles(none, dataset).assert().isEmpty()
        clearWording(none, dataset).assertProblem(NOT_FOUND, "wow.aggregate.not-found")
        setWording(none, dataset, "none").assertOk().id.assert().isNotEqualTo(wordingInA)
        wordingTitles(inA, dataset).assert().containsExactly("A")
    }

    /**
     * A caller with no space gets today's ids byte for byte, those `main` and the 9.x view store derived (the 9.x ones
     * `migrate-data` keeps are pinned in `ScopedIdsTest`), so no stream of a deployment without spaces moves.
     */
    @Test
    fun `a caller with no space should write under today's ids (#8976)`() {
        val none = signedIn("alice", USER_ROLE, ViewStoreRoles.SHARED_WRITER)
        setPreferences(none, "orders-8976-golden", "none").assertOk().id.assert()
            .isEqualTo("a2321d35b24d31f0beca6006c6ad3dff")
        setWording(none, "sales-8976-golden", "none").assertOk().id.assert()
            .isEqualTo("1094ed099764c9bb9610ea003338ba1d")
    }

    /**
     * The parts of an id are joined by NUL, so a definition or dataset holding one could derive, for a caller with no
     * space, the id a caller in a space derives for another and take it first. Over HTTP the edge refuses a body
     * holding NUL before the view store sees it; the view store refuses any control character itself (#8976), as the
     * command topic is not behind that edge (`DerivedIdsTest` holds that path).
     */
    @Test
    fun `a definition or dataset holding a control character should be refused (#8976)`() {
        val definition = definition()
        val dataset = "sales-${UUID.randomUUID()}"
        val none = signedIn("alice", USER_ROLE, ViewStoreRoles.SHARED_WRITER)
        val inA = signedIn("alice", USER_ROLE, ViewStoreRoles.SHARED_WRITER, space = "space-a")

        setPreferences(none, "$definition\\u0000space-a", "none").assertProblem(BAD_REQUEST, "wow.command.malformed")
        setPreferences(none, "$definition\\u0001", "none")
            .assertProblem(BAD_REQUEST, ViewStoreRejections.INVALID).json["detail"].asString()
            .assert().contains("control character")
        setWording(none, "$dataset\\u0001", "none").assertProblem(BAD_REQUEST, ViewStoreRejections.INVALID)
        setPreferences(inA, definition, "a").assertOk()
        preferencesOrders(inA, definition).assert().containsExactly("a")
        setWording(inA, dataset, "A").assertOk()
        wordingTitles(inA, dataset).assert().containsExactly("A")
    }

    @Test
    fun `an identity without an app should write and read nothing, whatever app the client declares`() {
        val alice = signedIn("alice", USER_ROLE, app = "").with(APP_ID_HEADER, APP)
        create(alice, definition()).assertProblem(BAD_REQUEST, ViewStoreRejections.APP_REQUIRED)
        store.post(VIEW_QUERY, """{"kind":"list","filter":{"op":"match-all"}}""", alice)
            .assertProblem(BAD_REQUEST, "wow.query.malformed")
        store.get(SYSTEM_VIEWS, alice).assertProblem(BAD_REQUEST, ViewStoreRejections.APP_REQUIRED)
    }

    @Test
    fun `a request without an identity should be answered 401`() {
        val app = Who(mapOf(APP_ID_HEADER to APP))
        create(app, definition()).status.assert().isEqualTo(UNAUTHORIZED)
        list(app, definition()).status.assert().isEqualTo(UNAUTHORIZED)
        store.get(SYSTEM_VIEWS, app).status.assert().isEqualTo(UNAUTHORIZED)
    }

    private fun createDashboard(who: Who, definition: String, title: String, referencedViewId: String): Answer =
        store.post(
            VIEWS,
            """{"definitionId":"$definition","title":"$title","config":{"kind":"dashboard","columns":24,"fixed":{"op":"and","children":[]},"tabs":[],"fields":[],"panels":[{"click":{"instanceId":"$referencedViewId"}}]}}""",
            who,
        )

    @Test
    fun `claim-view by a space-confined caller must not leak unspaced or other-space dashboard titles or ids`() {
        val definition = definition()
        val noSpaceAdmin = signedIn("admin", USER_ROLE, ViewStoreRoles.SHARED_WRITER)
        val bobSpaceA = signedIn("bob", USER_ROLE, ViewStoreRoles.SHARED_WRITER, space = "space-a")
        val carolSpaceB = signedIn("carol", USER_ROLE, ViewStoreRoles.SHARED_WRITER, space = "space-b")
        val platformAdmin =
            signedIn("sys", USER_ROLE, ViewStoreRoles.SYSTEM_WRITER, tenant = ViewStoreContext.SYSTEM_TENANT_ID)

        val viewInA = create(bobSpaceA.shared, definition).assertOk().id

        // 1. Referenced only by a no-space shared dashboard: 409 without leaking title, id, or boards entry.
        val unspacedBoardTitle = "Unspaced Confidential Board"
        val unspacedBoardId = createDashboard(noSpaceAdmin.shared, definition, unspacedBoardTitle, viewInA)
            .assertOk().id
        val unspacedRefusal = store.post("/view-store/view/$viewInA/claim-view", "{}", bobSpaceA.shared)
            .assertProblem(CONFLICT, ViewStoreRejections.REFERENCED_BY_SHARED_DASHBOARD)
        unspacedRefusal.text.assert().doesNotContain(unspacedBoardTitle).doesNotContain(unspacedBoardId)
        unspacedRefusal.json[ViewStoreRejections.BOARDS].values().assert().isEmpty()

        // 2. Also referenced by an other-space (space-b) shared dashboard: still 409 with neither board leaked.
        val spaceBBoardTitle = "Space B Private Board"
        val spaceBBoardId = createDashboard(carolSpaceB.shared, definition, spaceBBoardTitle, viewInA)
            .assertOk().id
        store.delete("/view-store/view/$unspacedBoardId", noSpaceAdmin.shared).assertOk()
        val otherSpaceRefusal = store.post("/view-store/view/$viewInA/claim-view", "{}", bobSpaceA.shared)
            .assertProblem(CONFLICT, ViewStoreRejections.REFERENCED_BY_SHARED_DASHBOARD)
        otherSpaceRefusal.text.assert().doesNotContain(spaceBBoardTitle).doesNotContain(spaceBBoardId)
        otherSpaceRefusal.json[ViewStoreRejections.BOARDS].values().assert().isEmpty()

        // 3. Same-space (space-a) dashboard added alongside space-b dashboard: only same-space dashboard is named.
        val spaceABoardTitle = "Space A Overview"
        val spaceABoardId = createDashboard(bobSpaceA.shared, definition, spaceABoardTitle, viewInA)
            .assertOk().id
        val mixedRefusal = store.post("/view-store/view/$viewInA/claim-view", "{}", bobSpaceA.shared)
            .assertProblem(CONFLICT, ViewStoreRejections.REFERENCED_BY_SHARED_DASHBOARD)
        mixedRefusal.text.assert()
            .contains(spaceABoardTitle)
            .contains(spaceABoardId)
            .doesNotContain(spaceBBoardTitle)
            .doesNotContain(spaceBBoardId)
        mixedRefusal.json[ViewStoreRejections.BOARDS].values()
            .map { it["id"].asString() to it["title"].asString() }
            .assert().containsExactly(spaceABoardId to spaceABoardTitle)

        // 4. Stored system dashboard is readable by everyone and still named even for a space-confined caller.
        store.delete("/view-store/view/$spaceABoardId", bobSpaceA.shared).assertOk()
        store.delete("/view-store/view/$spaceBBoardId", carolSpaceB.shared).assertOk()
        val systemBoardTitle = "Platform Summary"
        val systemBoardId = createDashboard(platformAdmin.system, definition, systemBoardTitle, viewInA)
            .assertOk().id
        val systemRefusal = store.post("/view-store/view/$viewInA/claim-view", "{}", bobSpaceA.shared)
            .assertProblem(CONFLICT, ViewStoreRejections.REFERENCED_BY_SHARED_DASHBOARD)
        systemRefusal.text.assert().contains(systemBoardTitle).contains(systemBoardId)
        systemRefusal.json[ViewStoreRejections.BOARDS].values()
            .map { it["id"].asString() to it["title"].asString() }
            .assert().containsExactly(systemBoardId to systemBoardTitle)
    }

    private companion object {
        /**
         * The request header a CoSec 7 client named its application in, which CoSec 8 reads no more: the service
         * takes the application from the caller its resolver authenticated, never from a header a client sends.
         */
        const val APP_ID_HEADER = "CoSec-App-Id"
        const val APP = "orders-console"
        const val USER_ROLE = "orders-user"
        const val VIEWS = "/view-store/view/create-view"
        const val VIEW_QUERY = "/view-store/view/snapshot/query"
        const val VIEW_EVENTS = "/view-store/view/events/query"
        const val SYSTEM_VIEWS = "/view-store/system-views"
        const val VIEW_BY_ID = "/view-store/views"
        const val PREFERENCES = "/view-store/view_preferences/set-view-preferences"
        const val PREFERENCES_QUERY = "/view-store/view_preferences/snapshot/query"
        const val WORDING = "/view-store/dataset_wording/set-dataset-wording"
        const val WORDING_CLEAR = "/view-store/dataset_wording/clear-dataset-wording"
        const val WORDING_QUERY = "/view-store/dataset_wording/snapshot/query"
        const val RECORD =
            """{"kind":"record","filter":{"op":"and","children":[]},"sort":[],"table":{"columns":[{"field":"id"}]},"card":{"title":"id","fields":[]}}"""
        const val BAD_REQUEST = 400
        const val UNAUTHORIZED = 401
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        const val CONFLICT = 409
    }
}
