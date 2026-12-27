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
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessPolicy
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.access.ScopeAccess
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.AggregateOwnFailure
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.declares
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.query.error.QueryTimeoutException
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.runtime.state.StateReads
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.redacted
import me.ahoo.wow.spi.tenant.TenantPolicy
import org.springframework.http.HttpStatus
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode

/**
 * Whether the caller of an operator's route reaches the aggregate the route is on: a parked entry's ([parkedRoutes]) or
 * a timer's or a job's ([scheduleOpsRoutes]). It is the boundary the aggregate's own reads and commands keep, its
 * tenant, owner, space and access policy, so an operator's role opens no aggregate the caller could not read or change
 * itself. A route asks it before its authorizer, and answers an aggregate its caller may not read as one that is not
 * there, and a change of one it may only read with 403 `wow.auth.forbidden`.
 */
@InternalWowApi
fun interface OpsAggregateAccess {
    /** Whether [caller] may change [ref] when [write], else read it; false for what cannot be told. */
    suspend fun allows(caller: Caller, ref: AggregateRef, write: Boolean): Boolean

    @InternalWowApi
    companion object {
        /**
         * The caller's tenants alone ([TenantPolicy.reaches]), whoever owns an aggregate there: for routes built
         * without a node to read its aggregates from. A host gives its routes the node's ([of]).
         */
        @JvmField
        val TENANTS: OpsAggregateAccess =
            OpsAggregateAccess { caller, ref, _ -> TenantPolicy.reaches(caller, ref.tenantId) }

        /**
         * The boundary of a node's aggregates. A caller reaches none outside its tenants ([TenantPolicy.reaches]).
         *
         * Of an aggregate the node serves ([models]), judged on its latest state ([states]) for reads and on its log
         * head ([StateReads.caughtUp]) for actions so a stale snapshot never outlives an ownership move or policy
         * change:
         * - one an access policy governs ([policies]) is reached when the policy's predicate for the caller, `write` or
         *   `read`, holds of it, as its commands and reads are decided, and never without a state to compare;
         * - any other by the default rule ([ScopeAccess]) on its owner and space. Without a state, not created yet or
         *   not readable, it is reached only by a caller that rule restricts in nothing there: one of its whole
         *   tenant, or any of an aggregate that belongs to its tenant, who acts in no space.
         *
         * A caller that may act across scopes is judged in the aggregate's own tenant and scope, so its roles and
         * claims still meet the policy.
         *
         * An aggregate of another context is read when [queries] show the caller its state, and never changed: this
         * node does not know who may change it.
         *
         * A job's instance decides for the entries of its manual runs ([ScheduleJobModel.jobOf]).
         */
        fun of(
            models: ModelRegistry,
            states: StateReads,
            policies: WritePolicies,
            queries: NodeQueryApi? = null,
        ): OpsAggregateAccess = NodeAggregateAccess(models, states, policies, queries)
    }
}

