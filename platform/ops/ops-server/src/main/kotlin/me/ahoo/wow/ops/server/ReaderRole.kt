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

package me.ahoo.wow.ops.server

import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.query.policy.ReadAction
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.runtime.admission.RouteAction
import me.ahoo.wow.runtime.admission.ServiceRouteAuthorizer
import me.ahoo.wow.spi.auth.Authorization

/**
 * Who reads the ops service's aggregates (parked entries, topology, and any other aggregate this service serves): a
 * caller with one of [OpsRoles.READERS] reads them, and any other caller's read of them, a query of any model, a state
 * read or a trace, is refused as `wow.auth.forbidden`, before anything is read; trusted in-process code, which reads
 * with no caller, is not asked. Every aggregate this service serves is in the platform's tenant, `(platform)`, whose
 * callers alone hold the roles ([OpsRoles.PLATFORM]).
 *
 * Each ops aggregate is a resource of that tenant (`Ownership.TENANT`): no caller's owner restricts its reads, and the
 * type's fixed tenant narrows every caller's read to it, whatever the caller's own tenant, so the default rule lets
 * every signed-in caller read them all, an owner-level one (a principal with no ops role) as a tenant-level one. The
 * roles, which only a caller of `(platform)` holds, are what keeps them to the operators and viewers: who reads, not
 * which rows. So this decides every read, whether or not CoSec decides the commands (#7510).
 */
class ReaderRole : ReadAuthorizer {
    override suspend fun authorize(caller: Caller, read: ReadAction): Authorization =
        if (caller.roles?.any { it in OpsRoles.READERS } == true) {
            Authorization.Allowed
        } else {
            Authorization.Denied.of(
                "${caller.subject ?: "An anonymous caller"} may not read ${read.ref}: it needs ${OpsRoles.VIEWER} " +
                    "or ${OpsRoles.OPERATOR}.",
            )
        }
}

/**
 * Who calls the service routes this service serves, whatever their context: the ops context's own (such as
 * `GET /ops/topology-reads`) and the framework's (`GET /wow/ops/subscriptions`, whose context is `wow`). It takes the
 * same [OpsRoles.READERS] as [ReaderRole], decided whether or not CoSec decides the requests: every one of them reads
 * what concerns the platform, so a caller that acts across scopes with no ops role is refused too.
 */
class OpsRouteAuthorizer : ServiceRouteAuthorizer {
    override suspend fun authorize(caller: Caller, action: RouteAction): Authorization =
        if (caller.roles?.any { it in OpsRoles.READERS } == true) {
            Authorization.Allowed
        } else {
            Authorization.Denied.of(
                "${caller.subject ?: "An anonymous caller"} may not call ${action.context}.${action.name}: it needs " +
                    "${OpsRoles.VIEWER} or ${OpsRoles.OPERATOR}.",
            )
        }
}
