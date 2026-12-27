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
import me.ahoo.wow.api.problem.ProblemMapper
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.Schedules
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
import me.ahoo.wow.runtime.admission.CommandAction
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.node.FireTimerRequest
import me.ahoo.wow.runtime.node.JobTriggerResult
import me.ahoo.wow.runtime.node.RunJobRequest
import me.ahoo.wow.runtime.node.ScheduleOps
import me.ahoo.wow.runtime.node.TimerTriggerResult
import me.ahoo.wow.runtime.node.TriggeredCommand
import me.ahoo.wow.runtime.node.UnknownScheduleTargetException
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.tenant.TenantPolicy
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.coRouter
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.time.format.DateTimeParseException

/**
 * The operator's routes for immediately triggering scheduled work, under [OpsPaths.SCHEDULES]:
 *
 * - `POST /wow/ops/schedules/run-job`: runs an `@OnSchedule` job once immediately, supporting optional `tenantId`,
 *   `aggregateIds`, `partition` (for `SHARDED` jobs), and single-call `now` (ISO-8601 instant). A full run of a due
 *   slot (no `now`, no filter, and a PENDING due tick timer) commits the slot's own `wow.schedule.TickJob` under the
 *   slot's request id, advances the tick timer, and answers `dispatched` with the settled `TickJob` command(s) so
 *   every bound handler executes through its own subscription with retry, parking, and deduplication against regular
 *   ticks (#8995, #9026). Any other run executes every bound handler in-process, leaves the tick timer unmoved, and
 *   returns the derived commands' synchronous settlement outcomes (`executed` or `no-work`).
 * - `POST /wow/ops/schedules/fire-timer`: immediately claims, fires, and settles an aggregate's pending timer by
 *   `context`, `aggregate`, `id`, `key`, optional `tenantId` (defaulting to the caller's tenant), and optional
 *   single-call `now` (ISO-8601 instant).
 *
 * Like the parked entries' routes ([parkedRoutes]) and query index routes ([queryIndexRoutes]), every route
 * authenticates the caller with [callerResolver] (401 otherwise) and then decides, in this order:
 *
 * 1. Without an [authorizer] that decides operational commands ([CommandAuthorizer.decidesOperational]), every request
 *    is refused with 403 `wow.auth.forbidden`.
 * 2. A caller confined to one tenant is refused what concerns every tenant ([refuseConfined]): any run of a `SYSTEM` or
 *    `SHARDED` job, or of one the node does not know, its own `tenantId` named or not, since the job's handlers run
 *    whole; and the timer of such a job's instance, which is in the default tenant. A caller that may act across scopes
 *    may name a `tenantId`, which keeps of the commands the handlers return those of that tenant.
 * 3. The caller is kept in the tenants it reaches ([TenantPolicy.reaches]): a run in another is a 403, a timer there,
 *    of a job's instance too, a 404.
 * 4. The aggregate is one the caller itself may change ([access]), by its owner, its space and its access policy: the
 *    timer's, or the instance of the `TENANT` job to run, which has a space and no owner. An aggregate the caller may
 *    not read is a 404, as one that is not there; one it may read but not change is a 403 `wow.auth.forbidden`. A host
 *    gives the node's ([OpsAggregateAccess.of]); the default checks the tenant alone.
 * 5. [authorizer] authorizes the operational action, [ScheduleJobs.RUN_JOB] on `schedule/<job>` or
 *    [Schedules.FIRE_TIMER] on `<aggregate>/<id>`.
 *
 * A query parameter, a `Wow-Scope` and a member of the body the route does not take are refused with 400, and nothing
 * is run ([OperatorRequests]).
 */
