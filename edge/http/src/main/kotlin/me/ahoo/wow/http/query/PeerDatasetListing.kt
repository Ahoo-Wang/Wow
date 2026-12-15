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
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.wire.ScopeHeader
import me.ahoo.wow.http.EntityTags
import me.ahoo.wow.http.HttpJson
import me.ahoo.wow.http.caller.Authenticator
import me.ahoo.wow.http.caller.CallPermits
import me.ahoo.wow.http.command.Negotiation
import me.ahoo.wow.http.command.RequestHeaders
import me.ahoo.wow.http.entityTag
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.ProblemException
import me.ahoo.wow.http.vouchedFor
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.admission.QueryTargetException
import me.ahoo.wow.query.admission.QueryTargets
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.error.QueryError
import me.ahoo.wow.query.error.QueryErrors
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.buildAndAwait
import java.security.MessageDigest
import java.util.HexFormat

/**
 * Handles `GET /wow/dataset` on the internal peer-read port (`PeerReadRoutes`): enforces calling-service [permits],
 * root caller admission, [HttpQueries.datasetVisibility], `ReadAuthorizer(QueryType.DESCRIBE)`, optional `?tag=`
 * filtering (refusing any other query parameter fail-closed), and content-hash `ETag` / `If-None-Match` (`304`) with
 * `Cache-Control: private, no-cache`.
 */
internal class PeerDatasetListing(
    private val queries: HttpQueries,
    private val authenticator: Authenticator,
    private val headers: RequestHeaders,
    private val statuses: ErrorStatuses,
    private val targets: QueryTargets,
    private val permits: CallPermits,
    private val datasetTags: (QueryDataset) -> List<String> = QueryDataset::tags,
) {
    @Suppress("TooGenericExceptionCaught")
    suspend fun list(request: ServerRequest, service: Caller?): ServerResponse = try {
        val tag = tagParam(request)
        val caller = authenticator.authenticate(request)
        val named = headers.queryTarget(request)
        targets.admit(caller, named?.targetScope, named?.crossTenant)
        Negotiation.checkAcceptable(request, alsoEventStream = false)
        val actions = queries.datasetActions
        val listed = queries.datasets.all.sortedBy { it.dataset.name.toString() }.mapNotNull { gateway ->
            val dataset = gateway.dataset
            val tags = datasetTags(dataset)
            val allowedByPermit = service == null || permits.readRefusal(service, dataset.name.toString()) == null
            val matchesTag = tag == null || tag in tags
            if (!allowedByPermit || !matchesTag) return@mapNotNull null
            val queryCaller = queryCaller(dataset.name, caller, named)?.vouchedFor(request) ?: return@mapNotNull null
            if (!queries.datasetVisibility.visible(dataset, queryCaller) || !gateway.allowsDescribe(queryCaller)) {
                return@mapNotNull null
            }
            val version = if (dataset.unavailable == null) {
                gateway.describeVersionUnchecked(
                    QueryEntry.HTTP,
                    gateway.entryPolicy.http.listDefault(queries.defaultListSize),
                )
            } else {
                null
            }
            DatasetEntry(
                name = dataset.name.toString(),
                context = dataset.name.context,
                dataset = dataset.name.name,
                title = dataset.title,
                path = QueryHandler.datasetPath(dataset.name),
                description = dataset.description,
                version = version,
                tags = tags.takeIf { it.isNotEmpty() },
                actionsPath = if (actions?.hasActions(dataset) == true) {
                    QueryHandler.datasetActionsPath(dataset.name)
                } else {
                    null
                },
            )
        }
        val body = HttpJson.write(DatasetList(listed))
        tagged(request, body)
    } catch (problem: ProblemException) {
        problem.problem.respond()
    } catch (failure: RuntimeException) {
        val error = failure as? QueryError ?: throw failure
        statuses.problemOf(error.errorCode, error.message).copyWith(violations = error.violations).respond()
    }

    private fun tagParam(request: ServerRequest): String? {
        val params = request.queryParams()
        val unexpected = params.keys.firstOrNull { it != TAG_PARAM }
        if (unexpected != null) {
            val detail = "'$unexpected' is a query parameter, which this route does not take: only '$TAG_PARAM' is supported."
            throw ProblemException(
                statuses.problemOf(FrameworkCodes.QUERY_INVALID, detail)
                    .copyWith(violations = listOf(Violation(unexpected, FrameworkCodes.QUERY_INVALID, detail))),
            )
        }
        return params.getFirst(TAG_PARAM)?.takeIf { it.isNotBlank() }
    }

    private fun queryCaller(type: AggregateType, caller: Caller, named: ScopeHeader.QueryTarget?): QueryCaller? = try {
        targets.of(type, caller, named?.targetScope, named?.crossTenant)
    } catch (refused: QueryTargetException) {
        if (refused.errorCode != QueryErrors.MALFORMED && refused.errorCode != QueryErrors.FORBIDDEN) throw refused
        null
    }

    private suspend fun tagged(request: ServerRequest, body: ByteArray): ServerResponse {
        val etag = etagOf(body)
        val matched = request.headers().header(HttpHeaders.IF_NONE_MATCH).any { line ->
            EntityTags.parse(line)?.let { EntityTags.matchesWeakly(it, etag) } == true
        }
        if (matched) {
            return ServerResponse.status(NOT_MODIFIED).entityTag(etag).buildAndAwait()
        }
        return ServerResponse.ok().entityTag(etag).contentType(MediaType.APPLICATION_JSON).bodyValueAndAwait(body)
    }

    companion object {
        const val TAG_PARAM: String = "tag"
        private const val NOT_MODIFIED = 304
        private const val DIGEST_HEX_LENGTH = 16

        internal fun etagOf(body: ByteArray): String {
            val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body))
            return "\"${digest.take(DIGEST_HEX_LENGTH)}\""
        }
    }
}
