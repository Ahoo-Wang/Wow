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

package me.ahoo.wow.http.ops

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.ledger.LedgerCommand
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.http.HttpJson
import me.ahoo.wow.http.PublicRequests
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.awaitBytesOrNull
import me.ahoo.wow.http.caller.Authenticator
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.command.Negotiation
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.Problem
import me.ahoo.wow.http.problem.ProblemException
import me.ahoo.wow.http.problem.describe
import me.ahoo.wow.http.problem.tooLargeProblem
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.runtime.admission.CommandAction
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.node.ParkedKey
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.ParkedView
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.SystemCommandGroups
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.tenant.TenantPolicy
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.coRouter
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import java.util.Base64
import kotlin.time.Duration

/**
 * The operator's routes over a node's parked entries, under [OpsPaths.PARKED]. Every one is a `POST` whose path holds
 * no data (#6626): the entry it acts on, its tenant and id among them, is in its JSON body, so a route an entry may
 * exist for is always one a gateway carries, whatever the length of the tenant and the id the rules allow.
 *
 * - `POST /wow/ops/parked/list` (`{"subscription": ..., "after": ..., "limit": ...}`, each member optional): a page of
 *   entries, by subscription and aggregate, with the cursor of the next page (`next`, passed back as `after`);
 * - `POST /wow/ops/parked/entry`: one entry. Its body names it, the body of every action below too:
 *   `{"subscription": ..., "context": ..., "aggregate": ..., "tenantId": ..., "id": ...}`, the members of a ledger
 *   command ([LedgerCommand]), the subscription by its key, `<context>.<name>` ([SubscriptionId.key]), as the views
 *   write it, on the aggregate `{context}.{aggregate}`;
 * - `POST /wow/ops/parked/retry` and `POST /wow/ops/parked/skip`: Retry and Skip, 200 when this node ran it (the entry
 *   resolved or still parked), 202 when it was left for the owner of the entry's partition. The body's
 *   `failedAt` (epoch ms) names the parking the operator saw (the entry's `failedAt`): an entry parked at another time
 *   since, resolved and parked again, is refused as 409 `wow.ledger.stale`, as the ops context's `RetryParked` and
 *   `SkipParked` are. A skip requires it (400 without), since it discards what was parked; a retry may leave it out
 *   and acts on the current parking, since it only handles the parked streams again;
 * - `POST /wow/ops/parked/mark-recoverable` (`"recoverable": "recoverable" | "unrecoverable" | "unknown"`) and
 *   `POST /wow/ops/parked/apply-retry-spec` (`"maxRetries": 5, "initialBackoff": "1m", "claimTtl": "2m"`, each duration
 *   written as the ops context's `ApplyRetrySpec` and the configuration write one, `500ms`, `1h 30m` or `PT3M`; a
 *   member left out keeps the value the entry is retried by now): 9.x's `MarkRecoverable` and `ApplyRetrySpec`,
 *   answering the entry. Their body's `failedAt`, which the console always sends, names the parking as a retry's
 *   does, checked in the ledger's own write (409 `wow.ledger.stale` for another); left out, they act on whichever
 *   parking is there.
 *
 * An action's `outcome` (`resolved`, `parked` or `requested`) and the entry's `recoverable`, `request` and `status` are
 * written, and `recoverable` read, by their wire names ([WireNames]), as every Wow enumeration on the wire; the
 * failure ledger stores them as it always has.
 *
 * An entry that is not parked is a 404. Every route authenticates the caller with [callerResolver] (401 otherwise),
 * and keeps it in the tenants it reaches ([TenantPolicy.reaches]): a caller that may not act across scopes lists only
 * its tenant's entries, which the ledger filters, and an entry of another tenant is a 404 to it, as one that is not
 * parked. An action on the entry of a job that runs for every tenant, its instance's in the default tenant, is refused to
 * a caller confined to that tenant ([refuseConfined]), since the job is every tenant's; [jobScopeOf] tells whom a job of
 * a context runs for, null for one it does not know, which is taken as such a job. The four actions are
 * then authorized by [authorizer] as the system commands [OpsCommands] names on the parked aggregate (a
 * [CommandAction] without creation, in the caller's scope), so a CoSec policy guards them as it guards a command, and
 * CoSec's WebFilter can guard the routes by their paths (one per action) too; without an [authorizer] that decides
 * operational commands ([CommandAuthorizer.decidesOperational]) every action is refused (403 `wow.auth.forbidden`),
 * never allowed by default. The reads are authorized the same way, as `wow.ledger.Read`
 * ([OpsPaths.READ]) on each entry's aggregate, since an entry shows its failure's message: a listing
 * leaves out the entries the caller may not read, and without such an [authorizer] both reads are refused too. Errors are
 * problems as on the other public routes, a store that is unavailable `wow.storage.unavailable` with `Retry-After`.
 * The public port's one filter ([PublicRequests]) is theirs too: an unknown `Wow-` header, matrix parameters and the
 * internal port's headers are refused as on every public route. No route of these reads a query parameter or
 * `Wow-Scope`: either is refused, 400 `wow.request.malformed`, a parameter named in a violation and a `Wow-Scope` only
 * when it does not parse (#7528).
 */
