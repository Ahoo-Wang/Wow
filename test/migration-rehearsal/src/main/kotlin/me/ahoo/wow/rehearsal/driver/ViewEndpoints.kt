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

package me.ahoo.wow.rehearsal.driver

import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration

/** A view of the rehearsal: its id, its tenant and its owner (`(shared)` for a shared one), as both versions address it. */
data class ViewRef(val id: String, val tenant: String, val owner: String)

/** What one read of a view's state says of it. Only [Absent] says that the view is not there. */
sealed interface ViewState {
    /** The view is at [version], with [state]. */
    data class Present(val version: Int, val state: JsonNode) : ViewState

    /** The view was deleted: its history is there, up to [version]. */
    data class Deleted(val version: Int) : ViewState

    /** The host answered that it has no such view. */
    data object Absent : ViewState

    /** The read failed with [status], or answered a body that holds no state: whether the view is there is not known. */
    data class ReadFailure(val status: Int, val detail: String) : ViewState
}

/**
 * One version's routes for the view store: the 9.x view store the example-server embeds (`/view-store/tenant/{tenant}
 * /owner/{owner}/…`, the application in `CoSec-App-Id`), or the V10 view store service (`/view-store/<aggregate>/{id}
 * /<command>`, the caller in `Wow-User`, `Wow-Owner`, `Wow-Tenant` and `Wow-App`, in a development profile).
 * A preferences or wording body is the 9.x route's input; V10's command also names the definition or the dataset the
 * 9.x path named. Every command is answered once its events are stored. The 9.x store closes its state routes, so a 9.x view is read
 * from its snapshot, which the example-server writes at every version.
 */
