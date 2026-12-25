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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.result.FrameworkCodes

/**
 * The unified lookup of error codes, HTTP statuses, and RFC 9457 titles from a [Manifest], [FrameworkErrors], and
 * host [overrides]: shared by the HTTP edge (`ErrorStatuses`) and OpenAPI generation (`ErrorResponses`).
 *
 * Status precedence:
 * 1. a status the host configures for the code ([overrides]) wins;
 * 2. `wow.aggregate.version-mismatch` is 412 ([FrameworkErrors.PRECONDITION_FAILED_STATUS]) when `ifMatch` is true;
 * 3. the table of the context the request acts in (its domain rejection codes);
 * 4. the Manifest's framework table, and [FrameworkErrors.ALL] for a Manifest that lists none;
 * 5. else a domain rejection is 422 ([FrameworkErrors.DOMAIN_REJECTION_STATUS]) and an unknown framework code
 *    (`wow.*`) 500 ([FrameworkErrors.INTERNAL_ERROR_STATUS]).
 */
@InternalWowApi
class ErrorTable(manifest: Manifest, private val overrides: Map<String, Int> = emptyMap()) {
    private val framework: Map<String, ErrorManifest> =
        FrameworkErrors.BY_CODE + manifest.errors.associateBy { it.code }

    private val byContext: Map<String, Map<String, ErrorManifest>> =
        manifest.contexts.associate { context -> context.name to context.errors.associateBy { it.code } }

    /**
     * The description of each domain code the Manifest's contexts declare, wherever a problem of it is answered: one
     * description the contexts that declare the code agree on. A code two contexts declare with two descriptions has
     * none here, so only its own context's table names it.
     */
    private val descriptions: Map<String, String> = manifest.contexts.flatMap { it.errors }
        .groupBy({ it.code }, { it.description })
        .mapNotNull { (code, described) -> described.filterNotNull().distinct().singleOrNull()?.let { code to it } }
        .toMap()

    /** The status the host configures for [code], or `null` when it configures none. */
    fun configured(code: String): Int? = overrides[code]

    /** The framework error entry for [code] from the Manifest or [FrameworkErrors], or `null` when unknown. */
    fun framework(code: String): ErrorManifest? = framework[code]

    /** The error entries declared by [context], in declaration order, or empty when [context] is absent. */
    fun contextErrors(context: String?): List<ErrorManifest> =
        context?.let { byContext[it]?.values?.toList() }.orEmpty()

    /** The error entry for [code] in [context]'s table first, else the framework table, or `null` when unknown. */
    fun find(code: String, context: String? = null): ErrorManifest? =
        context?.let { byContext[it]?.get(code) } ?: framework[code]

    /** The effective HTTP status for [error], applying [overrides] first. */
    fun status(error: ErrorManifest): Int = overrides[error.code] ?: error.status

    /** The effective HTTP status for [code] in [context]; [ifMatch] when the request carried `If-Match`. */
    fun status(code: String, context: String? = null, ifMatch: Boolean = false): Int {
        overrides[code]?.let { return it }
        if (ifMatch && code == FrameworkCodes.AGGREGATE_VERSION_MISMATCH) {
            return FrameworkErrors.PRECONDITION_FAILED_STATUS
        }
        return find(code, context)?.status
            ?: if (code.startsWith(FrameworkCodes.PREFIX)) {
                FrameworkErrors.INTERNAL_ERROR_STATUS
            } else {
                FrameworkErrors.DOMAIN_REJECTION_STATUS
            }
    }

    /**
     * The RFC 9457 title of [code] in [context]: a framework code's short title ([FrameworkErrors.TITLES]), else a
     * domain code's description in [context]'s table, else the unique description across contexts, or `null` when none
     * is declared (leaving the HTTP reason phrase fallback to the caller).
     */
    fun title(code: String, context: String? = null): String? =
        FrameworkErrors.TITLES[code]
            ?: context?.let { byContext[it]?.get(code)?.description }
            ?: descriptions[code]
}
