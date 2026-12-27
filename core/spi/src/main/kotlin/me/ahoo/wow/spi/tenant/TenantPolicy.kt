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

package me.ahoo.wow.spi.tenant

import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.ReservedTargets
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.config.configCheck
import me.ahoo.wow.spi.config.configNotNull

/** The name a refusal of a reserved target gives its configuration: the declarations a service makes. */
private const val RESERVED_TARGETS: String = "ReservedTargets"

/**
 * Which tenant the aggregates of a type are in (replacing 9.x `@StaticTenantId`): by default the
 * caller's, or the one a cross-scope caller names, unless [fixedTenant] fixes one for the type, which
 * then holds whoever the caller is. Every path that gives a command its tenant decides it through [tenantOf], the one
 * rule: the gateway and the test DSL (`CallerAdmission`), a transformer's target, the commands a
 * saga derives, a timer's and those the command topic delivers; the query admission (`QueryTargets`) decides a read's
 * tenant through it too, and which tenants a caller reaches through [reaches]: one rule for the write and the read
 * side.
 */
@InternalWowApi
fun interface TenantPolicy {
    /** The tenant every aggregate of [type] is in, or null when it is the caller's. */
    fun fixedTenant(type: AggregateType): String?

    /**
     * The tenant a command of [type] is in, sent for the [acting] tenant (the caller's, or the execution's that derived
     * it: the commit's, the receipt's or the job instance's; the scheduling aggregate's for a timer) to the tenant
     * [named], if it names one:
     *
     * - a tenant the same as [acting] is not named: a handler's `CommandRequest.to(event.ref, …)` acting in the event's
     *   tenant names none, which is the derived command's rule (an execution's acting tenant), not a client's. With no
     *   [acting] tenant known (null), whatever [named] says is named;
     * - the type's fixed tenant when it has one: a named tenant that is another is a [TenantConflictException], refused,
     *   never ignored nor rewritten;
     * - else the named tenant, else [acting]. Whether its sender may name another tenant than its own is checked apart.
     */
    fun tenantOf(type: AggregateType, named: String?, acting: String?): String {
        val fixed = fixedTenant(type) ?: return requireNotNull(named ?: acting) {
            "A command of $type names no tenant and acts for none."
        }
        val asked = named?.takeUnless { it == acting }
        if (asked != null && asked != fixed) {
            throw TenantConflictException(type, fixed, asked)
        }
        return fixed
    }

    /**
     * The tenant [caller] addresses an aggregate of [type] in, with the cross-scope [target] it may name (whether the
     * caller may name one is checked apart), by the one rule ([tenantOf]): a target's tenant is named, whoever names
     * it, the caller's own beside another scope included; with none, the caller's tenant is the acting one. A target
     * of the caller's own tenant and scope is none by then ([targetOf], #7498), so a type of a fixed tenant is in it,
     * as for a request without one; but a reserved target stays a target ([targetOf]), so one that names a tenant names
     * it, the caller's own included, and a type fixed to another tenant refuses it ([TenantConflictException]).
     */
    fun tenantOf(type: AggregateType, caller: Caller, target: TargetScope? = null): String =
        target?.tenantId?.let { tenantOf(type, it, null) } ?: tenantOf(type, null, caller.tenantId)

    /**
     * The targets this service reserves (#7333, [me.ahoo.wow.api.caller.ReservedTargets], which the host unites here):
     * those any caller its resolver gives may name in `Wow-Scope` beyond its own scope, such as the view store's owner
     * `(shared)` of the caller's tenant and owner `(system)` of the tenant `(platform)`. Admission (`CallerAdmission`)
     * and the read side (`QueryTargets`) take a request naming one ([reserves]) as they take a cross-scope caller's.
     * Naming one is all it grants: who may write there is the authorizer's, and who is let in at all the resolver's, so
     * in development the anonymous caller reads there and its writes are refused, and behind CoSec there is no
     * anonymous caller. It gives no reach: [reaches] and [confinedTo] read [Caller.crossScope] alone, so naming one
     * reaches no other tenant and no other target. None by default.
     */
    val reservedTargets: Set<TargetScope> get() = emptySet()

    /**
     * The target [target] that [caller] names, as admission keeps it (#7498, #7564, #8167, #9307), in order:
     * - for a non-cross-scope caller confined to a space, a same-tenant reserved target declared without a tenant or
     *   fixed space (such as `owner="(shared)"` with `spaceId = null`) preserves the caller's own `spaceId`
     *   ([ReservedTargets.scopeFor], #9307);
     * - one named exactly as this service reserves it ([reservedTargets]) stays a target (with that preserved space)
     *   whatever the caller's own scope is, so a reserved target that names a tenant is still refused by a type fixed
     *   to another tenant; when the resolved place is the caller's own tenant and scope, admission still records
     *   `actedElsewhere = false`;
     * - else one that acts in exactly the caller's own tenant and scope is none ([TargetScope.elsewhereFor]): the
     *   caller's own place, written in full or not, is the caller's own request;
     * - else one this service reserves in its other form ([reserves]) is kept as the reserved one names it: with its
     *   tenant, the caller's own, when that tenanted form is what is reserved;
     * - else it is kept as named (with that preserved space).
     *
     * The one rule of the write side's admission (`CallerAdmission`) and the read side's (`QueryTargets`).
     */
    fun targetOf(caller: Caller, target: TargetScope?): TargetScope? = target?.let {
        val effective = if (reservedTargets.isEmpty()) it else ReservedTargets(reservedTargets).scopeFor(caller, it)
        when {
            it in reservedTargets -> effective
            effective.elsewhereFor(caller) == null -> null
            effective.tenantId == null && reserves(caller, effective) ->
                if (effective.scope != null && TargetScope.of(caller.tenantId, effective.scope) in reservedTargets) {
                    TargetScope.of(caller.tenantId, effective.scope)
                } else {
                    effective
                }

            else -> effective
        }
    }

    /**
     * Whether [target], which [caller] names, is one this service reserves ([reservedTargets]), by the one rule that
     * matches a reserved target ([ReservedTargets.reserves], #7564): whether or not its tenant, the caller's own,
     * travelled with it.
     *
     * It knows no type, and opens none by itself: it admits where a call acts (a service route's, before its handler
     * reads or sends anything) and which targets a caller may name at all. Each read of a type and each command is then
     * held to [opens], which asks whether the owner the target names restricts the type for the caller, and the tenant
     * the caller came from: the one rule of a reserved target on a type, which the read side's admission (`QueryTargets`,
     * every typed read and its recheck) and the write side's (`CallerAdmission`, every command) ask (#8454, #8499).
     */
    fun reserves(caller: Caller, target: TargetScope): Boolean =
        reservedTargets.isNotEmpty() && ReservedTargets(reservedTargets).reserves(caller, target)

    /**
     * This policy with [targets] reserved too ([reservedTargets]); itself when there are none. A target that names a
     * tenant and no owner is refused ([WowConfigurationException], #8499): to a caller of another tenant it would open
     * no type ([opens]: only the owner it names restricts a type there), so it is a mistake to declare it; it names its
     * owner, or names no tenant, the caller's own.
     */
    fun withReserved(targets: Collection<TargetScope>): TenantPolicy {
        if (targets.isEmpty()) {
            return this
        }
        targets.forEach { target ->
            val tenant = target.tenantId ?: return@forEach
            configCheck(
                target.scope?.ownerId != null,
                RESERVED_TARGETS,
                target,
                "Name the owner the target reserves, or name no tenant: a target of no tenant is its caller's own.",
            ) {
                "The reserved target $target names the tenant $tenant and no owner: to a caller of another tenant it " +
                    "opens only a type the owner it names restricts (#8499)."
            }
        }
        val base = this
        val reserved = ReservedTargets(base.reservedTargets + targets)
        return object : TenantPolicy {
            override fun fixedTenant(type: AggregateType): String? = base.fixedTenant(type)

            override val reservedTargets: Set<TargetScope> = reserved.targets

            override fun reserves(caller: Caller, target: TargetScope): Boolean = reserved.reserves(caller, target)
        }
    }

    @InternalWowApi
    companion object {
        /**
         * Whether [target], once admitted, opens a type to a caller of the tenant [originTenantId] that may not act
         * across scopes (#8059, #8454, #8499): in no tenant but [originTenantId] any type; in another, only a type the
         * owner [target] names restricts for the caller ([ownerRestricts], [restrictsTo]), since there the owner it
         * names is all that keeps the caller from that tenant's aggregates. [ownerRestricts] is asked in that case
         * alone: only a request under a reserved target of another tenant, from a caller without reach, pays for it.
         *
         * The half of [reserves] of a type that the reservation of [target] does not decide: an entry that admitted the
         * target with no type (a service route's call, `QueryTargets.acting`) asks it of each read of the call in
         * process, whatever policy admitted it. A null [originTenantId], one not known, opens nothing but a type the
         * owner a tenant-naming target names restricts.
         */
        @JvmStatic
        fun opens(target: TargetScope, originTenantId: String?, ownerRestricts: () -> Boolean): Boolean =
            target.tenantId == null || target.tenantId == originTenantId || ownerRestricts()

        /**
         * Whether an aggregate of [ownership], read or changed under [predicate] (its access policy's, for the caller
         * acting in the target and for the action asked; null for one no policy governs, the default rule), is held to
         * the owner [ownerId] the target names, so that the target opens it to a caller of another tenant (#8499):
         * - one of [Ownership.TENANT] never is, with a policy or without: it records no owner, so there is none to hold
         *   it to, whatever a predicate compares;
         * - one of [Ownership.OWNER] with no policy is: its default rule compares the acting caller's owner, the
         *   target's;
         * - one of [Ownership.OWNER] with a policy is when its predicate requires the owner: a comparison of
         *   [AccessAttribute.OWNER] equal to [ownerId]
         *   (what `ownerAndSpace(caller)` gives for the acting caller), as the predicate itself or as a conjunct of an
         *   [AccessPredicate.AllOf] at any depth; under an [AccessPredicate.AnyOf], only when each of its branches does.
         *   Anything else does not: one that compares claims alone, or the owner only in some branch, would open that
         *   tenant's aggregates to any caller whose claims it accepts.
         *
         * The one place the answer is computed, for the read side (`AccessPolicies`) and the write side
         * (`CallerAdmission`) alike; [notRestrictedByOwner] is the refusal it leads to under a policy.
         */
        @JvmStatic
        fun restrictsTo(ownerId: String, ownership: Ownership, predicate: AccessPredicate?): Boolean =
            ownership == Ownership.OWNER && (predicate == null || requiresOwner(predicate, ownerId))

        /**
         * The refusal of a read or a command of [type], an aggregate of [ownership], under [target], a reserved target
         * of another tenant than the caller's, whose access policy does not hold the caller to the owner [target]
         * names ([restrictsTo]): what the service writes instead (#8499). A policy of an aggregate of its owner holds
         * the caller to that owner by `ownerAndSpace(caller)`; one of an aggregate of its tenant cannot, since such an
         * aggregate checks no owner, so the target is not to be reserved. [governed] is the aggregate whose policy it
         * is, [type] itself, but for a dataset: the one its rows are of.
         */
        @JvmStatic
        @JvmOverloads
        fun notRestrictedByOwner(
            target: TargetScope,
            type: AggregateType,
            ownership: Ownership,
            governed: AggregateType = type,
        ): String {
            val refused = "The reserved target of tenant ${target.tenantId} and owner ${target.scope?.ownerId} opens " +
                "no $type to a caller of another tenant: "
            return if (ownership == Ownership.OWNER) {
                refused + "the access policy of $governed does not hold the caller to that owner. Add " +
                    "ownerAndSpace(caller) to the policy, or do not reserve the target."
            } else {
                refused + "a $governed belongs to its tenant and checks no owner, which no policy changes. Do not reserve " +
                    "the target for it."
            }
        }

        private fun requiresOwner(predicate: AccessPredicate, ownerId: String): Boolean = when (predicate) {
            is AccessPredicate.Comparison ->
                predicate.attribute == AccessAttribute.OWNER &&
                    predicate.operator == AccessOperator.EQUAL && predicate.values == listOf(ownerId)
            is AccessPredicate.AllOf -> predicate.predicates.any { requiresOwner(it, ownerId) }
            is AccessPredicate.AnyOf ->
                predicate.predicates.isNotEmpty() && predicate.predicates.all { requiresOwner(it, ownerId) }
            else -> false
        }

        /**
         * Whether [caller] reaches what is in [tenantId], whatever tenant a type is fixed to: its own
         * tenant, and every tenant for a caller that may act across scopes.
         */
        @JvmStatic
        fun reaches(caller: Caller, tenantId: String): Boolean = caller.crossScope || caller.tenantId == tenantId

        /**
         * The one tenant [caller] reaches ([reaches]): its own; null for a caller that may act across scopes, which
         * reaches every tenant. A read that a store filters by tenant takes it.
         */
        @JvmStatic
        fun confinedTo(caller: Caller): String? = caller.tenantId.takeUnless { caller.crossScope }

        /**
         * Why a caller is refused a target ([targetOf]) it names without [Caller.crossScope] that this service does not
         * reserve ([reservedTargets]), where it was to act: the one sentence of every entry that acts there,
         * admission's (`CallerAdmission`) and a service route's (`QueryTargets.acting`, #7630). A query, which only
         * reads there, says so instead.
         */
        @Suppress("MayBeConst") // An interface's companion with a @JvmField property holds no const.
        @JvmField
        val CANNOT_ACT_ELSEWHERE: String = "The caller may not act in another scope."

        /** Every aggregate is in its caller's tenant. */
        @JvmField
        val CALLERS: TenantPolicy = TenantPolicy { null }

        /** The aggregates of each type of [tenants] are in its tenant, those of the other types in their caller's. */
        @JvmStatic
        fun fixed(tenants: Map<AggregateType, String>): TenantPolicy {
            tenants.forEach { (type, tenant) -> require(tenant.isNotBlank()) { "The fixed tenant of $type is blank." } }
            if (tenants.isEmpty()) {
                return CALLERS
            }
            val fixed = tenants.toMap()
            return TenantPolicy { fixed[it] }
        }

        /**
         * The fixed tenants a configuration names ([fixed]): [tenants] maps the name of a type,
         * `<context>.<aggregate>`, to its tenant, and each name is one of [types], which [whose] says whose they are.
         * A name of no such type, or a blank tenant, is a [WowConfigurationException] of the key [entryKey] or
         * [tenantKey] gives the name: one rule and one wording wherever a fixed tenant is configured, the host's
         * `wow.aggregates.[<name>].tenant` and migrate-data's `tenants`, whose check reads the same fixed tenants
         * the host's configuration states.
         */
        @JvmStatic
        fun configured(
            tenants: Map<String, String>,
            types: Collection<AggregateType>,
            whose: String,
            entryKey: (String) -> String,
            tenantKey: (String) -> String,
        ): TenantPolicy {
            val named = types.associateBy { "${it.context}.${it.name}" }
            return fixed(
                tenants.map { (name, tenant) ->
                    val fix = "Name one of the aggregate types $whose: ${named.keys}."
                    val type = configNotNull(named[name], entryKey(name), fix) {
                        "${tenantKey(name)} names no aggregate type $whose."
                    }
                    configCheck(tenant.isNotBlank(), tenantKey(name), tenant, "Name the tenant.") {
                        "${tenantKey(name)} is blank."
                    }
                    type to tenant
                }.toMap(),
            )
        }
    }
}

/** A cross-scope target named [named] as the tenant of [type], whose tenant is fixed to [fixed]. */
@InternalWowApi
class TenantConflictException(val type: AggregateType, val fixed: String, val named: String) :
    IllegalArgumentException("The tenant of $type is fixed to $fixed; the request names $named.")
