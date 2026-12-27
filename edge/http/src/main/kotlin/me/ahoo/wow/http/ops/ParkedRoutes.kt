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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.ledger.LedgerCommand
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.problem.ProblemMapper
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.http.HttpJson
import me.ahoo.wow.http.PublicRequests
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.caller.Authenticator
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.FailureProblems
import me.ahoo.wow.http.problem.Problem
import me.ahoo.wow.http.problem.ProblemException
import me.ahoo.wow.http.problem.answering
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.PublicRoutes
import me.ahoo.wow.runtime.admission.CommandAction
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.node.ParkedKey
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.ParkedView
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
import tools.jackson.databind.JsonNode
import kotlin.time.Duration

/**
 * The operator's routes over a node's parked entries, under [OpsPaths.PARKED]. Every one is a `POST` whose path holds
 * no data (#6626): the entry it acts on, its tenant and id among them, is in its JSON body, so a route an entry may
 * exist for is always one a gateway carries, whatever the length of the tenant and the id the rules allow.
 *
 * - `POST /wow/ops/parked/list` (`{"subscription": ..., "after": ..., "limit": ...}`, each member optional): a page of
 *   entries, by subscription and aggregate, with the cursor of the next page (`next`, passed back as `after`; null when
 *   no further entry is the caller's to see);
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
 * An entry that is not parked is a 404. Every route authenticates the caller with [callerResolver] (401 otherwise) and
 * then decides, in this order:
 *
 * 1. Without an [authorizer] that decides operational commands ([CommandAuthorizer.decidesOperational]) every action
 *    and read is refused (403 `wow.auth.forbidden`), never allowed by default.
 * 2. The caller is kept in the tenants it reaches ([TenantPolicy.reaches]): one that may not act across scopes lists
 *    only its tenant's entries, which the ledger filters, and an entry of another tenant is a 404 to it, as one that is
 *    not parked.
 * 3. An action on the entry of a job that runs for every tenant, its instance's in the default tenant, is refused to a
 *    caller confined to that tenant ([refuseConfined]), since the job is every tenant's; [jobScopeOf] tells whom a job
 *    of a context runs for, null for one it does not know, which is taken as such a job.
 * 4. The parked aggregate is one the caller itself reaches ([access]), to read it for a read and to change it for an
 *    action: by its owner, its space and its access policy. The entry of any other is a 404 too. A host gives the
 *    node's ([OpsAggregateAccess.of]); the default checks the tenant alone.
 * 5. [authorizer] authorizes it: the four actions as the system commands [OpsCommands] names on the parked aggregate (a
 *    [CommandAction] without creation, in the caller's scope), so a CoSec policy guards them as it guards a command,
 *    and CoSec's WebFilter can guard the routes by their paths (one per action) too; the reads the same way, as
 *    `wow.ledger.Read` ([OpsPaths.READ]) on each entry's aggregate, since an entry shows its failure's message.
 *
 * A listing leaves out the entries that 4 or 5 keeps from the caller, and reads on past them until its page is full,
 * the ledger ends, or it has read ten entries for each one asked for, at least a thousand. Its `next` tells nothing of
 * what it left out: it names the last entry shown when the page is full and may have a next one, is null at the end,
 * and is sealed where that bound stopped the listing short of a full page, so a page may hold fewer entries than asked
 * for, or none, and still have a next one ([ParkedCursors]).
 *
 * Errors are problems as on the other public routes, a store that is unavailable `wow.storage.unavailable` with
 * `Retry-After`. The public port's one filter ([PublicRequests]) is theirs too: an unknown `Wow-` header, matrix
 * parameters and the internal port's headers are refused as on every public route. No route of these reads a query
 * parameter or `Wow-Scope`: either is refused, 400 `wow.request.malformed`, a parameter named in a violation (#7528). A
 * member of the body the route does not take is refused too, 400 `wow.command.malformed`, and nothing changes
 * ([OperatorRequests]).
 */
@InternalWowApi
fun parkedRoutes(
    ops: ParkedOps,
    manifest: Manifest,
    authorizer: CommandAuthorizer? = null,
    callerResolver: CallerResolver = CallerResolver.ANONYMOUS,
    options: WowHttpOptions = WowHttpOptions(),
    mappers: List<ProblemMapper> = emptyList(),
    access: OpsAggregateAccess = OpsAggregateAccess.TENANTS,
    jobScopeOf: (context: String, job: String) -> JobScope?,
): RouterFunction<ServerResponse> {
    val statuses = ErrorStatuses(manifest, options.errorStatuses)
    val problems = FailureProblems.of(manifest, statuses, mappers)
    val handler = ParkedHandler(
        ops,
        OperatorRequests(Authenticator.public(callerResolver, statuses, options), statuses),
        authorizer?.takeIf { it.decidesOperational } ?: UNAUTHORIZED,
        access,
        statuses,
        jobScopeOf,
    )
    val parked = OpsPaths.PARKED
    return coRouter {
        POST("$parked/${OpsPaths.LIST}") { request -> problems.answering { handler.list(request) } }
        POST("$parked/${OpsPaths.ENTRY}") { request -> problems.answering { handler.get(request) } }
        POST("$parked/${OpsPaths.RETRY}") { request -> problems.answering { handler.retry(request) } }
        POST("$parked/${OpsPaths.SKIP}") { request -> problems.answering { handler.skip(request) } }
        POST("$parked/${OpsPaths.MARK_RECOVERABLE}") { request ->
            problems.answering { handler.markRecoverable(request) }
        }
        POST("$parked/${OpsPaths.APPLY_RETRY_SPEC}") { request ->
            problems.answering { handler.applyRetrySpec(request) }
        }
    }.filter(PublicRequests.of(statuses, options))
}

