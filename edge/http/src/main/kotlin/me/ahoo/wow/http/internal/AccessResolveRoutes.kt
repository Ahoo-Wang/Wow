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
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.access.ScopeAccess
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.HttpJson
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.awaitBytesOrNull
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.http.caller.verifyCaller
import me.ahoo.wow.http.command.Negotiation
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.FailureProblems
import me.ahoo.wow.http.problem.Problem
import me.ahoo.wow.http.problem.answering
import me.ahoo.wow.http.problem.tooLargeProblem
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.policy.AccessPolicies
import me.ahoo.wow.query.policy.ReadAction
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.spi.access.AccessPredicateJson
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.json.WowJson
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.coRouter
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.security.MessageDigest
import java.util.Locale

/** Default cache TTL (in seconds) returned by `POST /wow/internal/access/resolve`. */
@InternalWowApi
const val DEFAULT_ACCESS_RESOLVE_TTL_SECONDS: Int = 20

private const val MAX_BATCH_SIZE: Int = 64

/**
 * Internal partial-evaluation route `POST /wow/internal/access/resolve` (Layer 2 of a dataset's policy): evaluates this service's
 * native [AccessPolicies] (including arbitrary Kotlin closures) and [ReadAuthorizer]s in a batch for a full
 * authenticated caller, returning `{ results: [{ aggregate, authorized, denyCode?, predicate?, policyVersion,
 * ttlSeconds }] }`.
 *
 * **Security constraint**: bare vouched callers (`Wow-Call`) strip `roles` and custom `attributes` and are ALWAYS
 * rejected with `403 wow.auth.forbidden`. Callers MUST be authenticated with full identity credentials (such as a
 * forwarded `CoSec-Identity` resolved via [callerResolver]); missing, anonymous, service, reserved-subject, or
 * invalid-platform-role callers are rejected fail-closed (`401`/`403`).
 */
@InternalWowApi
fun accessResolveRoutes(
    manifest: Manifest,
    access: AccessPolicies,
    callerResolver: CallerResolver,
    readAuthorizer: ReadAuthorizer = ReadAuthorizer.ALLOW_ALL,
    options: WowHttpOptions = WowHttpOptions(),
    defaultTtlSeconds: Int = DEFAULT_ACCESS_RESOLVE_TTL_SECONDS,
    policyVersionOf: (AggregateType) -> String = defaultPolicyVersionOf(manifest, access),
    ttlSecondsOf: (AggregateType) -> Int = { defaultTtlSeconds },
    requireService: Boolean = true,
): RouterFunction<ServerResponse> {
    require(defaultTtlSeconds >= 0) { "defaultTtlSeconds must be >= 0, got $defaultTtlSeconds." }
    val aggregates: Map<AggregateType, AggregateManifest> = manifest.contexts.flatMap { context ->
        context.aggregates.map { AggregateType(context.name, it.name) to it }
    }.toMap()
    val statuses = ErrorStatuses(manifest, options.errorStatuses)
    val problems = FailureProblems.of(manifest, statuses, emptyList())
    val handler = AccessResolveHandler(
        aggregates = aggregates,
        access = access,
        callerResolver = callerResolver,
        readAuthorizer = readAuthorizer,
        options = options,
        statuses = statuses,
        policyVersionOf = policyVersionOf,
        ttlSecondsOf = ttlSecondsOf,
        requireService = requireService,
    )
    return coRouter {
        POST(InternalHttp.ACCESS_RESOLVE_PATH) { request ->
            problems.answering { handler.handle(request) }
        }
    }
}

