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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.PlatformRoles
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.FrameworkErrors
import me.ahoo.wow.spi.json.JsonReadFailures
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.ObjectWriter
import tools.jackson.databind.json.JsonMapper
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * What the host configures of the public routes (and the `wow.http.*` properties of the host).
 *
 * - [requestFacts] are the request headers copied into a command's headers, as they are named here; a name the
 *   framework reserves cannot be one, in any case: `Wow-*`, `wow.*`, under which the framework adds its later facts,
 *   and the standard request facts ([RequestFacts]), which the edge records beside them and no request header sets:
 *   `app_id`, the caller's authenticated application, and on the public port `user_agent` and `remote_ip`, unless
 *   [clientFacts] is off.
 * - [clientFacts] records the client's address and `User-Agent` (`remote_ip`, `user_agent`) on the public port's
 *   commands, as 9.x did, for audit: personal data that cannot be erased once written, since events are never
 *   deleted. Off, neither is recorded.
 * - [errorStatuses] overrides the HTTP status of an error code, a domain rejection's (422 by default) or a framework
 *   one's.
 * - [manifestEndpoint] serves `GET /wow/manifest`; [openApiEndpoint] serves `GET /wow/openapi`.
 * - [requestIdHeaders] are the headers a command's request id is read from, the first one present: `Wow-Request-Id`
 *   always first, then one an integration adds, such as CoSec's `CoSec-Request-Id`, which a CoSec gateway sets on the
 *   requests it forwards.
 * - [filterCodes] are the framework codes a filter an integration puts before the routes may answer any request with,
 *   such as CoSec's 429 `wow.request.rate-limited` and 503 `wow.auth.unavailable`. The routes never answer them; the
 *   OpenAPI document lists them on every operation, beside the request facts and the request id headers.
 * - [platformRoles] are the roles the services declare platform-wide power by ([PlatformRoles]): a caller of another
 *   tenant than [Caller.PLATFORM_TENANT] that holds one is refused with 403 `wow.auth.forbidden` on every route, before
 *   the route reads its request (#7346). The host unites the services' declarations.
 * - [spaceHeader] is the header that selects the caller's own space on every route: `Wow-Space` by default, or an
 *   integration's own space header (CoSec's `CoSec-Space-Id` on a CoSec host), which the OpenAPI document lists in
 *   place of `Wow-Space` and which the authenticator checks against the caller's space. When it is not `Wow-Space`,
 *   the public port refuses `Wow-Space` with 400 `wow.request.malformed`, naming [spaceHeader].
 *
 * Fields may be added: Wow builds it from the host's configuration, so the constructor is internal
 * to Wow.
 */
