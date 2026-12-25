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

package me.ahoo.wow.kernel

import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.lifecycle.RestoreAggregate
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.spi.log.EventStreamRecord
import java.time.Instant

// The kernel's answers that need nothing but the command and what the log holds: its refusals before and after
// deciding and its answers to a request already committed.

/**
 * Refuses [command] before deciding when the aggregate as [loaded] cannot take it, checked in this order: it does not
 * exist and the command does not create it; the command's caller may not change it ([reach]); it is deleted and the
 * command neither restores it nor is decided on a deleted aggregate ([DecideFunction.onDeleted], which includes
 * `CancelSchedule`); it exists and the
 * command must create it; it is not at the expected version.
 *
 * An aggregate the caller may not change is answered as one that does not exist, with the same code and message, as
 * a read of it is, unless the caller may read it: the caller learns nothing of it, neither that it exists, nor whether
 * it is deleted, nor its version. One the caller may read but not change is [FrameworkCodes.AGGREGATE_FORBIDDEN], and
 * so is one a command that may create the aggregate names: whether such a command succeeds already tells whether the
 * aggregate exists, so not found would be false and hide nothing. Whether the caller may read it is evaluated only to
 * choose the answer.
 */
@Suppress("CyclomaticComplexMethod") // One branch per refusal, in their order.
internal fun admissible(
    decider: DecideFunction<*>,
    command: Command<*>,
    loaded: CachedState,
    reach: CommandReach,
): CommandOutcome? {
    val version = loaded.version
    return when {
        version == 0 && decider.creation == Creation.NONE -> notFound(command)

        version > 0 && !reach.writes(loaded) ->
            if (decider.creation == Creation.NONE && !reach.reads(loaded)) notFound(command) else forbidden(command)

        loaded.deleted && !decider.onDeleted && command.body !is RestoreAggregate ->
            rejected(FrameworkCodes.AGGREGATE_DELETED, "${command.ref} is deleted.")

        version > 0 && decider.creation == Creation.REQUIRED ->
            rejected(FrameworkCodes.AGGREGATE_EXISTS, "${command.ref} already exists.")

        command.expectedVersion != null && command.expectedVersion != version ->
            rejected(
                FrameworkCodes.AGGREGATE_VERSION_MISMATCH,
                "${command.ref} is at version $version, not ${command.expectedVersion}.",
            )

        else -> null
    }
}

/**
 * Why [attempt] of [command] cannot be written at the time its command declares (`@OccurredAt`): one before the
 * epoch, or one the node's clock has not reached when the attempt opens ([AttemptScope.writtenAt]); null when it
 * declares none, or one that has come.
 */
internal fun unwritable(command: Command<*>, attempt: AttemptScope): CommandOutcome? {
    if (!attempt.declaresTime) return null
    val writtenAt = attempt.writtenAt
    val declared = attempt.now
    val name = command.body.javaClass.simpleName
    return when {
        declared < 0 -> rejected(
            FrameworkCodes.COMMAND_INVALID,
            "$name declares it occurred at $declared, which is no epoch millisecond.",
        )

        declared > writtenAt -> rejected(
            FrameworkCodes.COMMAND_INVALID,
            "$name declares it occurred at ${Instant.ofEpochMilli(declared)} ($declared), after now " +
                "(${Instant.ofEpochMilli(writtenAt)}): a time the node's clock has not reached.",
        )

        else -> null
    }
}