@InternalWowApi
fun parkedRoutes(
    ops: ParkedOps,
    manifest: Manifest,
    authorizer: CommandAuthorizer? = null,
    callerResolver: CallerResolver = CallerResolver.ANONYMOUS,
    options: WowHttpOptions = WowHttpOptions(),
    jobScopeOf: (context: String, job: String) -> JobScope? = { _, _ -> null },
): RouterFunction<ServerResponse> {
    val statuses = ErrorStatuses(manifest, options.errorStatuses)
    val handler = ParkedHandler(
        ops,
        Authenticator.public(callerResolver, statuses, options),
        authorizer?.takeIf { it.decidesOperational } ?: UNAUTHORIZED,
        statuses,
        jobScopeOf,
    )
    val parked = OpsPaths.PARKED
    return coRouter {
        POST("$parked/${OpsPaths.LIST}") { request -> statuses.answering { handler.list(request) } }
        POST("$parked/${OpsPaths.ENTRY}") { request -> statuses.answering { handler.get(request) } }
        POST("$parked/${OpsPaths.RETRY}") { request -> statuses.answering { handler.retry(request) } }
        POST("$parked/${OpsPaths.SKIP}") { request -> statuses.answering { handler.skip(request) } }
        POST("$parked/${OpsPaths.MARK_RECOVERABLE}") { request ->
            statuses.answering { handler.markRecoverable(request) }
        }
        POST("$parked/${OpsPaths.APPLY_RETRY_SPEC}") { request ->
            statuses.answering { handler.applyRetrySpec(request) }
        }
    }.filter(PublicRequests.of(statuses, options))
}

/** The paths of the operator's routes, under the reserved context `wow`. */
@ExperimentalWowApi
object OpsPaths {
    /** The parked entries: each route under it is an action, the entry it acts on in its body ([parkedRoutes]). */
    const val PARKED: String = "/wow/ops/parked"

    /** The node's subscriptions, read-only ([subscriptionRoutes]). */
    const val SUBSCRIPTIONS: String = "/wow/ops/subscriptions"

    /** The node's query indexes: the drop of those its plan no longer names ([queryIndexRoutes]). */
    const val QUERY_INDEXES: String = "/wow/ops/query-indexes"

    /** The drop of an aggregate type's unplanned query indexes, under [QUERY_INDEXES]. */
    const val DROP_UNPLANNED: String = "drop-unplanned"

    /** The node's scheduled jobs and aggregate timers: manual immediate runs ([scheduleOpsRoutes]). */
    const val SCHEDULES: String = "/wow/ops/schedules"

    /** Runs an `@OnSchedule` job once immediately, under [SCHEDULES]. */
    const val RUN_JOB: String = "run-job"

