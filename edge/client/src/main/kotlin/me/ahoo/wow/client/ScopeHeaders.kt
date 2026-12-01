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
 * the target's own, else this caller's, each member the caller has, beside the tenant the target names. A node of this
 * release reads a tenant alone as the caller's own scope, and one of the release before as no owner and no space, so
 * the client writes the caller's scope out and both read the same one; a caller with no owner and no space writes the
 * tenant alone, which both read as that. Null for no target, or one that names nothing: the request carries no header.
 */
internal fun Caller.scopeHeaderOf(target: TargetScope?): String? {
    if (target == null || target.tenantId == null && target.scope == null) {
        return null
    }
    val scope = target.scope ?: scope.takeUnless { it == Scope.NONE }
    return ScopeHeader.format(TargetScope.of(target.tenantId, scope))
}
