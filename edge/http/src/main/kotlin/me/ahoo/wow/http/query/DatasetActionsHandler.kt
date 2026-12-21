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

package me.ahoo.wow.http.query

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.HttpJson
import me.ahoo.wow.http.awaitBytesOrNull
import me.ahoo.wow.http.caller.AcceptPolicy
import me.ahoo.wow.http.caller.Authenticator
import me.ahoo.wow.http.command.Negotiation
import me.ahoo.wow.http.command.RequestHeaders
import me.ahoo.wow.http.entityTag
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.FailureProblems
import me.ahoo.wow.http.problem.ProblemException
import me.ahoo.wow.http.problem.describe
import me.ahoo.wow.http.revealedFor
import me.ahoo.wow.http.vouchedFor
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.admission.QueryTargets
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.json.QueryJson
import me.ahoo.wow.query.policy.DeniedColumns
import me.ahoo.wow.query.policy.EffectiveDataset
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.buildAndAwait
import tools.jackson.core.JacksonException
import tools.jackson.databind.node.ObjectNode
import kotlin.coroutines.cancellation.CancellationException

/**
 * Serves generic multi-aggregate row actions and relative live state preview for datasets when a
 * [DatasetActionsProvider] is configured on [HttpQueries]:
 *
 * - `GET /wow/dataset/{context}/{dataset}/actions` (`ETag` / `If-None-Match` 304, `Cache-Control: private, no-cache`)
 * - `POST /wow/dataset/{context}/{dataset}/actions/{field}/{command}` (forwarding `Wow-Request-Id`, `Wow-Wait`,
 *   `Wow-Wait-Timeout`, `If-Match`; refusing `@InternalCommand`; relaying `CommandResult` and `Problem` verbatim)
 * - `GET /wow/dataset/{context}/{dataset}/actions/{field}/state?id={id}&tenantId={tenantId?}` (relative subpath only,
 *   available only when `statePreview == true`, returning `Snapshot` + `ETag` + `Cache-Control: private, no-cache`)
 */