@InternalWowApi
@OptIn(ExperimentalWowApi::class)
fun scheduleOpsRoutes(
    ops: ScheduleOps,
    manifest: Manifest,
    authorizer: CommandAuthorizer? = null,
    callerResolver: CallerResolver = CallerResolver.ANONYMOUS,
    options: WowHttpOptions = WowHttpOptions(),
    mappers: List<ProblemMapper> = emptyList(),
    access: OpsAggregateAccess = OpsAggregateAccess.TENANTS,
): RouterFunction<ServerResponse> {
    val statuses = ErrorStatuses(manifest, options.errorStatuses)
    val problems = FailureProblems.of(manifest, statuses, mappers)
    val handler = ScheduleOpsHandler(
        ops,
        OperatorRequests(Authenticator.public(callerResolver, statuses, options), statuses),
        authorizer?.takeIf { it.decidesOperational } ?: UNAUTHORIZED,
        access,
        statuses,
    )
    return coRouter {
        POST("${OpsPaths.SCHEDULES}/${OpsPaths.RUN_JOB}") { request ->
            problems.answering { handler.runJob(request) }
        }
        POST("${OpsPaths.SCHEDULES}/${OpsPaths.FIRE_TIMER}") { request ->
            problems.answering { handler.fireTimer(request) }
        }
    }.filter(PublicRequests.of(statuses, options))
}

