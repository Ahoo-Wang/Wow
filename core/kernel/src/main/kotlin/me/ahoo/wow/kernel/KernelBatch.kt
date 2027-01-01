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

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.call.DecidingCommand
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.ExecutionLease
import me.ahoo.wow.spi.log.TransportCodec
import me.ahoo.wow.spi.observation.Observation
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.TraceContext
import me.ahoo.wow.spi.wait.WaitContext
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * A command an aggregate's lane hands to [Kernel.executeBatch], with the wait context the runtime built for it and the
 * trace of its caller's coroutine, none when it has none: a batch runs in its first command's coroutine, and each
 * command's execution is observed in its own caller's trace, as when it runs alone.
 */
@InternalWowApi
class QueuedCommand(val command: Command<*>, val wait: WaitContext? = null, val trace: TraceContext? = null)

/** What [Kernel.executeBatch] did with one command of a batch. */
@InternalWowApi
sealed interface BatchOutcome {
    /** The command's outcome, as [Kernel.execute] would have answered it. */
    @InternalWowApi
    class Done(val outcome: CommandOutcome) : BatchOutcome

    /** The command failed with [failure], as [Kernel.execute] would have thrown it. */
    @InternalWowApi
    class Failed(val failure: Throwable) : BatchOutcome

    /**
     * Not executed: a stream before it in the batch did not commit, or it could not join the batch. The lane runs it
     * again, in order.
     */
    @InternalWowApi
    data object Again : BatchOutcome
}

/**
 * How the [Kernel] runs a batch of an aggregate's commands ([Kernel.executeBatch]): the commands the batch takes, each
 * decided on the state the ones before it left ([membersOf]), and their streams appended together and settled in order
 * ([commitBatch]).
 *
 * Each command's execution is observed as a command alone's is, in its caller's trace ([executing]): from the start of
 * its decision in the batch to its outcome, its decision and its stream's append the execution's own stages. The batch
 * ends those observations for each command it settles. A command it hands back to its lane ([BatchOutcome.Again]) is
 * decided again, and observed by the run that settles it: the batch drops its observations without ending them, and
 * observes nothing of a decision it did not keep (one that appends nothing, or fails). A command handed back once its
 * stream was decided, behind a stream that did not commit, leaves that decision's observation ended and its
 * execution's dropped: a tracer exports that decision's span without its parent. The first command's execution is
 * [Kernel.executeBatch]'s, which goes on observing it when it runs the command again alone.
 */