class WowHttpOptions @InternalWowApi constructor(
    val requestFacts: Set<String> = emptySet(),
    val errorStatuses: Map<String, Int> = emptyMap(),
    val manifestEndpoint: Boolean = true,
    val openApiEndpoint: Boolean = true,
    val clientFacts: Boolean = true,
    val requestIdHeaders: List<String> = listOf(WowHeaders.REQUEST_ID),
    val filterCodes: List<String> = emptyList(),
    val platformRoles: PlatformRoles = PlatformRoles.NONE,
    val spaceHeader: String = WowHeaders.SPACE,
    val opsEndpoints: Boolean = false,
) {
    init {
        val reserved = requestFacts.filter {
            it.startsWith("wow-", ignoreCase = true) || it.startsWith("wow.", ignoreCase = true) ||
                it.lowercase() in RequestFacts.STANDARD
        }
        require(reserved.isEmpty()) { "Request facts cannot take a name the framework reserves: $reserved" }
        require(requestFacts.none { it.isBlank() }) { "A request fact is named." }
        val invalid = errorStatuses.filterValues { it !in MIN_ERROR_STATUS..MAX_ERROR_STATUS }
        require(invalid.isEmpty()) { "An error status is a 4xx or 5xx status: $invalid" }
        require(requestIdHeaders.firstOrNull() == WowHeaders.REQUEST_ID) {
            "A command's request id is read from ${WowHeaders.REQUEST_ID} first: $requestIdHeaders"
        }
        val unknown = filterCodes.filter { it !in FrameworkErrors.BY_CODE }
        require(unknown.isEmpty()) { "A filter's code is one of the framework's: $unknown" }
        require(spaceHeader.isNotBlank() && spaceHeader.none(Char::isWhitespace)) {
            "The space header is named: '$spaceHeader'."
        }
        require(
            !spaceHeader.startsWith("wow-", ignoreCase = true) ||
                spaceHeader.equals(WowHeaders.SPACE, ignoreCase = true),
        ) {
            "The space header cannot take another name the framework reserves: $spaceHeader"
        }
    }

    private companion object {
        const val MIN_ERROR_STATUS = 400
        const val MAX_ERROR_STATUS = 599
    }

    /** This WowHttpOptions with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        requestFacts: Set<String> = this.requestFacts,
        errorStatuses: Map<String, Int> = this.errorStatuses,
        manifestEndpoint: Boolean = this.manifestEndpoint,
        openApiEndpoint: Boolean = this.openApiEndpoint,
        clientFacts: Boolean = this.clientFacts,
        requestIdHeaders: List<String> = this.requestIdHeaders,
        filterCodes: List<String> = this.filterCodes,
        platformRoles: PlatformRoles = this.platformRoles,
        spaceHeader: String = this.spaceHeader,
        opsEndpoints: Boolean = this.opsEndpoints,
    ): WowHttpOptions = WowHttpOptions(
        requestFacts,
        errorStatuses,
        manifestEndpoint,
        openApiEndpoint,
        clientFacts,
        requestIdHeaders,
        filterCodes,
        platformRoles,
        spaceHeader,
        opsEndpoints,
    )

    override fun equals(other: Any?): Boolean =
        this === other || other is WowHttpOptions && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "WowHttpOptions(requestFacts=$requestFacts, errorStatuses=$errorStatuses, " +
            "manifestEndpoint=$manifestEndpoint, openApiEndpoint=$openApiEndpoint, clientFacts=$clientFacts, " +
            "requestIdHeaders=$requestIdHeaders, filterCodes=$filterCodes, platformRoles=$platformRoles, " +
            "spaceHeader=$spaceHeader, opsEndpoints=$opsEndpoints)"

    private fun valueFields(): List<Any?> =
        listOf(
            requestFacts,
            errorStatuses,
            manifestEndpoint,
            openApiEndpoint,
            clientFacts,
            requestIdHeaders,
            filterCodes,
            platformRoles,
            spaceHeader,
            opsEndpoints,
        )
}

/** The paths of the framework's own public endpoints, under the reserved context `wow`. */
internal object WowPaths {
    /** Serves the Manifest the routes were built from. */
    const val MANIFEST: String = "/wow/manifest"

    /** Serves the OpenAPI 3.1 document of the routes (.2), from the Manifest they were built from. */
    const val OPENAPI: String = "/wow/openapi"

    /**
     * The datasets the caller sees, and the root of each dataset's query route,
     * `/wow/dataset/{context}/{dataset}/query`: a dataset is not an aggregate of the Manifest, so its routes live
     * under the framework's context rather than its own.
     */
    const val DATASETS: String = "/wow/dataset"

    /** The last segment of a state read: `GET /{context}/{aggregate}/{id}/state`. */
    const val STATE: String = CommandRoutes.STATE

    /** The query parameter of a state read at a version. */
    const val VERSION: String = "version"

    /**
     * The query parameter of a state read of at least a version (read your writes), the version a
     * command's result names.
     */
    const val MIN_VERSION: String = "minVersion"

    /** The query parameter of a state read as of a time, an ISO-8601 instant. */
    const val AT: String = "at"

    /** The segment after [STATE] of a trace: `GET /{context}/{aggregate}/{id}/state/trace`. */
    const val TRACE: String = CommandRoutes.TRACE

    /** The query parameter of a trace's first version. */
    const val FROM: String = "from"

    /** The query parameter of a trace's last version. */
    const val TO: String = "to"

    /** The query parameter of the most commits a trace holds. */
    const val LIMIT: String = "limit"
}

/**
 * The JSON of the public port and of the HTTP clients: Wow's one configuration ([WowJson]), as
 * the cluster codec's. Spring's codecs are not used: responses are written as bytes. A decimal in a peer's results or
 * a rejection's extensions read back by a synchronous call (`wow-client`) keeps its exact
 * value, as the same result forwarded over the cluster channel does.
 */
internal object HttpJson {
    val mapper: JsonMapper = WowJson.builder().build()

    /** Request-body reader and failure diagnostics keeping Jackson's default 1,000-digit limit. */
    val failures: JsonReadFailures = JsonReadFailures(mapper)

    private val writers = ConcurrentHashMap<Class<*>, ObjectWriter>()
    private val commandResultWriter: ObjectWriter = mapper.writerFor(CommandResult::class.java)

    private fun writerFor(type: Class<*>): ObjectWriter =
        writers[type] ?: writers.computeIfAbsent(type) { mapper.writerFor(it) }

    fun write(value: Any): ByteArray = writerFor(value.javaClass).writeValueAsBytes(value)

    fun writeString(value: Any): String = writerFor(value.javaClass).writeValueAsString(value)

    fun writeCommandResult(result: CommandResult, out: OutputStream) {
        commandResultWriter.writeValue(out, result)
    }
}
