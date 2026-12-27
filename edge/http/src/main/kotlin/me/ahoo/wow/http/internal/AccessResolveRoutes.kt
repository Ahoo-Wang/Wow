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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.HttpJson
import me.ahoo.wow.http.MatrixParameters
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.awaitBytesOrNull
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.caller.verifyCaller
import me.ahoo.wow.http.command.Negotiation
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.FailureProblems
import me.ahoo.wow.http.problem.answering
import me.ahoo.wow.http.problem.tooLargeProblem
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.admission.QueryTargetException
import me.ahoo.wow.query.admission.QueryTargets
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.policy.AccessPolicies
import me.ahoo.wow.query.policy.QueryOwnership
import me.ahoo.wow.query.policy.ReadAction
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.spi.access.AccessPredicateJson
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.tenant.TenantPolicy
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.http.CacheControl
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.coRouter
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.util.Locale

private const val ACCESS_RESOLVE_TTL_SECONDS: Int = 20

private const val MAX_BATCH_SIZE: Int = 64

private val QUESTION_FIELDS: Set<String> = linkedSetOf("requests", "caller", "target")

private val ITEM_FIELDS: Set<String> = linkedSetOf("aggregate", "queryType")

private val CALLER_FIELDS: Set<String> = linkedSetOf("subject", "tenantId", "spaceId")

private val TARGET_FIELDS: Set<String> = linkedSetOf("tenantId", "ownerId", "spaceId")

/**
 * Internal partial-evaluation route `POST /wow/internal/access/resolve` (Layer 2 of a dataset's policy): evaluates this service's
 * native [AccessPolicies] (including arbitrary Kotlin closures) and [ReadAuthorizer]s in a batch for a full
 * authenticated caller, returning `{ results: [{ aggregate, authorized, denyCode?, predicate?, ttlSeconds }] }`.
 *
 * **Security constraint**: bare vouched callers (`Wow-Call`) strip `roles` and custom `attributes` and are ALWAYS
 * rejected with `403 wow.auth.forbidden`. Callers MUST be authenticated with full identity credentials (such as a
 * forwarded `CoSec-Identity` resolved via [callerResolver]); missing, anonymous, service, reserved-subject, or
 * invalid-platform-role callers are rejected fail-closed (`401`/`403`).
 *
 * The body is `{ requests: [{ aggregate, queryType }], caller?: { subject?, tenantId?, spaceId? }, target?: { tenantId?,
 * ownerId?, spaceId? } }`, and any other field is `400`, so a newer asker's question is never answered in part:
 *
 * - `caller` is who the asking node reads for, and in which space: a question whose credentials resolve to another
 *   subject, tenant or space is `403`, never answered for that one. The space is compared where the caller keeps its own
 *   scope, a null one as none; a `target` that names an owner or a space replaces it.
 * - `target` is the target that caller reads in (`Wow-Scope`): each aggregate admits it by [targets], as a query of its
 *   snapshots here would, and the authorizer and the policy then decide for the caller acting in it.
 */
@InternalWowApi
fun accessResolveRoutes(
    manifest: Manifest,
    access: AccessPolicies,
    callerResolver: CallerResolver,
    readAuthorizer: ReadAuthorizer = ReadAuthorizer.ALLOW_ALL,
    options: WowHttpOptions = WowHttpOptions(),
    targets: QueryTargets =
        QueryTargets(TenantPolicy.CALLERS, QueryOwnership.of(manifest), access.ownerRestrictions { null }),
): RouterFunction<ServerResponse> {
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
        targets = targets,
    )
    return coRouter {
        POST(InternalHttp.ACCESS_RESOLVE_PATH) { request ->
            problems.answering { handler.handle(request) }
        }
    }.filter(MatrixParameters(statuses))
}

