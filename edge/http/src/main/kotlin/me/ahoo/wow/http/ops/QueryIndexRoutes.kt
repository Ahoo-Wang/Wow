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

package me.ahoo.wow.http.ops

import kotlinx.coroutines.withContext
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.index.QueryIndexes
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.http.HttpJson
import me.ahoo.wow.http.PublicRequests
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.awaitBytesOrNull
import me.ahoo.wow.http.caller.Authenticator
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.command.Negotiation
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.Problem
import me.ahoo.wow.http.problem.ProblemException
import me.ahoo.wow.http.problem.describe
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.runtime.admission.CommandAction
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.tenant.TenantPolicy
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.coRouter
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode

/**
 * What the operator's drop asks of the calling node's query indexes ([queryIndexRoutes]): the host gives it, from the
 * plan of each aggregate type the node serves.
 */
@InternalWowApi
fun interface QueryIndexDrops {
    /**
     * Drops the managed query indexes of [type] that the node's plan no longer names, once every planned one stands;
     * null when the node manages no query index of [type]. It calls its stores: the route calls it off the event loop.
     */
    fun drop(type: AggregateType): QueryIndexDrop?
}

/** What a drop of an aggregate type's unplanned query indexes came to ([QueryIndexDrops.drop]). */
@InternalWowApi
sealed interface QueryIndexDrop {
    /** The plan stood: the unplanned indexes it dropped, by name, none when there were none. */
    @InternalWowApi
    class Dropped(val names: List<String>) : QueryIndexDrop

    /** The plan does not stand: it dropped nothing, and these planned indexes are missing, invalid or building. */
    @InternalWowApi
    class Unsettled(val missing: List<String>, val invalid: List<String>, val building: List<String>) : QueryIndexDrop
}

/**
 * The operator's route over the calling node's query indexes, under [OpsPaths.QUERY_INDEXES]:
 * `POST /wow/ops/query-indexes/drop-unplanned`, body `{"aggregate": "<context>.<aggregate>"}`, one aggregate type a
 * call. It drops the managed indexes of that type that the node's own plan no longer names, and only once every planned
 * one stands: 200 `{"dropped": [...]}`, the names it dropped. A plan that does not wholly stand drops nothing:
 * 409 `wow.query.indexes-unsettled`, naming what is missing, invalid or building, and a later identical call may pass.
 * A type the node manages no query index of is a 404. Run it once no node of an earlier version of the application
 * runs: the calling node's plan decides what is unplanned, and the route cannot know what another version still reads.
 *
 * Like the parked entries' routes ([parkedRoutes]), it authenticates the caller with [callerResolver] (401 otherwise)
 * and has [authorizer] authorize the action as the system action [QueryIndexes.DROP_UNPLANNED] on the aggregate type
 * (a [CommandAction] of no instance, in the caller's tenant and scope), an operational one: without an [authorizer]
 * that decides operational commands it is refused, 403 `wow.auth.forbidden`, never allowed by default. The indexes are
 * every tenant's: a caller confined to one tenant ([TenantPolicy.confinedTo]) is refused before the [authorizer] is
 * asked, 403 `wow.auth.forbidden`, as by the subscriptions' route. It reads no
 * query parameter or `Wow-Scope`. The host registers it only where the stores drop what they manage, under `auto`.
 */
@InternalWowApi
fun queryIndexRoutes(
    drops: QueryIndexDrops,
    manifest: Manifest,
    authorizer: CommandAuthorizer? = null,
    callerResolver: CallerResolver = CallerResolver.ANONYMOUS,
    options: WowHttpOptions = WowHttpOptions(),
): RouterFunction<ServerResponse> {
    val statuses = ErrorStatuses(manifest, options.errorStatuses)
    val handler = QueryIndexHandler(
        drops,
        Authenticator.public(callerResolver, statuses, options),
        authorizer?.takeIf { it.decidesOperational } ?: UNAUTHORIZED,
        statuses,
    )
    return coRouter {
        POST("${OpsPaths.QUERY_INDEXES}/${OpsPaths.DROP_UNPLANNED}") { request ->
            statuses.answering { handler.drop(request) }
        }
    }.filter(PublicRequests.of(statuses, options))
}

