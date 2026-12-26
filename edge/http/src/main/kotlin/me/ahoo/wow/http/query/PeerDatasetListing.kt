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

import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.wire.ScopeHeader
import me.ahoo.wow.http.HttpJson
import me.ahoo.wow.http.caller.Authenticator
import me.ahoo.wow.http.caller.CallPermits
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
import me.ahoo.wow.query.schema.QueryModelRef
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.buildAndAwait
import java.security.MessageDigest
import java.util.HexFormat

/**
 * Handles `GET /wow/dataset` on the internal peer-read port (`PeerReadRoutes`): enforces calling-service [permits],
 * root caller admission, [HttpQueries.datasetVisibility], `ReadAuthorizer(QueryType.DESCRIBE)`, optional single
 * non-blank `?tag=` filtering (refusing blank/duplicate `tag` and any other query parameter fail-closed), and
 * content-hash `ETag` / `If-None-Match` (`304`) with `Cache-Control: private, no-cache`.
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
        val tag = DatasetListingSupport.tagParameter(request, statuses)
        val caller = authenticator.authenticate(request)
        val named = headers.queryTarget(request)
        targets.admit(caller, named?.targetScope, named?.crossTenant)
        val listed = queries.datasets.all.sortedBy { it.dataset.name.toString() }.mapNotNull { gateway ->
            val dataset = gateway.dataset
            val tags = datasetTags(dataset)
            val allowedByPermit = service == null || permits.readRefusal(service, dataset.name.toString()) == null
            val matchesTag = tag == null || tag in tags
            if (!allowedByPermit || !matchesTag) return@mapNotNull null
            val queryCaller = queryCaller(dataset.name, caller, named)?.vouchedFor(request) ?: return@mapNotNull null
            if (!queries.datasetVisibility.visible(dataset, queryCaller)) return@mapNotNull null
            val effective = gateway.effectiveDataset(queryCaller) ?: return@mapNotNull null
            val version = if (dataset.unavailable == null) {
                gateway.describeVersion(
                    QueryEntry.HTTP,
                    effective,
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

    private fun queryCaller(name: DatasetName, caller: Caller, named: ScopeHeader.QueryTarget?): QueryCaller? = try {
        targets.of(QueryModelRef.Dataset(name), caller, named?.targetScope, named?.crossTenant)
    } catch (refused: QueryTargetException) {
        if (refused.errorCode != QueryErrors.MALFORMED && refused.errorCode != QueryErrors.FORBIDDEN) throw refused
        null
    }

    private suspend fun tagged(request: ServerRequest, body: ByteArray): ServerResponse {
        val etag = etagOf(body)
        if (DatasetListingSupport.matchesIfNoneMatch(request, etag)) {
            return ServerResponse.status(NOT_MODIFIED).entityTag(etag).buildAndAwait()
        }
        return ServerResponse.ok().entityTag(etag).contentType(MediaType.APPLICATION_JSON).bodyValueAndAwait(body)
    }

    companion object {
        private const val NOT_MODIFIED = 304
        private const val DIGEST_HEX_LENGTH = 16

        internal fun etagOf(body: ByteArray): String {
            val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body))
            return "\"${digest.take(DIGEST_HEX_LENGTH)}\""
        }
    }
}
