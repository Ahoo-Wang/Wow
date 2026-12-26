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

package me.ahoo.wow.http

import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.Problem

/**
 * The headers taken on the internal port alone, each with why the public port refuses it (403 `wow.auth.forbidden`),
 * whatever the request's credential: on every route of the public port.
 */
internal object InternalPortHeaders {
    private val REFUSALS: Map<String, String> = sortedMapOf(
        String.CASE_INSENSITIVE_ORDER,
        WowHeaders.CALL to "${WowHeaders.CALL} is taken on the internal port alone, never on the public one.",
        WowHeaders.REVEAL to "${WowHeaders.REVEAL} is a service's read of its peer on the internal port: a read on the " +
            "public port is a caller's, whose DISPLAY values are masked.",
        WowHeaders.SERVICE to "${WowHeaders.SERVICE} names the service a request to the internal port comes from: the " +
            "public port takes no service's request.",
    ).also {
        check(it.keys.toSet() == WowHeaders.INTERNAL) {
            "InternalPortHeaders.REFUSALS must match WowHeaders.INTERNAL."
        }
    }

    operator fun contains(name: String): Boolean = name in REFUSALS

    /** Why the public port refuses the header [name], or null when it is not one of these. */
    fun refusal(name: String, statuses: ErrorStatuses): Problem? =
        REFUSALS[name]?.let { statuses.problemOf(FrameworkCodes.AUTH_FORBIDDEN, it) }
}
