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

@file:JvmName("CommandClients")

package me.ahoo.wow.api.client

import kotlinx.coroutines.flow.Flow
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.decide.requireUse
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.wire.WaitHeader

/**
 * Sends [command] to the aggregate [aggregateId] names (none for a creation), with the fields [block] sets, its type
 * derived from its class unless the block sets it: [CommandClient.send] of [command]'s [toCommandRequest].
 */
suspend fun <C : Any> CommandClient.send(
    command: C,
    aggregateId: String? = null,
    block: CommandRequest.Builder<C>.() -> Unit = {},
): CommandResult = send(command.toCommandRequest(aggregateId, block))

/** Sends [command] to the aggregate the ref [to] names, with the fields [block] sets; see [send] of an id. */
suspend fun <C : Any> CommandClient.send(
    command: C,
    to: AggregateRef,
    block: CommandRequest.Builder<C>.() -> Unit = {},
): CommandResult = send(command.toCommandRequest(to, block))

/**
 * Sends [command] to the aggregate [aggregateId] names, with the fields [block] sets (`wait(plan)` among them), and
 * waits for its result: [CommandClient.wait] of [command]'s [toCommandRequest].
 */
suspend fun <C : Any> CommandClient.wait(
    command: C,
    aggregateId: String? = null,
    block: CommandRequest.Builder<C>.() -> Unit = {},
): CommandResult = wait(command.toCommandRequest(aggregateId, block))

/** Sends [command] to the aggregate the ref [to] names and waits for its result; see [wait] of an id. */
suspend fun <C : Any> CommandClient.wait(
    command: C,
    to: AggregateRef,
    block: CommandRequest.Builder<C>.() -> Unit = {},
): CommandResult = wait(command.toCommandRequest(to, block))

/**
 * The results of [command] sent to the aggregate [aggregateId] names, with the fields [block] sets:
 * [CommandClient.stream] of [command]'s [toCommandRequest].
 */
fun <C : Any> CommandClient.stream(
    command: C,
    aggregateId: String? = null,
    block: CommandRequest.Builder<C>.() -> Unit = {},
): Flow<CommandResult> = stream(command.toCommandRequest(aggregateId, block))

/** The results of [command] sent to the aggregate the ref [to] names; see [stream] of an id. */
fun <C : Any> CommandClient.stream(
    command: C,
    to: AggregateRef,
    block: CommandRequest.Builder<C>.() -> Unit = {},
): Flow<CommandResult> = stream(command.toCommandRequest(to, block))

/**
 * The aggregate type of [request]: its own, else the one [candidates] (the types that decide its command's class, as
 * the client knows them) holds. A lifecycle command, which every type takes, none or several fail, saying to set the
 * request's type. Wow's clients' rule.
 */
@InternalWowApi
fun typeOf(request: CommandRequest<*>, candidates: (Class<*>) -> List<AggregateType>): AggregateType {
    request.type?.let { return it }
    val command = request.command.javaClass
    requireUse(Lifecycle.nameOf(command) == null) {
        "${command.simpleName} is a lifecycle command every aggregate takes: set CommandRequest.type."
    }
    val types = candidates(command).distinct()
    return types.singleOrNull() ?: throw Misuse.Argument(
        if (types.isEmpty()) {
            "${command.name} is decided by no aggregate the client knows (a context of the service, or a peer whose " +
                "api module is on the class path): set CommandRequest.type."
        } else {
            "${command.name} is decided by several aggregates, ${types.joinToString()}: set CommandRequest.type."
        },
    )
}

/**
 * [request], which [CommandClient.send] sends: it answers on acceptance, so a request that waits for more, a wait plan
 * other than ACCEPTED, fails before anything is sent rather than be answered sooner than it asks. Wow's clients' rule.
 */
@InternalWowApi
fun sendable(request: CommandRequest<*>): CommandRequest<*> = request.also {
    val wait = request.wait ?: return@also
    requireUse(wait.hops.size == 1 && wait.hops.single().stage == Stage.ACCEPTED) {
        "send answers on acceptance: use wait() for the plan ${WaitHeader.format(wait)}."
    }
}

/**
 * The first hop of [wait] past the commit of a command of the aggregate type [type], which another service serves: a
 * HANDLED hop, or one in a context other than the command's; null when it has none. Neither that service's command
 * topic nor its internal port answers later than the commit, so a plan with such a hop is refused
 * ([me.ahoo.wow.api.result.FrameworkCodes.WAIT_INVALID]) before the command is sent, never swapped for a shorter wait.
 * No plan and [WaitPlan.DEFAULT], the plan of a caller that asked for none, have none: that command is answered at its
 * commit. The rule of the command topic and of Wow's client in service mode.
 */
@InternalWowApi
fun hopPastCommit(type: AggregateType, wait: WaitPlan?): Hop? {
    if (wait == null || wait.isDefault) return null
    return wait.hops.firstOrNull { hop ->
        hop.stage == Stage.HANDLED || hop.context != null && hop.context != type.context
    }
}

/**
 * The tenant [request] targets, as [callerTenant] sends it: its target tenant, unless it is the caller's own and the
 * target names no scope, which changes nothing. Beside a scope the caller's own tenant stays named, as admission reads a
 * target (`TenantPolicy.tenantOf`) and as the HTTP clients write `Wow-Scope` (#7564). Wow's clients' rule.
 */
@InternalWowApi
fun targetTenantOf(request: CommandRequest<*>, callerTenant: String): String? {
    val target = request.targetScope ?: return null
    return target.tenantId?.takeUnless { it == callerTenant && target.scope == null }
}
