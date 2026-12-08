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

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.ReservedTargets
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.config.configCheck
import me.ahoo.wow.spi.config.configNotNull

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
     * The target [target] that [caller] names, as admission keeps it (#7498, #7564, #8167), in order:
     * - one named exactly as this service reserves it ([reservedTargets]) stays a target whatever the caller's own scope
     *   is, so a reserved target that names a tenant is still refused by a type fixed to another tenant; when the
     *   resolved place is the caller's own tenant and scope, admission still records `actedElsewhere = false`;
     * - else one that acts in exactly the caller's own tenant and scope is none ([TargetScope.elsewhereFor]): the
     *   caller's own place, written in full or not, is the caller's own request;
     * - else one this service reserves in its other form ([reserves]) is kept as the reserved one names it: with its
     *   tenant, the caller's own, when it was named without it;
     * - else it is kept as named.
     *
     * The one rule of the write side's admission (`CallerAdmission`) and the read side's (`QueryTargets`).
     */
    fun targetOf(caller: Caller, target: TargetScope?): TargetScope? = target?.let {
        when {
            it in reservedTargets -> it
            it.elsewhereFor(caller) == null -> null
            it.tenantId == null && reserves(caller, it) -> TargetScope.of(caller.tenantId, it.scope)
            else -> it
        }
    }

    /**
     * Whether [target], which [caller] names, is one this service reserves ([reservedTargets]), by the one rule that
     * matches a reserved target ([ReservedTargets.reserves], #7564): whether or not its tenant, the caller's own,
     * travelled with it.
     *
     * It knows no type, and opens none by itself: it admits where a call acts (a service route's, before its handler
     * reads or sends anything) and which targets a caller may name at all. Each read of a type and each command is then
     * held to the four-argument [reserves], which asks the type's ownership and the tenant the caller came from.
     */
    fun reserves(caller: Caller, target: TargetScope): Boolean =
        reservedTargets.isNotEmpty() && ReservedTargets(reservedTargets).reserves(caller, target)

    /**
     * Whether [target], which [caller] names, opens a type of [ownership] to a caller of the tenant [originTenantId]
     * (#8059, #8454): it is reserved ([reserves]), and, for a type that belongs to its tenant ([Ownership.TENANT]),
     * names no tenant but [originTenantId]. Such a type checks no owner, so the owner a reserved target names would
     * restrict nothing in another tenant: it would open the whole of that tenant to any caller. A tenant-less target is
     * the caller's own tenant. The one rule of a reserved target on a type, which the read side's admission
     * (`QueryTargets`, every typed read and its recheck) and the write side's (`CallerAdmission`, every command) ask.
     *
     * [originTenantId] is the tenant of the caller as its entry authenticated it, before it acted in the target; null
     * when it is not known, which opens no type of its tenant in a target naming a tenant.
     */
    fun reserves(caller: Caller, target: TargetScope, ownership: Ownership, originTenantId: String?): Boolean =
        reserves(caller, target) && opens(target, ownership, originTenantId)

    /** This policy with [targets] reserved too ([reservedTargets]); itself when there are none. */
    fun withReserved(targets: Collection<TargetScope>): TenantPolicy {
        if (targets.isEmpty()) {
            return this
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
         * Whether [target], once admitted, opens a type of [ownership] to a caller of the tenant [originTenantId], that
         * may not act across scopes (#8059, #8454): a type that belongs to its tenant ([Ownership.TENANT]) only in no
         * tenant but [originTenantId], since it checks no owner; any other type. The half of [reserves] of a type that
         * the reservation of [target] does not decide: an entry that admitted the target with no type (a service
         * route's call, `QueryTargets.acting`) asks it of each read of the call in process, whatever policy admitted
         * it. A null [originTenantId], one not known, opens no such type in a target naming a tenant.
         */
        @JvmStatic
        fun opens(target: TargetScope, ownership: Ownership, originTenantId: String?): Boolean =
            ownership != Ownership.TENANT || target.tenantId == null || target.tenantId == originTenantId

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