    /** Fires an aggregate's pending timer immediately, under [SCHEDULES]. */
    const val FIRE_TIMER: String = "fire-timer"

    /** A page of the entries. */
    const val LIST: String = "list"

    /** One entry. */
    const val ENTRY: String = "entry"
    const val RETRY: String = "retry"
    const val SKIP: String = "skip"
    const val MARK_RECOVERABLE: String = "mark-recoverable"
    const val APPLY_RETRY_SPEC: String = "apply-retry-spec"

    /**
     * The system action a read of the entries is authorized as, on each entry's aggregate, as the four
     * actions are: a CoSec policy grants it to the operators.
     */
    const val READ: String = Ledger.READ

    /** The members of a listing's body. */
    const val SUBSCRIPTION: String = "subscription"
    const val AFTER: String = "after"
    const val LIMIT: String = "limit"
}

/**
 * The system commands the operator's actions are authorized as: a [CommandAuthorizer] sees a
 * [CommandAction] of one of these types on the parked aggregate.
 */
@ExperimentalWowApi
internal object OpsCommands {
    const val RETRY: String = Ledger.RETRY_PARKED
    const val SKIP: String = Ledger.SKIP_PARKED
    const val MARK_RECOVERABLE: String = Ledger.MARK_PARKED_RECOVERABLE
    const val APPLY_RETRY_SPEC: String = Ledger.APPLY_PARKED_RETRY_SPEC

    /** The type of a read: no command runs, so its class is the view a read answers. */
    private val READ_TYPE = CommandType(OpsPaths.READ, ParkedView::class.java)

    /**
     * The command type of [name], one of these or [OpsPaths.READ]: the class of its ledger command, as the intakes
     * authorize it. Each is an operational one ([SystemCommandGroups.OPERATIONAL]), which a node without an
     * authorizer that decides them refuses ([UNAUTHORIZED]) and an authorizer reads as `CommandAction.isOperational`.
     */
    fun typeOf(name: String): CommandType {
        require(name in SystemCommandGroups.OPERATIONAL) { "$name is no operational command of the ledger." }
        return if (name == OpsPaths.READ) READ_TYPE else CommandType(name, Ledger.COMMANDS.getValue(name))
    }
}

/** The operator routes' authorizer when none of the application's decides operational commands: all are refused. */
internal val UNAUTHORIZED =
    CommandAuthorizer { _, action -> Authorization.Denied(refusedWithoutAuthorizer(action.type.name)) }

private fun refusedWithoutAuthorizer(action: String): String =
    "$action is refused: no CommandAuthorizer of the service decides the operator's actions, Wow's operational " +
        "commands (CommandAuthorizer.operational, or CoSec's with wow.cosec.authorizer.enabled)."

private const val SUBSCRIPTION = "subscription"
private const val CONTEXT = "context"
private const val AGGREGATE = "aggregate"
private const val TENANT = "tenantId"
private const val ID = "id"
private const val FAILED_AT = "failedAt"

