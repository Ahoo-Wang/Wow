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

package me.ahoo.wow.client

import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.wire.ScopeHeader

/**
 * The `Wow-Scope` the HTTP clients write for [target], a request of this caller (#7498): the scope the request acts in,
 * the target's own, else this caller's, each member the caller has, beside the tenant the target names. A target of
 * this caller's own tenant alone names nothing: the request carries no header, as it does for no target. Beside a scope
 * the tenant stays named, as admission reads a target (a whole equal target is none), so a reserved target of this
 * caller's own tenant stays the one reserved. The command client drops its caller's own tenant even beside a scope
 * ([me.ahoo.wow.api.client.targetTenantOf], #7564) before it asks here.
 *
 * The caller is the one the client was given. In user mode it only chooses the credential to forward: the node resolves
 * its own caller from that credential, whose scope may not be this caller's, so a target of this caller's own tenant
 * alone is not written out in this caller's scope, which the node's caller may not name.
 * A node of this release reads a tenant alone as its caller's own scope, and one of the release before as no owner and
 * no space: written out, both read the same scope where the client's caller is the one the node resolves. A client
 * given none ([me.ahoo.wow.api.caller.Caller.ANONYMOUS], no owner and no space) writes the tenant alone, which the two
 * read apart, as they read the TypeScript client's. An id outside printable ASCII is written as a Display String,
 * which a node of the release before refuses.
 */
internal fun Caller.scopeHeaderOf(target: TargetScope?): String? {
    val named = target?.scope
    val tenant = target?.tenantId?.takeUnless { it == tenantId && named == null }
    if (tenant == null && named == null) {
        return null
    }
    val scope = named ?: scope.takeUnless { it == Scope.NONE }
    return ScopeHeader.format(TargetScope.of(tenant, scope))
}
