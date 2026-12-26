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

package me.ahoo.wow.query.admission

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.query.CrossTenant
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.error.QueryError
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.policy.AccessPolicies
import me.ahoo.wow.query.policy.OwnerRestrictions
import me.ahoo.wow.query.policy.QueryOwnership
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.spi.tenant.TenantConflictException
import me.ahoo.wow.spi.tenant.TenantPolicy

/**
 * Where a read decides the tenant and scope its caller reads in: the one home of the read side's
 * scope authorization, which every edge asks instead of deciding it itself. A query route, a state read and the
 * dataset listing all read through [of].
 *
 * - A caller names another scope (`Wow-Scope`) only when it may act across scopes
 *   ([Caller.crossScope]), or when the service reserves it ([TenantPolicy.reservedTargets]), which any caller names;
 *   any other caller naming one is refused, [QueryErrors.FORBIDDEN]. Where a reserved target names another tenant than
 *   the caller's, it opens only a type the owner it names restricts for the caller (#8059, #8454, #8499): the tenant
 *   policy's one rule ([TenantPolicy.opens]), asked with what [restrictions] answer (an [Ownership.TENANT] type checks
 *   no owner; a governed one is restricted when its policy's predicate requires the owner), which the type-free
 *   checks ([acting], [admit]) leave to each read of a type, in process too ([recheck]). A target that acts
 *   in exactly the caller's own tenant and scope is no target unless the service reserves it ([TenantPolicy.targetOf],
 *   #7498), which any caller names: [of], [acting] and [admit] take it as none. The tenants it reads across (`reads`)
 *   take a cross-scope caller alone.
 * - A cross-tenant read is refused while [crossTenant] is off (`wow.query.allow-cross-tenant`),
 *   [QueryErrors.FORBIDDEN] too.
 * - The tenant follows [tenants]: a type whose tenant is fixed is read in that tenant alone, so a
 *   cross-tenant read of it is narrowed to it, and one whose tenants leave it out, or a target naming another
 *   tenant, is refused, [QueryErrors.MALFORMED].
 */
