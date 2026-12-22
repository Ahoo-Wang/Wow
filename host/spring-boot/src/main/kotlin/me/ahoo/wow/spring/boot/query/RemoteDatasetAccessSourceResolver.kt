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
 * Strictly fail-closed: any transport, identity-forwarding, timeout, or upstream protocol error returns a denied
 * [SourceAccessDecision] carrying the refusal error code so `PRIMARY`/`INNER`/`RESTRICT` fail with `403` and
 * `LEFT + MASK_COLUMNS` masks the right-side columns to `NULL`, an array column to an empty array.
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
            return SourceAccessDecision(
                authorized = false,
                predicate = AccessPredicate.Denied,
                denyCode = ex.code,
            )
        }
        if (resolved == null) {
            return SourceAccessDecision(
                authorized = false,
                predicate = AccessPredicate.Denied,
                denyCode = FrameworkCodes.PEER_UNAVAILABLE,
            )
        }
        return if (resolved.authorized) {
            SourceAccessDecision(
                authorized = true,
                predicate = resolved.predicate ?: AccessPredicate.Denied,
            )
        } else {
            SourceAccessDecision(
                authorized = false,
                predicate = AccessPredicate.Denied,
                denyCode = resolved.denyCode ?: FrameworkCodes.AUTH_FORBIDDEN,
            )
        }
    }

    private companion object {
        val logger = KotlinLogging.logger {}
    }
}