private class ParkedHandler(
    private val ops: ParkedOps,
    private val authenticator: Authenticator,
    private val authorizer: CommandAuthorizer,
    private val statuses: ErrorStatuses,
    private val jobScopeOf: (context: String, job: String) -> JobScope?,
) {
    suspend fun list(request: ServerRequest): ServerResponse {
        val caller = authenticate(request)
        val body = body(request)
        val subscription = textOf(body, OpsPaths.SUBSCRIPTION)?.takeIf { it.isNotBlank() }?.let(::subscriptionOf)
        val after = textOf(body, OpsPaths.AFTER)?.takeIf { it.isNotBlank() }?.let(::cursorOf)
        val limit = body.get(OpsPaths.LIMIT)?.takeUnless { it.isNull }?.let { value ->
            value.takeIf { it.isInt }?.asInt()?.takeIf { it in 1..ParkedOps.MAX_LIMIT }
                ?: throw badRequest("limit is a number from 1 to ${ParkedOps.MAX_LIMIT}: '$value'.")
        } ?: ParkedOps.DEFAULT_LIMIT
        if (authorizer === UNAUTHORIZED) {
            throw ProblemException(
                statuses.problemOf(FrameworkCodes.AUTH_FORBIDDEN, refusedWithoutAuthorizer(OpsPaths.READ))
            )
        }
        val page = ops.list(subscription, after, limit, TenantPolicy.confinedTo(caller))
        val readable = page.entries.filter { view -> readable(caller, view.entry.ref) }
        return ok(
            mapOf(
                "entries" to readable.map(::viewOf),
                "next" to page.next?.let(::encodeCursor),
            ),
        )
    }

    suspend fun get(request: ServerRequest): ServerResponse {
        val caller = authenticate(request)
        val (subscription, ref) = authorized(caller, body(request), OpsPaths.READ)
        return ok(viewOf(ops.get(subscription, ref) ?: throw notParked(subscription, ref)))
    }

    /** Whether [caller] may read the entry of [ref]. */
    private suspend fun readable(caller: Caller, ref: AggregateRef): Boolean =
        authorizer.authorize(caller, actionOf(caller, OpsPaths.READ, ref)) is Authorization.Allowed

    suspend fun retry(request: ServerRequest): ServerResponse =
        act(request, OpsCommands.RETRY) { subscription, ref, failedAt -> ops.retry(subscription, ref, failedAt) }

    suspend fun skip(request: ServerRequest): ServerResponse =
        act(request, OpsCommands.SKIP) { subscription, ref, failedAt ->
            ops.skip(
                subscription,
                ref,
                failedAt ?: throw badRequest(
                    "A skip names the parking it discards: the body's $FAILED_AT, the entry's failedAt."
                ),
            )
        }

    private suspend fun act(
        request: ServerRequest,
        command: String,
        action: suspend (SubscriptionId, AggregateRef, Long?) -> ParkedOps.Outcome,
    ): ServerResponse {
        val caller = authenticate(request)
        val body = body(request)
        val (subscription, ref) = authorized(caller, body, command)
        val failedAt = failedAtOf(body)
        val outcome = action(subscription, ref, failedAt)
        if (outcome == ParkedOps.Outcome.NOT_PARKED) {
            throw notParked(subscription, ref)
        }
        if (outcome == ParkedOps.Outcome.STALE) {
            throw stale(subscription, ref, failedAt)
        }
        val status = if (outcome == ParkedOps.Outcome.REQUESTED) HttpStatus.ACCEPTED else HttpStatus.OK
        val answer = buildMap {
            put("outcome", WireNames.of(outcome))
            ops.get(subscription, ref)?.let { put("entry", viewOf(it)) }
        }
        return respond(status, answer)
    }

    suspend fun markRecoverable(request: ServerRequest): ServerResponse {
        val caller = authenticate(request)
        val body = body(request)
        val (subscription, ref) = authorized(caller, body, OpsCommands.MARK_RECOVERABLE)
        val failedAt = failedAtOf(body)
        val view = ops.markRecoverable(subscription, ref, recoverableOf(body), failedAt)
            ?: throw missed(subscription, ref, failedAt)
        return ok(viewOf(view))
    }

    /** Why an operator's change of [ref] naming the parking at [failedAt] changed nothing: stale, or not parked. */
    private suspend fun missed(subscription: SubscriptionId, ref: AggregateRef, failedAt: Long?): ProblemException =
        if (ops.missed(subscription, ref, failedAt) == ParkedOps.Outcome.STALE) {
            stale(subscription, ref, failedAt)
        } else {
            notParked(subscription, ref)
        }

    private suspend fun stale(subscription: SubscriptionId, ref: AggregateRef, failedAt: Long?): ProblemException {
        val held = ops.get(subscription, ref)?.entry?.failedAt
        return ProblemException(
            statuses.problemOf(
                FrameworkCodes.LEDGER_STALE,
                "The entry of $subscription on $ref was parked at $held, not at $failedAt: it was resolved and " +
                    "parked again since; read it again before acting on it.",
            ),
        )
    }

    private fun recoverableOf(body: JsonNode): Recoverable {
        val value = body[RECOVERABLE]?.takeIf { it.isString }?.asString()
            ?: throw badRequest("The body names the entry's \"recoverable\": ${WireNames.namesOf<Recoverable>().joinToString()}.")
        return WireNames.entryOf<Recoverable>(value)
            ?: throw badRequest("Not a recoverable: '$value'; one of ${WireNames.namesOf<Recoverable>().joinToString()}.")
    }

    suspend fun applyRetrySpec(request: ServerRequest): ServerResponse {
        val caller = authenticate(request)
        val body = body(request)
        val (subscription, ref) = authorized(caller, body, OpsCommands.APPLY_RETRY_SPEC)
        val current = ops.get(subscription, ref)?.spec ?: throw notParked(subscription, ref)
        val failedAt = failedAtOf(body)
        val view = ops.applyRetrySpec(subscription, ref, specOf(body, current), failedAt)
            ?: throw missed(subscription, ref, failedAt)
        return ok(viewOf(view))
    }

    /** The spec [body] gives, each member it leaves out [current]'s. */
    private fun specOf(body: JsonNode, current: ParkedRetrySpec): ParkedRetrySpec {
        val maxRetries = body[MAX_RETRIES]?.let { node ->
            node.takeIf { it.isInt }?.asInt() ?: throw badRequest("maxRetries is a whole number.")
        }
        return try {
            ParkedRetrySpec(
                maxRetries = maxRetries ?: current.maxRetries,
                initialBackoff = body[INITIAL_BACKOFF]?.let { durationOf(INITIAL_BACKOFF, it) } ?: current.initialBackoff,
                claimTtl = body[CLAIM_TTL]?.let { durationOf(CLAIM_TTL, it) } ?: current.claimTtl,
            )
        } catch (invalid: IllegalArgumentException) {
            throw badRequest(invalid.message ?: "Not a retry spec.")
        }
    }

    private suspend fun authenticate(request: ServerRequest): Caller {
        val caller = authenticator.authenticate(request)
        Negotiation.checkAcceptable(request, alsoEventStream = false)
        return caller
    }

    /** The entry [body] names, once [command] on its aggregate is authorized for [caller]. */
    private suspend fun authorized(
        caller: Caller,
        body: JsonNode,
        command: String,
    ): Pair<SubscriptionId, AggregateRef> {
        val target = target(body, caller)
        val (_, ref) = target
        if (command != OpsPaths.READ && isWholeServiceJob(ref)) {
            statuses.refuseConfined(caller, "act on the parked entry of job '${ref.id}'", ref.type.context)
        }
        authorize(caller, command, ref)
        return target
    }

    /** Whether [ref] is the instance of a job that runs for every tenant ([runsForEveryTenant]). */
    private fun isWholeServiceJob(ref: AggregateRef): Boolean =
        ref.type.name == ScheduleJobs.AGGREGATE &&
            runsForEveryTenant(ref.tenantId, jobScopeOf(ref.type.context, ref.id))

    /** Refuses [command] on [ref] unless [authorizer] allows it to [caller]. */
    private suspend fun authorize(caller: Caller, command: String, ref: AggregateRef) {
        val authorization = authorizer.authorize(caller, actionOf(caller, command, ref))
        if (authorization is Authorization.Denied) {
            throw ProblemException(statuses.problemOf(authorization.code, authorization.message, ref.type.context))
        }
    }

    private fun actionOf(caller: Caller, command: String, ref: AggregateRef): CommandAction =
        CommandAction(OpsCommands.typeOf(command), ref, caller.scope, Creation.NONE)

    /** The entry [body] names: one of [caller]'s tenant, else a 404 as for an entry that is not parked. */
    private fun target(body: JsonNode, caller: Caller): Pair<SubscriptionId, AggregateRef> {
        val subscription = subscriptionOf(required(body, SUBSCRIPTION))
        val target = try {
            subscription to
                AggregateType(required(body, CONTEXT), required(body, AGGREGATE))
                    .ref(required(body, TENANT), required(body, ID))
        } catch (invalid: IllegalArgumentException) {
            throw badRequest(invalid.message ?: "Not a parked entry.")
        }
        if (!caller.sees(target.second)) {
            throw notParked(target.first, target.second)
        }
        return target
    }

    /** Whether this caller sees the entry of [ref]: one of a tenant it reaches ([TenantPolicy.reaches]). */
    private fun Caller.sees(ref: AggregateRef): Boolean = TenantPolicy.reaches(this, ref.tenantId)

    private suspend fun body(request: ServerRequest): JsonNode {
        Negotiation.checkJsonBody(request, "The body", typeRequired = true)
        val bytes = request.awaitBytesOrNull()?.takeIf { it.isNotEmpty() } ?: return EMPTY
        val node = try {
            HttpJson.failures.requestReader.readTree(bytes)
        } catch (malformed: JacksonException) {
            throw badRequest(malformed.describe("The body", bytes))
        }
        if (!node.isObject) {
            throw badRequest("The body is a JSON object.")
        }
        return node
    }

    /** [body]'s member [name], a string; null when it has none. */
    private fun textOf(body: JsonNode, name: String): String? {
        val node = body.get(name)?.takeUnless { it.isNull } ?: return null
        return node.takeIf { it.isString }?.asString() ?: throw badRequest("$name must be a string.")
    }

    /** [body]'s member [name], which names the entry: `subscription`, `context`, `aggregate`, `tenantId` or `id`. */
    private fun required(body: JsonNode, name: String): String = textOf(body, name)
        ?: throw badRequest(
            "The body names the entry: $SUBSCRIPTION (<context>.<name>), $CONTEXT, $AGGREGATE, $TENANT and $ID; " +
                "$name is missing.",
        )

    /** The parking an action names: the body's `failedAt`, epoch milliseconds; null when it names none. */
    private fun failedAtOf(body: JsonNode): Long? {
        val failedAt = body.get(FAILED_AT)?.takeUnless { it.isNull } ?: return null
        if (!failedAt.isIntegralNumber || !failedAt.canConvertToLong()) {
            throw badRequest("$FAILED_AT is the entry's failedAt, a number of epoch milliseconds: '$failedAt'.")
        }
        return failedAt.asLong()
    }

    /** [node] as a duration, written as the ops context's `ApplyRetrySpec` and the configuration write one. */
    private fun durationOf(name: String, node: JsonNode): Duration =
        node.takeIf { it.isString }?.asString()?.trim()?.let(Duration::parseOrNull)
            ?.takeIf { it.isFinite() && !it.isNegative() }
            ?: throw badRequest("$name is a duration, such as 500ms, 3m, 1h 30m or PT3M: '$node'.")

    /**
     * The key a listing's `after` names; a cursor this listing did not write is refused as every member of an
     * operator's body that does not read (#8636).
     */
    private fun cursorOf(cursor: String): ParkedKey =
        decodeCursor(cursor) ?: throw badRequest("${OpsPaths.AFTER} is not a cursor of this listing.")

    /** The subscription [key] names, `<context>.<name>`. */
    private fun subscriptionOf(key: String): SubscriptionId = SubscriptionId.parse(key)
        ?: throw badRequest("A subscription is named <context>.<name>, as the configuration keys it: '$key'.")

    private fun notParked(subscription: SubscriptionId, ref: AggregateRef) = ProblemException(
        Problem.ofStatus(HttpStatus.NOT_FOUND, "$subscription has not parked $ref."),
    )

    private fun badRequest(detail: String) = ProblemException(
        statuses.problemOf(FrameworkCodes.COMMAND_MALFORMED, detail),
    )

    private suspend fun ok(body: Any): ServerResponse = respond(HttpStatus.OK, body)

    private suspend fun respond(status: HttpStatus, body: Any): ServerResponse =
        ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON).bodyValueAndAwait(HttpJson.write(body))

    private companion object {
        const val RECOVERABLE = "recoverable"
        const val MAX_RETRIES = "maxRetries"
        const val INITIAL_BACKOFF = "initialBackoff"
        const val CLAIM_TTL = "claimTtl"
        val EMPTY: JsonNode = HttpJson.mapper.createObjectNode()
    }
}

