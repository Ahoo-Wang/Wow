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

package me.ahoo.wow.openapi

import me.ahoo.wow.api.annotation.InternalWowApi
import java.util.Locale

/**
 * What the document says beyond the Manifest: the routes the host serves or not, and its error statuses.
 *
 * - [title] names a service the Manifest does not ([me.ahoo.wow.manifest.Manifest.service], a fragment's).
 * - [servers] are the base URLs of the document's `servers`; none by default, so a client reads the routes relative
 *   to where it fetched the document.
 * - [datasets] documents the dataset routes (`/wow/dataset`), which a node serves when it has a dataset
 *   backend: off unless the host says it serves them, as the document says what the node serves; the routes are
 *   marked experimental (`x-wow-experimental`). [manifestEndpoint] `GET /wow/manifest`; [openApiEndpoint]
 *   `GET /wow/openapi`.
 * - [errorStatuses] are the statuses the host configures for error codes (`wow.http.errors.[<code>].status`),
 *   which win over the Manifest's tables as they do at the edge.
 * - [securitySchemes] ([withSecuritySchemes]) are how a caller presents its identity, which the host fills from its
 *   caller resolver: the parts of one identity, presented together.
 * - What the host adds to the routes, which the Manifest does not say: the [requestFacts] (`wow.http.request-facts`)
 *   and the [requestIdHeaders] beside `Wow-Request-Id` (CoSec's `CoSec-Request-Id`), header parameters of every
 *   command; the [filterCodes] a filter before the routes answers (CoSec's 429 `wow.request.rate-limited` and
 *   503 `wow.auth.unavailable`), listed on every operation; and the [spaceHeader] that selects the caller's own space
 *   on every route (`Wow-Space` by default, or CoSec's `CoSec-Space-Id` on a CoSec host, in place of `Wow-Space`).
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
class OpenApiOptions @InternalWowApi constructor(
    val title: String = DEFAULT_TITLE,
    val servers: List<String> = emptyList(),
    val datasets: Boolean = false,
    val manifestEndpoint: Boolean = true,
    val openApiEndpoint: Boolean = true,
    val errorStatuses: Map<String, Int> = emptyMap(),
    /**
     * How a caller presents its identity, by scheme name: the document's `components.securitySchemes`, and its
     * global `security`, one requirement naming them all, since a caller presents them together (the development
     * callers' `Wow-*` headers). None by default.
     */
    val securitySchemes: Map<String, OpenApiSecurityScheme> = emptyMap(),
    val requestFacts: Set<String> = emptySet(),
    val requestIdHeaders: List<String> = emptyList(),
    val filterCodes: List<String> = emptyList(),
    val spaceHeader: String = WowHttpContract.SPACE_HEADER,
    val ops: Boolean = false,
) {
    init {
        require(spaceHeader.isNotBlank() && spaceHeader.none(Char::isWhitespace)) {
            "The space header is named: '$spaceHeader'."
        }
        require(
            !spaceHeader.startsWith("wow-", ignoreCase = true) ||
                spaceHeader.equals(WowHttpContract.SPACE_HEADER, ignoreCase = true),
        ) {
            "The space header cannot take another name the framework reserves: $spaceHeader"
        }
        require(spaceHeader.lowercase(Locale.ROOT) !in RESERVED_HEADERS) {
            "The space header cannot take a header the framework already reads: $spaceHeader"
        }
    }

    /** These options with [schemes] as the [securitySchemes]. */
    fun withSecuritySchemes(schemes: Map<String, OpenApiSecurityScheme>): OpenApiOptions = OpenApiOptions(
        title,
        servers,
        datasets,
        manifestEndpoint,
        openApiEndpoint,
        errorStatuses,
        schemes.toMap(),
        requestFacts,
        requestIdHeaders,
        filterCodes,
        spaceHeader,
        ops,
    )

    override fun equals(other: Any?): Boolean =
        this === other || other is OpenApiOptions && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "OpenApiOptions(title=$title, servers=$servers, datasets=$datasets, " +
            "manifestEndpoint=$manifestEndpoint, openApiEndpoint=$openApiEndpoint, errorStatuses=$errorStatuses, " +
            "securitySchemes=$securitySchemes, requestFacts=$requestFacts, requestIdHeaders=$requestIdHeaders, " +
            "filterCodes=$filterCodes, spaceHeader=$spaceHeader, ops=$ops)"

    private fun valueFields(): List<Any?> = listOf(
        title,
        servers,
        datasets,
        manifestEndpoint,
        openApiEndpoint,
        errorStatuses,
        securitySchemes,
        requestFacts,
        requestIdHeaders,
        filterCodes,
        spaceHeader,
        ops,
    )

    companion object {
        /** The title of a document whose Manifest names no service. */
        const val DEFAULT_TITLE: String = "Wow service"

        /** An [OpenApiOptions] of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        @Suppress("LongParameterList")
        fun of(
            title: String = DEFAULT_TITLE,
            servers: List<String> = emptyList(),
            datasets: Boolean = false,
            manifestEndpoint: Boolean = true,
            openApiEndpoint: Boolean = true,
            errorStatuses: Map<String, Int> = emptyMap(),
            securitySchemes: Map<String, OpenApiSecurityScheme> = emptyMap(),
            requestFacts: Set<String> = emptySet(),
            requestIdHeaders: List<String> = emptyList(),
            filterCodes: List<String> = emptyList(),
            spaceHeader: String = WowHttpContract.SPACE_HEADER,
            ops: Boolean = false,
        ): OpenApiOptions = OpenApiOptions(
            title = title,
            servers = servers,
            datasets = datasets,
            manifestEndpoint = manifestEndpoint,
            openApiEndpoint = openApiEndpoint,
            errorStatuses = errorStatuses,
            securitySchemes = securitySchemes,
            requestFacts = requestFacts,
            requestIdHeaders = requestIdHeaders,
            filterCodes = filterCodes,
            spaceHeader = spaceHeader,
            ops = ops,
        )

        private val RESERVED_HEADERS: Set<String> = setOf(
            WowHttpContract.TRACEPARENT_HEADER,
            WowHttpContract.TRACESTATE_HEADER,
            WowHttpContract.BAGGAGE_HEADER,
            WowHttpContract.IF_MATCH_HEADER,
            WowHttpContract.IF_NONE_MATCH_HEADER,
            WowHttpContract.LAST_EVENT_ID_HEADER,
        ).mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
    }
}
