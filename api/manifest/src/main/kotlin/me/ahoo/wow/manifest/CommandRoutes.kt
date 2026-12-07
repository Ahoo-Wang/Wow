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

package me.ahoo.wow.manifest

import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.schedule.ScheduleJobs

/**
 * The REST routes of a command, and the names they reserve.
 *
 * Every command is `POST /{context}/{aggregate}/{id}/{segment}`; a creation command ([Creation.REQUIRED] or
 * [Creation.ALLOWED]) is also `POST /{context}/{aggregate}/{segment}`, where the server generates the id, and so is a
 * mounted or `@Unaddressed` command, whose transformer finds the aggregate it acts on when the request
 * names none. The
 * segment is the command's name in kebab case ([segment]); `{id}` is written literally, as a template variable. A
 * command whose body holds its aggregate's id ([CommandManifest.idProperty], `@AggregateId`) has that route alone
 * ([unaddressed]): the request names the aggregate in its body.
 *
 * The [system][CommandManifest.system] commands are routed on reserved segments, and the Manifest lists their routes
 * like any command's, so the edge serves and a client sends them from the Manifest alone:
 *
 * - an aggregate's lifecycle commands: `DELETE /{context}/{aggregate}/{id}` for `wow.lifecycle.DeleteAggregate`
 *   ([deleteRoute]), `POST /{context}/{aggregate}/{id}/wow.lifecycle.<segment>` for the others ([byIdPath] of the
 *   system name: `wow.lifecycle.restore-aggregate`);
 * - an aggregate's snapshot rebuild: `POST /{context}/{aggregate}/wow.snapshot.rebuild-snapshot`, the ids in its body
 *   ([unaddressed] of the system name);
 * - a context's schedule jobs: `POST /{context}/schedule/{id}/wow.schedule.<segment>`, the routes by id of its
 *   built-in job aggregate, the job's name as the id ([jobRoute] of the system name: `.../wow.schedule.enable-job`,
 *   `.../wow.schedule.reschedule-job`, `.../wow.schedule.disable-job`).
 *
 * An aggregate whose id is its owner's (`@AggregateRoot(idSource = OWNER)`) has, beside every route by id, the same route
 * without `{id}`, which an owner-level caller sends for its own aggregate: `POST /{context}/{aggregate}/{segment}`
 * for each command and lifecycle command, `DELETE /{context}/{aggregate}` for the delete ([ownDeleteRoute]). None of
 * them generates an id; the routes by id are for the callers with no owner.
 *
 * So that a command route never shadows a route of the framework, [ManifestMerger] refuses the context
 * [RESERVED_CONTEXT] (the framework's own endpoints, `/wow/...`), and a route whose last segment is one of
 * [RESERVED_SEGMENTS] (`POST /{context}/{aggregate}/{model}/query`, `GET .../{id}/state`, `GET .../{id}/state/trace`)
 * or starts with [SYSTEM_SEGMENT_PREFIX] (the lifecycle routes, and any later system command).
 */
object CommandRoutes {
    const val POST: String = "POST"

    /** The path variable of the aggregate id. */
    const val ID: String = "{id}"

    /** The context name the framework's own endpoints live under. */
    const val RESERVED_CONTEXT: String = "wow"

    /** The last segment of a state read: `GET /{context}/{aggregate}/{id}/state`. */
    @InternalWowApi
    const val STATE: String = "state"

    /** The segment after [STATE] of a trace: `GET /{context}/{aggregate}/{id}/state/trace`. */
    @InternalWowApi
    const val TRACE: String = "trace"

    /** Last path segments of the framework's routes beside the command routes. */
    val RESERVED_SEGMENTS: Set<String> = setOf("query", STATE, TRACE)

    /** The prefix of the system commands' names and segments, `wow.lifecycle.` among them. */
    const val SYSTEM_SEGMENT_PREFIX: String = "wow."

    /** The method of the route of `wow.lifecycle.DeleteAggregate` ([deleteRoute]). */
    const val DELETE: String = "DELETE"

    /** The path segment a context's schedule jobs are routed under, its built-in job aggregate's name ([jobRoute]). */
    internal const val JOBS: String = ScheduleJobs.AGGREGATE

    private const val ID_NAME = "id"
    private val VARIABLE = Regex("\\{([A-Za-z_][A-Za-z0-9_]*)}")
    private val ACRONYM_END = Regex("([A-Z]+)([A-Z][a-z])")
    private val WORD_END = Regex("([a-z0-9])([A-Z])")
    private val SEPARATORS = Regex("[_\\s]+")