private class AccessResolveHandler(
    private val aggregates: Map<AggregateType, AggregateManifest>,
    private val access: AccessPolicies,
    private val callerResolver: CallerResolver,
    private val readAuthorizer: ReadAuthorizer,
    private val options: WowHttpOptions,
    private val statuses: ErrorStatuses,
    private val targets: QueryTargets,
) {
    private data class Item(val aggregate: AggregateType, val queryType: QueryType)

    /** A question: what it asks, who its asker says the credentials beside it are, and the target that caller reads in. */
    private class Question(val items: List<Item>, val stated: StatedCaller?, val target: TargetScope?)

    /** The caller a question states; a part it leaves out is not compared, a null space is a caller without one. */
    private class StatedCaller(
        val subject: String?,
        val tenantId: String?,
        val statesSpace: Boolean,
        val spaceId: String?,
    ) {
        fun matches(caller: Caller, target: TargetScope?): Boolean =
            (subject == null || subject == caller.subject) &&
                (tenantId == null || tenantId == caller.tenantId) &&
                (!statesSpace || target?.scope != null || spaceId == caller.scope.spaceId)
    }

    suspend fun handle(request: ServerRequest): ServerResponse {
        InternalServiceTarget.refusal(
            rawServiceHeader = request.headers().firstHeader(WowHeaders.SERVICE),
            path = request.path(),
            required = true,
            statuses = statuses,
        )?.let { return it.respond() }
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

        val question = when (val parsed = parseQuestion(request)) {
            is ParseOutcome.Failure -> return parsed.response
            is ParseOutcome.Success -> parsed.question
        }
        if (question.stated?.matches(caller, question.target) == false) {
            return forbidden("The forwarded request credentials do not match the query caller.")
        }

        val response = WowJson.mapper.createObjectNode()
        val array = response.putArray("results")
        for (item in question.items) {
            array.add(evaluateItem(caller, question.target, item))
        }
        return ServerResponse.ok()
            .contentType(MediaType.APPLICATION_JSON)
            .cacheControl(CacheControl.noStore().cachePrivate())
            .bodyValueAndAwait(HttpJson.write(response))
    }

    /** What [caller], the request's own, reads of [item] in [target], by this service's authorizer and policy. */
    private suspend fun evaluateItem(caller: Caller, target: TargetScope?, item: Item): ObjectNode {
        val manifest = aggregates[item.aggregate]
        if (manifest == null) {
            return deniedResult(item.aggregate, FrameworkCodes.AUTH_FORBIDDEN, 0)
        }
        try {
            access.requireReadable(item.aggregate)
        } catch (_: IllegalStateException) {
            return deniedResult(item.aggregate, FrameworkCodes.AUTH_FORBIDDEN, 0)
        }
        val ref = QueryModelRef.Snapshot(item.aggregate)
        val acting = try {
            targets.of(ref, caller, target, entry = QueryEntry.HTTP).caller!!
        } catch (refused: QueryTargetException) {
            return when (refused.errorCode) {
                QueryErrors.FORBIDDEN ->
                    deniedResult(item.aggregate, FrameworkCodes.AUTH_FORBIDDEN, ACCESS_RESOLVE_TTL_SECONDS)
                QueryErrors.MALFORMED -> deniedResult(item.aggregate, FrameworkCodes.REQUEST_MALFORMED, 0)
                else -> throw refused
            }
        }
        val readAction = ReadAction.of(
            ref = ref,
            operation = item.queryType,
            entry = QueryEntry.HTTP,
            vouched = false,
        )
        val auth = readAuthorizer.authorize(acting, readAction)
        if (auth is Authorization.Denied) {
            return deniedResult(item.aggregate, auth.code, ACCESS_RESOLVE_TTL_SECONDS)
        }
        val predicate: AccessPredicate = access.of(item.aggregate)?.read(acting, manifest.ownership)
            ?: access.defaultRuleOf(item.aggregate, manifest.ownership, acting)
        return WowJson.mapper.createObjectNode().apply {
            put("aggregate", item.aggregate.toString())
            put("authorized", true)
            set("predicate", AccessPredicateJson.toJsonNode(predicate))
            put("ttlSeconds", ACCESS_RESOLVE_TTL_SECONDS)
        }
    }

    private fun deniedResult(
        aggregate: AggregateType,
        denyCode: String,
        ttlSeconds: Int,
    ): ObjectNode = WowJson.mapper.createObjectNode().apply {
        put("aggregate", aggregate.toString())
        put("authorized", false)
        put("denyCode", denyCode)
        put("ttlSeconds", ttlSeconds)
    }

    private sealed interface ParseOutcome {
        class Success(val question: Question) : ParseOutcome
        class Failure(val response: ServerResponse) : ParseOutcome
    }

    private suspend fun parseQuestion(request: ServerRequest): ParseOutcome {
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
            logger.debug { "Malformed access resolve body: ${FailureReasons.DEFAULT.reasonOf(ex)}" }
            return ParseOutcome.Failure(malformed("Request body is not valid JSON."))
        }
        return questionOf(root)
    }

    private suspend fun questionOf(root: JsonNode): ParseOutcome {
        if (!root.namesOnly(QUESTION_FIELDS)) {
            return ParseOutcome.Failure(malformed("The body takes no field but ${QUESTION_FIELDS.joinToString()}."))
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
                malformed(
                    "Each entry in 'requests' must specify a valid 'aggregate' (<context>.<name>) and 'queryType', " +
                        "and nothing else.",
                ),
            )
            items += parsed
        }
        val stated = root.get("caller")?.let { node ->
            parseCaller(node) ?: return ParseOutcome.Failure(
                malformed(
                    "Field 'caller' takes ${CALLER_FIELDS.joinToString()} alone, each a string that is not blank but " +
                        "for a null 'spaceId'.",
                ),
            )
        }
        val target = root.get("target")?.let { node ->
            parseTarget(node) ?: return ParseOutcome.Failure(
                malformed(
                    "Field 'target' takes ${TARGET_FIELDS.joinToString()} alone, at least one, each a string that is " +
                        "not blank (or null for 'ownerId' or 'spaceId').",
                ),
            )
        }
        return ParseOutcome.Success(Question(items, stated, target))
    }

    /** The caller [node] states, or null when it is malformed. */
    private fun parseCaller(node: JsonNode): StatedCaller? {
        val space = node.get("spaceId")
        val wellFormed = node.isObject && node.namesOnly(CALLER_FIELDS) &&
            node.textOrAbsent("subject") && node.textOrAbsent("tenantId") &&
            node.nullableTextOrAbsent("spaceId")
        if (!wellFormed) return null
        return StatedCaller(
            subject = node.get("subject")?.asString(),
            tenantId = node.get("tenantId")?.asString(),
            statesSpace = space != null,
            spaceId = space?.takeIf { it.isString }?.asString(),
        )
    }

    /**
     * The target [node] names, or null when it is malformed; one that names a tenant alone keeps the caller's scope,
     * while explicit null `ownerId` or `spaceId` clears the scope ([Scope.NONE] when both are absent or null).
     */
    private fun parseTarget(node: JsonNode): TargetScope? {
        val wellFormed = node.isObject && !node.isEmpty && node.namesOnly(TARGET_FIELDS) &&
            node.textOrAbsent("tenantId") &&
            node.nullableTextOrAbsent("ownerId") &&
            node.nullableTextOrAbsent("spaceId")
        if (!wellFormed) return null
        val scope = if (node.has("ownerId") || node.has("spaceId")) {
            Scope(
                ownerId = node.get("ownerId")?.takeIf { it.isString }?.asString(),
                spaceId = node.get("spaceId")?.takeIf { it.isString }?.asString(),
            )
        } else {
            null
        }
        return TargetScope(node.get("tenantId")?.asString(), scope)
    }

    private fun JsonNode.namesOnly(fields: Set<String>): Boolean = propertyNames().all { it in fields }

    /** Whether [field] is left out, or a string that is not blank. */
    private fun JsonNode.textOrAbsent(field: String): Boolean =
        get(field).let { it == null || it.isString && it.asString().isNotBlank() }

    /** Whether [field] is left out, explicit JSON null, or a string that is not blank. */
    private fun JsonNode.nullableTextOrAbsent(field: String): Boolean =
        get(field).let { it == null || it.isNull || it.isString && it.asString().isNotBlank() }

    private fun parseItem(node: JsonNode): Item? {
        if (!node.isObject || !node.namesOnly(ITEM_FIELDS)) return null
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

    private suspend fun unauthenticated(detail: String): ServerResponse =
        statuses.problemOf(FrameworkCodes.AUTH_UNAUTHENTICATED, detail).respond()

    private suspend fun forbidden(detail: String): ServerResponse =
        statuses.problemOf(FrameworkCodes.AUTH_FORBIDDEN, detail).respond()

    private suspend fun malformed(detail: String): ServerResponse =
        statuses.problemOf(FrameworkCodes.REQUEST_MALFORMED, detail).respond()
}

private val logger = KotlinLogging.logger {}

private val QUERY_TYPES: Map<String, QueryType> =
    QueryType.entries.associateBy { it.name.lowercase(Locale.ROOT) }