/**
 * Answers [command], whose request id [existing] already committed: a retry gets that stream back, before the
 * aggregate is loaded and without deciding again.
 *
 * A retry comes from a caller who could change the aggregate ([reach]), so the answer is given only to such a
 * caller: one who could not, reusing or guessing another caller's request id, is answered as if the aggregate did not
 * exist ([notFound]) and learns neither the stream nor which command committed it, so this check comes before the
 * command types are compared. By the default rule, the caller is checked on the aggregate's scope before the
 * stream ([transferred]): retrying a transfer is still answered though the caller no longer holds the aggregate, and
 * no one else's command that names its request id is. Under an access policy, the caller is answered if it may read the
 * aggregate by the attributes the stream records, its owner and space those before it ([CommandReach.retries]), and,
 * for a stream that transferred it, the state before it as well, [replayed] (null for any other stream or caller): a
 * check on a mix of the two alone would answer a caller who may read the aggregate neither before nor after, so a retry
 * whose state before cannot be replayed is not answered here at all. A derived command is answered whatever its scope: its retry is the server handling the
 * same commit again, not a caller.
 *
 * A request id is one request on one aggregate: [existing] on another aggregate than [command]'s is a request id
 * reused there, [FrameworkCodes.COMMAND_REQUEST_ID_REUSED] (#8545), unless that aggregate was not the request's to
 * name: admission chose [command]'s id ([Command.assigned]), so [existing] is its request's creation, committed by
 * another attempt under the id that attempt was given, or a transformer chose it for the same input ([sameInput]).
 * [existing] is then the answer. When the aggregate matches (or both sides carry matching transformer input ids) and
 * a command or input name is unknown to [model], whether [existing] is the same command is [Sameness.UNDECIDED]: an
 * [UndecidedRetryException] is thrown so [RequestCheck] answers [CommandOutcome.Unknown] rather than a final refusal
 * (#11246). Which aggregates a request id meets is the log's request key's ([me.ahoo.wow.spi.log.EventLog]): every
 * aggregate of the type on a log whose key spans it, those of one partition on MongoDB's. A reuse the key does not
 * meet is not found, and commits.
 */
internal fun duplicate(
    existing: EventStreamRecord,
    command: Command<*>,
    commandType: CommandType,
    model: AggregateModel<*>,
    reach: CommandReach,
    replayed: CachedState?,
    commandTypes: CommandTypes = CommandTypes.NONE,
): CommandOutcome {
    // The stream's own check ([CommandReach.retries]) ran first, in [RequestCheck.duplicateOf], before any replay.
    if (replayed != null && !reach.reads(replayed)) return notFound(command)
    val aggregate = if (existing.ref == command.ref || command.assigned) Sameness.SAME else Sameness.OTHER
    val byCommand = sameCommand(commandType.name, existing.commandType, model::knownCommandType)
    val byInput = sameInput(existing, command, model, commandTypes)
    return when (maxOf(byInput, minOf(aggregate, byCommand))) {
        Sameness.SAME ->
            // A retry of a command rejected with events is answered with the same rejection.
            existing.rejection?.let { CommandOutcome.Rejected(it, existing.version, duplicate = true, ref = existing.ref) }
                ?: CommandOutcome.AlreadyCommitted(existing)

        Sameness.OTHER -> if (aggregate == Sameness.OTHER) {
            rejected(
                FrameworkCodes.COMMAND_REQUEST_ID_REUSED,
                "Request ${existing.requestId} was already used on another aggregate.",
            )
        } else {
            rejected(
                FrameworkCodes.COMMAND_REQUEST_ID_REUSED,
                "Request ${existing.requestId} was already used by another command.",
            )
        }

        Sameness.UNDECIDED -> throw undecidedRetry(model, commandType.name, existing, command)
    }
}

/**
 * Whether [existing] and [command], of one request id, were made of the same input: a transformer took each from a
 * command of the same type that named the same aggregate, or none ([EventStreamRecord.TRANSFORMED_FROM],
 * [EventStreamRecord.TRANSFORMED_FROM_ID]). They are then one request, whatever type and aggregate the transformer
 * chose each time: it runs anew for every attempt, on data an earlier one may have changed (#10876).
 *
 * Compared by [sameCommand] against [model] and the node's [commandTypes] (decided and mounted, including `@Alias`):
 * when both sides carry the same input id and at least one input name is unknown across this node's models (a newer
 * release's rename), returns [Sameness.UNDECIDED] so a rolling upgrade never answers a final rejection (#11246); when
 * both input names are known to this node (including inputs mounted on another aggregate type) and differ, returns
 * [Sameness.OTHER].
 */
