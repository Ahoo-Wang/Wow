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

package me.ahoo.wow.runtime.wait

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.RefusedCommand
import me.ahoo.wow.manifest.FrameworkErrors
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventStreamRecord

/**
 * The error codes the runtime answers with, beside the kernel's rejection codes: constants of the
 * framework's table ([FrameworkErrors]).
 */
@InternalWowApi
object ResultCodes {
    /** Concurrent writers kept winning the version slot; retrying with the same request id is safe. */
    const val CONTENDED = FrameworkCodes.COMMAND_CONTENDED

    /**
     * Whether the command committed is unknown, or only some of the instances of the sharded job it addresses took
     * it, or a call made while deciding it did not end with a final answer (the command itself then committed nothing,
     * but the call may have taken effect); retrying with the same request id is safe.
     */
    const val UNKNOWN = FrameworkCodes.COMMAND_UNKNOWN

    /**
     * The aggregate's log lost a version or holds one twice, so its state could not be loaded: the command committed
     * nothing, and a retry fails alike until the log is restored.
     */
    const val HISTORY_INCOMPLETE = FrameworkCodes.AGGREGATE_HISTORY_INCOMPLETE

    /**
     * The command's handling threw an unexpected error (a bug in a decide function or an after hook, a missing
     * dependency): it committed nothing, and a retry fails the same way until the service is fixed.
     */
    const val FAILED = FrameworkCodes.COMMAND_FAILED

    /**
     * The command's decision did not finish in time: its bound, a store's time limit, or a call it bounded with
     * `withTimeout` (#8484). It committed nothing, so retrying with the same request id is safe.
     */
    const val DECIDE_TIMEOUT = FrameworkCodes.COMMAND_DECIDE_TIMEOUT

    /**
     * The command's handling produced an event its decide function or an after hook does not declare: a bug in the
     * model, named by the message; it committed nothing.
     */
    const val UNDECLARED_EVENT = FrameworkCodes.COMMAND_UNDECLARED_EVENT

    /** The wait ran out of time. It says only that the wait gave up, not that the command failed. */
    const val WAIT_TIMEOUT = FrameworkCodes.WAIT_TIMEOUT

    /** The wait plan is not a chain the runtime can follow, so the command was not executed. */
    const val WAIT_INVALID = FrameworkCodes.WAIT_INVALID

    /** A subscription on the chain parked the aggregate: the hop will not be reached until it is retried. */
    const val SUBSCRIPTION_PARKED = FrameworkCodes.SUBSCRIPTION_PARKED

    /** The aggregate's lane on the executor is full, so the command was not taken; it may be retried. */
    const val BUSY = FrameworkCodes.COMMAND_BUSY

    /** The node is shutting down, so the command was not taken; another node may take it. */
    const val NODE_CLOSING = FrameworkCodes.NODE_CLOSING

    /** The node is on standby until a migration's cut-over, so the command was not taken. */
    const val NODE_STANDBY = FrameworkCodes.NODE_STANDBY

    /** The node is starting, not ready to join yet, so the command was not taken; another node may take it. */
    const val NODE_STARTING = FrameworkCodes.NODE_STARTING

    /**
     * A store the command needed could not be reached or did not answer in time
     * ([me.ahoo.wow.spi.StorageUnavailableException]); retrying with the same request id is safe.
     */
    const val STORAGE_UNAVAILABLE = FrameworkCodes.STORAGE_UNAVAILABLE

    /**
     * A command a schedule sent arrived longer before its due time, on the target node's clock, than the node waits
     * for one (`wow.timers.max-early-wait`): the firing node's clock is ahead. It was not decided;
     * sending it again later with the same request id is safe.
     */
    const val SCHEDULE_NOT_DUE = FrameworkCodes.SCHEDULE_NOT_DUE
}

/** The function of [command]'s decide function on [model]: the aggregate and the command's model name. */
internal fun commandFunction(model: AggregateModel<*>, command: Command<*>): FunctionInfo {
    val type = command.ref.type
    val body = command.body
    val name = when {
        body is RefusedCommand -> body.type.substringAfterLast('.').ifBlank { body.type }
        model.decider(body.javaClass) != null -> model.commandType(body.javaClass).name.substringAfterLast('.')
        else -> body.javaClass.simpleName.ifBlank { body.javaClass.name }
    }
    return FunctionInfo(FunctionKind.COMMAND, type.context, type.name, name)
}

/**
 * The function of a subscription named [subscription] (`processor.function`) of [kind] in [context]:
 * the processor is the part before the last dot; a name without one is both.
 */