private class QueryIndexHandler(
    private val drops: QueryIndexDrops,
    private val authenticator: Authenticator,
    private val authorizer: CommandAuthorizer,
    private val statuses: ErrorStatuses,
) {
    suspend fun drop(request: ServerRequest): ServerResponse {
        val caller = authenticator.authenticate(request)
        val type = typeOf(body(request))
        authorize(caller, type)
        val drop = withContext(VirtualThreads.dispatcher) { drops.drop(type) }
        if (drop is QueryIndexDrop.Dropped) {
            return ServerResponse.status(HttpStatus.OK).contentType(MediaType.APPLICATION_JSON)
                .bodyValueAndAwait(HttpJson.write(mapOf(DROPPED to drop.names)))
        }
        throw refusal(type, drop as QueryIndexDrop.Unsettled?)
    }

    /** Refuses the drop of [type] to a [caller] confined to a tenant, and unless [authorizer] allows it. */
    private suspend fun authorize(caller: Caller, type: AggregateType) {
        TenantPolicy.confinedTo(caller)?.let { tenant ->
            throw ProblemException(
                statuses.problemOf(
                    FrameworkCodes.AUTH_FORBIDDEN,
                    "The query indexes of $type are every tenant's: a caller confined to tenant $tenant may not drop them.",
                    type.context,
                ),
            )
        }
        val authorization = authorizer.authorize(caller, actionOf(caller, type))
        if (authorization is Authorization.Denied) {
            throw ProblemException(statuses.problemOf(authorization.code, authorization.message, type.context))
        }
    }

    /** The refusal of a drop of [type] that found its plan [unsettled], or no index of it (null). */
    private fun refusal(type: AggregateType, unsettled: QueryIndexDrop.Unsettled?): ProblemException =
        if (unsettled == null) {
            ProblemException(Problem.ofStatus(HttpStatus.NOT_FOUND, "This node manages no query index of $type."))
        } else {
            ProblemException(
                statuses.problemOf(
                    FrameworkCodes.QUERY_INDEXES_UNSETTLED,
                    "The planned query indexes of $type do not all stand on this node, so none is dropped: missing " +
                        "${unsettled.missing}, invalid ${unsettled.invalid}, building ${unsettled.building}.",
                    type.context,
                ),
            )
        }

    /** The drop of [type]'s unplanned indexes, as [caller] asks it: on the type, of no instance, in its tenant. */
    private fun actionOf(caller: Caller, type: AggregateType): CommandAction =
        CommandAction(DROP_TYPE, type.unassigned(caller.tenantId), caller.scope, Creation.NONE)

    /** The aggregate type [body] names: `"<context>.<aggregate>"`. */
    private fun typeOf(body: JsonNode): AggregateType {
        val text = body.get(AGGREGATE)?.takeIf { it.isString }?.asString()
            ?: throw badRequest("The body names one aggregate type: {\"$AGGREGATE\": \"<context>.<aggregate>\"}.")
        val dot = text.lastIndexOf('.')
        return try {
            require(dot > 0 && dot < text.length - 1)
            AggregateType(text.substring(0, dot), text.substring(dot + 1))
        } catch (_: IllegalArgumentException) {
            throw badRequest("$AGGREGATE is <context>.<aggregate>: '$text'.")
        }
    }

    private suspend fun body(request: ServerRequest): JsonNode {
        Negotiation.checkJsonBody(request, "The body", typeRequired = true)
        val bytes = request.awaitBytesOrNull()?.takeIf { it.isNotEmpty() } ?: return EMPTY
        val node = try {
            HttpJson.failures.requestReader.readTree(bytes)
        } catch (malformed: JacksonException) {
            throw badRequest(malformed.describe("The body", bytes))
        }
        if (!node.isObject) {
            throw badRequest("The body is a JSON object.")
        }
        return node
    }

    private fun badRequest(detail: String) = ProblemException(
        statuses.problemOf(FrameworkCodes.COMMAND_MALFORMED, detail)
    )

    private companion object {
        const val AGGREGATE = "aggregate"
        const val DROPPED = "dropped"
        val EMPTY: JsonNode = HttpJson.mapper.createObjectNode()

        /** The type the drop is authorized as: no command runs, so its class is what the drop answers. */
        val DROP_TYPE = CommandType(QueryIndexes.DROP_UNPLANNED, QueryIndexDrop.Dropped::class.java)
    }
}
