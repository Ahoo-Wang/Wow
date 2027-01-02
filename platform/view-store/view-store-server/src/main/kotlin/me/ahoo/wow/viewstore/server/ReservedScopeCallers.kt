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

import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.spring.boot.security.DecoratingCallerResolver
import org.springframework.web.reactive.function.server.ServerRequest

/**
 * The view store's reserved owners behind another resolver, CoSec's or the host's development callers': a caller whose
 * `Wow-Scope` names the owner `(shared)`, or the tenant `(platform)` with the owner `(system)`,
 * acts as that owner ([ViewStoreRoles.reservedTarget]), as 9.x had it from the path `…/owner/(shared)/…`. It asks the
 * one rule admission decides with ([me.ahoo.wow.api.caller.ReservedTargets.reserves], #7564), preserving the caller's
 * own `spaceId` when confined to a space (#9307), so a target it does not make the caller's own is one admission takes
 * as it is.
 *
 * Naming the target is the service's reserved targets' to grant ([ViewStoreRoles.RESERVED], declared in
 * [ViewStoreConfiguration]): admission and the reads take it from any caller [decorated] gives, which then reaches
 * nothing else (#7333). What this resolver still does is the owner: it makes the reserved owner the caller's own
 * scope, since the preferences are found by their caller's own owner ([PreferencesTarget], and the rule in
 * [ViewStoreAuthorizer] that writes them in the caller's own scope alone), so a write of the shared preferences finds
 * the shared ones. It never touches [Caller.crossScope] nor the caller's tenant: the tenant stays the caller's, which
 * the edge's platform roles and the kernel's backstop read (#7346). The [ViewStoreAuthorizer] decides who writes, by the
 * roles [decorated] gave. Any other `Wow-Scope` is left to [decorated] and admission: a user does not act as another.
 */
class ReservedScopeCallers(override val decorated: CallerResolver) : DecoratingCallerResolver {
    override suspend fun resolve(request: ServerRequest): Caller? {
        val caller = decorated.resolve(request) ?: return null
        // Its lines are one dictionary, as the routes read them.
        val scope = request.headers().header(WowHeaders.SCOPE).takeIf { it.isNotEmpty() }?.joinToString(", ")
        val reserved = ViewStoreRoles.reservedTarget(scope, caller) ?: return caller
        return Caller.of(
            tenantId = caller.tenantId,
            scope = reserved.scopeFor(caller.scope),
            subject = caller.subject,
            crossScope = caller.crossScope,
            attributes = caller.attributes,
            service = caller.service,
            roles = caller.roles,
        )
    }
}