@OptIn(ExperimentalWowApi::class)
private class ScheduleOpsHandler(
    private val ops: ScheduleOps,
    private val requests: OperatorRequests,
    private val authorizer: CommandAuthorizer,
    private val access: OpsAggregateAccess,
    private val statuses: ErrorStatuses,
) {
    suspend fun runJob(request: ServerRequest): ServerResponse {
        val (caller, body) = requests.read(request, RUN_JOB_MEMBERS)
        val context = required(body, CONTEXT)
        val job = required(body, JOB)
        val requestedTenant = optionalText(body, TENANT)
        val aggregateIds = aggregateIdsOf(body)
        val partition = partitionOf(body)
        val now = instantOf(body)
        statuses.refuseUndecided(authorizer, RUN_JOB_TYPE.name, context)
        val scope = ops.jobScopeOf(context, job)
        val authTenant = resolveJobAuthTenant(caller, context, job, requestedTenant, scope)
        val effectiveTenant = when {
            requestedTenant != null -> requestedTenant
            scope == JobScope.TENANT -> caller.tenantId
            else -> null
        }
        val ref = jobRefOf(context, authTenant, job)
        if (scope == JobScope.TENANT && !access.allows(caller, ref, write = true)) {
            throw if (access.allows(caller, ref, write = false)) {
                forbidden(context, "Caller may not run job '$job' in tenant '$authTenant'.")
            } else {
                notFound("Context '$context' has no @OnSchedule job '$job'.")
            }
        }
        authorize(caller, RUN_JOB_TYPE, ref)
        val result = executeRunJob(RunJobRequest(context, job, effectiveTenant, aggregateIds, partition, now))
        return ok(jobResultOf(result))
    }

    suspend fun fireTimer(request: ServerRequest): ServerResponse {
        val (caller, body) = requests.read(request, FIRE_TIMER_MEMBERS)
        val context = required(body, CONTEXT)
        val aggregate = required(body, AGGREGATE)
        val tenantId = optionalText(body, TENANT) ?: caller.tenantId
        val id = required(body, ID)
        val key = required(body, KEY)
        val now = instantOf(body)
        val owner = timerOwnerOf(context, aggregate, tenantId, id)
        statuses.refuseUndecided(authorizer, FIRE_TIMER_TYPE.name, context)
        if (!TenantPolicy.reaches(caller, owner.tenantId)) {
            throw noSchedule(owner, key)
        }
        if (runsForEveryTenant(owner, ops::jobScopeOf)) {
            statuses.refuseConfined(caller, "fire the timer '$key' of job '$id'", context)
        }
        if (!access.allows(caller, owner, write = true)) {
            throw if (access.allows(caller, owner, write = false)) {
                forbidden(context, "Caller may not fire timer '$key' on $owner.")
            } else {
                noSchedule(owner, key)
            }
        }
        authorize(caller, FIRE_TIMER_TYPE, owner)
        val result = executeFireTimer(FireTimerRequest(owner, key, now))
        return ok(timerResultOf(result))
    }

    /**
     * The tenant a run of [job], of [scope], is authorized in: [requestedTenant] when it names one, else the [caller]'s
     * for a `TENANT` job and the default one for any other. A job of another scope, or one this node does not know,
     * concerns every tenant, so a confined caller is refused it first, whether it names its own tenant or none.
     */
    private fun resolveJobAuthTenant(
        caller: Caller,
        context: String,
        job: String,
        requestedTenant: String?,
        scope: JobScope?,
    ): String {
        if (scope != JobScope.TENANT) {
            statuses.refuseConfined(caller, "run job '$job'", context)
        }
        if (requestedTenant != null && !TenantPolicy.reaches(caller, requestedTenant)) {
            throw forbidden(context, "Caller may not run job '$job' in tenant '$requestedTenant'.")
        }
        return requestedTenant ?: if (scope == JobScope.TENANT) caller.tenantId else Caller.DEFAULT_TENANT
    }

    private fun jobRefOf(context: String, authTenant: String, job: String): AggregateRef = try {
        ScheduleJobs.typeOf(context).ref(authTenant, job)
    } catch (invalid: IllegalArgumentException) {
        throw badRequest(invalid.message ?: "Invalid job target.")
    }

    private fun timerOwnerOf(context: String, aggregate: String, tenantId: String, id: String): AggregateRef = try {
        AggregateType(context, aggregate).ref(tenantId, id)
    } catch (invalid: IllegalArgumentException) {
        throw badRequest(invalid.message ?: "Invalid timer target.")
    }

    private suspend fun executeRunJob(request: RunJobRequest): JobTriggerResult = try {
        ops.runJob(request)
    } catch (missing: UnknownScheduleTargetException) {
        throw notFound(missing.message ?: "Job not found.")
    } catch (invalid: IllegalArgumentException) {
        throw badRequest(invalid.message ?: "Invalid job trigger request.")
    }

    private suspend fun executeFireTimer(request: FireTimerRequest): TimerTriggerResult = try {
        ops.fireTimer(request)
    } catch (missing: UnknownScheduleTargetException) {
        throw notFound(missing.message ?: "Timer target not found.")
    }

    private suspend fun authorize(caller: Caller, commandType: CommandType, ref: AggregateRef) {
        val authorization = authorizer.authorize(caller, CommandAction(commandType, ref, caller.scope, Creation.NONE))
        if (authorization is Authorization.Denied) {
            throw ProblemException(statuses.problemOf(authorization.code, authorization.message, ref.type.context))
        }
    }

    private fun required(body: JsonNode, name: String): String = optionalText(body, name)
        ?: throw badRequest("The body requires '$name'.")

    private fun optionalText(body: JsonNode, name: String): String? {
        val node = body.get(name)?.takeUnless { it.isNull } ?: return null
        val text = node.takeIf { it.isString }?.asString() ?: throw badRequest("'$name' must be a string.")
        if (text.isBlank()) {
            throw badRequest("'$name' must not be blank.")
        }
        return text
    }

    private fun aggregateIdsOf(body: JsonNode): Set<String>? {
        val node = body.get(AGGREGATE_IDS)?.takeUnless { it.isNull } ?: return null
        if (!node.isArray || node.isEmpty) {
            throw badRequest("'$AGGREGATE_IDS' must be a non-empty array of non-blank strings.")
        }
        val ids = LinkedHashSet<String>(node.size())
        node.forEach { element ->
            val text = element.takeIf { it.isString }?.asString()?.takeIf { it.isNotBlank() }
                ?: throw badRequest("'$AGGREGATE_IDS' must contain non-blank strings.")
            ids += text
        }
        return ids
    }

    private fun partitionOf(body: JsonNode): Int? {
        val node = body.get(PARTITION)?.takeUnless { it.isNull } ?: return null
        if (!node.isIntegralNumber || !node.canConvertToInt()) {
            throw badRequest("'$PARTITION' must be a whole number.")
        }
        val value = node.asInt()
        if (value < 0) {
            throw badRequest("'$PARTITION' must not be negative: $value.")
        }
        return value
    }

    private fun instantOf(body: JsonNode): Instant? {
        val node = body.get(NOW)?.takeUnless { it.isNull } ?: return null
        val text = node.takeIf { it.isString }?.asString()
            ?: throw badRequest("'$NOW' must be an ISO-8601 instant string, such as 2026-10-20T06:00:00Z.")
        return try {
            Instant.parse(text)
        } catch (_: DateTimeParseException) {
            throw badRequest("'$NOW' is not a valid ISO-8601 instant: '$text'.")
        }
    }

    private fun jobResultOf(result: JobTriggerResult): Map<String, Any?> = buildMap {
        put("status", WireNames.of(result.status))
        put("context", result.context)
        put("job", result.job)
        put("tenantId", result.tenantId)
        put("now", result.now.toString())
        put("filteredOut", result.filteredOut)
        result.reason?.let { put("reason", it) }
        put("commands", result.commands.map(::commandOf))
    }

    private fun timerResultOf(result: TimerTriggerResult): Map<String, Any?> = buildMap {
        put("status", WireNames.of(result.status))
        put("aggregate", refOf(result.owner))
        put("key", result.key)
        result.timerId?.let { put("timerId", it) }
        result.timerStatus?.let { put("timerStatus", WireNames.of(it)) }
        put("now", result.now.toString())
        result.reason?.let { put("reason", it) }
        put("commands", result.commands.map(::commandOf))
    }

    private fun commandOf(command: TriggeredCommand): Map<String, Any?> = buildMap {
        put("commandId", command.commandId)
        put("commandType", command.commandType)
        put("aggregate", refOf(command.ref))
        put("status", WireNames.of(command.status))
        command.version?.let { put("version", it) }
        command.error?.let { put("error", errorOf(it)) }
    }

    private fun refOf(ref: AggregateRef): Map<String, String> = mapOf(
        "context" to ref.type.context,
        "name" to ref.type.name,
        "tenantId" to ref.tenantId,
        "id" to ref.id,
    )

    private fun errorOf(error: ErrorInfo): Map<String, Any?> = buildMap {
        put("code", error.code)
        put("message", error.message)
        if (error.violations.isNotEmpty()) {
            put("violations", error.violations)
        }
    }

    private fun badRequest(detail: String) = ProblemException(
        statuses.problemOf(FrameworkCodes.COMMAND_MALFORMED, detail),
    )

    private fun forbidden(context: String, detail: String) = ProblemException(
        statuses.problemOf(FrameworkCodes.AUTH_FORBIDDEN, detail, context),
    )

    private fun noSchedule(owner: AggregateRef, key: String) = notFound("No schedule '$key' exists for $owner.")

    private fun notFound(detail: String) = ProblemException(
        Problem.ofStatus(HttpStatus.NOT_FOUND, detail),
    )

    private suspend fun ok(body: Any): ServerResponse =
        ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValueAndAwait(HttpJson.write(body))

    private companion object {
        const val CONTEXT = "context"
        const val JOB = "job"
        const val AGGREGATE = "aggregate"
        const val TENANT = OperatorRequests.TENANT
        const val ID = "id"
        const val KEY = "key"
        const val AGGREGATE_IDS = "aggregateIds"
        const val PARTITION = "partition"
        const val NOW = "now"
        val RUN_JOB_MEMBERS = setOf(CONTEXT, JOB, TENANT, AGGREGATE_IDS, PARTITION, NOW)
        val FIRE_TIMER_MEMBERS = setOf(CONTEXT, AGGREGATE, TENANT, ID, KEY, NOW)
        val RUN_JOB_TYPE = CommandType(ScheduleJobs.RUN_JOB, JobTriggerResult::class.java)
        val FIRE_TIMER_TYPE = CommandType(Schedules.FIRE_TIMER, TimerTriggerResult::class.java)
    }
}
