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
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.spi.call.RouteCallRequest
import me.ahoo.wow.spi.call.RouteCallRequests

/**
 * [client], the node's client of the call's [caller], sending each request in [target] for what the request leaves
 * out: its tenant, else the target's, and its scope, else the target's. So a request that names no target acts
 * where the call acts, and one that names only a tenant keeps the call's scope, as a request keeps its sender's own.
 * A request that names only its caller's own tenant (#7564) acts in the call's scope with the tenant the call's target
 * holds beside it, if it is that tenant, else with none written, so in the caller's own tenant either way, as on
 * `main`, even in a call of another tenant. With no [target], a request is sent as it is.
 *
 * The target is [caller]'s alone: admission let that caller name it, for this call, and no other caller. A client of
 * the same caller ([of]) is this one, and a client of another is the node's client of it, in its own tenant and
 * scope, as [CommandClient.of] gives one everywhere else: its requests still take the call's request ids.
 *
 * A request with no request id of its own takes the next of the call's [requests] (#8973), whichever caller it is sent
 * as: the call's id, so a route called again under the same request id sends the same commands under the same ids. That
 * holds only while each request names the aggregate it named in the first call, or again names none, and sends the same
 * command type; otherwise the retry takes another id and commits on two aggregates, or on one aggregate twice
 * ([RouteCallRequests], #10899). A client of Wow's takes the id ([me.ahoo.wow.spi.call.requestIdOf]); a client of the
 * application's own takes it only through one of Wow's.
 *
 * The one rule of a call's commands, which the edge gives a handler and the test DSL's call gives it too: built by
 * [Companion.of] with the call's [requests].
 */
@InternalWowApi
class RouteCallCommands private constructor(
    private val client: CommandClient,
    private val caller: Caller,
    private val target: TargetScope?,
    private val requests: RouteCallRequests?,
) : CommandClient {
    @InternalWowApi
    companion object {
        /**
         * The commands of a call of [caller] over [client]: [client]'s client of [caller], sending in [target] for what
         * a request leaves out when the call acts in one, and as it is when the call acts in the caller's own scope.
         * Its requests take no request id of the call's: a call that has one gives it to the other [of].
         */
        fun of(client: CommandClient, caller: Caller, target: TargetScope?): CommandClient {
            val sender = client.of(caller)
            return target?.let { RouteCallCommands(sender, caller, it, requests = null) } ?: sender
        }

        /**
         * The commands of a call of [caller] over [client], as [of] gives them, a request with no request id of its own
         * taking the next of the call's [requests] (#8973). [requests] is the call's, one for all its commands: each
         * takes its index there, however many times the handler asks the call for its commands.
         */
        fun of(
            client: CommandClient,
            caller: Caller,
            target: TargetScope?,
            requests: RouteCallRequests,
        ): CommandClient = RouteCallCommands(client.of(caller), caller, target, requests)
    }

    override fun of(caller: Caller): CommandClient = when {
        caller == this.caller -> this
        // Another caller sends in its own tenant and scope, the call's request ids still the call's.
        requests != null -> RouteCallCommands(client.of(caller), caller, target = null, requests)
        else -> client.of(caller)
    }

    override suspend fun send(request: CommandRequest<*>): CommandResult =
        derived(request) { client.send(inTarget(request)) }

    override suspend fun wait(request: CommandRequest<*>): CommandResult =
        derived(request) { client.wait(inTarget(request)) }

    override fun stream(request: CommandRequest<*>): Flow<CommandResult> {
        val sent = client.stream(inTarget(request))
        val derived = requestId(request) ?: return sent
        // Each collection sends the request again, under the same id, taken once by that collection.
        return flow { emitAll(sent.flowOn(RouteCallRequest(derived))) }
    }

    /** [send] in a context giving [request] the call's next request id, when it takes one. */
    private suspend fun derived(request: CommandRequest<*>, send: suspend () -> CommandResult): CommandResult {
        val derived = requestId(request) ?: return send()
        return withContext(RouteCallRequest(derived)) { send() }
    }

    /** The call's next request id for [request], when it names none of its own and the call derives one. */
    private fun requestId(request: CommandRequest<*>): String? =
        if (request.requestId == null) requests?.next(request) else null

    override fun toString(): String = "RouteCallCommands($client)"

    private fun inTarget(request: CommandRequest<*>): CommandRequest<*> {
        val target = target ?: return request
        val own = request.targetScope
        // A request naming its caller's own tenant alone (#7564): its tenant is written beside the call's scope only
        // where the call's target holds that tenant there, so it is answered as the call's own target is.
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