    /**
     * The command [name] in kebab case: a word starts at an upper-case letter that follows a lower-case letter or a
     * digit, and at the last letter of an upper-case run followed by a lower-case one; underscores and white space
     * separate words too, and every letter is lowered. `AddCartItem` → `add-cart-item`, `HTTPRequest` →
     * `http-request`, `AddItemV2` → `add-item-v2`, `add_item` → `add-item`. Dots are kept, so a system name keeps
     * its namespace: `wow.lifecycle.RestoreAggregate` → `wow.lifecycle.restore-aggregate`.
     */
    @InternalWowApi
    fun segment(name: String): String =
        name.replace(ACRONYM_END, "$1-$2")
            .replace(WORD_END, "$1-$2")
            .replace(SEPARATORS, "-")
            .lowercase()

    /**
     * The routes of the command [name] of [aggregate] in [context], which creates its aggregate as [creation] says;
     * [unaddressed] when a request may name no aggregate, which a transformer finds (a mounted or `@Unaddressed`
     * command).
     */
    @InternalWowApi
    fun of(
        context: String,
        aggregate: String,
        name: String,
        creation: Creation,
        unaddressed: Boolean = false,
    ): List<RouteManifest> {
        val byId = RouteManifest(POST, byIdPath(context, aggregate, name))
        return if (creation == Creation.NONE && !unaddressed) {
            listOf(byId)
        } else {
            listOf(byId, unaddressed(context, aggregate, name))
        }
    }

    /**
     * The longest route by id the framework serves of [aggregate] in [context] beside its commands': the trace of its
     * state, `/{context}/{aggregate}/{id}/state/trace`.
     */
    @InternalWowApi
    fun tracePath(context: String, aggregate: String): String = "/$context/$aggregate/$ID/$STATE/$TRACE"

    /** The path of the command [name] of [aggregate] in [context] to the aggregate of the path's id. */
    @InternalWowApi
    fun byIdPath(context: String, aggregate: String, name: String): String =
        "/$context/$aggregate/$ID/${segment(name)}"

    /**
     * The name of the path variable holding the aggregate id in [path], or `null` when [path] names no aggregate
     * variable (#7931). Prefers `{id}` when present; otherwise takes the first plain `{name}` variable segment.
     */
    @InternalWowApi
    fun idVariable(path: String): String? {
        val segments = path.split('/')
        if (ID in segments) return ID_NAME
        return segments.firstNotNullOfOrNull { VARIABLE.matchEntire(it)?.groupValues?.get(1) }
    }

    /** The route of [routes] to an aggregate by its id (a path with an id variable) when [byId], else one without. */
    @InternalWowApi
    fun routeOf(routes: List<RouteManifest>, byId: Boolean): RouteManifest? =
        routes.firstOrNull { (idVariable(it.path) != null) == byId }

    /** The path of [route] to the aggregate of [encodedId], already encoded as a path segment; the route's own without. */
    @InternalWowApi
    fun pathOf(route: RouteManifest, encodedId: String?): String {
        if (encodedId == null) return route.path
        val variable = idVariable(route.path) ?: return route.path
        return route.path.replace("{$variable}", encodedId)
    }

    /** The route of the command [name] of [aggregate] in [context] that names no aggregate id. */
    @InternalWowApi
    fun unaddressed(context: String, aggregate: String, name: String): RouteManifest =
        RouteManifest(POST, "/$context/$aggregate/${segment(name)}")

    /** The route of `wow.lifecycle.DeleteAggregate` to an aggregate of [aggregate] in [context]: `DELETE` its path. */
    @InternalWowApi
    fun deleteRoute(context: String, aggregate: String): RouteManifest =
        RouteManifest(DELETE, "/$context/$aggregate/$ID")

    /**
     * The route of `wow.lifecycle.DeleteAggregate` to the caller's own aggregate of [aggregate] in [context], one whose
     * id is its owner's: `DELETE /{context}/{aggregate}`.
     */
    @InternalWowApi
    fun ownDeleteRoute(context: String, aggregate: String): RouteManifest =
        RouteManifest(DELETE, "/$context/$aggregate")

    /**
     * The route of the schedule job command [name] (`wow.schedule.EnableJob`) of [context], to the job the path's id
     * names: `POST /{context}/schedule/{id}/wow.schedule.enable-job`, a route by id of the context's job aggregate
     * ending in the system name, as an aggregate's lifecycle commands' do.
     */
    @InternalWowApi
    fun jobRoute(context: String, name: String): RouteManifest =
        RouteManifest(POST, "/$context/$JOBS/$ID/${segment(name)}")

    /** Whether [segment], the last segment of a command route, is one the framework keeps for itself. */
    fun isReserved(segment: String): Boolean =
        segment in RESERVED_SEGMENTS || segment.startsWith(SYSTEM_SEGMENT_PREFIX)
}
