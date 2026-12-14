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

package me.ahoo.wow.kernel

import me.ahoo.wow.api.access.AccessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.spi.tenant.TenantConflictException
import me.ahoo.wow.spi.tenant.TenantPolicy
import me.ahoo.wow.spi.truncateUtf16

/** What [CallerAdmission.admit] answers: the caller's [CallerAdmission], or why it is [CallerAdmission.Refused]. */
@InternalWowApi
sealed interface CallerAnswer

/**
 * What a command records of the caller that sends it, as admission derives it: the tenant it is sent in ([tenantId]),
 * the [scope] it acts in, the [operator] that sends it and the request [facts] of the caller, its application's among
 * them. The command gateway (for every request: the edge's, the node's own `CommandClient`'s, a relayed peer
 * command's) and the test DSL decide them alike ([admit]), refusing alike a caller that may not send the command
 * there, and record the request's facts under them alike ([headersOf]).
 */
@InternalWowApi
class CallerAdmission private constructor(
    /** The tenant the command is sent in: the type's fixed one, else the target's, else the caller's. */
    val tenantId: String,
    /** The target's scope when there is one, else the caller's. */
    val scope: Scope,
    /**
     * The caller's operator, acting elsewhere when [target] acts outside the caller's own tenant and scope
     * ([TargetScope.elsewhereFor]); null for an anonymous caller.
     */
    val operator: Operator?,
    /** The caller's request facts: its application as [RequestFacts.APP_ID] when it has one. */
    val facts: Map<String, String>,
    /**
     * The target the command acts in, as admission kept it: the request's, none when it acts in the caller's own
     * tenant and scope and the service does not reserve it ([TenantPolicy.targetOf], #7498); a call's root as it
     * stands. A transformation's result is admitted ([admit]) in this one.
     */
    val target: TargetScope?,
) : CallerAnswer {
    /** The refusal [admit] answers, with its [code] ([FrameworkCodes]) and its [message], as the gateway gives it. */
    @InternalWowApi
    class Refused(val code: String, val message: String) : CallerAnswer

    /**
     * The request facts [headers] as a command of this caller records them: with the caller's [facts] in place of any
     * of their names ([FACTS]), which no request sets, whoever builds it; no copy when there is nothing to add or drop.
     */
    fun headersOf(headers: Map<String, String>): Map<String, String> = when {
        headers.isEmpty() -> facts
        FACTS.none(headers::containsKey) -> if (facts.isEmpty()) headers else headers + facts
        else -> headers.filterKeys { it !in FACTS } + facts
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is CallerAdmission && tenantId == other.tenantId && scope == other.scope &&
            operator == other.operator && facts == other.facts && target == other.target

    override fun hashCode(): Int = listOf(tenantId, scope, operator, facts, target).hashCode()

    override fun toString(): String =
        "CallerAdmission(tenantId=$tenantId, scope=$scope, operator=$operator, facts=$facts, target=$target)"

    @InternalWowApi
    companion object {
        /**
         * The admission of a command of [caller], acting in [target] when given (a crossing `Wow-Scope`, a call's
         * root), else in its own scope, and in the target's tenant, else the caller's ([tenantId] for a type of no
         * fixed tenant). Whether the caller may send it there is [admit]'s to answer.
         */
        @JvmStatic
        @JvmOverloads
        fun of(
            caller: Caller,
            target: TargetScope? = null,
            tenantId: String = target?.tenantId ?: caller.tenantId,
        ): CallerAdmission = CallerAdmission(
            tenantId = tenantId,
            scope = target?.scope ?: caller.scope,
            operator = caller.toOperator(actedElsewhere = target?.elsewhereFor(caller) != null),
            facts = factsOf(caller),
            target = target,
        )

        /**
         * The admission of a command of [type], an aggregate of [ownership] that the access [policy] governs (null for
         * none: the default rule), that [caller] sends, acting in [target] when it names one, to an aggregate whose ref
         * names the tenant [named] (null for none), or why it is refused:
         *
         * - a target that acts in exactly the caller's own tenant and scope is no target ([TenantPolicy.targetOf],
         *   #7498): the request is the caller's own, which any caller sends; one the service reserves stays a target.
         *   A [called] one's root stands as it is;
         * - a target is the caller's to name only when it acts across scopes ([Caller.crossScope]) or the service
         *   reserves it ([TenantPolicy.reserves], which any caller names and which reaches nothing else): a reserved
         *   target that names another tenant than the caller's opens only an aggregate the owner it names restricts
         *   for the caller acting there, by the tenant policy's one rule ([TenantPolicy.opens]) on [policy]'s write
         *   predicate, or on [ownership] without one (#8454, #8499), the read side's rule (#8059).
         *   [FrameworkCodes.AUTH_FORBIDDEN] else, a policy that does not hold the caller to that owner saying what to
         *   write ([TenantPolicy.notRestrictedByOwner]). A service's synchronous call ([called]) names its root's
         *   scope, which is checked apart;
         * - the tenant is [tenants]' ([TenantPolicy.tenantOf]): a target naming another than the type's fixed one is
         *   [FrameworkCodes.COMMAND_MALFORMED]. A call's root tenant is its target's, and the call says which tenant
         *   its saga acts for ([acting]): a root tenant that is that one names none, so a type of a fixed tenant is in
         *   it, as the saga's own derived command would be;
         * - a ref naming another tenant than that one is [FrameworkCodes.COMMAND_MALFORMED]: a ref's tenant is the
         *   caller's, a cross-scope target's or the type's fixed one, never a request's choice;
         * - a caller's request (not a [called] one) whose command lands in the platform tenant
         *   ([Caller.PLATFORM_TENANT]) while the caller is of another tenant is [FrameworkCodes.AUTH_FORBIDDEN],
         *   whatever its roles and [Caller.crossScope] say: the backstop behind the edge's rule on platform roles, which
         *   no resolver goes around (#7346). A service's own code is not asked: a saga's derived command, a timer's and
         *   a job's do not come through here, and a call stays as the saga's own derived command would be. A
         *   transformation's result is a request of its own type here (#7745): the gateway asks again for it.
         *
         * Before all that, a caller that is not a service identity whose subject the framework reserves (`service:`,
         * `system:`, in any letter case) is [FrameworkCodes.AUTH_FORBIDDEN] ([Caller.reservedSubjectRefusal], #7364): the
         * edge's refusal again, for a request no edge stands in front of (the node's own `CommandClient` with a caller
         * the application built, a relayed peer command, the test DSL).
         *
         * The one rule of the gateway, for this node's aggregates and a peer's, a transformation's result included
         * (asked with the caller and the target it admitted for the request, and no [named] tenant, so that only what
         * the result's type changes is answered anew), of a relayed request at the peer's intake, and of the test DSL.
         */
        @JvmStatic
        @Suppress("LongParameterList")
        fun admit(
            type: AggregateType,
            ownership: Ownership,
            policy: AccessPolicy<*>?,
            caller: Caller,
            target: TargetScope?,
            named: String?,
            tenants: TenantPolicy,
            called: Boolean = false,
            acting: String? = null,
        ): CallerAnswer {
            Caller.reservedSubjectRefusal(caller)?.let { return Refused(FrameworkCodes.AUTH_FORBIDDEN, it) }
            // A request's target of the caller's own tenant and scope is none, unless the service reserves it; a call's
            // root is checked apart.
            val kept = if (called) target else tenants.targetOf(caller, target)
            // A target only a cross-scope caller names: one the service does not reserve, or does not open to this type
            // for the tenant the caller came from.
            if (!called && kept != null && !caller.crossScope) {
                refusalOf(type, ownership, policy, caller, kept, tenants)?.let {
                    return Refused(FrameworkCodes.AUTH_FORBIDDEN, it)
                }
            }
            val tenantId = try {
                tenantOf(type, caller, kept, tenants, called, acting)
            } catch (conflict: TenantConflictException) {
                return Refused(FrameworkCodes.COMMAND_MALFORMED, conflict.message!!)
            }
            if (!called && tenantId == Caller.PLATFORM_TENANT && caller.tenantId != Caller.PLATFORM_TENANT) {
                return Refused(
                    FrameworkCodes.AUTH_FORBIDDEN,
                    "A caller of tenant ${caller.tenantId} may not send a command into tenant " +
                        "${Caller.PLATFORM_TENANT}, which takes commands only from callers of that tenant and from the " +
                        "service's own code.",
                )
            }
            if (named != null && named != tenantId) {
                return Refused(
                    FrameworkCodes.COMMAND_MALFORMED,
                    "The command's ref names tenant $named, but it is sent in tenant $tenantId: a ref's tenant is " +
                        "the caller's, a cross-scope target's or the one fixed for its type.",
                )
            }
            return of(caller, kept, tenantId)
        }

        /**
         * Why [caller], who may not act across scopes, may not send a command of [type] in [target]: not reserved, or a
         * reserved target of another tenant that does not open the type ([TenantPolicy.opens]), whose owner does not
         * restrict it for the caller acting there, by [policy]'s write predicate or by [ownership]; null when it may. The
         * predicate is built only for a target that names another tenant than the caller's.
         */
        @Suppress("LongParameterList")
        private fun refusalOf(
            type: AggregateType,
            ownership: Ownership,
            policy: AccessPolicy<*>?,
            caller: Caller,
            target: TargetScope,
            tenants: TenantPolicy,
        ): String? {
            if (!tenants.reserves(caller, target)) {
                return TenantPolicy.CANNOT_ACT_ELSEWHERE
            }
            val opens = TenantPolicy.opens(target, caller.tenantId) {
                val owner = target.scope?.ownerId
                val acting = caller.copyWith(
                    tenantId = target.tenantId ?: caller.tenantId,
                    scope = target.scopeFor(caller.scope)
                )
                owner != null && TenantPolicy.restrictsTo(owner, ownership, policy?.write(acting, ownership))
            }
            return when {
                opens -> null
                policy != null -> TenantPolicy.notRestrictedByOwner(target, type, ownership)
                else -> TenantPolicy.CANNOT_ACT_ELSEWHERE
            }
        }

        /**
         * The tenant a command of [type] that [caller] sends in [target] is in ([tenants]' one rule): a [called] one,
         * a service's synchronous call, in the tenant its root names for the [acting] tenant its saga acts for; any
         * other in the target's, else the caller's. A [TenantConflictException] when it names another than the type's
         * fixed one. The tenant alone, which [admit] decides with before it refuses what lands where its caller may
         * not send it (the platform tenant from a caller of another): a command a caller sends, a transformation's
         * result included (#7745), is admitted by [admit], not by this.
         */
        @JvmStatic
        fun tenantOf(
            type: AggregateType,
            caller: Caller,
            target: TargetScope?,
            tenants: TenantPolicy,
            called: Boolean,
            acting: String?,
        ): String =
            if (called) tenants.tenantOf(type, target?.tenantId, acting) else tenants.tenantOf(type, caller, target)

        /** The most characters of one request fact a command records; the rest is cut off. */
        const val MAX_FACT_LENGTH: Int = 512

        /**
         * The names of the request facts admission derives from the caller ([factsOf]): a command's headers take them
         * from its caller alone, in place of any of the same name its request carries.
         */
        @JvmField
        val FACTS: Set<String> = setOf(RequestFacts.APP_ID)

        /**
         * The request facts of [caller]: its application as [RequestFacts.APP_ID] when it has one, cut to
         * [MAX_FACT_LENGTH] characters, since a fact lands in the immutable log.
         */
        @JvmStatic
        fun factsOf(caller: Caller): Map<String, String> =
            caller.app?.let { mapOf(RequestFacts.APP_ID to it.trim().truncateUtf16(MAX_FACT_LENGTH)) }.orEmpty()
    }
}
