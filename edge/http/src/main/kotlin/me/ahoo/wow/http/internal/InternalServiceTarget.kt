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

package me.ahoo.wow.http.internal

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.Problem
import me.ahoo.wow.manifest.Manifest

/**
 * Pure internal-port decision for whether a request names an allowed service (`Wow-Service`):
 *
 * - When [required] is false, every request is allowed.
 * - When [expectedService] is non-null, the request must name [expectedService] (401 when absent or invalid, 403 when
 *   naming another service).
 * - When [expectedService] is null and [required] is true, the request must name any valid service (401 when absent or
 *   invalid).
 *
 * Shared across [internalRoutes], [FastForwardHandler], and [accessResolveRoutes] so `Wow-Service` validation, RFC 9457
 * catalog titles, and refusal logs stay identical across WebFlux and direct Reactor Netty handlers.
 */
internal object InternalServiceTarget {
    /**
     * Catalog error statuses without `wow.http.errors` overrides: internal cluster routes keep fixed 401/403/400 wire
     * statuses because peer callers (`HttpClusterChannel.checkAccepted`) classify literal 401/403 as `unsent = true`,
     * while caller-facing internal routes (`accessResolveRoutes`) pass their configured [ErrorStatuses].
     */
    val DEFAULT_STATUSES: ErrorStatuses = ErrorStatuses(Manifest())

    fun refusal(
        rawServiceHeader: String?,
        path: String,
        expectedService: String? = null,
        required: Boolean = expectedService != null,
        statuses: ErrorStatuses = DEFAULT_STATUSES,
    ): Problem? {
        if (!required) {
            return null
        }
        val named = rawServiceHeader?.trim()?.takeIf(DeclaredServices::isName)
        if (named == null) {
            logger.debug { "A request on $path names no service." }
            return statuses.problemOf(
                FrameworkCodes.AUTH_UNAUTHENTICATED,
                "The internal port takes this request from a service that names itself (${WowHeaders.SERVICE}).",
            )
        }
        if (expectedService == null || named == expectedService) {
            return null
        }
        val detail = "Only the nodes of service $expectedService use $path; the request names service $named."
        logger.warn { "Refused a request on $path: $detail" }
        return statuses.problemOf(FrameworkCodes.AUTH_FORBIDDEN, detail)
    }

    private val logger = KotlinLogging.logger("me.ahoo.wow.http.internal")
}