internal class DatasetActionsHandler(
    private val queries: HttpQueries,
    private val provider: DatasetActionsProvider,
    private val authenticator: Authenticator,
    private val headers: RequestHeaders,
    private val statuses: ErrorStatuses,
    private val targets: QueryTargets,
    private val problems: FailureProblems,
) {
    suspend fun actions(request: ServerRequest, name: AggregateType): ServerResponse = answering(name.context) {
        val caller = caller(request, name)
        val effective = authorizedDataset(name, caller)
        Negotiation.checkAcceptable(request, alsoEventStream = false)
        val discovered = provider.actionsOf(effective.dataset, caller.caller)?.without(effective.denied)
            ?: throw notFound("No reference actions are served for dataset $name.", name.context)
        val tag = "\"${discovered.version}\""
        if (request.headers().header(HttpHeaders.IF_NONE_MATCH).any { QueryHandler.matches(it, tag) }) {
            return@answering ServerResponse.status(NOT_MODIFIED).entityTag(tag).buildAndAwait()
        }
        val body = QueryJson.mapper.writeValueAsBytes(discovered)
        ServerResponse.ok().entityTag(tag).contentType(MediaType.APPLICATION_JSON).bodyValueAndAwait(body)
    }

    suspend fun send(request: ServerRequest, name: AggregateType, field: String, command: String): ServerResponse =
        answering(name.context) {
            val caller = caller(request, name)
            val effective = authorizedDataset(name, caller)
            Negotiation.checkJsonBody(request, "A dataset row action")
            Negotiation.checkAcceptable(request, alsoEventStream = false)
            val (target, body) = parseActionRequest(request.awaitBytesOrNull(), name.context)
            if (field in effective.denied) throw notAReference(field, effective.dataset)
            val call = DatasetActionCall(
                caller = caller.caller,
                dataset = effective.dataset,
                field = field,
                command = command,
                target = target,
                body = body,
                requestId = request.headers().firstHeader(WowHeaders.REQUEST_ID)?.trim()?.takeIf { it.isNotEmpty() },
                wait = request.headers().firstHeader(WowHeaders.WAIT)?.trim()?.takeIf { it.isNotEmpty() },
                waitTimeout = request.headers().firstHeader(WowHeaders.WAIT_TIMEOUT)?.trim()
                    ?.takeIf { it.isNotEmpty() },
                ifMatch = request.headers().firstHeader(HttpHeaders.IF_MATCH)?.trim()?.takeIf { it.isNotEmpty() },
            )
            val result = provider.send(call)
            ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValueAndAwait(HttpJson.write(result))
        }

    suspend fun readState(request: ServerRequest, name: AggregateType, field: String): ServerResponse =
        answering(name.context) {
            val caller = caller(request, name)
            val effective = authorizedDataset(name, caller)
            Negotiation.checkAcceptable(request, alsoEventStream = false)
            val target = parseStateTarget(request, name.context)
            val ifNoneMatch = request.headers().firstHeader(HttpHeaders.IF_NONE_MATCH)?.trim()
                ?.takeIf { it.isNotEmpty() }
            val call = DatasetStatePreviewCall(
                caller = caller.caller,
                dataset = effective.dataset,
                field = field,
                target = target,
                ifNoneMatch = ifNoneMatch,
            )
            val preview = call.takeUnless { field in effective.denied }?.let { provider.readState(it) }
                ?: throw notFound("No state preview is available for [$field] on dataset $name.", name.context)
            val tag = preview.eTag?.let(::quotedTag)
            val tagMatched = tag != null && ifNoneMatch != null && QueryHandler.matches(ifNoneMatch, tag)
            if (preview.notModified || tagMatched) {
                val builder = ServerResponse.status(NOT_MODIFIED)
                if (tag != null) builder.entityTag(tag)
                return@answering builder.buildAndAwait()
            }
            val builder = ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
            if (tag != null) builder.entityTag(tag)
            builder.bodyValueAndAwait(preview.body)
        }

    private suspend fun caller(request: ServerRequest, type: AggregateType): QueryCaller {
        // Content negotiation is deferred until authorizedDataset checks dataset visibility (404 before 406).
        val caller = authenticator.authenticate(request, AcceptPolicy.DEFERRED)
        val named = headers.queryTarget(request)
        return targets.of(type, caller, named?.targetScope, named?.crossTenant).revealedFor(request)
            .vouchedFor(request)
    }

    /** The caller-scoped [EffectiveDataset] [name] serves [caller]: no answer here names a denied column. */
    private suspend fun authorizedDataset(name: AggregateType, caller: QueryCaller): EffectiveDataset {
        val gateway = queries.datasets[name]?.takeIf { queries.datasetVisibility.visible(it.dataset, caller) }
            ?: throw ProblemException(
                statuses.problemOf(QueryErrors.DATASET_NOT_FOUND, "No dataset $name is served.", name.context),
            )
        return gateway.effectiveDataset(caller) ?: throw ProblemException(
            statuses.problemOf(
                FrameworkCodes.AUTH_FORBIDDEN,
                "Not authorized to access dataset $name.",
                name.context,
            ),
        )
    }

    /** These actions without those on a column of [denied], and without the name of a tenant column among them. */
    private fun DatasetReferenceActions.without(denied: DeniedColumns): DatasetReferenceActions {
        fun DatasetReferenceField.tenantDenied() =
            tenantField?.let { it in denied || denied.containsBeside(field, it) } == true
        if (fields.none { it.field in denied || it.tenantDenied() }) return this
        return DatasetReferenceActions.of(
            dataset,
            fields.filterNot { it.field in denied }.map { reference ->
                DatasetReferenceField.of(
                    field = reference.field,
                    context = reference.context,
                    aggregate = reference.aggregate,
                    commands = reference.commands,
                    label = reference.label,
                    tenantField = reference.tenantField?.takeUnless { reference.tenantDenied() },
                    statePreview = reference.statePreview,
                )
            },
        )
    }

    private fun parseActionRequest(raw: ByteArray?, context: String): Pair<DatasetActionTarget, ObjectNode> {
        val node = if (raw == null || raw.isEmpty()) {
            failMalformed("Dataset row action requires a JSON body with a target object.", context)
        } else {
            try {
                QueryJson.mapper.readTree(raw)
            } catch (error: JacksonException) {
                failMalformed(error.describe("Dataset row action body", raw), context)
            }
        }
        if (node !is ObjectNode) {
            failMalformed("Dataset row action body must be a JSON object.", context)
        }
        val unknown = node.propertyNames().filterNot { it in ACTION_REQUEST_KEYS }
        if (unknown.isNotEmpty()) {
            failMalformed("Unknown dataset row action properties: $unknown.", context)
        }
        val target = parseActionTarget(node, context)
        val bodyNode = when (val rawBody = node.get(BODY)) {
            null -> QueryJson.mapper.createObjectNode()
            is ObjectNode -> rawBody
            else -> failMalformed("Dataset row action body must be a JSON object.", context)
        }
        return target to bodyNode
    }

    private fun parseActionTarget(node: ObjectNode, context: String): DatasetActionTarget {
        val targetNode = node.get(TARGET) as? ObjectNode
            ?: failMalformed("Dataset row action requires a 'target' object with a non-blank 'id'.", context)
        val unknownTarget = targetNode.propertyNames().filterNot { it in TARGET_KEYS }
        if (unknownTarget.isNotEmpty()) {
            failMalformed("Unknown dataset row action target properties: $unknownTarget.", context)
        }
        val id = targetNode.get(ID)?.takeIf { it.isString }?.stringValue()?.takeIf { it.isNotBlank() }
            ?: failMalformed("Dataset row action target.id must be a non-blank string.", context)
        val tenantId = targetNode.get(TENANT_ID)?.takeIf { !it.isNull }?.let {
            if (!it.isString || it.stringValue().isBlank()) {
                failMalformed("Dataset row action target.tenantId must be a non-blank string.", context)
            }
            it.stringValue()
        }
        return DatasetActionTarget(id, tenantId)
    }

    private fun parseStateTarget(request: ServerRequest, context: String): DatasetActionTarget {
        val params = request.queryParams()
        val unknown = params.keys.firstOrNull { it !in STATE_QUERY_PARAMS }
        if (unknown != null) {
            failInvalidParam(unknown, "'$unknown' is not a query parameter of dataset state preview.", context)
        }
        val idValues = params[ID]
        if (idValues.isNullOrEmpty() || idValues.size > 1 || idValues.single().isBlank()) {
            failInvalidParam(ID, "Query parameter 'id' must be a single non-blank value.", context)
        }
        val tenantValues = params[TENANT_ID]
        val tenantId = when {
            tenantValues == null -> null
            tenantValues.size != 1 || tenantValues.single().isBlank() ->
                failInvalidParam(TENANT_ID, "Query parameter 'tenantId' must be a single non-blank value.", context)
            else -> tenantValues.single()
        }
        return DatasetActionTarget(idValues.single(), tenantId)
    }

    private fun quotedTag(raw: String): String =
        if (raw.startsWith("\"") && raw.endsWith("\"") || raw.startsWith("W/\"")) raw else "\"$raw\""

    private fun notFound(detail: String, context: String) =
        ProblemException(statuses.problemOf(FrameworkCodes.ROUTE_NOT_FOUND, detail, context))

    private fun failMalformed(detail: String, context: String): Nothing =
        throw ProblemException(statuses.problemOf(FrameworkCodes.REQUEST_MALFORMED, detail, context))

    private fun failInvalidParam(name: String, detail: String, context: String): Nothing = throw ProblemException(
        statuses.problemOf(QueryErrors.INVALID, detail, context)
            .copyWith(violations = listOf(Violation(name, QueryErrors.INVALID, detail))),
    )

    @Suppress("TooGenericExceptionCaught")
    private suspend inline fun answering(context: String, block: () -> ServerResponse): ServerResponse = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        problems.problemOf(failure, context).respond()
    }

    private companion object {
        const val NOT_MODIFIED = 304
        const val TARGET = "target"
        const val BODY = "body"
        const val ID = "id"
        const val TENANT_ID = "tenantId"
        val ACTION_REQUEST_KEYS = setOf(TARGET, BODY)
        val TARGET_KEYS = setOf(ID, TENANT_ID)
        val STATE_QUERY_PARAMS = setOf(ID, TENANT_ID)
    }
}
