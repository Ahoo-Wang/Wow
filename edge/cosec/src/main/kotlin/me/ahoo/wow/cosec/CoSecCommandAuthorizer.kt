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

package me.ahoo.wow.cosec

import me.ahoo.cosec.runtime.AuthorizationChecker
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.runtime.admission.Authorization
import me.ahoo.wow.runtime.admission.CommandAction
import me.ahoo.wow.runtime.admission.CommandAuthorizer

/**
 * Authorizes a command with CoSec's documents, as its caller: the command is the action
 * `<context>:<command>` on the resource `<aggregate>/<id>` ([CoSecActions]), the name CoSec's route map gives its
 * HTTP route, so one policy guards both. CoSec's [checker] evaluates it for the principal and scope of the request
 * the caller comes from ([CoSecRequest]); a command it does not permit is denied.
 *
 * A request-less caller gets no objection: a saga's, a timer's, a compensation's or a scheduled job's command, which
 * carries the scope and operator of the root command its own service admitted, and the service's own call on the
 * internal port, a saga's or one a service makes as itself. CoSec has no request of theirs to evaluate, and the
 * node's other authorizers still apply. A caller CoSec cannot evaluate is denied, the operational commands included: a
 * caller of a request that is not the principal CoSec authenticated for it (one an application's `CallerResolver`
 * mapped to another subject or tenant, or the anonymous one), and a caller a calling service vouches for in a
 * service-mode request ([CommandAction.vouched], #7692), whose credential this node never saw. On the public port
 * CoSec's pipeline has already decided the command's route by the same action, so the host leaves this authorizer off
 * unless `wow.cosec.authorizer.enabled` asks for it. It decides Wow's operational commands ([decidesOperational]): a
 * policy grants their actions to the operators.
 */
@ExperimentalWowApi
class CoSecCommandAuthorizer(
    private val checker: AuthorizationChecker,
    private val defaultTenant: String = Caller.DEFAULT_TENANT,
) : CommandAuthorizer {
    /** CoSec's policies decide Wow's operational commands as they decide any action. */
    override val decidesOperational: Boolean get() = true

    override suspend fun authorize(caller: Caller, action: CommandAction): Authorization {
        val name = CoSecActions.command(action)
        val resource = CoSecActions.resource(action)
        val security = when (val request = CoSecRequest.of(caller, action.vouched, defaultTenant)) {
            CoSecRequest.RequestLess -> return Authorization.Allowed
            is CoSecRequest.Foreign -> return request.denied(name, resource)
            is CoSecRequest.Of -> request.security
        }
        return if (checker.check(security, name, resource)) {
            Authorization.Allowed
        } else {
            Authorization.Denied("CoSec does not permit $name on $resource.")
        }
    }
}