internal fun sameInput(
    existing: EventStreamRecord,
    command: Command<*>,
    model: AggregateModel<*>,
    commandTypes: CommandTypes = CommandTypes.NONE,
): Sameness {
    val input = command.headers[EventStreamRecord.TRANSFORMED_FROM] ?: return Sameness.OTHER
    val recorded = existing.headers[EventStreamRecord.TRANSFORMED_FROM] ?: return Sameness.OTHER
    if (existing.headers[EventStreamRecord.TRANSFORMED_FROM_ID] != command.headers[EventStreamRecord.TRANSFORMED_FROM_ID]) {
        return Sameness.OTHER
    }
    return sameCommand(input, recorded) { name -> model.knownCommandType(name) ?: commandTypes.knownCommandType(name) }
}

private fun undecidedRetry(
    model: AggregateModel<*>,
    sent: String,
    existing: EventStreamRecord,
    command: Command<*>,
): UndecidedRetryException {
    val input = command.headers[EventStreamRecord.TRANSFORMED_FROM]
    val recordedInput = existing.headers[EventStreamRecord.TRANSFORMED_FROM]
    val message = if (input != null && recordedInput != null) {
        "${model.type} cannot decide whether $sent (from $input) is a retry of " +
            "${existing.commandType} (from $recordedInput)."
    } else {
        "${model.type} cannot decide whether $sent is a retry of ${existing.commandType}."
    }
    return UndecidedRetryException(message)
}

/**
 * Whether [stream]'s own events transferred its aggregate's owner or space: the one case in which the scope it records,
 * its aggregate's after it, is not the scope before it.
 */
internal fun transferred(stream: EventStreamRecord): Boolean =
    stream.events.any { it.name == Lifecycle.OWNER_TRANSFERRED || it.name == Lifecycle.SPACE_TRANSFERRED }

/**
 * Refuses [command], decided on its aggregate at [version], once decided when the aggregate it leaves, in [scope]
 * with the declared access attributes [after], is out of its caller's reach ([reach]): when it creates the aggregate,
 * and, under an access policy, when it changes the declared attributes from [before]. The answer is
 * [FrameworkCodes.AGGREGATE_FORBIDDEN], and nothing is appended: a caller neither creates an aggregate nor moves one
 * out of what it may change. A transfer of the owner or the space changes no declared attribute: it gives the
 * aggregate away on purpose, and is checked before deciding only.
 */
internal fun leaves(
    command: Command<*>,
    reach: CommandReach,
    version: Int,
    scope: Scope,
    before: Map<String, Any?>,
    after: Map<String, Any?>,
): CommandOutcome? {
    // Neither a creation nor, under a policy, a change of the declared attributes: checked before deciding only.
    val unchanged = version > 0 && (!reach.governed || before == after)
    return if (unchanged || reach.writes(scope, after)) {
        null
    } else {
        rejected(
            FrameworkCodes.AGGREGATE_FORBIDDEN,
            "${command.ref} would be out of the reach of the command's caller."
        )
    }
}

/** The answer to a command on an aggregate that does not exist, or that its caller may not change: the same. */
internal fun notFound(command: Command<*>) =
    rejected(FrameworkCodes.AGGREGATE_NOT_FOUND, "${command.ref} does not exist.")

internal fun forbidden(command: Command<*>) =
    rejected(FrameworkCodes.AGGREGATE_FORBIDDEN, "The command's caller may not change ${command.ref}.")

internal fun rejected(code: String, message: String) = CommandOutcome.Rejected(Rejection(code, message))

/** The answer to [command] when its request was voided: no attempt of it commits, so it is sent under a new id. */
internal fun voided(command: Command<*>) = rejected(
    FrameworkCodes.COMMAND_REQUEST_VOIDED,
    voidedMessage(command.requestId)
)

/** The text of [FrameworkCodes.COMMAND_REQUEST_VOIDED] for [requestId]: the kernel and admission answer a voided request alike. */
@InternalWowApi
fun voidedMessage(requestId: String): String =
    "Request $requestId was voided: its key reservation expired before it committed. " +
        "Send the command again under a new request id."
