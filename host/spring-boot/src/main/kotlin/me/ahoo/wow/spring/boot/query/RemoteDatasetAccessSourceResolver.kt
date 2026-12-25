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

package me.ahoo.wow.spring.boot.query

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.client.AccessResolveClient
import me.ahoo.wow.client.AccessResolveException
import me.ahoo.wow.client.AccessResolveRequest
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.policy.DatasetAccessSourceResolver
import me.ahoo.wow.query.policy.SourceAccessDecision
import java.util.Locale

/**
 * Adapts [AccessResolveClient] (Layer 2 remote partial evaluation over `POST /wow/internal/access/resolve`) to
 * [DatasetAccessSourceResolver] for governed wide-table sources without a local policy or static Layer 1 IR.
 *
 * Strictly fail-closed, and it says which of two it was:
 *
 * - **Denied**: the owning service denied the source in its answer, or refused the question with a Wow `wow.auth.*`
 *   code other than `wow.auth.unavailable`, or this node had no caller identity to send. `PRIMARY`/`INNER`/`RESTRICT`
 *   refuse the query with that code; `LEFT + MASK_COLUMNS` masks the right-side columns to `NULL`, an array column to
 *   an empty array.
 * - **[Undecided][SourceAccessDecision.undecided]**: `wow.auth.unavailable`, a codeless proxy/mesh 401/403, or any
 *   other failure to get an answer (no node reached, a timeout, an answer that cannot be read). The whole query is
 *   refused with its code, whatever the join.
 */
@InternalWowApi
class RemoteDatasetAccessSourceResolver(
    private val client: AccessResolveClient,
) : DatasetAccessSourceResolver {
    override suspend fun resolve(
        caller: Caller,
        source: QueryDatasetAccessSource,
        operation: QueryType,
    ): SourceAccessDecision {
        val request = AccessResolveRequest.of(
            aggregate = source.aggregate,
            queryType = operation.name.lowercase(Locale.ROOT),
            service = source.service,
        )
        val resolved = try {
            client.resolve(caller, listOf(request))[source.aggregate]
        } catch (ex: AccessResolveException) {
            logger.warn {
                "Layer 2 access resolve failed closed for ${source.aggregate} (${operation.name}): " +
                    "[${ex.code}] ${ex.message}"
            }
            // The cause may quote the answer's values, so it is logged at DEBUG alone.
            logger.debug(ex) { "Layer 2 access resolve of ${source.aggregate} failed." }
            val undecided = !ex.peerDecided ||
                ex.code == FrameworkCodes.AUTH_UNAVAILABLE ||
                !ex.code.startsWith(AUTH_PREFIX)
            return denied(ex.code, undecided = undecided)
        }
        if (resolved == null) return denied(FrameworkCodes.PEER_UNAVAILABLE, undecided = true)
        return if (resolved.authorized) {
            SourceAccessDecision(
                authorized = true,
                predicate = resolved.predicate ?: AccessPredicate.Denied,
            )
        } else {
            val code = resolved.denyCode ?: FrameworkCodes.AUTH_FORBIDDEN
            denied(code, undecided = code == FrameworkCodes.AUTH_UNAVAILABLE)
        }
    }

    private fun denied(code: String, undecided: Boolean) =
        SourceAccessDecision(false, AccessPredicate.Denied, denyCode = code, undecided = undecided)

    private companion object {
        /** The codes of a refusal for who the caller is, not for want of an answer. */
        const val AUTH_PREFIX = "wow.auth."
        val logger = KotlinLogging.logger {}
    }
}
