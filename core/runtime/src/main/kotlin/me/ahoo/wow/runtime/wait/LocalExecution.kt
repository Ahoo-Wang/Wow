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

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.DecideTimeoutException
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.kernel.NonContiguousHistoryException
import me.ahoo.wow.kernel.ScheduleNotDueException
import me.ahoo.wow.kernel.SourceCommitConflictException
import me.ahoo.wow.kernel.UndeclaredEventException
import me.ahoo.wow.kernel.UnreadableEventException
import me.ahoo.wow.kernel.schedule.UnknownScheduleJobException
import me.ahoo.wow.kernel.settlesBeforeCommit
import me.ahoo.wow.manifest.FrameworkErrors
import me.ahoo.wow.runtime.CommandWithdrawnException
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.ExecutorBusyException
import me.ahoo.wow.runtime.ExecutorClosedException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.redacted
import me.ahoo.wow.spi.truncateUtf16
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import java.time.Clock

/**
 * What a node answers for a command it runs itself ([execute]): the kernel's outcome, or the executor's refusal, as the
 * [Settlement] the command's wait goes on with, on the node the command arrived at or on its partition's owner. The
 * [WaitCoordinator] runs its commands here, and the owner of a forwarded one does ([WaitCoordinator.executeHere]).
 */
internal class LocalExecution(
    private val executor: Executor,
    private val directory: SubscriptionDirectory,
    private val observer: Observer,
    private val clock: Clock,
    /** This node, as signals address it: read when a clock skew is logged, since the node may learn it late. */
    private val origin: () -> Origin,
) {
    /**
     * Executes [command] on [model]'s aggregate on this node, with the [wait] context it arrived with, and settles
     * what it reaches at once: its result at COMMITTED, then its next HANDLED hop when that is already reached (a
     * command that changed nothing appended no entry to handle; a duplicate whose subscription is past it; a commit
     * of an aggregate type its subscription leaves out, [uncoveredHop]).
     * The node a command arrived at runs it so when its router chooses this node, and the owner of its
     * partition runs it so for a forward.
     *
     * A command the executor does not take is settled FAILED at COMMITTED, not thrown: its aggregate's
     * lane is full or the node has its most commands in flight ([ResultCodes.BUSY]), or the executor
     * is closed ([ResultCodes.NODE_CLOSING]). So is one that waited in its lane past its wait's deadline and was
     * withdrawn before it ran ([ResultCodes.WAIT_TIMEOUT]: its waiter has gone, and it committed nothing). So is one whose
     * execution a store failed with a transient failure ([StorageUnavailableException], such as the request id's
     * lookup during a restart): [ResultCodes.STORAGE_UNAVAILABLE], which a retry with the same request id may pass, as
     * the kernel deduplicates it. So is a scheduled command due longer from now than the kernel waits for one
     * ([ScheduleNotDueException]): [ResultCodes.SCHEDULE_NOT_DUE], logged with the clock skew; a timer
     * of this context sends it again later, and the intake of a command another context's timer sent waits for its
     * due time before it runs it, then retries it as any technical failure. An append whose outcome is unknown is [ResultCodes.UNKNOWN], from the
     * kernel. An event the model does not declare for the command ([UndeclaredEventException]) is
     * [ResultCodes.UNDECLARED_EVENT], with the message that names the model, the command and the event. A decision that did
     * not finish in time (its bound, a store's time limit or a call it bounded: [DecideTimeoutException]) is
     * [ResultCodes.DECIDE_TIMEOUT], with its message (#8484). A log that lost a version of the aggregate or holds one
     * twice ([NonContiguousHistoryException]) is [ResultCodes.HISTORY_INCOMPLETE], naming the aggregate and the
     * version (#10352). A tick of a non-sharded job this node does not declare ([UnknownScheduleJobException]) is
     * FAILED with [FrameworkCodes.SCHEDULE_JOB_INVALID] (carrying the exception as [Settlement.cause]), logged at
     * DEBUG, so the firing runner keeps the slot pending without parking it (#10420). A call its handling made that
     * did not end with a final answer ([openCall]: its wait ran out, or it was refused at admission or past its commit,
     * say) is [ResultCodes.UNKNOWN]: the command committed nothing, and the same request id makes the same call again,
     * which its target answers as a repeat. Any other
     * failure of its handling (a decide function or an after hook that throws, a missing
     * dependency), which the kernel compensated, is [ResultCodes.FAILED], logged with its cause and answered without
     * it: the owner of a forwarded command answers it so, not with an error the sender could not tell from a lost
     * reply. One failure is thrown as it is, as a cancellation is: the request is held from another source commit
     * ([SourceCommitConflictException]), which is for whoever sent the command to park, and no result of it.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever else the handling throws, the command committed nothing.
    suspend fun execute(model: AggregateModel<*>, command: Command<*>, wait: WaitContext?): Settlement {
        val function = commandFunction(model, command)
        val hop = Hop.committed(command.ref.type.context)
        val outcome = try {
            executor.execute(model, command, wait)
        } catch (busy: ExecutorBusyException) {
            return refused(command, function, hop, ResultCodes.BUSY, busy.message!!)
        } catch (withdrawn: CommandWithdrawnException) {
            logger.debug { withdrawn.message }
            return refused(command, function, hop, ResultCodes.WAIT_TIMEOUT, withdrawn.message!!)
        } catch (closed: ExecutorClosedException) {
            return refused(command, function, hop, ResultCodes.NODE_CLOSING, closed.message!!)
        } catch (unavailable: StorageUnavailableException) {
            logger.warn(reasons.forLog(unavailable)) {
                "Command ${command.id} on ${command.ref} failed: a store is unavailable " +
                    "(${reasons.reasonOf(unavailable)})."
            }
            return refused(command, function, hop, ResultCodes.STORAGE_UNAVAILABLE, unavailable.message!!, unavailable)
        } catch (early: ScheduleNotDueException) {
            logger.warn { "Clock skew at node ${origin().node}: ${early.message}" }
            return Settlement(
                reachedResult(
                    command,
                    function,
                    hop,
                    clock.millis()
                ).failed(ResultCodes.SCHEDULE_NOT_DUE, early.message!!),
            )
        } catch (unknown: UnknownScheduleJobException) {
            logger.debug { unknown.message }
            return Settlement(
                reachedResult(
                    command,
                    function,
                    hop,
                    clock.millis(),
                ).failed(FrameworkCodes.SCHEDULE_JOB_INVALID, unknown.message!!),
                cause = unknown,
            )
        } catch (undeclared: UndeclaredEventException) {
            return undeclared(command, function, hop, undeclared)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (conflict: SourceCommitConflictException) {
            throw conflict
        } catch (failure: Exception) {
            return failed(command, function, hop, failure)
        }
        if (outcome is CommandOutcome.Unknown) {
            logger.warn(reasons.forLog(outcome.cause)) {
                "Whether command ${command.id} on ${command.ref} committed is unknown: " +
                    "${reasons.reasonOf(outcome.cause)}."
            }
        }
        return settled(command, function, wait, outcome)
    }

    /**
     * What [command], with the [wait] context it arrived with, reached at once by [outcome], the kernel's, as [execute]
     * says: its result at COMMITTED, from [function], then its next HANDLED hop when that is already reached. Nothing
     * runs here, so it settles an outcome known before the command was to run too ([KnownAnswer]).
     */
    suspend fun settled(
        command: Command<*>,
        function: FunctionInfo,
        wait: WaitContext?,
        outcome: CommandOutcome,
    ): Settlement {
        val committed = outcome.toResult(command, function, Hop.committed(command.ref.type.context), clock.millis())
        val after = wait?.afterCommitted()?.remaining.orEmpty()
        val next = after.firstOrNull()
        val reached = when (outcome) {
            is CommandOutcome.Unchanged -> next?.let {
                committed.copyWith(
                    hop = it,
                    signalTime = clock.millis()
                )
            }
            is CommandOutcome.Committed -> uncoveredHop(outcome.stream, next)
            is CommandOutcome.AlreadyCommitted ->
                uncoveredHop(outcome.stream, next)?.copyWith(commandId = command.id, duplicate = true)
                    ?: handledBefore(command, outcome, next, after.size == 1)
            else -> null
        }
        return Settlement(committed, listOfNotNull(reached), outcome)
    }

    /**
     * The settlement of [command], whose handling failed with [failure] having committed nothing: a decision that did
     * not finish in time ([DecideTimeoutException]) is [ResultCodes.DECIDE_TIMEOUT], with its message, logged as a
     * warning (#8484); an unreadable historical event ([UnreadableEventException]) is [ResultCodes.FAILED], naming the
     * event, its revision, its stream version and the missing upgrade rather than blaming the decide function; a
     * non-contiguous history of the target aggregate ([NonContiguousHistoryException]) is
     * [ResultCodes.HISTORY_INCOMPLETE], naming the aggregate and the missing or duplicate version (#10352); a call it
     * made that did not end with a final answer ([openCall]) is [ResultCodes.UNKNOWN], logged as a warning and answered
     * without what the call's target said; any other is [ResultCodes.FAILED], logged with its cause and answered
     * without it.
     */
    private fun failed(command: Command<*>, function: FunctionInfo, hop: Hop, failure: Exception): Settlement {
        val result = reachedResult(command, function, hop, clock.millis())
        if (failure is DecideTimeoutException) {
            logger.warn { "Command ${command.id} on ${command.ref} failed: ${failure.message}" }
            return Settlement(result.failed(ResultCodes.DECIDE_TIMEOUT, failure.message!!), cause = failure)
        }
        if (failure is UnreadableEventException) {
            // Its message names the event, its revision and its version, and describes the cause without a value.
            logger.error(reasons.forLog(failure)) {
                "Command ${command.id} on ${command.ref} failed while loading state: ${failure.message}"
            }
            return Settlement(
                result.failed(
                    ResultCodes.FAILED,
                    "The aggregate state could not be rebuilt because stored event '${failure.name}' at " +
                        "revision ${failure.revision} (version ${failure.version}) could not be read; " +
                        "add an @Upgrade for this revision or check the event schema. The command committed nothing.",
                ),
                cause = failure,
            )
        }
        if (failure is NonContiguousHistoryException) {
            // Its message is the kernel's own: the aggregate and the version its log lacks or holds twice.
            logger.error(reasons.forLog(failure)) {
                "Command ${command.id} on ${command.ref} failed while loading state: ${failure.message}"
            }
            return Settlement(
                result.failed(ResultCodes.HISTORY_INCOMPLETE, "${failure.detail} The command committed nothing."),
                cause = failure,
            )
        }
        openCall(failure)?.let { code ->
            // The code alone, on one line: the answer's message and result are the target's, about its own command.
            logger.warn(failure.redacted()) {
                "Command ${command.id} on ${command.ref} failed: a call its handling made ended with " +
                    "${loggable(code)}, without a final answer."
            }
            return Settlement(
                result.failed(
                    ResultCodes.UNKNOWN,
                    "A call made by ${function.processor}.${function.name} did not end with a final answer. " +
                        "This command committed nothing; send it again with the same request id.",
                ),
                cause = failure,
            )
        }
        logger.error(reasons.forLog(failure)) {
            "Command ${command.id} on ${command.ref} failed: its handling threw ${reasons.reasonOf(failure)}."
        }
        return Settlement(
            result.failed(
                ResultCodes.FAILED,
                "The command failed with an unexpected error in ${function.processor}.${function.name}; " +
                    "it committed nothing.",
            ),
            cause = failure,
        )
    }

    /**
     * The code of the answer [failure] says a call ended with, when that answer is not final: an attempt of the call,
     * this one or an earlier one under the same request id, may have taken effect. Null for a failure of no call, and
     * for a final answer. The outermost answer in its causes decides, as what the call ended with: one below it is
     * what that answer came from.
     *
     * A rejection is final only when it proves that no attempt committed ([settlesBeforeCommit]); for a problem, see
     * [leavesOpen].
     */
    private fun openCall(failure: Throwable): String? {
        val answer = causesOf(failure).firstOrNull { it is WowProblemException || it is CommandRejectedException }
        return when (answer) {
            is WowProblemException -> answer.code.takeIf { leavesOpen(answer) }
            is CommandRejectedException -> answer.code.takeUnless { answer.result.settlesBeforeCommit() }
            else -> null
        }
    }

    /**
     * Whether the call that ended with [problem] leaves open what came of it, by this attempt or by an earlier one
     * under its request id. An earlier attempt of this command may have made the same call, so an answer that speaks
     * of the last attempt alone (a validator's refusal, a node out of reach) settles nothing. The HTTP client reads an
     * answer so too: a command's is final here only where `settled-commands.json` has its `earlier` as `settled`.
     *
     * - With a result, it is a command's answer, open unless the result [settles] the command, and its retry
     *   ([RetryAdvice.SAME_REQUEST]) and its code ([LEFT_OPEN]) say nothing else.
     * - Without one, but naming the request id the command was sent with, it is open unless that request was voided
     *   ([FrameworkCodes.COMMAND_REQUEST_VOIDED]), which no attempt then commits. A result the client could not read,
     *   of a later format, is told so too.
     * - With neither, it is a query's answer, or a failure of this process. It is open when a retry may get past it,
     *   by its retry or by its code ([LEFT_OPEN]), and when it is a 5xx without a code of the service's (`http.500`: a
     *   route that threw, or a gateway) or by a code of a newer target ([isLater]). Any other a retry meets again.
     */
    private fun leavesOpen(problem: WowProblemException): Boolean {
        val result = problem.result
        return when {
            result != null ->
                problem.retry == RetryAdvice.SAME_REQUEST || problem.code in LEFT_OPEN || !settles(result, problem.code)
            problem.requestId != null -> problem.code != FrameworkCodes.COMMAND_REQUEST_VOIDED
            problem.retry != RetryAdvice.NONE || problem.code in LEFT_OPEN -> true
            else -> problem.status >= SERVER_ERROR && (RELAYED_STATUS.matches(problem.code) || isLater(problem.code))
        }
    }

    /**
     * Whether [result], of a command that failed by [code], proves that no attempt of it committed
     * ([settlesBeforeCommit]), in words this node knows: its status is one a command ends with ([ENDED]), and it did
     * not fail by a code of a newer target ([isLater]).
     */
    private fun settles(result: CommandResult, code: String): Boolean =
        result.settlesBeforeCommit() && result.status in ENDED &&
            !(result.status == CommandResult.Status.FAILED && isLater(code))

    /** Whether [code] is a framework one this node does not know: a newer target's. */
    private fun isLater(code: String): Boolean =
        code.startsWith(FrameworkCodes.PREFIX) && code !in FrameworkErrors.BY_CODE

    /** [command] settled FAILED as a bug of its model: it produced an event its function does not declare. */
    private fun undeclared(
        command: Command<*>,
        function: FunctionInfo,
        hop: Hop,
        undeclared: UndeclaredEventException,
    ): Settlement {
        logger.error(undeclared) { "Command ${command.id} on ${command.ref} failed: ${undeclared.message}" }
        val failed = reachedResult(command, function, hop, clock.millis())
            .failed(ResultCodes.UNDECLARED_EVENT, undeclared.message!!)
        return Settlement(failed, cause = undeclared)
    }

    /**
     * [command] settled FAILED with [code] at [hop] before the kernel took it, from [cause] when one is known, and
     * observed so.
     */
    private fun refused(
        command: Command<*>,
        function: FunctionInfo,
        hop: Hop,
        code: String,
        message: String,
        cause: Throwable? = null,
    ): Settlement {
        observer.observed(ObservedEvent.Refused(command.ref.type, code))
        return Settlement(reachedResult(command, function, hop, clock.millis()).failed(code, message), cause = cause)
    }

    /**
     * The result of [command], a duplicate of the request committed as [outcome], at its [handled] hop, when that hop
     * is known to be reached: it [endsChain] (a saga's derived commands cannot be found again), it is
     * of the command's own context, and its subscription is past the stream for good. Null otherwise.
     */
    private suspend fun handledBefore(
        command: Command<*>,
        outcome: CommandOutcome.AlreadyCommitted,
        handled: Hop?,
        endsChain: Boolean,
    ): CommandResult? {
        val subscription = handled?.subscription ?: return null
        val context = command.ref.type.context
        if (!endsChain || handled.context != context || !directory.hasHandled(subscription, outcome.stream)) {
            return null
        }
        val kind = directory.kindOf(context, subscription) ?: return null
        return handledResult(outcome.stream, handled, subscriptionFunction(kind, context, subscription), clock.millis())
            .copyWith(commandId = command.id, duplicate = true)
    }

    /**
     * The result at [handled], the hop after its commit, of the command that committed [stream], when the commit is
     * all that hop needs: its subscription reads the log of [stream]'s context and its filter leaves [stream]'s type
     * out, so there is nothing for it to handle ([passesOver]). Null otherwise, and for a stream that holds a
     * rejection's events, which ends the wait at COMMITTED.
     *
     * Such a hop follows a saga's, whose derived commands may be of several types; for a root command [WaitChain]
     * refuses it. The subscription signals it as it passes the entry over ([me.ahoo.wow.runtime.subscription.WaitHops]),
     * but only where it reads the entry whole: one catching up reads the position alone
     * ([me.ahoo.wow.spi.log.FilteredTailLog]), and with it no wait to signal. So the node that ran the command answers
     * the hop here, a duplicate's too, however far the subscription has come. Where the subscription signals it as
     * well, the wait takes the first of the two: a command reaches a hop once ([WaitState]).
     */
    private fun uncoveredHop(stream: EventStreamRecord, handled: Hop?): CommandResult? {
        val subscription = handled?.subscription ?: return null
        val type = stream.ref.type
        if (stream.rejection != null || (handled.context ?: type.context) != type.context) {
            return null
        }
        if (!passesOver(subscription, type)) {
            return null
        }
        val kind = directory.kindOf(type.context, subscription) ?: return null
        return handledResult(stream, handled, subscriptionFunction(kind, type.context, subscription), clock.millis())
    }

    /**
     * Whether [subscription], of [type]'s context, reads the log and passes over the streams of [type].
     *
     * `wow.snapshot` and `wow.queryable` do so for a type that keeps no snapshots: its placement is the targets'
     * fallback ([me.ahoo.wow.runtime.snapshot.SnapshotTargets.placementOf]), whose subscriptions answer the two hops as
     * they pass the type's entries over on the shared tail.
     *
     * That [subscription] does not cover [type] ([SubscriptionDirectory.covers]) is not enough, though. The directory
     * says the same of three that signal no hop as they pass an entry over, and that are not answered here: an
     * `@OnCommitted` receipt handler, whose hop is reached once the command's receipt was handled, with what that
     * derived; a subscription known only as a reader of another context's published streams, which this log never
     * reaches; and the subscription of a snapshot store other than the default, `wow.snapshot:<store>`, which answers
     * by the two names above and never by its own.
     */
    private fun passesOver(subscription: String, type: AggregateType): Boolean {
        val context = type.context
        val apart = when (directory) {
            is SourcedHops ->
                directory.isReceiptHandler(context, subscription) || directory.isSourcedOnly(context, subscription)
            is ReceiptHops -> directory.isReceiptHandler(context, subscription)
            else -> false
        }
        return !apart && !isStoreSubscription(subscription) && !directory.covers(subscription, type)
    }

    /** Whether [subscription] is the one of a snapshot store other than the default: `wow.snapshot:<store>`. */
    private fun isStoreSubscription(subscription: String): Boolean =
        subscription.startsWith("${SystemSubscriptions.SNAPSHOT}:")

    private companion object {
        /** How the node's log takes a failure, and what a line names of one it takes without its messages. */
        val reasons: FailureReasons get() = FailureReasons.DEFAULT

        /** The codes that say of a call, whatever its retry, that it may have taken effect ([leavesOpen]). */
        val LEFT_OPEN: Set<String> =
            setOf(FrameworkCodes.COMMAND_UNKNOWN, FrameworkCodes.WAIT_TIMEOUT, FrameworkCodes.SUBSCRIPTION_PARKED)

        /** How a command that did not succeed ends, as far as this node knows: a newer target's status says nothing. */
        val ENDED: Set<CommandResult.Status> = setOf(CommandResult.Status.REJECTED, CommandResult.Status.FAILED)

        /** The first HTTP status of a server's own errors. */
        const val SERVER_ERROR = 500

        /** The code of a problem whose service gave none: its HTTP status alone. */
        val RELAYED_STATUS = Regex("""http\.\d{3}""")

        /** The most characters of a target's code a line of the log takes. */
        const val MAX_LOGGED_CODE = 200

        /** [code], a target's own word, as a line of the log takes it: bounded, and without a control character. */
        fun loggable(code: String): String =
            AcceptedCommands.sanitizeControlChars(code.truncateUtf16(MAX_LOGGED_CODE))

        // The lines moved from the coordinator keep its logger's name.
        val logger = KotlinLogging.logger(WaitCoordinator::class.java.name)
    }
}
