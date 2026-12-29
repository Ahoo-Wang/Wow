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
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.wire.DevelopmentHeaders.OWNER
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.test.server.eventually
import me.ahoo.wow.viewstore.api.ViewStoreContext
import me.ahoo.wow.viewstore.api.view.CreateView
import me.ahoo.wow.viewstore.domain.ViewStoreRejections
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode
import java.util.UUID
import me.ahoo.wow.viewstore.api.ViewStoreContract as Contract

/**
 * The view store end to end over HTTP: views created, updated, shared, claimed and queried per owner
 * and tenant (decision D189), preferences and wording by their derived ids, and the application kept apart. Each test
 * works on a definition of its own, so the tests share the server without seeing each other's views. It runs on the
 * memory backend ([ViewStoreMemoryTest]) and on PostgreSQL (`ViewStorePostgresTest`).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class ViewStoreContract {
    /** The view store server the requests go to. */
    protected abstract val store: ViewStoreNode

    @AfterAll
    fun closeStore() {
        store.close()
        afterClose()
    }

    /** What else the test stops once the store is closed, such as its database. */
    protected open fun afterClose() = Unit

    private fun definition(): String = "orders-${UUID.randomUUID()}"

    private fun create(who: Who, definition: String, title: String = "Orders", config: String = RECORD): String =
        store.post(VIEWS, """{"definitionId":"$definition","title":"$title","config":$config}""", who).assertOk().id

    /** The views of [definition] [who] lists, by id. */
    private fun list(who: Who, definition: String): List<String> = store.post(
        VIEW_QUERY,
        """{"kind":"list","filter":{"op":"eq","field":"state.definitionId","value":"$definition"},
            "sort":[{"field":"firstEventTime","direction":"asc"}]}""",
        who,
    ).assertOk().ids

    @Test
    fun `a user should create, save, rename and delete a personal view only it sees`() {
        val definition = definition()
        val id = create(ALICE, definition, title = "  Open orders ")
        store.post("/view-store/view/$id/save-view", """{"config":$DASHBOARD}""", ALICE).assertOk()
            .json["version"].asInt().assert().isEqualTo(2)
        store.post("/view-store/view/$id/rename-view", """{"title":"Closed orders"}""", ALICE, ifMatch(2))
            .assertOk().json["version"].asInt().assert().isEqualTo(3)
        // A stale version is refused with If-Match as 412.
        store.post("/view-store/view/$id/rename-view", """{"title":"Late"}""", ALICE, ifMatch(2))
            .assertProblem(PRECONDITION_FAILED, "wow.aggregate.version-mismatch")
        val single = store.post(VIEW_QUERY, """{"kind":"single","filter":{"op":"id","value":"$id"}}""", ALICE)
            .assertOk().json
        single["ownerId"].asString().assert().isEqualTo("alice")
        single["state"].let { state ->
            state["title"].asString().assert().isEqualTo("Closed orders")
            state["audience"].asString().assert().isEqualTo("personal")
            state["kind"].asString().assert().isEqualTo("dashboard")
            state["config"]["panels"][0]["instanceId"].asString().assert().isEqualTo("v1")
        }
        list(ALICE, definition).assert().containsExactly(id)
        list(BOB, definition).assert().isEmpty()
        store.post("/view-store/view/$id/rename-view", """{"title":"Mine"}""", BOB)
            .assertProblem(NOT_FOUND, "wow.aggregate.not-found")
        store.delete("/view-store/view/$id", ALICE).assertOk()
        list(ALICE, definition).assert().isEmpty()
    }

    @Test
    fun `a view should be kept in its tenant`() {
        val definition = definition()
        val id = create(ALICE, definition)
        list(ALICE_ELSEWHERE, definition).assert().isEmpty()
        create(ALICE_ELSEWHERE, definition).assert().isNotEqualTo(id)
        list(ALICE, definition).assert().containsExactly(id)
    }

    @Test
    fun `sharing should move a view to (shared), and claiming it to the user who claims it`() {
        val definition = definition()
        val id = create(ALICE, definition)
        // Sharing publishes the view to the tenant's shared list: it takes the shared role, sent as its user (#6920).
        store.post("/view-store/view/$id/share-view", "{}", ALICE).assertProblem(FORBIDDEN, "wow.auth.forbidden")
        list(BOB.shared, definition).assert().isEmpty()
        store.post("/view-store/view/$id/share-view", "{}", ALICE_SHARING, MOVED).assertOk()
        list(ALICE, definition).assert().isEmpty()
        list(BOB.shared, definition).assert().containsExactly(id)
        // Shared again: nothing changes. Version 2 shared it, version 3 is the saga's move to (shared).
        store.post("/view-store/view/$id/share-view", "{}", CAROL.shared).assertOk()
            .json["version"].asInt().assert().isEqualTo(3)
        // Writing a shared view takes the shared role.
        store.post("/view-store/view/$id/rename-view", """{"title":"Team"}""", BOB.shared)
            .assertProblem(FORBIDDEN, "wow.auth.forbidden")
        store.post("/view-store/view/$id/claim-view", "{}", BOB.shared).assertProblem(FORBIDDEN, "wow.auth.forbidden")
        store.post("/view-store/view/$id/claim-view", "{}", CAROL.shared, MOVED).assertOk()
        list(CAROL, definition).assert().containsExactly(id)
        list(BOB.shared, definition).assert().isEmpty()
        val view = store.post(VIEW_QUERY, """{"kind":"single","filter":{"op":"id","value":"$id"}}""", CAROL).json
        view["ownerId"].asString().assert().isEqualTo("carol")
        view["state"]["audience"].asString().assert().isEqualTo("personal")
    }

    @Test
    fun `a shared view a shared dashboard shows should stay shared`() {
        val definition = definition()
        val view = create(CAROL.shared, definition)
        // A title with " (" in it, which a client parsing the detail would cut.
        val board = create(CAROL.shared, definition, title = "Weekly (team) board", config = dashboardOf(view))
        val problem = store.post("/view-store/view/$view/claim-view", "{}", CAROL.shared)
            .assertProblem(CONFLICT, ViewStoreRejections.REFERENCED_BY_SHARED_DASHBOARD).json
        problem["detail"].asString().assert().contains("Weekly (team) board")
        problem[ViewStoreRejections.BOARDS].values().map { it["id"].asString() to it["title"].asString() }.assert()
            .containsExactly(board to "Weekly (team) board")
    }

    @Test
    fun `a shared view a stored system dashboard shows should stay shared, as for a shared dashboard`() {
        // A stored system dashboard is every reader's, as a shared one is: the view made personal would be blank on
        // it for all but its new owner (D486 ④).
        val definition = definition()
        val view = create(CAROL.shared, definition)
        val board = create(ADMIN.system, definition, title = "Platform board", config = dashboardOf(view))
        val problem = store.post("/view-store/view/$view/claim-view", "{}", CAROL.shared)
            .assertProblem(CONFLICT, ViewStoreRejections.REFERENCED_BY_SHARED_DASHBOARD).json
        problem[ViewStoreRejections.BOARDS].values().map { it["id"].asString() to it["title"].asString() }.assert()
            .containsExactly(board to "Platform board")
        // Once it is unpublished, nothing holds the view shared.
        store.delete("/view-store/view/$board", ADMIN.system).assertOk()
        store.post("/view-store/view/$view/claim-view", "{}", CAROL.shared, MOVED).assertOk()
    }

    @Test
    fun `a stored system view should be written by a system writer and read by everyone`() {
        val definition = definition()
        val id = create(ADMIN.system, definition)
        list(ALICE.system, definition).assert().containsExactly(id)
        list(ALICE_ELSEWHERE.system, definition).assert().containsExactly(id)
        // The anonymous caller of development names the reserved owners too, and reads there (#7333).
        list(Who.ANONYMOUS.system, definition).assert().containsExactly(id)
        // A caller of another tenant naming the system views writes nothing there: the kernel's backstop (#7346).
        store.post(VIEWS, """{"definitionId":"$definition","title":"Mine","config":$RECORD}""", ALICE.system)
            .assertProblem(FORBIDDEN, "wow.auth.forbidden").json["detail"].asString().assert()
            .startsWith("A caller of tenant (0) may not send a command into tenant (platform)")
        store.post("/view-store/view/$id/share-view", "{}", ADMIN.system)
            .assertProblem(FORBIDDEN, ViewStoreRejections.SYSTEM_VIEW_READ_ONLY)
    }

    /**
     * The system target named without its tenant, the caller's own `(platform)` (#7564): the same reserved target as
     * the tenant written out, on the command route and through the node's own command client, which keeps the caller's
     * own tenant beside a scope. Admission names it; the view store's authorizer decides the write.
     */
    @Test
    fun `the system views named without their tenant should be the reserved target the authorizer decides (#7564)`() {
        val definition = definition()
        val omitted = """owner="${ViewStoreContext.SYSTEM_OWNER_ID}""""
        val body = """{"definitionId":"$definition","title":"Board","config":$RECORD}"""
        // The route: the system writer writes there, the tenant written or not.
        val written = create(ADMIN.with(WowHeaders.SCOPE, omitted), definition)
        val explicit = create(ADMIN.system, definition)
        list(ALICE.system, definition).assert().containsExactlyInAnyOrder(written, explicit)
        // A caller of the platform without the system writer's role is refused by the authorizer, in either form, with
        // the status and code `main` gave it in both (there admission refused the omitted form), and nothing is written:
        // the system writer then creates that view and writes those preferences as never written.
        val reader = Who.user("reader", ViewStoreContext.SYSTEM_TENANT_ID)
        val refusedView = "/view-store/view/refused-${UUID.randomUUID()}/create-view"
        val preferences = """{"definitionId":"$definition","order":["v1"]}"""
        for (who in listOf(reader.with(WowHeaders.SCOPE, omitted), reader.system)) {
            for (write in listOf(store.post(refusedView, body, who), store.post(PREFERENCES, preferences, who))) {
                write.assertProblem(FORBIDDEN, "wow.auth.forbidden").json["detail"].asString().assert()
                    .doesNotContain("may not act in another scope")
            }
        }
        // A read in the omitted form reads what the full form reads, which `main` admitted, with or without the role.
        for (who in listOf(ADMIN, reader)) {
            list(who.with(WowHeaders.SCOPE, omitted), definition).assert().isEqualTo(list(who.system, definition))
                .containsExactlyInAnyOrder(written, explicit)
        }
        val created = store.post(refusedView, body, ADMIN.system).assertOk().id
        created.assert().isEqualTo(refusedView.removePrefix("/view-store/view/").removeSuffix("/create-view"))
        store.post(VIEW_EVENTS, """{"kind":"list","filter":{"op":"id","value":"$created"}}""", ADMIN.system)
            .assertOk().json["list"].values().map { it["version"].asInt() }.assert().containsExactly(1)
        store.post(PREFERENCES, preferences, ADMIN.system, ifMatch(0)).assertOk().json["version"].asInt().assert()
            .isEqualTo(1)
        // A caller of another tenant naming (system) alone names its own tenant's (system), which is not reserved.
        store.post(VIEWS, body, ALICE_SHARING.with(WowHeaders.SCOPE, omitted))
            .assertProblem(FORBIDDEN, "wow.auth.forbidden")
            .json["detail"].asString().assert().contains("may not act in another scope")
        // The node's command client, naming the system views with the caller's own tenant written: the same answers.
        val client = store.context.getBean(CommandClient::class.java)
        val system = TargetScope.of(ViewStoreContext.SYSTEM_TENANT_ID, Scope(ViewStoreContext.SYSTEM_OWNER_ID))
        val view = CreateView(definition, "Client", RECORD_MAP)
        fun request() = CommandRequest.builder(view).targetScope(system).build()
        fun platformCaller(vararg roles: String) = Caller.of(
            tenantId = ViewStoreContext.SYSTEM_TENANT_ID,
            scope = Scope("admin"),
            subject = "admin",
            roles = roles.toList(),
            attributes = mapOf(Caller.APP to listOf(Who.APP)),
        )
        val sent = runBlocking { client.of(platformCaller(ViewStoreRoles.SYSTEM_WRITER)).wait(request()) }.ref.id
        list(ALICE.system, definition).assert().contains(sent)
        val refused = assertThrows<CommandRejectedException> {
            runBlocking { client.of(platformCaller()).wait(request()) }
        }
        refused.code.assert().isEqualTo("wow.auth.forbidden")
        refused.error.message.assert().doesNotContain("may not act in another scope")
    }

    /**
     * The shared preferences named with the caller's own tenant written, as a Kotlin client's header now writes it
     * (#7564): the view store's resolver and admission ask one rule (`ReservedTargets.reserves`), so a shared writer
     * acts as `(shared)` in either form and writes the same shared preferences. The matrix's `viewer`, whose own owner is
     * `(shared)`, writing its own place in full, is its own request: the resolver leaves it, admission takes no target.
     */
    @Test
    fun `shared preferences named with the caller's own tenant written should be the same shared preferences (#7564)`() {
        val definition = definition()
        val written = """tenant="${Caller.DEFAULT_TENANT}", owner="${ViewStoreContext.SHARED_OWNER_ID}""""
        val body = """{"definitionId":"$definition","order":["v1"]}"""
        // Without the shared writer's role the authorizer refuses it in either form, never admission, with the status
        // and code `main` gave it in both, and nothing is written: the shared writer then writes the shared preferences
        // as never written.
        for (who in listOf(ALICE.shared, ALICE.with(WowHeaders.SCOPE, written))) {
            store.post(PREFERENCES, body, who).assertProblem(FORBIDDEN, "wow.auth.forbidden").json["detail"].asString()
                .assert().doesNotContain("may not act in another scope")
        }
        val first = store.post(PREFERENCES, body, CAROL.shared, ifMatch(0)).assertOk()
        first.json["version"].asInt().assert().isEqualTo(1)
        val omitted = first.id
        // The matrix's viewer, whose own owner is (shared), with the shared writer's role.
        val viewer = Who.user("viewer", null, ViewStoreRoles.SHARED_WRITER)
            .with(OWNER, ViewStoreContext.SHARED_OWNER_ID)
        val writers = listOf(
            CAROL.with(WowHeaders.SCOPE, written),
            viewer.shared,
            viewer.with(WowHeaders.SCOPE, written),
        )
        for (who in writers) {
            store.post(PREFERENCES, body, who).assertOk().id.assert().isEqualTo(omitted)
        }
    }

    /** The system target, which any caller names, reads the system views by id, never the platform's shared views. */
    @Test
    fun `a caller naming the system views should read a view by id as a system view alone (#7511)`() {
        val definition = definition()
        val sharing = Who.user("pat", ViewStoreContext.SYSTEM_TENANT_ID, ViewStoreRoles.SHARED_WRITER)
        val platformShared = create(sharing.shared, definition)
        // A caller of the platform's tenant reads it, as any tenant's caller reads its tenant's shared views.
        store.get("$VIEW_BY_ID/$platformShared", sharing).assertOk().json["scope"].asString().assert()
            .isEqualTo("shared")
        store.get("$VIEW_BY_ID/$platformShared", ALICE.system).assertProblem(NOT_FOUND, ViewStoreRejections.NOT_FOUND)
        val stored = create(ADMIN.system, definition)
        store.get("$VIEW_BY_ID/$stored", ALICE.system).assertOk().json.let { view ->
            view["scope"].asString().assert().isEqualTo("system")
            view["source"].asString().assert().isEqualTo("stored")
        }
    }

    @Test
    fun `the system writer held in another tenant than the platform's should be refused on every request (#7346)`() {
        val elsewhere = Who.user("mallory", null, ViewStoreRoles.SYSTEM_WRITER)
        val definition = definition()
        store.post(VIEWS, """{"definitionId":"$definition","title":"Everyone","config":$RECORD}""", elsewhere.system)
            .assertProblem(FORBIDDEN, "wow.auth.forbidden").json["detail"].asString().assert()
            .contains("holds ${ViewStoreRoles.SYSTEM_WRITER}, a platform role")
        // Refused whatever it asks, its own views too: the role is refused, not dropped.
        store.post(VIEWS, """{"definitionId":"$definition","title":"Mine","config":$RECORD}""", elsewhere)
            .assertProblem(FORBIDDEN, "wow.auth.forbidden")
        list(ALICE.system, definition).assert().isEmpty()
        // A tenant's shared writer still writes its tenant's shared views, which its tenant reads.
        val shared = create(CAROL.shared, definition)
        list(ALICE.shared, definition).assert().containsExactly(shared)
    }

    @Test
    fun `a write that acts as no owner should reach no view (R2_3-2)`() {
        // The kernel checks only the parts of the scope a command has (D189): without the authorizer's rule, the
        // anonymous caller, whose scope has no owner, would rename or delete the shared view of its tenant.
        val shared = create(CAROL.shared, definition())
        store.post("/view-store/view/$shared/rename-view", """{"title":"Anyone's"}""", Who.ANONYMOUS)
            .assertProblem(FORBIDDEN, "wow.auth.forbidden")
        store.delete("/view-store/view/$shared", Who.ANONYMOUS).assertProblem(FORBIDDEN, "wow.auth.forbidden")
        val mine = create(ALICE, definition())
        store.post("/view-store/view/$mine/rename-view", """{"title":"Anyone's"}""", Who.ANONYMOUS)
            .assertProblem(FORBIDDEN, "wow.auth.forbidden")
        store.post("/view-store/view/$shared/rename-view", """{"title":"Renamed"}""", CAROL.shared).assertOk()
    }

    @Test
    fun `a shared write records actedElsewhere false when the resolver makes the reserved owner the caller's (#8167)`() {
        val id = create(CAROL.shared, definition())
        // The resolver makes (shared) the caller's own owner, so both written forms resolve to the caller's own place
        // and record actedElsewhere = false (#8167).
        val events = """{"kind":"list","filter":{"op":"id","value":"$id"}}"""
        store.post(VIEW_EVENTS, events, CAROL.shared)
            .assertOk().json["list"].values().single()["operator"]["actedElsewhere"]
            .asBoolean().assert().isFalse()
    }

    @Test
    fun `a view's owner should change only by sharing or claiming`() {
        val id = create(ALICE, definition())
        store.post("/view-store/view/$id/wow.lifecycle.transfer-owner", """{"ownerId":"bob"}""", ALICE)
            .assertProblem(FORBIDDEN, "wow.auth.forbidden")
        // Nobody signed in reads the shared views, and writes none.
        val shared = create(CAROL.shared, definition())
        store.post(VIEW_QUERY, """{"kind":"single","filter":{"op":"id","value":"$shared"}}""", Who.ANONYMOUS.shared)
            .assertOk()
        store.post(VIEWS, """{"definitionId":"d","title":"Anyone's","config":$RECORD}""", Who.ANONYMOUS.shared)
            .assertProblem(FORBIDDEN, "wow.auth.forbidden")
            .json["detail"].asString().assert().startsWith("An anonymous caller")
        // A view's events and state are read in its application, as its snapshot is queried (review A3-11).
        val events = """{"kind":"list","filter":{"op":"id","value":"$id"}}"""
        store.post(VIEW_EVENTS, events, ALICE)
            .assertOk().json["list"].values().map { it["version"].asInt() }.assert().containsExactly(1)
        store.post(VIEW_EVENTS, events, ALICE.withoutApp).assertProblem(BAD_REQUEST, "wow.query.malformed")
        store.post(VIEW_EVENTS, events, ALICE.inApp("other-console"))
            .assertOk().json["list"].values().assert().isEmpty()
        store.get("/view-store/view/$id/state", ALICE).assertOk()
        store.get("/view-store/view/$id/state", ALICE.withoutApp).assertProblem(BAD_REQUEST, "wow.query.malformed")
        store.get("/view-store/view/$id/state", ALICE.inApp("other-console"))
            .assertProblem(NOT_FOUND, "wow.aggregate.not-found")
        // Acting as another user is refused: only the reserved owners are open to Wow-Scope.
        store.post(
            VIEW_QUERY,
            """{"kind":"list","filter":{"op":"match-all"}}""",
            ALICE.with(WowHeaders.SCOPE, "owner=bob")
        )
            .assertProblem(FORBIDDEN, "wow.auth.forbidden")
        store.post(
            VIEW_QUERY,
            """{"kind":"list","filter":{"op":"match-all"}}""",
            ALICE.with(WowHeaders.SCOPE, "owner=")
        )
            .assertProblem(BAD_REQUEST, "wow.request.malformed")
    }

    @Test
    fun `a view should be kept in its application`() {
        val definition = definition()
        val id = create(ALICE, definition)
        list(ALICE.inApp("other-console"), definition).assert().isEmpty()
        store.post("/view-store/view/$id/rename-view", """{"title":"Elsewhere"}""", ALICE.inApp("other-console"))
            .assertProblem(NOT_FOUND, ViewStoreRejections.NOT_FOUND)
        store.delete("/view-store/view/$id", ALICE.inApp("other-console"))
            .assertProblem(NOT_FOUND, ViewStoreRejections.NOT_FOUND)
        store.delete("/view-store/view/$id", ALICE.withoutApp)
            .assertProblem(BAD_REQUEST, ViewStoreRejections.APP_REQUIRED)
        list(ALICE, definition).assert().containsExactly(id)
        store.post(VIEWS, """{"definitionId":"$definition","title":"No app","config":$RECORD}""", ALICE.withoutApp)
            .assertProblem(BAD_REQUEST, ViewStoreRejections.APP_REQUIRED)
        store.post(VIEW_QUERY, """{"kind":"list","filter":{"op":"match-all"}}""", ALICE.withoutApp)
            .assertProblem(BAD_REQUEST, "wow.query.malformed")
        store.post(VIEWS, """{"definitionId":"$definition","title":"Open","config":{"kind":"chart"}}""", ALICE)
            .assertProblem(BAD_REQUEST, ViewStoreRejections.INVALID)
        // Malformed per-kind config skeletons are rejected at write with 400 view-store.invalid (#9142).
        store.post(
            VIEWS,
            """{"definitionId":"$definition","title":"Bad record","config":{"kind":"record","filter":"oops"}}""",
            ALICE
        )
            .assertProblem(BAD_REQUEST, ViewStoreRejections.INVALID)
        store.post(
            VIEWS,
            """{"definitionId":"$definition","title":"Bad analysis","config":{"kind":"analysis"}}""",
            ALICE
        )
            .assertProblem(BAD_REQUEST, ViewStoreRejections.INVALID)
        store.post(
            VIEWS,
            """{"definitionId":"$definition","title":"Bad board","config":{"kind":"dashboard","panels":[{"owned":null}]}}""",
            ALICE
        )
            .assertProblem(BAD_REQUEST, ViewStoreRejections.INVALID)
        store.post("/view-store/view/$id/save-view", """{"config":{"kind":"record"}}""", ALICE)
            .assertProblem(BAD_REQUEST, ViewStoreRejections.INVALID)
        // A write that acts as no owner is refused before the aggregate sees it (review R2.3-2).
        store.post(VIEWS, """{"definitionId":"$definition","title":"Nobody's","config":$RECORD}""", Who.ANONYMOUS)
            .assertProblem(FORBIDDEN, "wow.auth.forbidden")
    }

    @Test
    fun `preferences should be written by their derived id, once as never written`() {
        val definition = definition()
        val body = """{"definitionId":"$definition","order":["v2","v1"],"defaultInstanceId":"v2","autoRun":true}"""
        val first = store.post(PREFERENCES, body, ALICE, ifMatch(0)).assertOk()
        first.json["version"].asInt().assert().isEqualTo(1)
        store.post(PREFERENCES, body.replace("v2\",\"v1", "v1"), ALICE, ifMatch(0))
            .assertProblem(PRECONDITION_FAILED, "wow.aggregate.version-mismatch")
        // A request naming another id is sent to the derived one all the same.
        store.post("/view-store/view_preferences/someone-else/set-view-preferences", body, ALICE).assertOk()
            .id.assert().isEqualTo(first.id)
        val bobs = store.post(PREFERENCES, """{"definitionId":"$definition"}""", BOB, ifMatch(0)).assertOk()
        bobs.id.assert().isNotEqualTo(first.id)
        val query = """{"kind":"single","filter":{"op":"eq","field":"state.definitionId","value":"$definition"}}"""
        store.post(PREFERENCES_QUERY, query, ALICE).assertOk().json["state"]["order"].values().map { it.asString() }
            .assert().containsExactly("v2", "v1")
        store.post(PREFERENCES_QUERY, query, BOB).assertOk().json["state"]["order"].isEmpty.assert().isTrue()
        store.post(PREFERENCES, """{"definitionId":"$definition"}""", ALICE.withoutApp)
            .assertProblem(BAD_REQUEST, ViewStoreRejections.APP_REQUIRED)
    }

    @Test
    fun `a null in the preferences' JSON should be refused, and nothing kept of it`() {
        val definition = definition()
        // Wow's strict JSON command reader refuses null elements in both lists and maps before deciding.
        store.post(PREFERENCES, """{"definitionId":"$definition","order":["a",null]}""", ALICE, ifMatch(0))
            .assertProblem(BAD_REQUEST, "wow.command.malformed")
        store.post(PREFERENCES, """{"definitionId":"$definition","lastTabs":{"b-1":null}}""", ALICE, ifMatch(0))
            .assertProblem(BAD_REQUEST, "wow.command.malformed")
        val valid = """{"definitionId":"$definition","order":["a"],"lastTabs":{"b-1":"t-1"}}"""
        store.post(PREFERENCES, valid, ALICE, ifMatch(0)).assertOk()
        // Keys not stored, holding null, are refused and leave the stored version untouched.
        val added = """{"b-1":"t-1"," ":null,"${"x".repeat(5000)}":null}"""
        store.post(
            PREFERENCES,
            """{"definitionId":"$definition","order":["a"],"lastTabs":$added}""",
            ALICE,
            ifMatch(1),
        ).assertProblem(BAD_REQUEST, "wow.command.malformed")
        store.post(PREFERENCES, valid.replace("[\"a\"]", "[\"b\"]"), ALICE, ifMatch(1))
            .assertOk().json["version"].asInt().assert().isEqualTo(2)
    }

    @Test
    fun `a control character in the preferences' definitionId should be refused`() {
        val definition = definition()
        store.post(PREFERENCES, """{"definitionId":"$definition\u0001"}""", ALICE, ifMatch(0))
            .assertProblem(BAD_REQUEST, ViewStoreRejections.INVALID)
        // Admission takes no NUL in any command, so this one does not reach the aggregate.
        store.post(PREFERENCES, """{"definitionId":"$definition\u0000"}""", ALICE, ifMatch(0))
            .assertProblem(BAD_REQUEST, "wow.command.malformed")
    }

    @Test
    fun `a tenant's wording should be written by the shared role and read by everyone of the tenant`() {
        val dataset = "sales-${UUID.randomUUID()}"
        val body = """{"dataset":"$dataset","title":"Sales","recordNoun":"order","fields":{"amount":{"label":"金额"}}}"""
        store.post(WORDING, body, ALICE).assertProblem(FORBIDDEN, "wow.auth.forbidden")
        val id = store.post(WORDING, body, CAROL, ifMatch(0)).assertOk().id
        val query = """{"kind":"single","filter":{"op":"id","value":"$id"}}"""
        store.post(WORDING_QUERY, query, BOB).assertOk().json["state"].let { state ->
            state["title"].asString().assert().isEqualTo("Sales")
            state["fields"]["amount"]["label"].asString().assert().isEqualTo("金额")
        }
        store.post(WORDING_QUERY, query, ALICE_ELSEWHERE).assertProblem(NOT_FOUND, "wow.query.not-found")
        store.post(WORDING_CLEAR, """{"dataset":"$dataset"}""", CAROL).assertOk()
        store.post(WORDING_QUERY, query, BOB).assertOk().json["state"]["title"].isNull.assert().isTrue()
        store.post(WORDING_CLEAR, """{"dataset":"$dataset"}""", CAROL.withoutApp)
            .assertProblem(BAD_REQUEST, ViewStoreRejections.APP_REQUIRED)
    }

    @Test
    fun `the OpenAPI document should list the view store's routes`() {
        val paths = store.get("/wow/openapi", ALICE).assertOk().json["paths"]
        listOf(VIEWS, "/view-store/view/{id}/claim-view", PREFERENCES, WORDING_CLEAR, VIEW_QUERY).forEach {
            paths.has(it).assert().describedAs(it).isTrue()
        }
    }

    @Test
    fun `the configured system views should be served read-only beside the stored ones`() {
        val listed = store.get("$SYSTEM_VIEWS_PATH?definitionId=$SYSTEM_DEFINITION", ALICE)
            .assertOk().json["views"].values()
        listed.map { it["id"].asString() }.assert().containsExactly("all-orders", "open-orders")
        listed.first().let { view ->
            view["title"].asString().assert().isEqualTo("All orders")
            view["kind"].asString().assert().isEqualTo("record")
            view["source"].asString().assert().isEqualTo("configured")
            view["scope"].asString().assert().isEqualTo("system")
            view["version"].isNull.assert().isTrue()
            view["revision"].asString().assert().hasSize(16)
            view["config"]["table"]["columns"][0]["field"].asString().assert().isEqualTo("id")
        }
        // Another tenant and another application see their own entries.
        store.get("$SYSTEM_VIEWS_PATH?definitionId=$SYSTEM_DEFINITION", ALICE_ELSEWHERE)
            .assertOk().json["views"].values()
            .map { it["id"].asString() }.assert().containsExactly("all-orders", "open-orders", "tenant-2-only")
        store.get("$SYSTEM_VIEWS_PATH?definitionId=$SYSTEM_DEFINITION", ALICE.inApp("other-console"))
            .assertOk().json["views"].values()
            .map { it["id"].asString() }.assert().containsExactly("all-orders", "other-console-only")
        store.get("$VIEW_BY_ID/open-orders", BOB).assertOk().json.let { view ->
            view["title"].asString().assert().isEqualTo("Open orders")
            view["scope"].asString().assert().isEqualTo("system")
            view["source"].asString().assert().isEqualTo("configured")
            view["version"].isNull.assert().isTrue()
        }
        store.get("$VIEW_BY_ID/missing", BOB).assertProblem(NOT_FOUND, ViewStoreRejections.NOT_FOUND)
        store.get(SYSTEM_VIEWS_PATH, ALICE.withoutApp).assertProblem(BAD_REQUEST, ViewStoreRejections.APP_REQUIRED)
        // A configured view is not an aggregate: no route writes it.
        store.post("/view-store/view/all-orders/rename-view", """{"title":"Mine"}""", ADMIN.system)
            .assertProblem(NOT_FOUND, "wow.aggregate.not-found")
        // A stored system view of the same id wins, at its version; one of another definition is listed too.
        store.post(
            "/view-store/view/open-orders/create-view",
            """{"definitionId":"$SYSTEM_DEFINITION","title":"Open orders, stored","config":$DASHBOARD}""",
            ADMIN.system,
        ).assertOk()
        val merged = store.get("$SYSTEM_VIEWS_PATH?definitionId=$SYSTEM_DEFINITION", ALICE)
            .assertOk().json["views"].values()
        merged.map { it["id"].asString() to it["source"].asString() }.assert()
            .containsExactly("all-orders" to "configured", "open-orders" to "stored")
        store.get("$VIEW_BY_ID/open-orders", ALICE).assertOk().json.let { stored ->
            stored["title"].asString().assert().isEqualTo("Open orders, stored")
            stored["version"].asInt().assert().isEqualTo(1)
            stored["kind"].asString().assert().isEqualTo("dashboard")
            stored["source"].asString().assert().isEqualTo("stored")
            stored["revision"].asString().assert().hasSize(16)
        }
        store.get(SYSTEM_VIEWS_PATH, ALICE).assertOk().json["views"].values().map { it["id"].asString() }.assert()
            .contains("all-orders", "open-orders")
    }

    /**
     * The history of a stored system view as an import writes it: the creation at [revision] straight in the log, past
     * the checks of a write. Revision 1 is 9.x's, which records no kind.
     */
    @OptIn(InternalWowApi::class, WowSpi::class)
    private fun importSystemView(id: String, body: String, revision: Int = 1, app: String = Who.APP) {
        val created = """{"title":"Imported","audience":"system","appId":"$app",$body}"""
        val stream = EventStreamRecord(
            Contract.View.TYPE.ref(ViewStoreContext.SYSTEM_TENANT_ID, id),
            version = 1,
            commandId = "import-$id",
            requestId = "import-$id",
            commandType = "view-store.view.CreateView",
            commitTime = 1,
            events = listOf(EventRecord("view-store.view.ViewCreated", revision, created)),
            scope = Scope(ViewStoreContext.SYSTEM_OWNER_ID),
        )
        val log = store.server.bean<ServiceNode>().context(ViewStoreContext.NAME).backends.log
        runBlocking { log.append(stream) }.assert().isInstanceOf(AppendOutcome.Committed::class.java)
    }

    @Test
    fun `a stored system view an import brought should be served as it is stored, though a write would refuse it`() {
        val definition = definition()
        val board = """{"kind":"dashboard","panels":[]}"""
        val refused = """{"definitionId":"$definition","title":"Board","config":$board}"""
        store.post(VIEWS, refused, ADMIN.system).assertProblem(BAD_REQUEST, ViewStoreRejections.INVALID)
        // The board a write refuses, a kind of a later version and an id kept for the views declared in code.
        importSystemView("a-$definition", """"definitionId":"$definition","config":$board""")
        val future = """"definitionId":"$definition","kind":"kanban","config":{"kind":"kanban","lanes":[]}"""
        importSystemView("b-$definition", future, revision = 2)
        importSystemView("system:$definition", """"definitionId":"$definition","config":$RECORD""")
        importSystemView("c-$definition", """"definitionId":"$definition","config":$RECORD""", app = "other-console")
        val written = create(ADMIN.system, definition)
        fun listed(who: Who): List<JsonNode> = store.get("$SYSTEM_VIEWS_PATH?definitionId=$definition", who)
            .assertOk().json["views"].values().toList()
        eventually("the imported views have their snapshots") {
            listed(ALICE).size == 4 && listed(ALICE.inApp("other-console")).size == 1
        }
        val views = listed(ALICE)
        views.map { it["id"].asString() to it["kind"].asString() }.assert().containsExactly(
            "a-$definition" to "dashboard",
            "b-$definition" to "unknown",
            "system:$definition" to "record",
            written to "record",
        )
        views[0]["config"].toString().assert().isEqualTo(board)
        views[1]["config"]["kind"].asString().assert().isEqualTo("kanban")
        views.forEach { view ->
            val read = store.get("$VIEW_BY_ID/${view["id"].asString()}", ALICE).assertOk().json
            listOf("id", "title", "kind", "config", "source", "version", "revision").forEach { field ->
                read[field].assert().describedAs(field).isEqualTo(view[field])
            }
        }
        // Every tenant reads them; another application reads its own alone.
        listed(ALICE_ELSEWHERE).assert().isEqualTo(views)
        listed(ALICE.inApp("other-console")).map { it["id"].asString() }.assert().containsExactly("c-$definition")
        store.get("$VIEW_BY_ID/c-$definition", ALICE).assertProblem(NOT_FOUND, ViewStoreRejections.NOT_FOUND)
        store.get("$VIEW_BY_ID/a-$definition", ALICE.inApp("other-console"))
            .assertProblem(NOT_FOUND, ViewStoreRejections.NOT_FOUND)
    }

    @Test
    fun `a view by id should be read personal, then shared, then system, in the caller's application`() {
        val definition = definition()
        val personal = create(ALICE, definition, title = "Mine")
        store.get("$VIEW_BY_ID/$personal", ALICE).assertOk().json.let { view ->
            view["id"].asString().assert().isEqualTo(personal)
            view["definitionId"].asString().assert().isEqualTo(definition)
            view["title"].asString().assert().isEqualTo("Mine")
            view["kind"].asString().assert().isEqualTo("record")
            view["scope"].asString().assert().isEqualTo("personal")
            view["revision"].asString().assert().isEqualTo("1")
            view["version"].asInt().assert().isEqualTo(1)
            view["config"]["table"]["columns"][0]["field"].asString().assert().isEqualTo("id")
            view["source"].isNull.assert().isTrue()
        }
        // Another user's personal view, another application's or another tenant's view reads as none.
        store.get("$VIEW_BY_ID/$personal", BOB).assertProblem(NOT_FOUND, ViewStoreRejections.NOT_FOUND)
        store.get("$VIEW_BY_ID/$personal", ALICE.inApp("other-console"))
            .assertProblem(NOT_FOUND, ViewStoreRejections.NOT_FOUND)
        store.get("$VIEW_BY_ID/$personal", ALICE_ELSEWHERE).assertProblem(NOT_FOUND, ViewStoreRejections.NOT_FOUND)
        store.get("$VIEW_BY_ID/$personal", ALICE.withoutApp)
            .assertProblem(BAD_REQUEST, ViewStoreRejections.APP_REQUIRED)
        val shared = create(CAROL.shared, definition, title = "Team")
        store.get("$VIEW_BY_ID/$shared", BOB).assertOk().json["scope"].asString().assert().isEqualTo("shared")
        // A saved view shadows a system view of the same id; deleted, the system view is read again.
        store.get("$VIEW_BY_ID/$SHADOWED", ALICE).assertOk().json["scope"].asString().assert().isEqualTo("system")
        store.post(
            "/view-store/view/$SHADOWED/create-view",
            """{"definitionId":"$definition","title":"Mine too","config":$RECORD}""",
            ALICE,
        ).assertOk()
        store.get("$VIEW_BY_ID/$SHADOWED", ALICE).assertOk().json["scope"].asString().assert().isEqualTo("personal")
        store.get("$VIEW_BY_ID/$SHADOWED", BOB).assertOk().json["scope"].asString().assert().isEqualTo("system")
        store.post(
            "/view-store/view/$SHADOWED/create-view",
            """{"definitionId":"$definition","title":"Theirs","config":$RECORD}""",
            CAROL_ELSEWHERE.shared,
        ).assertOk()
        store.get("$VIEW_BY_ID/$SHADOWED", ALICE_ELSEWHERE).assertOk().json["scope"].asString().assert()
            .isEqualTo("shared")
        store.delete("/view-store/view/$SHADOWED", ALICE).assertOk()
        store.get("$VIEW_BY_ID/$SHADOWED", ALICE).assertOk().json["scope"].asString().assert().isEqualTo("system")
    }

    private fun ifMatch(version: Int): Map<String, String> = mapOf(WowHeaders.IF_MATCH to "\"$version\"")

    protected companion object {
        const val SYSTEM_VIEWS_PATH = "/view-store/system-views"
        const val VIEW_BY_ID = "/view-store/views"
        const val SYSTEM_DEFINITION = "system-orders"

        /** A configured system view of every tenant and application that saved views of the same id shadow. */
        const val SHADOWED = "shadowed-orders"

        /** The system views the tests' services configure (`wow.view-store.system-views`). */
        val SYSTEM_VIEWS: Array<Pair<String, Any>> = listOf(
            mapOf("id" to "all-orders", "title" to "All orders"),
            mapOf("id" to "open-orders", "title" to "Open orders", "app-id" to Who.APP),
            mapOf("id" to "tenant-2-only", "title" to "Tenant 2", "tenant-id" to "tenant-2"),
            mapOf("id" to "other-console-only", "title" to "Other console", "app-id" to "other-console"),
            mapOf("id" to SHADOWED, "title" to "Shadowed", "definition-id" to "shadowed"),
        ).flatMapIndexed { index, entry ->
            (mapOf("definition-id" to SYSTEM_DEFINITION, "config" to RECORD) + entry).map { (name, value) ->
                "wow.view-store.system-views[$index].$name" to value as Any
            }
        }.toTypedArray()

        const val VIEWS = "/view-store/view/create-view"
        const val VIEW_QUERY = "/view-store/view/snapshot/query"
        const val VIEW_EVENTS = "/view-store/view/events/query"
        const val PREFERENCES = "/view-store/view_preferences/set-view-preferences"
        const val PREFERENCES_QUERY = "/view-store/view_preferences/snapshot/query"
        const val WORDING = "/view-store/dataset_wording/set-dataset-wording"
        const val WORDING_CLEAR = "/view-store/dataset_wording/clear-dataset-wording"
        const val WORDING_QUERY = "/view-store/dataset_wording/snapshot/query"
        const val RECORD =
            """{"kind":"record","filter":{"op":"and","children":[]},"sort":[],"table":{"columns":[{"field":"id"}]},"card":{"title":"id","fields":[]}}"""
        val RECORD_MAP: Map<String, Any?> = mapOf(
            "kind" to "record",
            "filter" to mapOf("op" to "and", "children" to emptyList<Any>()),
            "sort" to emptyList<Any>(),
            "table" to mapOf("columns" to listOf(mapOf("field" to "id"))),
            "card" to mapOf("title" to "id", "fields" to emptyList<Any>()),
        )
        const val DASHBOARD =
            """{"kind":"dashboard","columns":24,"fixed":{"op":"and","children":[]},"tabs":[],"fields":[],"panels":[{"instanceId":"v1"}]}"""

        fun dashboardOf(view: String): String =
            """{"kind":"dashboard","columns":24,"fixed":{"op":"and","children":[]},"tabs":[],"fields":[],"panels":[{"click":{"instanceId":"$view"}}]}"""

        /** The wait of a share or a claim, until the saga moved the owner and the snapshot holds it. */
        val MOVED: Map<String, String> = mapOf(
            WowHeaders.WAIT to "handled(ViewAudienceSaga.onAudienceChanged)>snapshot"
        )

        val ALICE = Who.user("alice")

        /** Alice with the role that writes (shared), which sharing her views takes. */
        val ALICE_SHARING = Who.user("alice", null, ViewStoreRoles.SHARED_WRITER)
        val BOB = Who.user("bob")
        val CAROL = Who.user("carol", null, ViewStoreRoles.SHARED_WRITER)

        /** The system writer, a platform role: of the platform's tenant, where it counts (#7346). */
        val ADMIN = Who.user("admin", ViewStoreContext.SYSTEM_TENANT_ID, ViewStoreRoles.SYSTEM_WRITER)
        val ALICE_ELSEWHERE = Who.user("alice", "tenant-2")
        val CAROL_ELSEWHERE = Who.user("carol", "tenant-2", ViewStoreRoles.SHARED_WRITER)
        const val BAD_REQUEST = 400
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        const val CONFLICT = 409
        const val PRECONDITION_FAILED = 412
    }
}