/** A parked entry as the routes write it. */
internal fun viewOf(view: ParkedView): Map<String, Any?> {
    val entry = view.entry
    return linkedMapOf<String, Any?>("subscription" to view.id.key).apply { putGroup(view.group) } + linkedMapOf(
        "aggregate" to mapOf(
            "context" to entry.ref.type.context,
            "name" to entry.ref.type.name,
            "tenantId" to entry.ref.tenantId,
            "id" to entry.ref.id,
        ),
        "fromVersion" to entry.fromVersion,
        "fromPosition" to entry.fromPosition,
        "reason" to entry.reason,
        "failedAt" to entry.failedAt,
        "retries" to entry.retries,
        "lastRetryAt" to entry.lastRetryAt,
        "retrySpec" to mapOf(
            "maxRetries" to view.spec.maxRetries,
            "initialBackoff" to view.spec.initialBackoff.toIsoString(),
            "claimTtl" to view.spec.claimTtl.toIsoString(),
            "applied" to (entry.retrySpec != null),
        ),
        "recoverable" to WireNames.of(entry.recoverable),
        "request" to entry.request?.let(WireNames::of),
        "status" to WireNames.of(view.status),
        "nextRetryAt" to view.nextRetryAt,
    )
}

/**
 * A listing's cursor: the key of the last entry of a page, as URL-safe Base64 of its subscription and aggregate
 * separated by NUL, which no name or id holds.
 */