/** The paths of the operator's routes, under the reserved context `wow`. */
@ExperimentalWowApi
object OpsPaths {
    /** The parked entries: each route under it is an action, the entry it acts on in its body ([parkedRoutes]). */
    const val PARKED: String = PublicRoutes.OPS_PARKED

    /** The node's subscriptions, read-only ([subscriptionRoutes]). */
    const val SUBSCRIPTIONS: String = PublicRoutes.OPS_SUBSCRIPTIONS

    /** The node's query indexes: the drop of those its plan no longer names ([queryIndexRoutes]). */
    const val QUERY_INDEXES: String = PublicRoutes.OPS_QUERY_INDEXES

    /** The drop of an aggregate type's unplanned query indexes, under [QUERY_INDEXES]. */
    const val DROP_UNPLANNED: String = "drop-unplanned"

    /** The node's scheduled jobs and aggregate timers: manual immediate runs ([scheduleOpsRoutes]). */
    const val SCHEDULES: String = PublicRoutes.OPS_SCHEDULES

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

/**
 * Refuses [action], 403 `wow.auth.forbidden`, when no authorizer of the application's decides it ([UNAUTHORIZED]):
 * before what it would act on is looked at, so the refusal is the same whatever is there.
 */
internal fun ErrorStatuses.refuseUndecided(authorizer: CommandAuthorizer, action: String, context: String? = null) {
    if (authorizer === UNAUTHORIZED) {
        throw ProblemException(problemOf(FrameworkCodes.AUTH_FORBIDDEN, refusedWithoutAuthorizer(action), context))
    }
}

private fun refusedWithoutAuthorizer(action: String): String =
    "$action is refused: no CommandAuthorizer of the service decides the operator's actions, Wow's operational " +
        "commands (CommandAuthorizer.operational, or CoSec's with wow.cosec.authorizer.enabled)."

private const val SUBSCRIPTION = "subscription"
private const val CONTEXT = "context"
private const val AGGREGATE = "aggregate"
private const val TENANT = OperatorRequests.TENANT
private const val ID = "id"
private const val FAILED_AT = "failedAt"

private class ParkedHandler(
    private val ops: ParkedOps,
    private val requests: OperatorRequests,
    private val authorizer: CommandAuthorizer,
    private val access: OpsAggregateAccess,
    private val statuses: ErrorStatuses,
    private val jobScopeOf: (context: String, job: String) -> JobScope?,
) {
    private val cursors = ParkedCursors()

    suspend fun list(request: ServerRequest): ServerResponse {
        val (caller, body) = requests.read(request, LIST_MEMBERS)
        val subscription = textOf(body, OpsPaths.SUBSCRIPTION)?.takeIf { it.isNotBlank() }?.let(::subscriptionOf)
        val after = textOf(body, OpsPaths.AFTER)?.takeIf { it.isNotBlank() }?.let(::cursorOf)
        val limit = body.get(OpsPaths.LIMIT)?.takeUnless { it.isNull }?.let { value ->
            value.takeIf { it.isInt }?.asInt()?.takeIf { it in 1..ParkedOps.MAX_LIMIT }
                ?: throw badRequest("limit is a number from 1 to ${ParkedOps.MAX_LIMIT}: '$value'.")
        } ?: ParkedOps.DEFAULT_LIMIT
        statuses.refuseUndecided(authorizer, OpsPaths.READ)
        val (shown, next) = page(caller, subscription, after, limit)
        return ok(mapOf("entries" to shown.map(::viewOf), "next" to next))
    }

    /**
     * Up to [limit] of the entries after [after] that [caller] may read, with the cursor of the next page: of the last
     * one shown when another it may read follows, null when the ledger holds none.
     */
    private suspend fun page(
        caller: Caller,
        subscription: SubscriptionId?,
        after: ParkedKey?,
        limit: Int,
    ): Pair<List<ParkedView>, String?> {
        val shown = ArrayList<ParkedView>()
        var last = after
        var left = maxOf(limit * SCANNED_PER_ENTRY, MIN_SCANNED)
        while (left > 0) {
            // One more than the page still takes tells whether another follows.
            val size = maxOf(limit + 1 - shown.size, ParkedOps.DEFAULT_LIMIT).coerceAtMost(ParkedOps.MAX_LIMIT)
            val read = ops.list(subscription, last, minOf(size, left), TenantPolicy.confinedTo(caller))
            for (view in read.entries) {
                if (readable(caller, view.entry.ref)) {
                    if (shown.size == limit) {
                        return shown to encodeCursor(keyOf(shown.last()))
                    }
                    shown += view
                }
                last = keyOf(view)
            }
            if (read.next == null) {
                return shown to null
            }
            left -= read.entries.size
        }
        // Stopped by the bound. Past a full page it read only what it leaves out, which the next page starts with.
        val next = if (shown.size == limit) encodeCursor(keyOf(shown.last())) else last?.let(cursors::sealed)
        return shown to next
    }

    private fun keyOf(view: ParkedView): ParkedKey = ParkedKey(view.id, view.entry.ref)

    suspend fun get(request: ServerRequest): ServerResponse {
        val (caller, body) = requests.read(request, ENTRY_MEMBERS)
        val (subscription, ref) = authorized(caller, body, OpsPaths.READ)
        return ok(viewOf(ops.get(subscription, ref) ?: throw notParked(subscription, ref)))
    }

    /** Whether [caller] may read the entry of [ref]: it reaches the aggregate, and is authorized. */
    private suspend fun readable(caller: Caller, ref: AggregateRef): Boolean =
        access.allows(caller, ref, write = false) &&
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
        val (caller, body) = requests.read(request, ACT_MEMBERS)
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
        val (caller, body) = requests.read(request, MARK_MEMBERS)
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
        val (caller, body) = requests.read(request, SPEC_MEMBERS)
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

    /**
     * The entry [body] names, once [caller] reaches its aggregate for [command] and is authorized ([parkedRoutes]). One
     * it does not reach is a 404, as an entry that is not parked is, before the authorizer hears of it.
     */
    private suspend fun authorized(
        caller: Caller,
        body: JsonNode,
        command: String,
    ): Pair<SubscriptionId, AggregateRef> {
        val target = target(body)
        val (subscription, ref) = target
        val acts = command != OpsPaths.READ
        statuses.refuseUndecided(authorizer, command, ref.type.context)
        if (!TenantPolicy.reaches(caller, ref.tenantId)) {
            throw notParked(subscription, ref)
        }
        if (acts && runsForEveryTenant(ref, jobScopeOf)) {
            statuses.refuseConfined(caller, "act on the parked entry of job '${ref.id}'", ref.type.context)
        }
        if (!access.allows(caller, ref, write = acts)) {
            throw notParked(subscription, ref)
        }
        authorize(caller, command, ref)
        return target
    }

    /** Refuses [command] on [ref] unless [authorizer] allows it to [caller]. */
    private suspend fun authorize(caller: Caller, command: String, ref: AggregateRef) {
        val authorization = authorizer.authorize(caller, actionOf(caller, command, ref))
        if (authorization is Authorization.Denied) {
            throw ProblemException(statuses.problemOf(authorization.code, authorization.message, ref.type.context))
        }
    }

    private fun actionOf(caller: Caller, command: String, ref: AggregateRef): CommandAction =
        CommandAction(OpsCommands.typeOf(command), ref, caller.scope, Creation.NONE)

    /** The entry [body] names. */
    private fun target(body: JsonNode): Pair<SubscriptionId, AggregateRef> {
        val subscription = subscriptionOf(required(body, SUBSCRIPTION))
        return try {
            subscription to
                AggregateType(required(body, CONTEXT), required(body, AGGREGATE))
                    .ref(required(body, TENANT), required(body, ID))
        } catch (invalid: IllegalArgumentException) {
            throw badRequest(invalid.message ?: "Not a parked entry.")
        }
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
     * The key a listing's `after` names; a cursor this listing did not write, or that was changed since, is refused as
     * every member of an operator's body that does not read (#8636).
     */
    private fun cursorOf(cursor: String): ParkedKey =
        cursors.read(cursor) ?: throw badRequest("${OpsPaths.AFTER} is not a cursor of this listing.")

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
        /** How many entries a listing reads at most: for each one its page may hold, and for any page. */
        const val SCANNED_PER_ENTRY = 10
        const val MIN_SCANNED = 1_000

        const val RECOVERABLE = "recoverable"
        const val MAX_RETRIES = "maxRetries"
        const val INITIAL_BACKOFF = "initialBackoff"
        const val CLAIM_TTL = "claimTtl"

        val LIST_MEMBERS = setOf(OpsPaths.SUBSCRIPTION, OpsPaths.AFTER, OpsPaths.LIMIT)
        val ENTRY_MEMBERS = setOf(SUBSCRIPTION, CONTEXT, AGGREGATE, TENANT, ID)
        val ACT_MEMBERS = ENTRY_MEMBERS + FAILED_AT
        val MARK_MEMBERS = ACT_MEMBERS + RECOVERABLE
        val SPEC_MEMBERS = ACT_MEMBERS + MAX_RETRIES + INITIAL_BACKOFF + CLAIM_TTL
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
