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
package me.ahoo.wow.runtime.admission

import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.kernel.AggregateIds
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.kernel.RetryCheckUnknownException
import me.ahoo.wow.kernel.isDerived
import me.ahoo.wow.runtime.wait.KnownAnswer
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.spi.log.EventStreamRecord

/**
 * Whether the server itself made this command and no caller is in it: one a saga or a timer derived, or a service's own
 * call. Admission looks the request of such a command up before it refuses it for its form (#11059): a release that
 * tightened a schema or a limit, or dropped the type, does not undo what an earlier attempt committed. Nobody learns
 * what they may not: the kernel answers a derived command's duplicate whatever its scope. Of a command that carries a
 * caller, whoever wrote it, nothing is looked up.
 */
internal val Command<*>.isTheServersOwn: Boolean get() = isDerived && caller == null

/**
 * Whether a log can hold a stream of [requestId] on [ref]: not under an id with a NUL or an unpaired surrogate, which a
 * store refuses as a key. Looking one up would fail, and retry, then park, a command that is cleanly refused.
 */
internal fun findable(ref: AggregateRef, requestId: String): Boolean =
    listOf(requestId, ref.id, ref.tenantId).none { '\u0000' in it || AggregateIds.hasLoneSurrogate(it) }

/**
 * Where an append of a command to [ref] in [scope] met its request key: [ref], or, when it names no aggregate of a type
 * whose id is its owner's, that owner's, whether or not admission takes the id by now.
 */
internal fun AggregateModel<*>.keyRefOf(ref: AggregateRef, scope: Scope): AggregateRef {
    val owner = scope.ownerId?.takeIf { !ref.isAssigned && idSource == AggregateIdSource.OWNER && it.isNotBlank() }
    return if (owner == null) ref else ref.type.ref(ref.tenantId, owner)
}

/** What a command whose body this node does not read is, when its request was used before. */
internal sealed interface UnreadRetry {
    /** The retry of a request that committed: [command], without its body, is answered [known] and never runs. */
    class Answered(val command: Command<*>, val known: KnownAnswer) : UnreadRetry

    /** An attempt of a request that was voided, refused with [error]. */
    class Voided(val error: ErrorInfo) : UnreadRetry
}

/**
 * [command], of [model], answered by [held], the stream its request committed; null when it is no retry of it: [held] is
 * on another aggregate, or another command's. [command] has no body to read, and takes [held]'s aggregate when it names
 * none.
 *
 * [me.ahoo.wow.kernel.Kernel.answerOf] takes a command for the one [held] records, so its type is compared here: by
 * [type]'s names, now or before; by the [names] it was sent under when [model] has no such command. When [model] has
 * neither, they may be one command under two of its names: whether it committed is not known, and that is thrown.
 */
internal suspend fun WaitCoordinator.unreadRetryOf(
    model: AggregateModel<*>,
    type: CommandType?,
    names: Set<String>,
    command: Command<*>,
    held: EventStreamRecord,
): UnreadRetry.Answered? {
    val retry = if (command.ref.isAssigned) command else command.copyWith(ref = held.ref, assigned = true)
    val outcome = executor.answerOf(model, retry, held) ?: return null
    val committed = model.findCommandType(held.commandType)
    if (!(type?.isNamed(held.commandType) ?: (held.commandType in names))) {
        if (type != null || committed != null) return null
        val gone = "${model.type} has neither ${names.first()} nor ${held.commandType}, which committed its request."
        throw RetryCheckUnknownException(IllegalStateException(gone))
    }
    val function = committed?.let { functionOf(model.type, it) } ?: FunctionInfo(
        FunctionKind.COMMAND,
        model.type.context,
        model.type.name,
        held.commandType.substringAfterLast('.').ifBlank { held.commandType },
    )
    return UnreadRetry.Answered(retry, KnownAnswer(outcome, function))
}