private class NodeAggregateAccess(
    private val models: ModelRegistry,
    private val states: StateReads,
    private val policies: WritePolicies,
    private val queries: NodeQueryApi?,
) : OpsAggregateAccess {
    override suspend fun allows(caller: Caller, ref: AggregateRef, write: Boolean): Boolean {
        if (!TenantPolicy.reaches(caller, ref.tenantId)) {
            return false
        }
        val model = models.find(ref.type) ?: return !write && isShownElsewhere(caller, ref)
        val policy = policies.of(ref.type) ?: return allowsByDefault(caller, ref, model, write)
        val state = stateOf(ref, current = write) ?: return false
        val acting =
            if (caller.isUnconfined) caller.copyWith(tenantId = ref.tenantId, scope = state.scope) else caller
        return allowsByPolicy(policy, acting, model, state, write)
    }

    /** Whether this caller reaches every tenant, and so acts in the scope of the aggregate it asks for. */
    private val Caller.isUnconfined: Boolean get() = TenantPolicy.confinedTo(this) == null

    private suspend fun allowsByDefault(
        caller: Caller,
        ref: AggregateRef,
        model: AggregateModel<*>,
        write: Boolean,
    ): Boolean {
        // One that may act across scopes acts in the aggregate's own: the rule restricts it in nothing.
        val rule = if (caller.isUnconfined) AccessPredicate.Allowed else ScopeAccess.of(caller, model.ownership)
        return rule === AccessPredicate.Allowed ||
            stateOf(ref, current = write)?.let { ScopeAccess.allows(rule, it.scope) } == true
    }

    private fun allowsByPolicy(
        policy: AccessPolicy<*>,
        acting: Caller,
        model: AggregateModel<*>,
        state: Snapshot<JsonNode>,
        write: Boolean,
    ): Boolean {
        val declared = declaredOf(model, state.access)
        val predicate = if (write) policy.write(acting, model.ownership) else policy.read(acting, model.ownership)
        return predicate
            .reading { model.declares(it) && (it.name in AccessAttribute.BUILT_IN || it.name in declared) }
            .allows {
                if (it.name in AccessAttribute.BUILT_IN) ScopeAccess.valueOf(it, state.scope) else declared[it.name]
            }
    }

    /**
     * The state of [ref], a job's instance for its manual runs; null when there is none or it does not read. When
     * [current], catches up to the log head ([StateReads.caughtUp]) so a lagged or parked snapshot cannot grant a
     * former owner or revoked role write access.
     */
    private suspend fun stateOf(ref: AggregateRef, current: Boolean): Snapshot<JsonNode>? = readOrNull(ref) {
        val isJob = ref.type.name == ScheduleJobs.AGGREGATE
        val target = if (isJob) ref.type.ref(ref.tenantId, ScheduleJobModel.jobOf(ref.id)) else ref
        if (!current) {
            states.latest(target)
        } else {
            when (val caught = states.caughtUp(target)) {
                is StateReads.CatchUp.Head -> caught.state
                StateReads.CatchUp.NoSnapshot -> states.latest(target)
                StateReads.CatchUp.Missing -> null
            }
        }
    }

    /** Whether the node's queries show [caller] the state of [ref], of a context this node does not serve. */
    private suspend fun isShownElsewhere(caller: Caller, ref: AggregateRef): Boolean {
        val api = queries ?: return false
        return readOrNull(ref) {
            val scoped = if (caller.isUnconfined) {
                api.of(caller, TargetScope.of(ref.tenantId, Scope.NONE))
            } else {
                api.of(caller)
            }
            scoped.snapshots(ref.type).state(ref.id)?.takeIf { it.ref == ref }
        } != null
    }

    /**
     * What [read] gives of [ref]; null when it is refused or fails, since what cannot be told is not reached. So is a
     * failure of [ref]'s own ([AggregateOwnFailure]), such as a history its peer cannot read: passed on, it would fail
     * every listing that comes to [ref]. An outage of a store or peer or a timeout ([outageOf]), a cancellation and an
     * error fatal to the JVM pass: none of them says anything of [ref].
     */
    @Suppress("TooGenericExceptionCaught") // Whatever keeps a state from being read keeps the caller from it.
    private inline fun <T : Any> readOrNull(ref: AggregateRef, read: () -> T?): T? = try {
        read()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        Fatals.fatalIn(failure)?.let { throw it }
        outageOf(failure)?.let { throw it }
        logger.debug(failure.redacted()) { "The state of $ref does not read: no operator is judged on it." }
        null
    }

    private companion object {
        val logger = KotlinLogging.logger {}

        const val PEER_SILENT = "A peer that decides who may read an aggregate did not answer."

        val OUTAGE_CODES = setOf(
            FrameworkCodes.PEER_UNAVAILABLE,
            FrameworkCodes.QUERY_TIMEOUT,
            FrameworkCodes.QUERY_BUSY,
            FrameworkCodes.STORAGE_UNAVAILABLE,
        )

        /** The statuses of a peer that may answer later. A bare 500 is none: it may be the one aggregate's. */
        val OUTAGE_STATUSES = setOf(
            HttpStatus.TOO_MANY_REQUESTS.value(),
            HttpStatus.BAD_GATEWAY.value(),
            HttpStatus.SERVICE_UNAVAILABLE.value(),
            HttpStatus.GATEWAY_TIMEOUT.value(),
        )

        /**
         * What to throw for [failure] when it or one of its causes is an outage; null when none is, or when it is the
         * aggregate's own. No [WowProblemException] passes as it is: it is answered with its message, which names the
         * aggregate asked for, to a caller not yet known to reach it. The other outages are answered with fixed words.
         */
        fun outageOf(failure: Throwable): Throwable? {
            if (AggregateOwnFailure.isOwn(failure)) return null
            val outage = causesOf(failure).firstOrNull(::isOutage)
            return when {
                outage is WowProblemException -> unnamed(outage, failure)
                failure is WowProblemException -> outage
                else -> outage?.let { failure }
            }
        }

        fun isOutage(cause: Throwable): Boolean = when (cause) {
            is StorageUnavailableException, is StorageTimeoutException, is QueryTimeoutException -> true
            is WowProblemException -> cause.status in OUTAGE_STATUSES || cause.code in OUTAGE_CODES
            else -> false
        }

        /** [outage] in words that name no aggregate; [failure], as its cause, is for the log alone. */
        fun unnamed(outage: WowProblemException, failure: Throwable): WowProblemException = WowProblemException(
            outage.code,
            outage.status,
            outage.retry,
            outage.retryAfter,
            PEER_SILENT,
            cause = failure,
        )
    }
}

/**
 * The declared access attributes of [model] that [stored] holds, by name, each value of its attribute's type as a
 * policy compares it: an enum by its constant, a number as its class, several values as a set. One [stored] has no key
 * of, or whose value is of no such type, is left out: it is no value, not even null.
 */
private fun declaredOf(model: AggregateModel<*>, stored: Map<String, Any?>): Map<String, Any?> = buildMap {
    model.accessAttributes.filter { it.name in stored }.forEach { attribute ->
        val value = stored[attribute.name]
        try {
            when {
                value == null -> put(attribute.name, null)
                !attribute.multiple -> put(attribute.name, WowJson.mapper.convertValue(value, attribute.type))
                value is Collection<*> ->
                    put(attribute.name, value.mapTo(HashSet()) { WowJson.mapper.convertValue(it, attribute.type) })
            }
        } catch (_: JacksonException) {
            // Of another type than the model declares: left out, so a comparison of it holds neither way.
        }
    }
}

/**
 * This predicate as it reads an aggregate that has only the attributes [has] holds of: a comparison of any other holds
 * neither way, `isNull()` included ([AccessPredicate.Unknown]), as the kernel and the queries read it.
 */
private fun AccessPredicate.reading(has: (AccessAttribute<*, *>) -> Boolean): AccessPredicate = when (this) {
    is AccessPredicate.Comparison -> if (has(attribute)) this else AccessPredicate.Unknown
    is AccessPredicate.Not -> AccessPredicate.Not(predicate.reading(has))
    is AccessPredicate.AllOf -> AccessPredicate.AllOf(predicates.map { it.reading(has) })
    is AccessPredicate.AnyOf -> AccessPredicate.AnyOf(predicates.map { it.reading(has) })
    else -> this
}
