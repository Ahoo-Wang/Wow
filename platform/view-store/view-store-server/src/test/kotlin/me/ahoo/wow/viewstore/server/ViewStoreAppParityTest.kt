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
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import me.ahoo.wow.test.server.Answer
import me.ahoo.wow.viewstore.api.ViewStoreContext
import me.ahoo.wow.viewstore.domain.ScopedIds
import me.ahoo.wow.viewstore.domain.ViewStoreRejections
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.util.UUID

/**
 * What a caller may not see is answered exactly like something that does not exist: a command from another application,
 * or from none, on a live or a deleted view is answered as on a missing id, in status, error code, JSON body and
 * response headers, with and without `If-Match`. The writes of the view's own application, preferences, wordings, the
 * system writer's commands and derived audience moves go on as before.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ViewStoreAppParityTest {
    private val store: ViewStoreNode = startViewStore()

    /** The 404 of an id that names nothing, which another application's caller is answered. */
    private val notFound = Refusal(404, FrameworkCodes.AGGREGATE_NOT_FOUND)

    /** The 400 of a write without an application, whatever id it names. */
    private val appRequired = Refusal(400, ViewStoreRejections.APP_REQUIRED)

    private data class Refusal(val status: Int, val code: String)

    @AfterAll
    fun closeStore() {
        store.close()
    }

    private fun definition(): String = "orders-${UUID.randomUUID()}"

    private fun createView(who: Who, definition: String = definition()): String =
        store.post(VIEWS, """{"definitionId":"$definition","title":"Orders","config":$RECORD}""", who).assertOk().id

    private fun deletedView(who: Who, definition: String = definition()): String =
        createView(who, definition).also { store.delete("/view-store/view/$it", who).assertOk() }

    private fun ifMatch(version: Int): Map<String, String> = mapOf(WowHeaders.IF_MATCH to "\"$version\"")

    /** No expected version, the one a live view is at, and two it is not at. */
    private fun expectations(): List<Map<String, String>> = listOf(emptyMap(), ifMatch(1), ifMatch(99), ifMatch(0))

    /** Every command [caller] sends to a view that exists, by its name, as a call on the view's id. */
    private fun mutations(caller: Who, headers: Map<String, String>): Map<String, (String) -> Answer> {
        fun command(name: String, body: String): (String) -> Answer =
            { id -> store.post("/view-store/view/$id/$name", body, caller, headers) }
        return mapOf(
            "rename" to command("rename-view", """{"title":"Other"}"""),
            "save" to command("save-view", """{"config":$RECORD}"""),
            "share" to command("share-view", "{}"),
            "claim" to command("claim-view", "{}"),
            "delete" to { id: String ->
                store.server.http.request("DELETE", "/view-store/view/$id", headers = caller.headers + headers)
            },
        )
    }

    /** Asserts every command of [caller] on each of [views] is [refusal], as on an id that names nothing. */
    private fun assertMatchesMissing(caller: Who, views: Map<String, String>, refusal: Refusal) {
        for (headers in expectations()) {
            for ((name, call) in mutations(caller, headers)) {
                // As long as a view's id, so that `Content-Length` is compared as it is.
                val missingId = UUID.randomUUID().toString()
                val missing = call(missingId)
                for ((view, id) in views) {
                    assertParity("$name of a $view view, $headers", refusal, call(id) to id, missing to missingId)
                }
            }
        }
    }

    /** Asserts [actual] and [missing], each an answer and the id asked for, are [refusal], the id all that differs. */
    private fun assertParity(
        label: String,
        refusal: Refusal,
        actual: Pair<Answer, String>,
        missing: Pair<Answer, String>,
    ) {
        val (answer, _) = actual
        answer.status.assert().describedAs("$label status").isEqualTo(refusal.status)
        answer.json["code"].asString().assert().describedAs("$label code").isEqualTo(refusal.code)
        assertSameAnswer(label, actual, missing)
    }

    /** Asserts [actual] and [missing], each an answer and the id it is of, are the same but for the id. */
    private fun assertSameAnswer(label: String, actual: Pair<Answer, String>, missing: Pair<Answer, String>) {
        val (answer, id) = actual
        val (absent, missingId) = missing
        answer.status.assert().describedAs("$label status parity").isEqualTo(absent.status)
        normalized(answer.json, id).assert().describedAs("$label body parity")
            .isEqualTo(normalized(absent.json, missingId))
        normalized(answer.headers).assert().describedAs("$label headers parity").isEqualTo(normalized(absent.headers))
    }

    /**
     * [body], a problem or a command's result, without what each request has of its own: the [id] it names, its
     * command's ids and its time.
     */
    private fun normalized(body: JsonNode, id: String): JsonNode {
        val copy = body.deepCopy() as ObjectNode
        if (copy.has("detail")) {
            copy.put("detail", copy["detail"].asString().replace(id, "<id>"))
        }
        val result = if (copy.has("code")) copy.get("result") as? ObjectNode ?: return copy else copy
        listOf("commandId", "requestId", "correlationId").filter(result::has).forEach { key ->
            result[key].asString().isNotBlank().assert().describedAs("result.$key").isTrue()
            result.put(key, "<req>")
        }
        if (result.has("signalTime")) {
            result["signalTime"].asLong().assert().describedAs("result.signalTime").isGreaterThan(0L)
            result.put("signalTime", 0L)
        }
        val ref = result.get("ref") as? ObjectNode
        if (ref != null && ref.has("id")) {
            ref.put("id", ref["id"].asString().replace(id, "<id>"))
        }
        val error = result.get("error") as? ObjectNode
        if (error != null && error.has("message")) {
            error.put("message", error["message"].asString().replace(id, "<id>"))
        }
        return copy
    }

    /** [headers] without the time of the answer. */
    private fun normalized(headers: Map<String, List<String>>): Map<String, List<String>> =
        headers.mapKeys { (name, _) -> name.lowercase() } - "date"

    /**
     * A command [who] sends to an id the view store derives from the caller's application and a name, a definition's or
     * a dataset's: its [body] for the name, and the [id] for the application and the name.
     */
    private class Derived(
        val path: String,
        val who: Who,
        val body: (String) -> String,
        val id: (String, String) -> String,
    )

    /** What [derived] on [name] is answered from another application, and the id it is of. */
    private fun fromOtherApp(derived: Derived, name: String, headers: Map<String, String>): Pair<Answer, String> {
        val answer = store.post(derived.path, derived.body(name), derived.who.inApp(OTHER_APP), headers)
        val id = derived.id(OTHER_APP, name)
        answer.result!!.ref.id.assert().describedAs("${derived.path}, $headers").isEqualTo(id)
        return answer to id
    }

    /**
     * What the internal port answers a saga of another service that sends [body] to [path] while it handles an event of
     * alice's, with the [facts] of her request.
     */
    private fun sagaCall(path: String, body: String, facts: Map<String, String>): Answer {
        val call = CallContext.of(
            commandId = UUID.randomUUID().toString(),
            tenantId = Caller.DEFAULT_TENANT,
            scope = Scope("alice"),
            causation = Causation("place-order-1", "orders.order/o-1@1"),
            facts = facts,
        )
        val headers = mapOf(WowHeaders.SERVICE to "orders-service", WowHeaders.CALL to CallHeaders.format(call))
        return store.server.internal.post(path, body, headers)
    }

    @Test
    fun `commands from another application on a live or deleted view should match a missing id`() {
        val views = mapOf("live" to createView(ALICE), "deleted" to deletedView(ALICE))
        assertMatchesMissing(ALICE_SHARING.inApp(OTHER_APP), views, notFound)
    }

    @Test
    fun `commands without an application on a live or deleted view should match a missing id`() {
        val views = mapOf("live" to createView(ALICE), "deleted" to deletedView(ALICE))
        assertMatchesMissing(ALICE_SHARING.withoutApp, views, appRequired)
    }

    @Test
    fun `the system writer's commands from another application should match a missing id, and work from its own`() {
        val definition = definition()
        val systemId = createView(ADMIN.system, definition)
        val views = mapOf("live" to systemId, "deleted" to deletedView(ADMIN.system, definition))
        assertMatchesMissing(ADMIN.inApp(OTHER_APP).system, views, notFound)

        store.post("/view-store/view/$systemId/rename-view", """{"title":"Updated"}""", ADMIN.system, ifMatch(1))
            .assertOk().json["version"].asInt().assert().isEqualTo(2)
        store.delete("/view-store/view/$systemId", ADMIN.system).assertOk()
    }

    @Test
    fun `creating a view under another application's live or deleted id should be forbidden alike`() {
        val definition = definition()
        val otherApp = ALICE.inApp(OTHER_APP)
        val createBody = """{"definitionId":"$definition","title":"Taken","config":$RECORD}"""
        // Whether a creation succeeds already tells whether the id is taken: never whether its view is deleted.
        for (id in listOf(createView(ALICE, definition), deletedView(ALICE, definition))) {
            store.post("/view-store/view/$id/create-view", createBody, otherApp)
                .assertProblem(403, FrameworkCodes.AGGREGATE_FORBIDDEN)
        }
    }

    @Test
    fun `clearing a wording of another application should match clearing one no application has`() {
        val dataset = definition()
        store.post(WORDING, SET_WORDING.body(dataset), CAROL).assertOk()
        for (headers in expectations()) {
            val taken = fromOtherApp(CLEAR_WORDING, dataset, headers)
            assertParity("clear, $headers", notFound, taken, fromOtherApp(CLEAR_WORDING, definition(), headers))
        }
        store.post(CLEAR_WORDING.path, CLEAR_WORDING.body(dataset), CAROL, ifMatch(1)).assertOk()
            .json["version"].asInt().assert().isEqualTo(2)
    }

    @Test
    fun `setting preferences or a wording another application has should match setting what none has`() {
        for ((what, set) in mapOf("preferences" to SET_PREFERENCES, "a wording" to SET_WORDING)) {
            for (headers in expectations()) {
                val label = "$what, $headers"
                val name = definition()
                store.post(set.path, set.body(name), set.who).assertOk()
                    .id.assert().describedAs(label).isEqualTo(set.id(Who.APP, name))
                val taken = fromOtherApp(set, name, headers)
                assertSameAnswer(label, taken, fromOtherApp(set, definition(), headers))
                // Its own id is written for the first time, or is not at the version it expects.
                if (headers.isEmpty() || headers == ifMatch(0)) {
                    taken.first.assertOk().json["version"].asInt().assert().describedAs(label).isEqualTo(1)
                } else {
                    taken.first.assertProblem(412, FrameworkCodes.AGGREGATE_VERSION_MISMATCH)
                }
                // What the first application has is at the version it left it at.
                store.post(set.path, set.body(name), set.who, ifMatch(1)).assertOk()
            }
        }
    }

    @Test
    fun `a saga of another service should write by a synchronous call in the application its facts name`() {
        val inApp = mapOf(RequestFacts.APP_ID to Who.APP)
        val created = """{"definitionId":"${definition()}","title":"Orders","config":$RECORD}"""
        val id = sagaCall(VIEWS, created, inApp).assertOk().id
        val rename = "/view-store/view/$id/rename-view"
        sagaCall(rename, """{"title":"Renamed"}""", inApp).assertOk()
        // The view is alice's, in that application: her own next write follows the saga's two.
        store.post(rename, """{"title":"Mine"}""", ALICE, ifMatch(2)).assertOk()

        // The domain keeps the call to its application, and refuses it without one.
        sagaCall(rename, """{"title":"Theirs"}""", mapOf(RequestFacts.APP_ID to OTHER_APP))
            .assertProblem(404, ViewStoreRejections.NOT_FOUND)
        val refused = sagaCall(VIEWS, created, emptyMap()).assertProblem(400, ViewStoreRejections.APP_REQUIRED)
        // An authorizer refuses a creation before it is given an id: this one was given one, and decided.
        refused.result!!.ref.isAssigned.assert().isTrue()
    }

    @Test
    fun `preferences, wordings, saga audience moves, and idempotent retries keep working across apps`() {
        val definition = definition()
        val dataset = "sales-${UUID.randomUUID()}"
        val otherAlice = ALICE.inApp(OTHER_APP)
        val otherCarol = CAROL.inApp(OTHER_APP)

        // Preferences and wordings over HTTP isolate by derived app ID, with If-Match: "0" starting at version 1.
        val prefA = store.post(PREFERENCES, """{"definitionId":"$definition","order":["a"]}""", ALICE, ifMatch(0))
            .assertOk()
        val prefB = store.post(PREFERENCES, """{"definitionId":"$definition","order":["b"]}""", otherAlice, ifMatch(0))
            .assertOk()
        prefB.id.assert().isNotEqualTo(prefA.id)
        prefB.json["version"].asInt().assert().isEqualTo(1)

        val wordA = store.post(WORDING, """{"dataset":"$dataset","title":"A"}""", CAROL, ifMatch(0)).assertOk()
        val wordB = store.post(WORDING, """{"dataset":"$dataset","title":"B"}""", otherCarol, ifMatch(0)).assertOk()
        wordB.id.assert().isNotEqualTo(wordA.id)
        wordB.json["version"].asInt().assert().isEqualTo(1)

        // Share & claim via saga + idempotent retry with same request ID.
        val id = createView(ALICE, definition)
        val requestId = UUID.randomUUID().toString()
        val shared = store.post(
            "/view-store/view/$id/share-view",
            "{}",
            ALICE_SHARING,
            MOVED + (WowHeaders.REQUEST_ID to requestId),
        ).assertOk()
        val retried = store.post(
            "/view-store/view/$id/share-view",
            "{}",
            ALICE_SHARING,
            mapOf(WowHeaders.REQUEST_ID to requestId),
        ).assertOk()
        shared.json["version"].asInt().assert().isEqualTo(3)
        retried.json["version"].asInt().assert().isEqualTo(2)
        store.post("/view-store/view/$id/claim-view", "{}", CAROL.shared, MOVED).assertOk()
    }

    private companion object {
        const val VIEWS = "/view-store/view/create-view"
        const val PREFERENCES = "/view-store/view_preferences/set-view-preferences"
        const val WORDING = "/view-store/dataset_wording/set-dataset-wording"
        const val OTHER_APP = "other-console"
        const val RECORD =
            """{"kind":"record","filter":{"op":"and","children":[]},"sort":[],""" +
                """"table":{"columns":[{"field":"id"}]},"card":{"title":"id","fields":[]}}"""
        val MOVED = mapOf(WowHeaders.WAIT to "handled(ViewAudienceSaga.onAudienceChanged)>snapshot")
        val ALICE = Who.user("alice")
        val ALICE_SHARING = Who.user("alice", null, ViewStoreRoles.SHARED_WRITER)
        val CAROL = Who.user("carol", null, ViewStoreRoles.SHARED_WRITER)
        val ADMIN = Who.user("admin", ViewStoreContext.SYSTEM_TENANT_ID, ViewStoreRoles.SYSTEM_WRITER)

        private val SET_PREFERENCES = Derived(
            PREFERENCES,
            ALICE,
            body = { """{"definitionId":"$it","order":["a"]}""" },
            id = { app, definition -> ScopedIds.preferences(Caller.DEFAULT_TENANT, "alice", app, definition) },
        )
        private val SET_WORDING = Derived(
            WORDING,
            CAROL,
            body = { """{"dataset":"$it","title":"Orders"}""" },
            id = { app, dataset -> ScopedIds.wording(Caller.DEFAULT_TENANT, app, dataset) },
        )
        private val CLEAR_WORDING = Derived(
            "/view-store/dataset_wording/clear-dataset-wording",
            CAROL,
            body = { """{"dataset":"$it"}""" },
            id = SET_WORDING.id,
        )
    }
}