internal fun encodeCursor(key: ParkedKey): String {
    val ref = key.ref
    val subscription = key.subscription
    val parts = listOf(subscription.context, subscription.name, ref.type.context, ref.type.name, ref.tenantId, ref.id)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(parts.joinToString(SEPARATOR).toByteArray())
}

/** The key [cursor] names, a listing's `after`, or null when this listing did not write it. */
private fun decodeCursor(cursor: String): ParkedKey? {
    val parts = try {
        String(Base64.getUrlDecoder().decode(cursor)).split(SEPARATOR)
    } catch (_: IllegalArgumentException) {
        emptyList()
    }
    val key = parts.takeIf { it.size == CURSOR_PARTS }?.let { part ->
        runCatching {
            ParkedKey(SubscriptionId(part[0], part[1]), AggregateType(part[2], part[3]).ref(part[4], part[5]))
        }.getOrNull()
    }
    return key
}

private const val SEPARATOR = "\u0000"
private const val CURSOR_PARTS = 6

/**
 * [block]'s response, or the problem it was answered with, as on Wow's other routes: a store that is
 * unavailable is `wow.storage.unavailable` with `Retry-After`, a body larger than the codecs take 413, anything else a
 * 500 problem that says nothing of its cause, which is logged.
 */
@Suppress("TooGenericExceptionCaught") // Whatever else a route throws is answered as a problem, not a bare 500.
internal suspend inline fun ErrorStatuses.answering(block: () -> ServerResponse): ServerResponse = try {
    block()
} catch (problem: ProblemException) {
    problem.problem.respond()
} catch (unavailable: StorageUnavailableException) {
    logger.warn(unavailable) { "An operator's request failed: a store is unavailable." }
    problemOf(FrameworkCodes.STORAGE_UNAVAILABLE, STORAGE_UNAVAILABLE).respond()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    if (tooLargeProblem(failure) == null) {
        logger.error(failure) { "An operator's request failed with an unexpected error." }
    }
    Problem.ofFailure(failure).respond()
}

private const val STORAGE_UNAVAILABLE = "The storage is unavailable."
private val logger = KotlinLogging.logger {}