internal fun subscriptionFunction(kind: FunctionKind, context: String, subscription: String): FunctionInfo {
    val dot = subscription.lastIndexOf('.')
    return if (dot in 1 until subscription.lastIndex) {
        FunctionInfo(kind, context, subscription.substring(0, dot), subscription.substring(dot + 1))
    } else {
        FunctionInfo(kind, context, subscription, subscription)
    }
}

/** The root of the chain [command] belongs to: its causation's correlation id, or itself. */
internal val Command<*>.correlationId: String get() = causation?.correlationId ?: id

/** The root of the chain the command of this stream belongs to. */
internal val EventStreamRecord.correlationId: String get() = causation?.correlationId ?: commandId

/**
 * Maps the kernel's [CommandOutcome] of [command] to the outward [CommandResult] at [hop]:
 *
 * | outcome | status | |
 * |---|---|---|
 * | Committed | SUCCEEDED | the new version, with the decide function's results |
 * | Committed with a rejection | REJECTED | the rejection's code, at its events' version ([rejectedResult]) |
 * | AlreadyCommitted | SUCCEEDED | `duplicate`, the committed stream's ref and version, no results |
 * | Unchanged | SUCCEEDED | the unchanged version |
 * | Rejected | REJECTED | the rejection's code; `duplicate`, the ref and version it was committed at |
 * | Contended | FAILED | [ResultCodes.CONTENDED] |
 * | Unknown | FAILED | [ResultCodes.UNKNOWN] |
 *
 * An unknown outcome's message says nothing of its cause (a driver's exception, a host name): the node
 * logs it ([WaitCoordinator.executeHere]).
 */
internal fun CommandOutcome.toResult(command: Command<*>, function: FunctionInfo, hop: Hop, now: Long): CommandResult {
    val result = CommandResult(
        commandId = command.id,
        requestId = command.requestId,
        correlationId = command.correlationId,
        ref = command.ref,
        hop = hop,
        function = function,
        status = CommandResult.Status.SUCCEEDED,
        signalTime = now,
    )
    return when (this) {
        // A rejection whose events are committed: answered from their stream, as a subscription that handles it does.
        is CommandOutcome.Committed -> rejection?.let { stream.rejectedResult(it, now) }
            ?: result.copyWith(version = stream.version, results = results)
        // The committed stream's aggregate, not the command's: a creation without an id retried
        // after its first id was committed may have been given another one.
        is CommandOutcome.AlreadyCommitted -> result.copyWith(
            ref = stream.ref,
            version = stream.version,
            duplicate = true
        )
        is CommandOutcome.Unchanged -> result.copyWith(version = version)
        // A committed rejection's aggregate is not always the command's either ([CommandOutcome.Rejected.ref]).
        is CommandOutcome.Rejected -> result.copyWith(
            ref = ref ?: command.ref,
            status = CommandResult.Status.REJECTED,
            version = version,
            duplicate = duplicate,
            error = rejectedError(command, this),
        )

        is CommandOutcome.Contended -> result.failed(
            ResultCodes.CONTENDED,
            "Concurrent writers kept winning the version slot for $attempts attempts.",
        )

        is CommandOutcome.Unknown -> result.failed(
            ResultCodes.UNKNOWN,
            "Whether the command committed is unknown; retrying it with the same request id is safe.",
        )
    }
}

/**
 * The answer to the command whose events this stream holds with their [rejection] ([EventStreamRecord.rejection]):
 * REJECTED with the rejection's error at the command's COMMITTED hop, at the version the events reached, from the
 * command's decide function, with no results. It is made from the stream alone, so the node that ran the command
 * ([toResult]) and each subscription that handles the stream for a wait
 * ([me.ahoo.wow.runtime.subscription.WaitHops]) answer the same result, and a wait ends with it whichever of them
 * reaches it first (#7288).
 */
internal fun EventStreamRecord.rejectedResult(rejection: Rejection, now: Long): CommandResult = CommandResult(
    commandId = commandId,
    requestId = requestId,
    correlationId = correlationId,
    ref = ref,
    hop = Hop.committed(ref.type.context),
    // As [commandFunction] names it: the stream records the command's model name.
    function = FunctionInfo(
        FunctionKind.COMMAND,
        ref.type.context,
        ref.type.name,
        commandType.substringAfterLast('.').ifBlank { commandType },
    ),
    status = CommandResult.Status.REJECTED,
    version = version,
    error = rejection.toError(),
    signalTime = now,
)

