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

package me.ahoo.wow.api.caller

import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * The targets a service reserves (#7333): those any caller its resolver gives may name in `Wow-Scope` beyond its own
 * scope, such as the view store's owner `(shared)` of the caller's tenant and owner `(system)` of the tenant
 * `(platform)`. A service declares them in code, as a bean, which the host unites into the tenant policy every node of
 * the service applies alike.
 *
 * What a reserved target grants, and nothing more:
 * - Any caller the resolver gives may name it, the anonymous caller of a development node included: admission and the
 *   reads take a request naming it ([reserves]) as they take a cross-scope caller's ([Caller.crossScope]).
 * - It gives no reach: only [Caller.crossScope] reaches every tenant (an operator's routes: the parked entries, the
 *   subscriptions), so a caller that names one is answered there as any caller of its own tenant.
 * - It gives no other target: another scope still takes [Caller.crossScope].
 * - One that names another tenant than the caller's opens none of that tenant's aggregates that belong to their tenant
 *   (`Ownership.TENANT`), which check no owner, so the owner it names would restrict nothing there: their reads and
 *   their commands are refused as for a target the caller may not name (#8059, #8454).
 * - Who may write there is the authorizer's to decide, and who is let in at all the resolver's.
 *
 * Experimental: it may change within 10.x. Fields may be added: construct one with [of]; the constructor is internal
 * to Wow.
 */
@ExperimentalWowApi
class ReservedTargets @InternalWowApi constructor(val targets: Set<TargetScope>) {
    /**
     * Whether [target], as [caller] names it, is one of these reserved targets (#7564): the one rule that matches a
     * reserved target, which admission, the reads and a resolver that acts on one (the view store's) ask, so that one
     * written form gets one answer on every path.
     * - A target named exactly as one of [targets] is reserved, whoever names it.
     * - A target without a tenant is read with the caller's tenant.
     * - A target with the caller's own tenant is read without it.
     * - A target of another tenant, or without a scope, is reserved only as it is named.
     *
     * A target that is the caller's own tenant and scope, written otherwise than exactly as reserved, is the caller's
     * own request: admission does not ask this of it.
     */
    fun reserves(caller: Caller, target: TargetScope): Boolean {
        if (target in targets) {
            return true
        }
        val scope = target.scope ?: return false
        return when (target.tenantId) {
            null -> TargetScope.of(caller.tenantId, scope) in targets
            caller.tenantId -> TargetScope.of(scope = scope) in targets
            else -> false
        }
    }

    override fun equals(other: Any?): Boolean = this === other || other is ReservedTargets && targets == other.targets

    override fun hashCode(): Int = targets.hashCode()

    override fun toString(): String = "ReservedTargets(targets=$targets)"

    companion object {
        /** The reserved [targets]. */
        @JvmStatic
        fun of(vararg targets: TargetScope): ReservedTargets = ReservedTargets(targets.toSet())

        /** The reserved [targets]. */
        @JvmStatic
        fun of(targets: Collection<TargetScope>): ReservedTargets = ReservedTargets(targets.toSet())
    }
}
