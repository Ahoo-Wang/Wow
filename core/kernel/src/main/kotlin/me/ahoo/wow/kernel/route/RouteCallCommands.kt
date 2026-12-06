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

package me.ahoo.wow.kernel.route

import kotlinx.coroutines.flow.Flow
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.result.CommandResult

/**
 * [client], the node's client of the call's [caller], sending each request in [target] for what the request leaves
 * out: its tenant, else the target's, and its scope, else the target's. So a request that names no target acts
 * where the call acts, and one that names only a tenant keeps the call's scope, as a request keeps its sender's own.
 * A request that names only its caller's own tenant writes no tenant beside the call's scope the call did not write
 * there itself (#7564): it acts in the call's scope with the tenant the call names beside it, if it is that tenant,
 * else with none written (the caller's own), as the request alone names no target.
 *
 * The target is [caller]'s alone: admission let that caller name it, for this call, and no other caller. A client of
 * the same caller ([of]) is this one, and a client of another is the node's client of it, in its own tenant and
 * scope, as [CommandClient.of] gives one everywhere else.
 *
 * The one rule of a call's commands, which the edge gives a handler and the test DSL's call gives it too: built by
 * [Companion.of].
 */
@InternalWowApi
class RouteCallCommands private constructor(
    private val client: CommandClient,
    private val caller: Caller,
    private val target: TargetScope,
) : CommandClient {
    @InternalWowApi
    companion object {
        /**
         * The commands of a call of [caller] over [client]: [client]'s client of [caller], sending in [target] for what
         * a request leaves out when the call acts in one, and as it is when the call acts in the caller's own scope.
         */
        fun of(client: CommandClient, caller: Caller, target: TargetScope?): CommandClient {
            val sender = client.of(caller)
            return target?.let { RouteCallCommands(sender, caller, it) } ?: sender
        }
    }

    override fun of(caller: Caller): CommandClient = if (caller == this.caller) this else client.of(caller)

    override suspend fun send(request: CommandRequest<*>): CommandResult = client.send(inTarget(request))

    override suspend fun wait(request: CommandRequest<*>): CommandResult = client.wait(inTarget(request))

    override fun stream(request: CommandRequest<*>): Flow<CommandResult> = client.stream(inTarget(request))

    private fun inTarget(request: CommandRequest<*>): CommandRequest<*> {
        val own = request.targetScope
        // A request naming its caller's own tenant alone (#7564): its tenant is written beside the call's scope only
        // where the call wrote that tenant there itself, so it is answered as the call's own target is.
        val ownTenantAlone = own != null && own.scope == null && own.tenantId == caller.tenantId
        val tenantId = if (ownTenantAlone) {
            target.tenantId?.takeIf { it == caller.tenantId }
        } else {
            own?.tenantId ?: target.tenantId
        }
        val scope = own?.scope ?: target.scope
        return request.toBuilder().targetScope(TargetScope.of(tenantId, scope)).build()
    }
}