@InternalWowApi
class QueryTargets(
    private val tenants: TenantPolicy,
    /**
     * Who each aggregate type belongs to besides its tenant, as the Manifest says ([QueryOwnership.of]): no default,
     * since the reserved targets' rule reads it, and so does every scope check of the same reads ([ownershipOf]).
     */
    private val ownerships: QueryOwnership,
    /**
     * What a reserved target of another tenant opens of each type ([AccessPolicies.ownerRestrictions], or
     * [OwnerRestrictions.BY_OWNERSHIP] with no policy): no default, since the reserved targets' rule reads it (#8499).
     */
    private val restrictions: OwnerRestrictions,
    private val crossTenant: Boolean = false,
) {
    /** Who [type] belongs to besides its tenant: the one answer the scope checks of these reads and its rule read. */
    fun ownershipOf(type: AggregateType): Ownership = ownerships.ownershipOf(type)

    /**
     * The query caller [caller] reads [ref] as on [entry], in the [target] scope and across the [tenants][reads] it
     * names, when it names them: the caller's identity acting in the decided tenant and scope, carrying the [target]
     * and, for a cross-tenant read, the tenants it reads. Throws the [QueryError] that refuses it.
     */
    fun of(
        ref: QueryModelRef,
        caller: Caller,
        target: TargetScope? = null,
        reads: CrossTenant? = null,
        entry: QueryEntry = QueryEntry.HTTP,
    ): QueryCaller {
        val named = targetOf(caller, target)
        check(caller, named, reads, ref, originTenantId = caller.tenantId)
        val scope = named?.scope ?: caller.scope
        val aggregate = ref.aggregate
        if (reads != null) {
            val fixed = aggregate?.let(tenants::fixedTenant)
            if (fixed != null && !reads.covers(fixed)) {
                throw QueryTargetException(QueryErrors.MALFORMED, "The tenant of $aggregate is fixed.")
            }
            // A fixed tenant narrows the read to itself, whatever else the caller names.
            val narrowed = fixed?.let { CrossTenant(setOf(it)) } ?: reads
            return QueryCaller(
                caller.copyWith(scope = scope),
                entry,
                targetScope = named,
                crossTenant = narrowed,
                originTenantId = caller.tenantId,
            )
        }
        val tenant = if (aggregate != null) {
            try {
                tenants.tenantOf(aggregate, caller, named)
            } catch (conflict: TenantConflictException) {
                throw QueryTargetException(QueryErrors.MALFORMED, conflict.message!!)
            }
        } else {
            named?.tenantId ?: caller.tenantId
        }
        return QueryCaller(
            caller.copyWith(tenantId = tenant, scope = scope),
            entry,
            targetScope = named,
            originTenantId = caller.tenantId,
        )
    }

    /**
     * The caller [caller] acts as on a route that reads no aggregate type of its own, such as a service route: in the
     * [target] scope and its tenant when it names one and may act across scopes, else in its own. Throws the
     * [QueryErrors.FORBIDDEN] [QueryError] that refuses it, in admission's sentence
     * ([TenantPolicy.CANNOT_ACT_ELSEWHERE], #7630): such a route's call reads and sends, so it acts there. It asks no
     * type, and opens none by itself: each read of the call is held to the rule of a reserved target on its type, with
     * the caller's own tenant ([recheck]), and each command to admission's (#8454).
     */
    fun acting(caller: Caller, target: TargetScope? = null): Caller {
        val named = targetOf(caller, target)
        check(caller, named, null, ref = null, originTenantId = caller.tenantId, TenantPolicy.CANNOT_ACT_ELSEWHERE)
        return caller.copyWith(tenantId = named?.tenantId ?: caller.tenantId, scope = named?.scope ?: caller.scope)
    }

    /**
     * Whether [caller], the request's own, may name [target] and the tenants it [reads] at all, whatever it reads: only
     * a caller that may act across scopes names either, and the tenants only while cross-tenant queries are on; a
     * target of its own tenant and scope is none. Throws the [QueryErrors.FORBIDDEN] [QueryError] that refuses it.
     */
    fun admit(caller: Caller, target: TargetScope? = null, reads: CrossTenant? = null) {
        check(caller, targetOf(caller, target), reads, ref = null, originTenantId = caller.tenantId)
    }

    /**
     * The target [caller] names, as the read side keeps it ([TenantPolicy.targetOf], #7498): none for its own tenant
     * and scope, unless the service reserves it. A service route hands its call this one.
     */
    fun targetOf(caller: Caller, target: TargetScope?): TargetScope? = tenants.targetOf(caller, target)

    /**
     * [admit]'s check of a [target] as it stands, no target of its own taken out: the entries' once they took it out,
     * and [recheck]'s, whose identity already acts in the target, which would take every target for that identity's
     * own. A target or tenants the caller may not name are refused with [elsewhere]: a read's sentence, unless its
     * entry acts there ([acting]). A reserved target opens [ref] to the tenant [originTenantId] the caller came from,
     * which each caller states (the identity of [recheck] already acts in the target); a check of no [ref] opens none.
     * A caller that may act across scopes names any target, and is asked nothing more.
     */
    @Suppress("LongParameterList")
    private fun check(
        caller: Caller,
        target: TargetScope?,
        reads: CrossTenant?,
        ref: QueryModelRef?,
        originTenantId: String?,
        elsewhere: String = CANNOT_READ_ELSEWHERE,
    ) {
        val refusal = when {
            caller.crossScope -> null
            reads != null -> elsewhere
            else -> target?.let { refusalOf(ref, caller, it, originTenantId, elsewhere) }
        } ?: "Cross-tenant queries are off (wow.query.allow-cross-tenant).".takeIf { reads != null && !crossTenant }
        refusal?.let { throw QueryTargetException(QueryErrors.FORBIDDEN, it) }
    }

    /**
     * Why [caller], who may not act across scopes, may not read [ref] (a model-free check when null, which opens none
     * by itself) under [target]: [elsewhere] for a target the service does not reserve; else what the tenant policy's
     * one rule ([TenantPolicy.opens]) refuses for a reserved target naming another tenant than [originTenantId], whose
     * owner does not restrict the model for the caller acting there ([refusalAt], #8059, #8454, #8499); null when it may.
     */
    private fun refusalOf(
        ref: QueryModelRef?,
        caller: Caller,
        target: TargetScope,
        originTenantId: String?,
        elsewhere: String,
    ): String? {
        if (!tenants.reserves(caller, target)) {
            return elsewhere
        }
        val acting = caller.copyWith(
            tenantId = target.tenantId ?: caller.tenantId,
            scope = target.scope ?: caller.scope
        )
        return ref?.let { refusalAt(it, target, originTenantId, acting, elsewhere) }
    }

    /**
     * Why [target], a reserved target or one an entry admitted with no model, does not open [ref] to [acting], the
     * caller of the tenant [originTenantId] acting in it, by [TenantPolicy.opens]: a governed model's policy that does not
     * hold the caller to the target's owner says so and what to write ([OwnerRestrictions.refusalOf]); any other,
     * [elsewhere]; null when it opens it. What [restrictions] answer is asked only where the target names another
     * tenant: no other read builds a policy's predicate for it.
     */
    private fun refusalAt(
        ref: QueryModelRef,
        target: TargetScope,
        originTenantId: String?,
        acting: Caller?,
        elsewhere: String,
    ): String? {
        val ownership = ref.aggregate?.let(ownerships::ownershipOf) ?: AccessPolicies.UNBOUND_DATASET_OWNERSHIP
        val opens = TenantPolicy.opens(target, originTenantId) {
            val owner = target.scope?.ownerId
            acting != null && owner != null && restrictions.restricts(ref, ownership, acting, owner)
        }
        if (opens) {
            return null
        }
        return restrictions.refusalOf(ref, target) ?: elsewhere
    }

    /**
     * Checks again, as the engine admits [caller]'s read of [ref], what [of] decided for an
     * [HTTP][QueryEntry.HTTP] caller: the [target][QueryCaller.targetScope] and the
     * [tenants it reads][QueryCaller.crossTenant] are refused unless its identity may name them, as [admit] checks
     * them but on the target as it stands (the identity acts in it already), and an aggregate whose tenant is fixed is
     * read in it alone. A caller [of] built passes; one built otherwise reaches no further. An
     * in-process caller is trusted by its entry, but for the target its entry admitted for it (a service route's call,
     * whose reads carry the call's `Wow-Scope`): to an identity that may not act across scopes, its target opens
     * [ref] only by the half of the rule of a reserved target on a model that its admission did not decide
     * ([TenantPolicy.opens], with the tenant the caller came from, `QueryCaller.originTenantId`, #8454), whichever
     * policy admitted it, and an aggregate whose tenant is fixed refuses a target naming another, by the one rule of a
     * read's target ([checkTarget]), as [of] refuses both on a query route. On either entry, an identity that may not
     * act across scopes, carrying a target that names a tenant and not the tenant it came from, reads no model of its
     * tenant.
     *
     * Before all that, whatever the entry, a caller that is no service identity whose subject the framework reserves
     * (`service:`, `system:`, in any letter case) is [QueryErrors.FORBIDDEN] ([Caller.reservedSubjectRefusal], #7642):
     * the edge's and the write side's refusal again, for a read no edge stands in front of (the node's own `QueryApi`
     * with a caller the application built).
     */
    fun recheck(ref: QueryModelRef, caller: QueryCaller) {
        checkSubject(caller)
        val target = caller.targetScope
        val aggregate = ref.aggregate
        if (caller.entry != QueryEntry.HTTP) {
            target?.let {
                checkOpens(ref, caller, it)
                if (aggregate != null) checkTarget(aggregate, it)
            }
            return
        }
        val reads = caller.crossTenant
        val identity = caller.caller
        if (identity == null) {
            if (target != null || reads != null) {
                throw QueryTargetException(QueryErrors.FORBIDDEN, CANNOT_READ_ELSEWHERE)
            }
            return
        }
        check(identity, target, reads, ref, originTenantId = caller.originTenantId)
        val fixed = aggregate?.let(tenants::fixedTenant)
        if (reads != null && fixed != null && !reads.covers(fixed)) {
            throw QueryTargetException(QueryErrors.MALFORMED, "The tenant of $aggregate is fixed.")
        }
        if (aggregate != null) target?.let { checkTarget(aggregate, it) }
    }

    /**
     * Refuses an in-process [caller]'s read of [ref] in the [target] its entry admitted with no model ([acting]), which
     * opens none by itself, where its identity may not act across scopes (one without an identity may not) and the
     * target does not open the model to the tenant it came from ([TenantPolicy.opens]), as [check] refuses it. Whatever
     * policy admitted the target (the node's, or a test's call of its own), the model's ownership is this read's.
     */
    private fun checkOpens(ref: QueryModelRef, caller: QueryCaller, target: TargetScope) {
        val identity = caller.caller
        if (identity?.crossScope == true) {
            return
        }
        refusalAt(ref, target, caller.originTenantId, identity, CANNOT_READ_ELSEWHERE)?.let { refusal ->
            throw QueryTargetException(QueryErrors.FORBIDDEN, refusal)
        }
    }

    /**
     * Refuses [target] for a read of [type] whose tenant is fixed to another than the one it names, as [of] refuses it:
     * [QueryErrors.MALFORMED], saying which tenant the type is fixed to and which the request names.
     */
    private fun checkTarget(type: AggregateType, target: TargetScope) {
        val named = target.tenantId ?: return
        try {
            tenants.tenantOf(type, named, null)
        } catch (conflict: TenantConflictException) {
            throw QueryTargetException(QueryErrors.MALFORMED, conflict.message!!)
        }
    }

    @InternalWowApi
    companion object {
        /** Why a read is refused a target or tenants its caller may not name: it may not read there. */
        private const val CANNOT_READ_ELSEWHERE = "The caller may not read in another scope."

        /** Every type in its caller's tenant, no target reserved, and no cross-tenant read. */
        @JvmField
        val DEFAULT: QueryTargets =
            QueryTargets(TenantPolicy.CALLERS, QueryOwnership.OWNERS, OwnerRestrictions.BY_OWNERSHIP)

        /**
         * Refuses [caller] when it is no service identity and its subject is one the framework reserves, as the edge
         * and the write side's admission refuse it: [QueryErrors.FORBIDDEN], the rule's own sentence
         * ([Caller.reservedSubjectRefusal], #7642). The first step of every read's admission, before anything runs
         * with the caller: a query's ([QueryAdmission]) and a state read's ([recheck], which the read facade runs
         * first).
         */
        @JvmStatic
        fun checkSubject(caller: QueryCaller) {
            val refusal = caller.caller?.let(Caller::reservedSubjectRefusal) ?: return
            throw QueryTargetException(QueryErrors.FORBIDDEN, refusal)
        }
    }
}

/** A read [QueryTargets] refuses: the scope or the tenants it names. */
@InternalWowApi
class QueryTargetException(override val errorCode: String, override val message: String) :
    RuntimeException(message), QueryError
