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

package me.ahoo.wow.viewstore.server

import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.PlatformRoles
import me.ahoo.wow.api.caller.ReservedTargets
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.wire.ScopeHeader
import me.ahoo.wow.viewstore.api.ViewStoreContext

/**
 * The view store's roles, which a caller lists in its `Caller.roles` (from the identity the CoSec gateway
 * forwards, or the `Wow-Roles` header in development), and its reserved owners, which a caller acts as by naming them
 * in `Wow-Scope` ([ReservedScopeCallers]).
 */
object ViewStoreRoles {
    /** The role that writes the owner `(shared)`'s views and preferences and the tenant's dataset wording. */
    const val SHARED_WRITER: String = "view-store.shared-writer"

    /**
     * The role that writes the stored system views, under the tenant `(platform)`: a platform role ([PLATFORM]), which
     * counts only for a caller of that tenant (#7346).
     */
    const val SYSTEM_WRITER: String = "view-store.system-writer"

    /**
     * The view store's platform roles: [SYSTEM_WRITER] alone, which writes what every tenant reads. [SHARED_WRITER] is a
     * tenant's own role: it writes its tenant's shared views.
     */
    @JvmField
    val PLATFORM: PlatformRoles = PlatformRoles.of(SYSTEM_WRITER)

    /** The `Wow-Scope` of the shared views and of the stored system views. */
    val SHARED: TargetScope = TargetScope.of(scope = Scope(ownerId = ViewStoreContext.SHARED_OWNER_ID))
    val SYSTEM: TargetScope =
        TargetScope.of(ViewStoreContext.SYSTEM_TENANT_ID, Scope(ownerId = ViewStoreContext.SYSTEM_OWNER_ID))

    /** The view store's reserved targets, which any caller names ([ReservedScopeCallers], #7333). */
    val RESERVED: Set<TargetScope> = setOf(SHARED, SYSTEM)

    /** [RESERVED] as the service declares them to the host, and as the one rule matches them ([reservedTarget]). */
    @OptIn(ExperimentalWowApi::class)
    internal val RESERVED_TARGETS: ReservedTargets = ReservedTargets.of(RESERVED)

    /**
     * The reserved scope [value] names for [caller], when it names one, by the rule admission decides it with
     * ([ReservedTargets.reserves], #7564, #9307): the owner `(shared)` (in [caller]'s own space when it is a
     * non-cross-scope caller confined to one, matching admission's space-preservation rule so `spaceId` is never
     * cleared to `null`) or, for a caller of the tenant `(platform)`, the owner `(system)`, whether or not the header
     * writes the tenant that is the caller's own; the tenant `(platform)` with the owner `(system)` from any caller.
     * Null for no header, one that does not parse (admission answers it) and any other.
     */
    @OptIn(ExperimentalWowApi::class)
    internal fun reservedTarget(value: String?, caller: Caller): TargetScope? {
        val target = value?.let { runCatching { ScopeHeader.parse(it) }.getOrNull() } ?: return null
        if (!RESERVED_TARGETS.reserves(caller, target)) {
            return null
        }
        return preserveSpace(caller, target)
    }

    /**
     * Matches `ReservedTargets.scopeFor`: preserves [caller]'s own non-null `spaceId` only for a non-cross-scope
     * caller naming a same-tenant reserved target declared without a tenant or fixed space (such as `(shared)`).
     * Cross-scope callers, unspaced callers, targets that already name a space, and explicitly tenanted targets
     * (`(platform)/(system)`) keep [target] unchanged (#9307).
     */
    private fun preserveSpace(caller: Caller, target: TargetScope): TargetScope {
        val ownSpace = caller.scope.spaceId ?: return target
        if (caller.crossScope) {
            return target
        }
        val scope = target.scope?.takeIf { it.spaceId == null } ?: return target
        val sameTenant = target.tenantId == null || target.tenantId == caller.tenantId
        if (!sameTenant || TargetScope.of(scope = Scope(ownerId = scope.ownerId)) !in RESERVED) {
            return target
        }
        return TargetScope.of(target.tenantId, Scope(ownerId = scope.ownerId, spaceId = ownSpace))
    }
}