/** The result of a subscription's [function] at [hop] for [stream]: SUCCEEDED with [derived], or FAILED with [error]. */
internal fun handledResult(
    stream: EventStreamRecord,
    hop: Hop,
    function: FunctionInfo,
    now: Long,
    derived: List<String> = emptyList(),
    error: ErrorInfo? = null,
): CommandResult = CommandResult(
    commandId = stream.commandId,
    requestId = stream.requestId,
    correlationId = stream.correlationId,
    ref = stream.ref,
    hop = hop,
    function = function,
    status = if (error == null) CommandResult.Status.SUCCEEDED else CommandResult.Status.FAILED,
    version = stream.version,
    error = error,
    derived = derived,
    signalTime = now,
)

/** The error of a command refused for this rejection: its code, message and extensions. */
internal fun Rejection.toError(): ErrorInfo = ErrorInfo(code, message, extensions = extensions)

/**
 * The error of [outcome] for [command]: keeps the full [ErrorInfo] (including violations) when [command] is a
 * [RefusedCommand] whose own admission refusal stood rather than a committed duplicate rejection.
 */
private fun rejectedError(command: Command<*>, outcome: CommandOutcome.Rejected): ErrorInfo {
    val refused = (command.body as? RefusedCommand)?.refusal
    return if (!outcome.duplicate && refused != null && refused.matches(outcome.rejection)) {
        refused
    } else {
        outcome.rejection.toError()
    }
}

private fun ErrorInfo.matches(rejection: Rejection): Boolean =
    code == rejection.code && message == rejection.message && extensions == rejection.extensions

/** This result, failed with [code] and [message]. */
internal fun CommandResult.failed(code: String, message: String): CommandResult =
    copyWith(status = CommandResult.Status.FAILED, error = ErrorInfo(code, message))

/** The result of [command] reaching [hop] without an outcome of the kernel to report, such as ACCEPTED. */
internal fun reachedResult(command: Command<*>, function: FunctionInfo, hop: Hop, now: Long) = CommandResult(
    commandId = command.id,
    requestId = command.requestId,
    correlationId = command.correlationId,
    ref = command.ref,
    hop = hop,
    function = function,
    status = CommandResult.Status.SUCCEEDED,
    signalTime = now,
)

/**
 * The result a streamed wait ends with ([WaitCoordinator.stream]) when [command]'s execution threw [failure] after it
 * was accepted, FAILED at the COMMITTED hop it did not reach, at [now]: `wow.storage.unavailable` when a store was
 * unavailable, among its first causes, else `wow.command.unknown`. Either way a retry with its request id is safe.
 */
internal fun failedAfterAcceptance(
    command: Command<*>,
    function: FunctionInfo,
    failure: Throwable,
    now: Long,
): CommandResult {
    val unavailable = generateSequence(failure) { it.cause }.take(MAX_CAUSES)
        .any { it is StorageUnavailableException }
    val committed = reachedResult(command, function, Hop.committed(command.ref.type.context), now)
    return if (unavailable) {
        committed.failed(
            FrameworkCodes.STORAGE_UNAVAILABLE,
            "A store was unavailable after the command was accepted; retry it with its request id.",
        )
    } else {
        committed.failed(
            FrameworkCodes.COMMAND_UNKNOWN,
            "The command's execution failed after it was accepted: whether it committed is unknown; retry it with " +
                "its request id.",
        )
    }
}

/** The causes [failedAfterAcceptance] looks through at most. */
private const val MAX_CAUSES = 16

/** The result of [command] refused at admission with [code], before anything was reached. */
internal fun admissionRejected(
    command: Command<*>,
    function: FunctionInfo,
    code: String,
    message: String,
    now: Long,
) = admissionRejected(
    commandId = command.id,
    requestId = command.requestId,
    correlationId = command.correlationId,
    ref = command.ref,
    function = function,
    error = ErrorInfo(code, message),
    now = now,
)

/**
 * The result of a command refused at admission with [error], at ACCEPTED of its context, before anything was reached:
 * for a request refused before its [Command] could be built, from the facts admission had decided by then.
 */
internal fun admissionRejected(
    commandId: String,
    requestId: String,
    correlationId: String,
    ref: AggregateRef,
    function: FunctionInfo,
    error: ErrorInfo,
    now: Long,
) = CommandResult(
    commandId = commandId,
    requestId = requestId,
    correlationId = correlationId,
    ref = ref,
    hop = Hop.accepted(ref.type.context),
    function = function,
    status = CommandResult.Status.REJECTED,
    error = error,
    signalTime = now,
)