sealed class ViewEndpoints(val base: URI) {
    protected val client: HttpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(5))
        .build()

    /** Creates a view of [owner]'s; the store chooses its id, which [Outcome.id] holds. */
    abstract fun create(tenant: String, owner: String, body: String): Outcome

    abstract fun rename(view: ViewRef, title: String): Outcome

    abstract fun save(view: ViewRef, config: String): Outcome

    abstract fun share(view: ViewRef): Outcome

    abstract fun claim(view: ViewRef, toOwner: String): Outcome

    abstract fun delete(view: ViewRef): Outcome

    abstract fun setPreferences(tenant: String, owner: String, definition: String, body: String): Outcome

    abstract fun setWording(tenant: String, dataset: String, body: String): Outcome

    abstract fun clearWording(tenant: String, dataset: String): Outcome

    /** What the host says of each of [views], by id. */
    abstract fun readStates(views: List<ViewRef>): Map<String, ViewState>

    protected fun send(request: HttpRequest.Builder, body: String?, method: String): HttpResponse<String> = client.send(
        request.timeout(Endpoints.REQUEST_TIMEOUT)
            .header("Content-Type", JSON)
            .header("Accept", JSON)
            .header(APP_ID, APP)
            .header(DEVELOPMENT_APP, APP)
            .method(
                method,
                body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody()
            )
            .build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    /** The 9.x view store, under the example-server's `/view-store` prefix. */
    class NineX(base: URI) : ViewEndpoints(base) {
        private fun scope(tenant: String, owner: String) = "/view-store/tenant/${segment(
            tenant
        )}/owner/${segment(owner)}"

        override fun create(tenant: String, owner: String, body: String): Outcome =
            command("${scope(tenant, owner)}/view", body, "POST")

        override fun rename(view: ViewRef, title: String): Outcome =
            command("${scope(view.tenant, view.owner)}/view/${view.id}/rename", """{"title":"$title"}""", "PUT")

        override fun save(view: ViewRef, config: String): Outcome =
            command("${scope(view.tenant, view.owner)}/view/${view.id}/save", """{"config":$config}""", "PUT")

        override fun share(view: ViewRef): Outcome =
            command("${scope(view.tenant, view.owner)}/view/${view.id}/share", "{}", "PUT")

        /** A claim is the claiming user's: the route names them as the owner. */
        override fun claim(view: ViewRef, toOwner: String): Outcome =
            command("${scope(view.tenant, toOwner)}/view/${view.id}/claim", """{"toOwnerId":"$toOwner"}""", "PUT")

        override fun delete(view: ViewRef): Outcome =
            command("${scope(view.tenant, view.owner)}/view/${view.id}", "{}", "DELETE")

        override fun setPreferences(tenant: String, owner: String, definition: String, body: String): Outcome =
            command("${scope(tenant, owner)}/definitions/$definition/preferences", body, "PUT")

        override fun setWording(tenant: String, dataset: String, body: String): Outcome =
            command("${scope(tenant, SHARED)}/datasets/$dataset/wording", body, "PUT")

        override fun clearWording(tenant: String, dataset: String): Outcome =
            command("${scope(tenant, SHARED)}/datasets/$dataset/wording", null, "DELETE")

        override fun readStates(views: List<ViewRef>): Map<String, ViewState> =
            views.groupBy { it.tenant to it.owner }.flatMap { (owner, group) ->
                group.chunked(QUERY_PAGE).flatMap { page -> snapshots(owner.first, owner.second, page) }
            }.toMap()

        /**
         * What 9.x says of each of [page], views of one tenant and owner, by id. It lists the snapshots it has, so a
         * view it leaves out is absent, but only where all it lists is a snapshot of one asked for: anything else may
         * stand for the view it leaves out.
         */
        private fun snapshots(tenant: String, owner: String, page: List<ViewRef>): List<Pair<String, ViewState>> {
            val ids = page.joinToString(",") { "\"${it.id}\"" }
            val response = send(
                HttpRequest.newBuilder(base.resolve("${scope(tenant, owner)}/view/snapshot/list")),
                """{"condition":{"field":"aggregateId","operator":"IN","value":[$ids]},"limit":${page.size}}""",
                "POST",
            )
            val body = response.body()
            val listed = if (response.statusCode() == Endpoints.OK) snapshotsIn(body) else null
            if (listed == null) {
                val failure = unread(response.statusCode(), body)
                return page.map { it.id to failure }
            }
            val byId = listed.groupBy { snapshot ->
                snapshot.get("aggregateId")?.takeIf { it.isString }?.stringValue()
            }
            val asked = page.mapTo(HashSet<String?>()) { it.id }
            val unlisted = if (asked.containsAll(byId.keys)) ViewState.Absent else unread(Endpoints.OK, body)
            return page.map { view ->
                val held = byId[view.id].orEmpty()
                view.id to when (held.size) {
                    0 -> unlisted
                    1 -> stateOf(held.single(), held.single().toString())
                    else -> unread(Endpoints.OK, held.toString())
                }
            }
        }

        /** The snapshots [body] lists; null when it is no list. */
        private fun snapshotsIn(body: String): List<JsonNode>? = try {
            (Endpoints.MAPPER.readTree(body) as? ArrayNode)?.toList()
        } catch (_: JacksonException) {
            null
        }

        private fun command(path: String, body: String?, method: String): Outcome {
            val request = HttpRequest.newBuilder(base.resolve(path))
                .header("Command-Wait-Stage", "PROCESSED")
                .header("Command-Wait-Timeout", Endpoints.WAIT_MILLIS.toString())
            val response = send(request, body, method)
            val node = runCatching { Endpoints.MAPPER.readTree(response.body()) }.getOrNull()
            val code = node?.get("errorCode")?.asString()
            return if (response.statusCode() == Endpoints.OK && code == "Ok") {
                Outcome(true, node.get("aggregateVersion")?.asInt(), null, node.get("aggregateId")?.asString())
            } else {
                Outcome(false, null, "http-${response.statusCode()} ${code ?: ""}")
            }
        }
    }

    /** The V10 view store service. */
    class V10(base: URI) : ViewEndpoints(base) {
        override fun create(tenant: String, owner: String, body: String): Outcome =
            command(tenant, owner, "view/create-view", body)

        override fun rename(view: ViewRef, title: String): Outcome =
            command(view.tenant, view.owner, "view/${view.id}/rename-view", """{"title":"$title"}""")

        override fun save(view: ViewRef, config: String): Outcome =
            command(view.tenant, view.owner, "view/${view.id}/save-view", """{"config":$config}""")

        override fun share(view: ViewRef): Outcome = command(
            view.tenant,
            view.owner,
            "view/${view.id}/share-view",
            "{}"
        )

        override fun claim(view: ViewRef, toOwner: String): Outcome =
            command(view.tenant, toOwner, "view/${view.id}/claim-view", """{"toOwnerId":"$toOwner"}""")

        override fun delete(view: ViewRef): Outcome =
            throw UnsupportedOperationException("The V10 view store deletes no view in the rehearsal.")

        override fun setPreferences(tenant: String, owner: String, definition: String, body: String): Outcome =
            command(tenant, owner, "view_preferences/set-view-preferences", named(body, "definitionId", definition))

        override fun setWording(tenant: String, dataset: String, body: String): Outcome =
            command(tenant, SHARED, "dataset_wording/set-dataset-wording", named(body, "dataset", dataset))

        override fun clearWording(tenant: String, dataset: String): Outcome =
            throw UnsupportedOperationException("The V10 view store clears no wording in the rehearsal.")

        override fun readStates(views: List<ViewRef>): Map<String, ViewState> = views.associate { view ->
            val response = send(
                caller(
                    HttpRequest.newBuilder(base.resolve("/view-store/view/${view.id}/state")),
                    view.tenant,
                    view.owner
                ),
                null,
                "GET",
            )
            view.id to when (response.statusCode()) {
                Endpoints.OK -> stateOf(response.body())
                Endpoints.NOT_FOUND -> ViewState.Absent
                else -> unread(response.statusCode(), response.body())
            }
        }

        /** What the state route's [body] says of the view. */
        private fun stateOf(body: String): ViewState = try {
            stateOf(Endpoints.MAPPER.readTree(body), body)
        } catch (unreadable: JacksonException) {
            unread(Endpoints.OK, "${unreadable.originalMessage}: $body")
        }

        private fun command(tenant: String, owner: String, path: String, body: String): Outcome {
            val request = caller(HttpRequest.newBuilder(base.resolve("/view-store/$path")), tenant, owner)
                .header("Wow-Wait", "committed")
            val response = send(request, body, "POST")
            val node = runCatching { Endpoints.MAPPER.readTree(response.body()) }.getOrNull()
            val result = node?.get("result") ?: node
            return if (response.statusCode() == Endpoints.OK && result?.get("status")?.asString() == "succeeded") {
                Outcome(true, result.get("version")?.asInt(), null, node?.get("ref")?.get("id")?.asString())
            } else {
                Outcome(false, null, "http-${response.statusCode()} ${node?.get("code")?.asString() ?: ""}")
            }
        }

        /** [body], a 9.x route's input, as the V10 command, which names in its body what the 9.x route's path named. */
        private fun named(body: String, field: String, value: String): String =
            (Endpoints.MAPPER.readTree(body) as ObjectNode).put(field, value).toString()

        /** The caller V10 reads from the headers: the owner as the user, or the reserved owner `(shared)` and its writer. */
        private fun caller(request: HttpRequest.Builder, tenant: String, owner: String): HttpRequest.Builder =
            request.header("Wow-Tenant", tenant).apply {
                if (owner == SHARED) {
                    // The owner (shared)'s writes take the shared writer's role.
                    header("Wow-Scope", "owner=\"$SHARED\"").header("Wow-User", "rehearsal")
                        .header("Wow-Roles", SHARED_WRITER)
                } else {
                    header("Wow-User", owner).header("Wow-Owner", owner)
                }
            }
    }

    companion object {
        /** The one application the rehearsal's views, preferences and wordings are kept in. */
        const val APP = "rehearsal-app"
        const val SHARED = "(shared)"
        private const val SHARED_WRITER = "view-store.shared-writer"
        private const val APP_ID = "CoSec-App-Id"

        /** The application a V10 development run reads, as 9.x read [APP_ID]. */
        private const val DEVELOPMENT_APP = "Wow-App"
        private const val JSON = "application/json"
        private const val QUERY_PAGE = 200
        private const val ERROR_BODY = 200

        private fun unread(status: Int, detail: String) = ViewState.ReadFailure(status, detail.take(ERROR_BODY))

        /**
         * What [node], a view's version with its state as both versions write them, says: the state, or that the view
         * is deleted at that version; a read that failed with [detail] when it says neither.
         */
        private fun stateOf(node: JsonNode, detail: String): ViewState {
            val version = node.get("version")?.takeIf { it.isInt }?.intValue()
            val deleted = node.get("deleted")?.takeUnless { it.isNull }
            val state = node.get("state")?.takeIf { it.isObject }
            return when {
                version == null || deleted?.isBoolean == false -> unread(Endpoints.OK, detail)
                deleted?.booleanValue() == true -> ViewState.Deleted(version)
                state == null -> unread(Endpoints.OK, detail)
                else -> ViewState.Present(version, state)
            }
        }

        private fun segment(value: String): String = URLEncoder.encode(
            value,
            StandardCharsets.UTF_8
        ).replace("+", "%20")

        fun of(version: String, base: String): ViewEndpoints = when (version) {
            "9x" -> NineX(URI.create(base))
            "v10" -> V10(URI.create(base))
            else -> throw IllegalArgumentException("Unknown version '$version': 9x or v10.")
        }
    }
}
