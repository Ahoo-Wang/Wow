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

import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.http.EntityTags
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.ProblemException
import org.springframework.http.HttpHeaders
import org.springframework.web.reactive.function.server.ServerRequest

/**
 * Shared validation and conditional-request matching for dataset listing routes (`QueryHandler`,
 * `PeerDatasetListing`, and `FederatedDatasetBff`):
 *
 * - `?tag=` query parameter validation: refuses any other query parameter, duplicate `tag` values, and blank `tag`
 *   values fail-closed with 400 `wow.query.invalid`, trimming valid values.
 * - `If-None-Match` weak comparison backed by [EntityTags.parse] and [EntityTags.matchesWeakly].
 *
 * Listing response envelopes and `ETag` formats stay owned by each route.
 */
internal object DatasetListingSupport {
    /** The sole optional query parameter accepted by dataset listing routes. */
    const val TAG_PARAM: String = "tag"

    /** Validates the optional single non-blank `tag` query parameter of a dataset listing [request]. */
    fun tagParameter(request: ServerRequest, statuses: ErrorStatuses): String? {
        val params = request.queryParams()
        val unexpected = params.keys.firstOrNull { it != TAG_PARAM }
        if (unexpected != null) {
            val detail = "'$unexpected' is a query parameter, which this route does not take: " +
                "only '$TAG_PARAM' is supported."
            throw ProblemException(
                statuses.problemOf(FrameworkCodes.QUERY_INVALID, detail)
                    .copyWith(violations = listOf(Violation(unexpected, FrameworkCodes.QUERY_INVALID, detail))),
            )
        }
        val values = params[TAG_PARAM] ?: return null
        if (values.size != 1 || values.single().isBlank()) {
            val detail = "Query parameter '$TAG_PARAM' must be a single non-blank value."
            val violation = Violation(TAG_PARAM, FrameworkCodes.QUERY_INVALID, detail)
            throw ProblemException(
                statuses.problemOf(FrameworkCodes.QUERY_INVALID, detail)
                    .copyWith(violations = listOf(violation)),
            )
        }
        return values.single().trim()
    }

    /** Whether the `If-None-Match` header of [request] weakly matches [etag] per RFC 9110 §5.3 & §13.1.2. */
    fun matchesIfNoneMatch(request: ServerRequest, etag: String): Boolean {
        val lines = request.headers().header(HttpHeaders.IF_NONE_MATCH)
        if (lines.isEmpty()) return false
        val condition = EntityTags.parse(lines.joinToString(",")) ?: return false
        return EntityTags.matchesWeakly(condition, etag)
    }
}