private class AccessResolveHandler(
    private val aggregates: Map<AggregateType, AggregateManifest>,
    private val access: AccessPolicies,
    private val callerResolver: CallerResolver,
    private val readAuthorizer: ReadAuthorizer,
    private val options: WowHttpOptions,
    private val statuses: ErrorStatuses,
    private val policyVersionOf: (AggregateType) -> String,
    private val ttlSecondsOf: (AggregateType) -> Int,
    private val requireService: Boolean,
) {
    private data class Item(val aggregate: AggregateType, val queryType: QueryType)

    suspend fun handle(request: ServerRequest): ServerResponse {
        if (requireService && DeclaredServices.nameOf(request) == null) {
            return unauthenticated(
                "The internal port takes this request from a service that names itself (${WowHeaders.SERVICE}).",
            )
        }
        // Security constraint: bare vouched callers strip roles and custom attributes.
        if (request.headers().firstHeader(WowHeaders.CALL) != null) {
            return forbidden(
                "Bare vouched callers (${WowHeaders.CALL}) strip roles and custom claims; " +
                    "forward a full authenticated identity (such as CoSec-Identity) to ${InternalHttp.ACCESS_RESOLVE_PATH}.",
            )
        }
        if (
            !options.spaceHeader.equals(WowHeaders.SPACE, ignoreCase = true) &&
            request.headers().firstHeader(WowHeaders.SPACE) != null
        ) {
            return malformed("${WowHeaders.SPACE} is not read on this host: send ${options.spaceHeader} instead.")
        }
        val caller = verifyCaller(
            caller = callerResolver.resolve(request),
            spaceHeaderValue = request.headers().firstHeader(options.spaceHeader),
            statuses = statuses,
            internalPort = false,
            platformRoles = options.platformRoles,
        )
        if (caller.subject == null) {
            return unauthenticated("An anonymous caller without a subject cannot resolve delegated access policies.")
        }

        val items = when (val parsed = parseBatch(request)) {
            is ParseOutcome.Failure -> return parsed.response
            is ParseOutcome.Success -> parsed.items
        }

        val response = WowJson.mapper.createObjectNode()
        val array = response.putArray("results")
        for (item in items) {
            array.add(evaluateItem(caller, item))
        }
        return ServerResponse.ok()
            .contentType(MediaType.APPLICATION_JSON)
            .cacheControl(CacheControl.noStore().cachePrivate())
            .bodyValueAndAwait(HttpJson.write(response))
    }

    private suspend fun evaluateItem(caller: Caller, item: Item): ObjectNode {
        val manifest = aggregates[item.aggregate]
        if (manifest == null) {
            return deniedResult(item.aggregate, FrameworkCodes.AUTH_FORBIDDEN, "unknown", 0)
        }
        val version = policyVersionOf(item.aggregate)
        val ttl = ttlSecondsOf(item.aggregate).coerceAtLeast(0)
        try {
            access.requireReadable(item.aggregate)
        } catch (_: IllegalStateException) {
            return deniedResult(item.aggregate, FrameworkCodes.AUTH_FORBIDDEN, version, 0)
        }
        val readAction = ReadAction.of(
            type = item.aggregate,
            model = QueryModel.SNAPSHOT,
            operation = item.queryType,
            entry = QueryEntry.HTTP,
            vouched = false,
        )
        val auth = readAuthorizer.authorize(caller, readAction)
        if (auth is Authorization.Denied) {
            return deniedResult(item.aggregate, auth.code, version, ttl)
        }
        val predicate: AccessPredicate = access.of(item.aggregate)?.read(caller, manifest.ownership)
            ?: ScopeAccess.of(manifest.ownership.scopeOf(caller.scope))
        return WowJson.mapper.createObjectNode().apply {
            put("aggregate", item.aggregate.toString())
            put("authorized", true)
            set("predicate", AccessPredicateJson.toJsonNode(predicate))
            put("policyVersion", version)
            put("ttlSeconds", ttl)
        }
    }

    private fun deniedResult(
        aggregate: AggregateType,
        denyCode: String,
        policyVersion: String,
        ttlSeconds: Int,
    ): ObjectNode = WowJson.mapper.createObjectNode().apply {
        put("aggregate", aggregate.toString())
        put("authorized", false)
        put("denyCode", denyCode)
        put("policyVersion", policyVersion)
        put("ttlSeconds", ttlSeconds)
    }

    private sealed interface ParseOutcome {
        class Success(val items: List<Item>) : ParseOutcome
        class Failure(val response: ServerResponse) : ParseOutcome
    }

    private suspend fun parseBatch(request: ServerRequest): ParseOutcome {
        Negotiation.checkJsonBody(request, "The body", typeRequired = true)
        val bytes = try {
            request.awaitBytesOrNull()
        } catch (_: DataBufferLimitException) {
            return ParseOutcome.Failure(tooLargeProblem().respond())
        } ?: return ParseOutcome.Failure(malformed("Request body is required."))
        if (bytes.isEmpty()) return ParseOutcome.Failure(malformed("Request body is empty."))
        val root = try {
            HttpJson.failures.requestReader.readTree(bytes)
        } catch (ex: JacksonException) {
            logger.debug { "Malformed access resolve body: ${ex.message}" }
            return ParseOutcome.Failure(malformed("Request body is not valid JSON."))
        }
        val requests = root.get("requests")?.takeIf { it.isArray }
            ?: return ParseOutcome.Failure(malformed("Field 'requests' must be a non-empty JSON array."))
        if (requests.isEmpty || requests.size() > MAX_BATCH_SIZE) {
            return ParseOutcome.Failure(
                malformed("Field 'requests' must contain between 1 and $MAX_BATCH_SIZE entries."),
            )
        }
        val items = ArrayList<Item>(requests.size())
        for (entry in requests) {
            val parsed = parseItem(entry) ?: return ParseOutcome.Failure(
                malformed("Each entry in 'requests' must specify a valid 'aggregate' (<context>.<name>) and 'queryType'."),
            )
            items += parsed
        }
        return ParseOutcome.Success(items)
    }

    private fun parseItem(node: JsonNode): Item? {
        if (!node.isObject) return null
        val aggText = node.get("aggregate")?.takeIf { it.isString }?.asString() ?: return null
        val dot = aggText.indexOf('.')
        if (dot <= 0 || dot != aggText.lastIndexOf('.') || dot == aggText.length - 1) return null
        val aggregate = try {
            AggregateType(aggText.substring(0, dot), aggText.substring(dot + 1))
        } catch (_: IllegalArgumentException) {
            return null
        }
        val opText = node.get("queryType")?.takeIf { it.isString }?.asString() ?: return null
        val queryType = QUERY_TYPES[opText.lowercase(Locale.ROOT)] ?: return null
        return Item(aggregate, queryType)
    }

    private suspend fun unauthenticated(detail: String): ServerResponse = Problem(
        HttpStatus.UNAUTHORIZED.value(),
        HttpStatus.UNAUTHORIZED.reasonPhrase,
        detail,
        FrameworkCodes.AUTH_UNAUTHENTICATED,
    ).respond()

    private suspend fun forbidden(detail: String): ServerResponse = Problem(
        HttpStatus.FORBIDDEN.value(),
        HttpStatus.FORBIDDEN.reasonPhrase,
        detail,
        FrameworkCodes.AUTH_FORBIDDEN,
    ).respond()

    private suspend fun malformed(detail: String): ServerResponse = Problem(
        HttpStatus.BAD_REQUEST.value(),
        HttpStatus.BAD_REQUEST.reasonPhrase,
        detail,
        FrameworkCodes.REQUEST_MALFORMED,
    ).respond()
}

private val logger = KotlinLogging.logger {}

private val QUERY_TYPES: Map<String, QueryType> =
    QueryType.entries.associateBy { it.name.lowercase(Locale.ROOT) }

private fun defaultPolicyVersionOf(
    manifest: Manifest,
    access: AccessPolicies,
): (AggregateType) -> String {
    val versions = manifest.contexts.flatMap { context ->
        context.aggregates.map { agg ->
            val type = AggregateType(context.name, agg.name)
            val governed = access.governs(type)
            val signature = buildString {
                append(type).append('|').append(agg.ownership).append('|').append(governed)
                agg.access.forEach {
                    append(
                        '|'
                    ).append(it.name).append(':').append(it.type).append(':').append(it.multiple)
                }
            }
            val hash = MessageDigest.getInstance("SHA-256").digest(signature.toByteArray(Charsets.UTF_8))
            val hex = hash.take(8).joinToString("") { "%02x".format(it) }
            type to "v1-$hex"
        }
    }.toMap()
    return { type -> versions[type] ?: "unknown" }
}