internal class Batching(
    private val log: EventLog,
    private val states: StateCache,
    private val checks: RequestChecks,
    private val source: StateSourcing,
    private val preparation: Preparation,
    private val appends: Appends,
    private val scopes: AttemptScopes,
    private val observer: Observer,
    private val codec: EventCodec,
) {
    /**
     * The batch [queued] starts, into [members]: the stream of each command it takes, decided in order on the state the
     * ones before it left. Empty when the first command cannot start one: its state, if loaded, is cached again
     * unchanged; or when its state's load fails as [loadedFirst] says, so that it runs alone, whose load failure is
     * answered after a lookup of its request, as [Kernel.execute] answers it (#9791). When it throws, [members] holds
     * the members decided, which [abandon] compensates.
     */
    internal suspend fun <S : Any> membersOf(
        model: AggregateModel<S>,
        queued: List<QueuedCommand>,
        appending: ((EventStreamRecord, CachedState) -> Unit)?,
        leading: Observation,
        members: BatchMembers,
    ) {
        val lease = currentCoroutineContext()[ExecutionLease]
        var state: CachedState? = null
        var caching = false
        // The first command's execution is observed from the start of the batch; any other's from its decision.
        var observed: Observation? = leading
        for (entry in queued) {
            val command = codec.settledCommand(entry.command.narrowedTo(model))
            val decider = model.decider(command.body.javaClass) ?: break
            val commandType = model.commandType(command.body.javaClass)
            val requests = checks.of(model, decider, command, commandType, lease)
            val reach = requests.reach
            if (!joins(requests, command)) break
            val current = state ?: (loadedFirst(model, requests) ?: break).also {
                state = it
                caching = requests.caching
            }
            val member = decided(model, decider, entry, command, commandType, requests, current, members, reach, observed)
                ?: break
            observed = null
            members.streams += member
            // Before the next command evolves the same (mutable) state further.
            appending?.invoke(member.stream, member.evolved)
            state = member.evolved
            // Its after-append actions run once the batch commits, and read the state it was decided on: no command
            // after it in this batch evolves that state further.
            if (member.attempt.readsAfterAppend) break
        }
        putBackUnchanged(members, queued.first().command.ref, state, caching)
    }

    /**
     * The first command's state, loaded for [requests]; null when the load fails, but for want of the store or of time
     * ([DecideTimeoutException], #10696), thrown as [Kernel.execute] throws them, a cancellation or a fatal error.
     */
    @Suppress("TooGenericExceptionCaught") // Answered by the command alone, after its request's lookup.
    private suspend fun <S : Any> loadedFirst(model: AggregateModel<S>, requests: RequestCheck): CachedState? = try {
        source.load(model, requests)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (unavailable: StorageUnavailableException) {
        throw unavailable
    } catch (slow: DecideTimeoutException) {
        requests.loadFailed(slow) // Throws it, so the slow load is not made again alone, unless the request committed.
        null
    } catch (failure: Throwable) {
        Fatals.fatalIn(failure)?.let { throw it }
        if (logger.isDebugEnabled()) {
            logger.debug(FailureReasons.DEFAULT.forLog(failure)) {
                "A batch of ${model.type} starts nothing: its first command's state does not load " +
                    "(${FailureReasons.DEFAULT.reasonOf(failure)})."
            }
        }
        null
    }

    /**
     * Compensates every member [members] decided, its batch abandoned before its append by [abandoned] ([membersOf]
     * threw it): nothing of the batch is appended. The first is compensated with what its caller is answered, its own;
     * the others, which the lane runs again, logged. A fatal error of the JVM compensates nothing more: the node is
     * going down, as when a compensation meets one.
     */
    internal suspend fun abandon(members: BatchMembers, abandoned: Throwable) = members.closing {
        if (Fatals.fatalIn(abandoned) != null) return@closing
        members.streams.forEachIndexed { at, member ->
            member.attempt.run {
                if (at == 0) compensate(abandoned) else compensateLogged(member.command, abandoned)
            }
        }
    }

    /** A command with I/O to decide, sent for a schedule, or carrying an explicit decision time runs alone. */
    private fun joins(requests: RequestCheck, command: Command<*>): Boolean =
        requests.pure && command.schedule == null && command.decidedAt == null

    /**
     * Caches [state] of [ref] again, as it was taken from the cache ([caching]), when [members] decided nothing and no
     * member evolved it (C4: only under the lease), unless it is the initial state of an aggregate not yet created; the
     * first command then runs alone. A first command that failed deciding may have evolved it part way: it is dropped.
     */
    private fun putBackUnchanged(members: BatchMembers, ref: AggregateRef, state: CachedState?, caching: Boolean) {
        if (members.streams.isNotEmpty() || !caching || members.tainted) return
        state?.takeIf { it.version > 0 }?.let { states.put(ref, it) }
    }

    /**
     * [command] decided on [current] as a member of [members]' batch, in its execution's observation: [executing], or
     * one started now in its caller's trace. Null when it cannot join it: a request the aggregate or the batch holds,
     * one refused before deciding, or one that fails, appends nothing or is refused deciding (each decided again alone,
     * at no cost: it is pure); the observation of its execution started here is then dropped.
     */
    private suspend fun <S : Any> decided(
        model: AggregateModel<S>,
        decider: DecideFunction<S>,
        entry: QueuedCommand,
        command: Command<*>,
        commandType: CommandType,
        requests: RequestCheck,
        current: CachedState,
        members: BatchMembers,
        reach: CommandReach,
        executing: Observation?,
    ): BatchMember? {
        val repeated = current.recentVersionOf(command.requestId) != null ||
            members.streams.any { it.stream.requestId == command.requestId }
        // A creation that declares its time (`@OccurredAt`) is decided alone, where that time is checked.
        val declares = current.version == 0 && model.occurredAtOf(command.body) != null
        if (repeated || declares || !isBatchAdmissible(decider, command, current, reach)) return null
        val encode = scopes.encoder(model)
        val wait = entry.wait.beyondCommitted()
        val observation = executing ?: executing(entry, commandType.name)
        val attempt = scopes.open(command, current, wait, encode, commandType = commandType.name)
        val prepared = try {
            observation.within {
                preparation.prepare(
                    model,
                    decider,
                    attempt,
                    current,
                    command,
                    commandType.name,
                    reach,
                    // A member is decided once here: decided again, it runs alone, through execute.
                    DecidingCommand(command.ref, command.requestId),
                    trial = true,
                )
            }
        } catch (cancelled: CancellationException) {
            attempt.abandoned(command, leading = executing != null, cancelled)
        } catch (
            @Suppress("TooGenericExceptionCaught") // Decided again alone, where it fails as execute fails it.
            failure: Throwable,
        ) {
            // A fatal error of the JVM is the node's: it abandons the batch. Any other failure is this command's own,
            // answered to nobody here, so what its compensations meet is logged.
            Fatals.fatalIn(failure)?.let { attempt.abandoned(command, leading = executing != null, it) }
            attempt.compensateLogged(command, failure)
            members.tainted = true
            return null
        }
        if (prepared !is Prepared.Append) {
            val done = prepared as Prepared.Done
            attempt.compensate(done.compensationReason())
            // Refused once its events evolved the state, which may have changed in place: the state is dropped.
            if (done.evolved) members.tainted = true
            return null
        }
        return BatchMember(command, commandType, requests, attempt, prepared.stream, prepared.evolved, observation)
    }

    /**
     * Whether [command] is admissible on [current] for batching; a non-fatal admission failure returns false so the
     * command runs alone through [Kernel.execute], where its request id is looked up (#8163).
     */
    private fun <S : Any> isBatchAdmissible(
        decider: DecideFunction<S>,
        command: Command<*>,
        current: CachedState,
        reach: CommandReach,
    ): Boolean = try {
        admissible(decider, command, current, reach) == null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") // Decided again alone, where execute looks up the request (#8163).
        failure: Throwable,
    ) {
        Fatals.fatalIn(failure)?.let { throw it }
        false
    }

    /**
     * The observation of [entry]'s execution, observed as [commandType]: started in its caller's trace
     * ([QueuedCommand.trace]) when the batch runs in another's, so its stages, and what its stream carries for
     * delivery, are of its own request's trace.
     */
    internal suspend fun executing(entry: QueuedCommand, commandType: String): Observation {
        val trace = entry.trace
        return if (trace == null || currentCoroutineContext()[TraceContext] === trace) {
            observer.executing(entry.command, commandType)
        } else {
            withContext(trace) { observer.executing(entry.command, commandType) }
        }
    }

    /**
     * Appends the batch's streams and settles each: the outcomes of [members], in order. Each stream's append is
     * observed in its command's execution, from before the batch's append until its outcome is settled, the outcome
     * it is told, as a command alone's is.
     */
    internal suspend fun commitBatch(members: BatchMembers): List<BatchOutcome> = members.closing {
        val caller = currentCoroutineContext()
        withContext(NonCancellable) { commitUncancelled(members, caller) }
    }

    /** [commitBatch], where no cancellation reaches it; [caller] is the context the batch runs in. */
    private suspend fun commitUncancelled(members: BatchMembers, caller: CoroutineContext): List<BatchOutcome> {
        val batch = members.streams
        val observations = batch.map { member -> member.executing.within { observer.appending(member.stream) } }
        val appended = try {
            appendedOf(batch, observations, caller)
        } catch (
            @Suppress("TooGenericExceptionCaught") // It leaves the batch, whose observations end with it.
            aborting: Throwable,
        ) {
            aborted(batch, observations, aborting)
            throw aborting
        }
        // Whether a stream before did not commit, and whether surely not: then none after it was appended either.
        var stopped = false
        var surely = false
        // The lookups of the commands whose stream is unwritable, made when the first one is ([FailedLookups]).
        var lookups: FailedLookups? = null
        return batch.mapIndexed { at, member ->
            // Surely not appended: it fails its own command with its cause, wherever it stands.
            (appended[at] as? AppendOutcome.Unwritable)?.let { unwritable ->
                stopped = true
                surely = true
                return@mapIndexed member.failedWith(
                    unwritable.cause,
                    observations[at],
                    alone = batch.size == 1,
                    // A group answers every stream of the type unwritable: one bound for the batch's lookups.
                    lookups ?: FailedLookups().also { lookups = it },
                )
            }
            val settled = if (stopped) {
                // Not appended: handed back, and observed by the run that settles it.
                behindStopped(appended[at], surely) ?: run {
                    surely = true
                    member.attempt.compensate(CompensationReason.NOT_APPENDED)
                    return@mapIndexed BatchOutcome.Again
                }
            } else {
                appends.settledUncancelled(member.stream, appended[at])
            }
            // Behind a stream that stayed unknown, an unknown one leaves both as they are.
            if (settled !is AppendOutcome.Committed) {
                stopped = true
                surely = settled !is AppendOutcome.Unknown
            }
            settle(member, settled, observations[at], first = at == 0)
        }.also {
            // A stream after the last committed one evolved the cached state: it is dropped, and reloaded.
            if (stopped) states.take(batch.first().stream.ref)
        }
    }

    /**
     * The outcome of [member], whose stream's append [settled], observed by [appending]: its command's outcome, its
     * execution's observation ended with it; a conflict is decided again, and observed by the run that settles it,
     * but the [first] command's, decided again at once, alone, in the same execution's observation (an attempt that
     * conflicted, as a command alone's). Inline, as it was the batch's loop body: it adds no continuation per command.
     */
    @Suppress("NOTHING_TO_INLINE")
    private suspend inline fun settle(
        member: BatchMember,
        settled: AppendOutcome,
        appending: Observation,
        first: Boolean,
    ): BatchOutcome {
        if (settled !is AppendOutcome.Conflict || first) {
            appending.outcome(settled.observedName)
            appending.end()
        }
        return member.executing.within {
            try {
                appends.settleAppend(settled, member)?.let { outcome ->
                    member.executing.outcome(outcome.observedName)
                    member.executing.end()
                    BatchOutcome.Done(outcome)
                } ?: BatchOutcome.Again
            } catch (
                @Suppress("TooGenericExceptionCaught") // A refused stream fails its own command, as in execute.
                failure: Exception,
            ) {
                Fatals.fatalIn(failure)?.let { throw it }
                member.executing.ended(failure)
                BatchOutcome.Failed(failure)
            }
        }
    }

    /**
     * What the log answered for the streams of [batch], each append observed by [observations]. A log that throws said
     * nothing of any of them, so each is unknown ([Appends.unknownOf]); when what they carry for delivery cannot be
     * encoded, none was sent, so each is [AppendOutcome.Unwritable]. Thrown are a fatal error of the JVM, thrown by the
     * log or answered, and the cancellation of the [caller].
     */
    private suspend fun appendedOf(
        batch: List<BatchMember>,
        observations: List<Observation>,
        caller: CoroutineContext,
    ): List<AppendOutcome> {
        val streams = try {
            batch.mapIndexed { at, member ->
                val transport = member.attempt.transport(observations[at].trace)
                Append.of(member.stream, transport?.let(TransportCodec::encode))
            }
        } catch (
            @Suppress("TooGenericExceptionCaught") // Whatever failed, the append was not made.
            failure: Throwable,
        ) {
            Fatals.fatalIn(failure)?.let { throw it }
            return List(batch.size) { AppendOutcome.Unwritable(failure) }
        }
        val outcomes = try {
            log.appendAll(streams)
        } catch (
            @Suppress("TooGenericExceptionCaught") // Whatever it threw, the streams may be in the log.
            failure: Throwable,
        ) {
            val unknown = appends.unknownOf(failure, caller)
            return List(batch.size) { unknown }
        }
        outcomes.forEach { if (it is AppendOutcome.Unwritable) Fatals.fatalIn(it.cause)?.let { fatal -> throw fatal } }
        return outcomes
    }

    /**
     * Ends every started observation of [batch] with [error], which leaves its append: a fatal error of the JVM
     * (#8325), or the caller's cancellation. Nothing is compensated: the streams may be in the log.
     */
    private fun aborted(batch: List<BatchMember>, observations: List<Observation>, error: Throwable) {
        observations.forEach { it.ended(error) }
        batch.forEach { it.executing.ended(error) }
        states.take(batch.first().stream.ref)
    }
}

private inline fun <T> BatchMembers.closing(block: () -> T): T = try {
    block()
} finally {
    streams.forEach { it.attempt.close() }
}

/**
 * This member's command failed with [failure], the log having said that it wrote nothing of its stream: compensated,
 * and answered as [RequestCheck.failed] answers it, a duplicate when its request is committed ([lookups]); the
 * observation of its append, [appending], ended with [failure], and that of its execution with its answer. The commands
 * of a batch may fail with one instance (a store that could not be reached), so what a compensation meets joins it only
 * when the command is [alone] in its batch, and is logged otherwise: no command's answer carries another's.
 */
private suspend fun BatchMember.failedWith(
    failure: Throwable,
    appending: Observation,
    alone: Boolean,
    lookups: FailedLookups,
): BatchOutcome {
    if (alone) attempt.compensate(failure) else attempt.compensateLogged(command, failure)
    appending.ended(failure)
    val outcome = try {
        executing.within { lookups.duplicateOf(requests, failure, alone) }
    } catch (
        @Suppress("TooGenericExceptionCaught") // A StorageUnavailableException or fatal error from the lookup.
        lookupFailure: Throwable,
    ) {
        // A fatal error ends the node: thrown, as a fatal error deciding is.
        Fatals.fatalIn(lookupFailure)?.let { throw it }
        executing.ended(lookupFailure)
        return BatchOutcome.Failed(lookupFailure)
    }
    if (outcome == null) {
        executing.ended(failure)
        return BatchOutcome.Failed(failure)
    }
    executing.outcome(outcome.observedName)
    executing.end()
    return BatchOutcome.Done(outcome)
}

/**
 * The request lookups of a batch's commands that failed with nothing appended ([RequestCheck.failedDuplicate]). A
 * batch is appended and settled whatever its callers' cancellation, so once one lookup fails (the store does not
 * answer) none more is sent: each later command is answered [CommandOutcome.Unknown] with that lookup's failure (or
 * fails with it when it is a [StorageUnavailableException]), and a failed batch holds its aggregate for one lookup's
 * failure, not one per command. A lookup the backend cancels (no caller can cancel it here) is no answer: that command
 * and every later one fail with their own failure, as before, with no more lookups.
 *
 * The failure of a command that is not alone in its batch is not attached to a lookup's, which the later ones share: no
 * member's answer carries another member's cause (#8159).
 */
private class FailedLookups {
    private var failed: Throwable? = null
    private var cancelled = false

    /**
     * [RequestCheck.failedDuplicate] of [requests] for [failure]; once a lookup failed, [CommandOutcome.Unknown] of
     * that failure (or rethrown if [StorageUnavailableException]); once one was cancelled, null, with no lookup.
     */
    suspend fun duplicateOf(requests: RequestCheck, failure: Throwable, alone: Boolean): CommandOutcome? {
        if (cancelled) return null
        failed?.let { cached ->
            if (cached is StorageUnavailableException) throw cached
            return CommandOutcome.Unknown(cached)
        }
        return try {
            requests.failedDuplicate(failure, suppressFailure = alone).also { outcome ->
                // An undecided command name is specific to that request, not a store outage affecting later members (#11246).
                if (outcome is CommandOutcome.Unknown && outcome.cause !is UndecidedRetryException) {
                    failed = outcome.cause
                }
            }
        } catch (backend: CancellationException) {
            cancelled = true
            logger.debug(FailureReasons.DEFAULT.forLog(backend)) {
                "A lookup of ${requests.ref}'s failed batch was cancelled by its backend."
            }
            null
        } catch (
            @Suppress("TooGenericExceptionCaught") // Remembered (StorageUnavailableException), then thrown unchanged.
            lookupFailure: Throwable,
        ) {
            if (SourceCommits.isOfTheStore(lookupFailure)) failed = lookupFailure
            throw lookupFailure
        }
    }
}

/**
 * Compensates this attempt of [command] where no answer is what its compensations meet can join: their failures are
 * logged at the level of a compensation's failure without a cause ([AttemptScope.compensate]), in one line that names
 * the command, with each failure's stack trace and the [cause] it was compensated for; an attempt whose compensations
 * all ran logs nothing.
 */
private suspend fun AttemptScope.compensateLogged(command: Command<*>, cause: Throwable) {
    val failures = CompensationFailures(command, cause)
    compensate(failures)
    if (failures.suppressed.isNotEmpty()) logger.warn(FailureReasons.DEFAULT.forLog(failures)) { failures.message }
}

/**
 * What the compensations of [command] met, each suppressed in it, compensated for [cause]: a carrier, without a stack
 * trace of its own. A fatal error a compensation meets carries it, and [cause] with it.
 */
private class CompensationFailures(command: Command<*>, cause: Throwable) :
    Exception("The compensations of ${command.ref}'s command ${command.id} failed.", cause, true, false)

private val logger = KotlinLogging.logger(Kernel::class.java.name)

/**
 * [own], the outcome of a stream behind one of its batch that did not commit, when it may have committed with it: own
 * unknown, behind streams none of which [surely] did not commit, or committed, which the log holds whatever came
 * before it (a write that carried it, the one before it left unknown by a read that failed). A stream that may have
 * committed is never undone, as on the single path: an unknown one is answered unknown, as execute answers it, not read
 * again, since the read that left the one before it unknown failed or found nothing. Null when it surely was not
 * appended.
 */
private fun behindStopped(own: AppendOutcome, surely: Boolean): AppendOutcome? =
    own.takeIf { it is AppendOutcome.Committed || !surely && it is AppendOutcome.Unknown }

/**
 * Throws [failure], which abandons this attempt of [command] while it is decided in a batch, once it is compensated:
 * with [failure] when it is the [leading] command's, whose caller is answered with it; logged otherwise.
 */
private suspend fun AttemptScope.abandoned(command: Command<*>, leading: Boolean, failure: Throwable): Nothing {
    if (leading) compensate(failure) else compensateLogged(command, failure)
    throw failure
}

/**
 * [Appends.settleAppend] of [member]'s stream, which its batch's append [appended]. A tail call, so it adds no
 * continuation per command.
 */
private suspend fun Appends.settleAppend(appended: AppendOutcome, member: BatchMember): CommandOutcome? =
    settleAppend(appended, member.stream, member.evolved, member.attempt, member.commandType, member.requests)

/**
 * Runs [block] in this observation's context, as [me.ahoo.wow.spi.observation.observe] does, neither telling it what
 * [block] fails with nor ending it: the caller ends it, or drops it. For an observation without a context (one nobody
 * traces) it only runs [block].
 */
internal suspend inline fun <T> Observation.within(crossinline block: suspend () -> T): T =
    context.let { if (it === EmptyCoroutineContext) block() else withContext(it) { block() } }

/** Tells this observation it failed with [failure], and ends it, as [me.ahoo.wow.spi.observation.observe] does. */
internal fun Observation.ended(failure: Throwable) = failed(failure).also { end() }

/** The streams a batch takes, in order. */
internal class BatchMembers {
    val streams = ArrayList<BatchMember>()

    /** Whether a command failed deciding after the state was taken: it may have evolved it part way. */
    var tainted = false
}

/** One command of a batch, decided: its stream, the state after it, and the observation of its execution. */
internal class BatchMember(
    val command: Command<*>,
    val commandType: CommandType,
    val requests: RequestCheck,
    val attempt: AttemptScope,
    val stream: EventStreamRecord,
    val evolved: CachedState,
    val executing: Observation,
)
