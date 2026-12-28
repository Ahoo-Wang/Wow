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

package me.ahoo.wow.runtime.subscription

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.kernel.AttemptSlot
import me.ahoo.wow.kernel.AttemptWatch
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.kernel.HandlerTimeoutException
import me.ahoo.wow.kernel.HandlingRejectedException
import me.ahoo.wow.runtime.CommandBusyException
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.observation.Observation
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedOutcome
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.observe
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.FailureClass
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * How a [SubscriptionWorker] handles one entry: its [subscription]'s handler attempted within its budget ([retry]), each
 * failure classified ([classification]), behind the partition's systemic [pause] and backpressure [throttles], which
 * the worker owns and hands over, and, for a sink's, behind the room its records take ([ExternalSink.records]), and
 * observed by [observer]. The worker runs it in the entry's lane; it holds no lock and no state of its own.
 */
internal class EntryHandling(
    private val group: CheckpointGroup,
    private val subscription: Subscription,
    private val partition: Int,
    private val source: EntrySource,
    private val options: SubscriptionOptions,
    /** How the handler is retried before its aggregate is parked: its subscription's budget. */
    private val retry: RetryPolicy,
    private val classification: FailureClassification,
    private val pause: PartitionPause,
    private val throttles: PartitionThrottles,
    private val observer: Observer,
    /** The jitter of the backpressure backoff. */
    private val random: Random,
    /** The sequence up to which the partition of the log holds imported history; 0 for none, and for a topic. */
    private val importedThrough: Long,
    /** The worker's handlings as its stop sees them: what is given up as it stops leaves them ([giveUp]). */
    private val running: RunningHandlings = RunningHandlings(),
    /** Epoch millisecond when this worker opened its partition: earlier commits are historical replays. */
    private val startedAt: Long = Long.MIN_VALUE,
    /** Monotonic clock used to measure attempt durations and solo-pause shares for [InPlaceBudget]. */
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    /**
     * What times out an attempt that outlasts the budget's timeout, null when it has none: the lanes' watch, which the
     * worker's lanes run ([AggregateLanes]).
     */
    val watch: AttemptWatch? = retry.timeout.takeIf { it.isFinite() }?.let { AttemptWatch(it) }

    /** What bounds the bytes a sink's records hold, over all its partitions; null for any other subscription. */
    private val records: RecordBudget? = subscription.externalSink?.records

    /** Optional pre-attempt admission gate (e.g. snapshot backfill throttling); null for most subscriptions. */
    private val admission: EntryAdmission? = subscription.admission

    /**
     * Runs the handler with its subscription's retries ([retry]), each attempt recorded in [slot], its lane's; returns
     * what it did, or the last failure once the retries are spent. An attempt that outlasts the budget's timeout is
     * cancelled by the [watch] and fails with a [HandlerTimeoutException]. A [HandlingRejectedException] is not retried:
     * a business outcome does not change.
     *
     * It is observed in [observed], which it ends: one a run of the entry's lane started and did not finish
     * ([LaneRuns]), or its own.
     *
     * [beforeFirstAttempt] is asked once, when the first attempt has passed its throttle and the partition's pause and,
     * for a sink's, has the room its record takes, and is about to run: a parked entry's retry is counted there, so one
     * that waits for any of them and is given up by a stop counts for nothing. The attempt holds all it passed while it
     * is asked, outside the handler's timeout: what it calls bounds that itself, as the ledger does each of its calls.
     * False: the handler does not run, and the result is a [LeaseLostException]. What it throws is thrown, neither the
     * handler's failure nor the partition's.
     *
     * [awaitCommands] is what the handler tells the commands it is about to send to other contexts
     * ([SubscribedEntry.awaitCommands]). What it throws fails the attempt, like anything else the handler asks for.
     */
    suspend fun handle(
        sourced: SourcedEntry,
        slot: AttemptSlot,
        observed: Observation = observation(sourced),
        parkedRetry: Boolean = false,
        beforeFirstAttempt: (suspend () -> Boolean)? = null,
        awaitCommands: (suspend (Set<String>) -> Unit)? = null,
        initialSpent: Duration = Duration.ZERO,
    ): Result<HandledEntry> {
        if (observed === Observation.NONE) {
            return retried(sourced, slot, parkedRetry, beforeFirstAttempt, awaitCommands, initialSpent = initialSpent)
        }
        return observed.observe {
            retried(sourced, slot, parkedRetry, beforeFirstAttempt, awaitCommands, initialSpent = initialSpent)
                .also { handled ->
                    when (val failure = handled.exceptionOrNull()) {
                        null -> Unit
                        // No handler ran here: the entry is another owner's to handle, or a later scan's.
                        is LeaseLostException -> observed.outcome(ObservedOutcome.SKIPPED)
                        else -> observed.failed(failure)
                    }
                }
        }
    }

    /**
     * Runs what the subscription does once a retry handled its aggregate's entries, [last] the last of them
     * ([Subscription.afterRetry]), attempted as [last] is handled, and observed as no handling of it. It builds no
     * record, so for a sink's it neither waits for the room of one nor takes it.
     */
    suspend fun afterRetry(last: SourcedEntry, slot: AttemptSlot): Result<HandledEntry> {
        val work = subscription.afterRetry ?: return Result.success(HandledEntry.NOTHING)
        return retried(last, slot, parkedRetry = true, work = work)
    }

    /** The observation of a handling of [sourced], in the trace the entry carries; its caller ends it. */
    fun observation(sourced: SourcedEntry): Observation {
        if (observer === Observer.NONE) {
            return Observation.NONE
        }
        val trace = sourced.transport?.trace.orEmpty()
        return observer.handling(group, subscription.name, subscription.context, sourced.stream, trace, source.topic)
    }

    /** Whether the partition is paused on a systemic failure: each attempt then waits for its turn to probe. */
    val paused: Boolean get() = pause.isPaused

    /**
     * One attempt of a run of [first]'s aggregate's entries ([block]), as an attempt of one entry is made: behind the
     * partition's pause and throttle, within the budget's timeout, a run with entries done reported to both as a
     * success; a sink's has room for its first record by then. A fatal error or the lane's own cancellation is thrown;
     * anything else [block] throws, a cancellation not the lane's or a stack overflow among them, is the run's failure,
     * at its first entry. The failure is neither classified nor charged: the entry it ended at is handled alone next,
     * which is.
     */
    @Suppress("TooGenericExceptionCaught") // A failure of the run is its result, whatever it is.
    suspend fun attemptRun(first: SourcedEntry, slot: AttemptSlot, block: suspend () -> RunHandled): RunHandled {
        val throttle = throttles.live
        val entered = tryEnter(first.stream.ref.type, throttle) ?: enter(first.stream.ref, throttle)
        val started = timeSource.markNow()
        val handled = try {
            timed(slot, entered.grant) { block() } ?: RunHandled(0, timeoutOf(first))
        } catch (failure: Throwable) {
            Fatals.fatalIn(failure)?.let { throw it }
            currentCoroutineContext().ensureActive()
            RunHandled(0, failure)
        } finally {
            leave(entered, throttle)
        }
        val unpacedFailure = handled.failure?.takeIf {
            handled.done == 0 && subscription.minRunInterval == Duration.ZERO
        }
        val took = if (unpacedFailure != null &&
            classification.classify(unpacedFailure, subscription.retry) != FailureClass.SYSTEMIC
        ) {
            started.elapsedNow()
        } else {
            Duration.ZERO
        }
        if (handled.done > 0) {
            succeeded(first.stream.ref, throttle)
        }
        return RunHandled(handled.done, handled.failure, handled.more, took)
    }

    /**
     * A handler may fail with anything: a [CancellationException] that is not this lane's own, such as
     * the handler's own `withTimeout` firing, or an [Error] such as [NotImplementedError] or [StackOverflowError], is a
     * failure like any other, retried and then parked, so the lane goes on and the checkpoint moves. Only the
     * cancellation of the lane itself stops the retries, and a fatal error ([Fatals.fatalIn]: out of memory, say)
     * propagates at once, to stop the lane ([drain]).
     *
     * Each failure is classified ([classification]): an unrecoverable one returns at once, so
     * the aggregate parks without a retry; a recoverable one is retried within the budget; a systemic one, or any
     * failure while the partition is paused but its aggregate's own ([me.ahoo.wow.kernel.AggregateOwnFailure]), is the
     * partition's ([pause]): the entry is tried again once the pause lets it, spending no attempt.
     *
     * A downstream that pushed back ([FailureClass.BACKPRESSURE]: a command refused as busy, a wait
     * that ran out, a busy query store, a 429 with `Retry-After`) is not a failure of the aggregate:
     * the entry is tried again after the backpressure backoff with jitter, at least the `Retry-After`, without
     * spending an attempt of the handler's budget, and the partition's throttle ([throttles]) slows down until attempts
     * succeed again; once [BackpressureOptions.maxAttempts] are spent, the aggregate parks as after any spent budget.
     * It never pauses the partition, which would only slow the overloaded downstream's recovery further.
     */
    @Suppress("TooGenericExceptionCaught", "CyclomaticComplexMethod", "LongMethod")
    private suspend fun retried(
        sourced: SourcedEntry,
        slot: AttemptSlot,
        parkedRetry: Boolean = false,
        /** Whether the first attempt may run ([handle]); null: it may. */
        beforeFirstAttempt: (suspend () -> Boolean)? = null,
        /** What the handler tells the commands it sends to other contexts ([handle]); null: nothing awaits them. */
        awaitCommands: (suspend (Set<String>) -> Unit)? = null,
        /** What each attempt does for the aggregate in place of handling [sourced]; null: it handles it. */
        work: (suspend (AggregateRef) -> Unit)? = null,
        /** Time already spent on this entry in a failed shared run ([LaneRuns]). */
        initialSpent: Duration = Duration.ZERO,
    ): Result<HandledEntry> {
        val ref = sourced.stream.ref
        val throttle = throttles.of(parkedRetry)
        val needsRoom = work == null
        val budget = InPlaceBudget(retry.maxInPlace, options.systemic.maxBackoff, timeSource)
        budget.attempted(initialSpent)
        var failures = 0
        var pushedBack = 0
        var unasked = beforeFirstAttempt
        while (true) {
            val entered = tryEnter(ref.type, throttle, needsRoom) ?: enter(ref, throttle, needsRoom)
            if (unasked != null) {
                if (!mayStart(unasked, entered, throttle)) {
                    return Result.failure(LeaseLostException())
                }
                unasked = null
            }
            val started = timeSource.markNow()
            val failure = try {
                val handled = attempt(sourced, slot, entered.grant, parkedRetry, awaitCommands, work)
                succeeded(ref, throttle)
                return Result.success(handled)
            } catch (rejected: HandlingRejectedException) {
                Fatals.fatalIn(rejected)?.let { throw it }
                // The handler reached a decision: what it depends on answers.
                succeeded(ref, throttle)
                return Result.failure(rejected)
            } catch (failure: Throwable) {
                // Never retried: the lane stops ([drain]).
                Fatals.fatalIn(failure)?.let { throw it }
                // The lane's own cancellation propagates; any other is the handler's failure.
                currentCoroutineContext().ensureActive()
                failure
            } finally {
                leave(entered, throttle)
            }
            val took = started.elapsedNow()
            if (running.stop.isCompleted) {
                giveUp(ref)
            }
            val kind = classification.classify(failure, subscription.retry)
            if (kind == FailureClass.SYSTEMIC && budget.heldByPause(pause.soloResumes, took) && budget.spent()) {
                pause.leaveOutage(ref)
                return Result.failure(failure)
            }
            if (pause.failed(ref, kind, failure, entered.probing)) {
                continue
            }
            budget.attempted(took)
            if (kind == FailureClass.BACKPRESSURE) {
                // Never the partition's pause: this entry backs off, the partition slows down.
                pushedBack++
                throttle.backpressure(ref)
                observer.observed(ObservedEvent.Backpressured(group, subscription.name, partition, codeOf(failure)))
                if (pushedBack >= options.backpressure.maxAttempts) {
                    return Result.failure(failure)
                }
                val retryAfter = FailureClassification.retryAfterOf(failure)
                val wait = options.backpressure.backoff(pushedBack, retryAfter, random.nextDouble())
                if (budget.spent(wait)) {
                    return Result.failure(failure)
                }
                logger.debug {
                    "Subscription ${subscription.name} met backpressure at $ref: ${classification.reasonOf(failure)}."
                }
                backOff(ref, wait)
                budget.waited(wait)
                continue
            }
            failures++
            if (kind == FailureClass.UNRECOVERABLE ||
                failure is UndecodableEntryException ||
                failures >= retry.maxAttempts
            ) {
                return Result.failure(failure)
            }
            val wait = retry.backoff(failures)
            if (budget.spent(wait)) {
                return Result.failure(failure)
            }
            backOff(ref, wait)
            budget.waited(wait)
        }
    }

    /** Enters an attempt that has nothing to wait for; null when it has, holding nothing ([enter]). */
    private fun tryEnter(type: AggregateType, throttle: PartitionThrottle, needsRoom: Boolean = true): Entered? {
        if (!pause.tryAdmitFast() || !throttle.tryAcquireFast()) {
            return null
        }
        val grant = if (records != null && needsRoom) {
            records.tryEnter() ?: run {
                throttle.release()
                return null
            }
        } else {
            null
        }
        val permit = if (admission != null && needsRoom) {
            admission.tryEnter(type) ?: run {
                grant?.close()
                throttle.release()
                return null
            }
        } else {
            null
        }
        return if (grant == null && permit == null) PLAIN else Entered(probing = false, grant, permit)
    }

    /**
     * Passes what an attempt for [ref] waits for, in this order: [throttle] and the partition's pause ([admitted]),
     * then, for a sink's that builds records ([needsRoom]), the room they take, and any pre-attempt [admission]. A
     * wait there is an attempt not started: its handler's timeout does not run, it holds no room, and a stop gives it
     * up at once ([giveUp]), holding nothing.
     *
     * A partition that paused while the attempt waited lets no attempt through but its probe: any other gives
     * everything back and starts over, behind the pause.
     */
    private suspend fun enter(ref: AggregateRef, throttle: PartitionThrottle, needsRoom: Boolean = true): Entered {
        while (!running.stop.isCompleted) {
            val admitted = if (admitted(ref, throttle)) PROBE else PLAIN
            if (!needsRoom || (records == null && admission == null)) {
                return admitted
            }
            val grant = records?.let { enterGate(ref, admitted, throttle) { it.enter(running.stop) } }
            val withGrant = if (grant == null) admitted else Entered(admitted.probing, grant)
            // A paused partition's recovery probe bypasses pre-attempt pacing so outages recover promptly.
            val gate = admission?.takeIf { !admitted.probing }
            val permit = gate?.let { enterGate(ref, withGrant, throttle) { it.enter(ref.type, running.stop) } }
            val entered = if (permit == null) withGrant else Entered(withGrant.probing, withGrant.grant, permit)
            if (entered.probing || !paused) {
                return entered
            }
            leave(entered, throttle)
        }
        giveUp(ref)
    }

    @Suppress("TooGenericExceptionCaught") // Releases what was already acquired on cancellation or failure.
    private suspend fun <T : Any> enterGate(
        ref: AggregateRef,
        held: Entered,
        throttle: PartitionThrottle,
        acquire: suspend () -> T?,
    ): T {
        val acquired = try {
            acquire()
        } catch (failure: Throwable) {
            leave(held, throttle)
            throw failure
        }
        if (acquired == null) {
            leave(held, throttle)
            giveUp(ref)
        }
        return acquired
    }

    /** Gives back what an attempt [entered] with, in the reverse order, the longest waiters of each let in. */
    private fun leave(entered: Entered, throttle: PartitionThrottle) {
        entered.permit?.close()
        entered.grant?.close()
        pause.release(entered.probing)
        throttle.release()
    }

    /**
     * Passes [throttle] and the partition's pause before an attempt for [ref]: whether it holds the pause's probe.
     * [throttle] comes first so an attempt waiting under a full throttle never holds the partition's single probe while
     * suspended (#10337). A stop gives the wait up ([giveUp]), holding nothing.
     */
    @Suppress("TooGenericExceptionCaught") // Releases the throttle on cancellation or any failure before rethrowing.
    private suspend fun admitted(ref: AggregateRef, throttle: PartitionThrottle): Boolean {
        if (!throttle.acquire(running.stop)) {
            giveUp(ref)
        }
        val probing = try {
            pause.admit(running.stop)
        } catch (failure: Throwable) {
            throttle.release()
            throw failure
        }
        if (probing == null) {
            throttle.release()
            giveUp(ref)
        }
        return probing
    }

    /**
     * Asks [starts], the pause, [throttle] and any record room passed ([enter]), whether the first attempt may run.
     * When it may not, or the asking fails or is cancelled, everything [entered] holds is given back: no attempt was
     * made, so the pause hears neither a failure nor a success.
     */
    private suspend fun mayStart(
        starts: suspend () -> Boolean,
        entered: Entered,
        throttle: PartitionThrottle,
    ): Boolean {
        var may = false
        try {
            may = starts()
        } finally {
            if (!may) {
                leave(entered, throttle)
            }
        }
        return may
    }

    /** Waits [backoff] before the next attempt for [ref]: a retry not started, which a stop gives up at once. */
    private suspend fun backOff(ref: AggregateRef, backoff: Duration) {
        if (withTimeoutOrNull(backoff) { running.stop.await() } != null) {
            giveUp(ref)
        }
    }

    /**
     * Gives [ref]'s entry up as the worker stops: neither retried nor parked, it was not handled, so its checkpoint
     * stays before it and the next owner handles it. The stop no longer waits for it; its lane's cancellation ends it.
     */
    private suspend fun giveUp(ref: AggregateRef): Nothing {
        running.givenUp(ref)
        awaitCancellation()
    }

    private fun succeeded(ref: AggregateRef, throttle: PartitionThrottle) {
        pause.succeeded(ref)
        throttle.succeeded()
    }

    /** The code a backpressure [failure] names: the downstream's error code, its own or a cause's, else its class's full name. */
    private fun codeOf(failure: Throwable): String =
        generateSequence(failure) { it.cause.takeIf { cause -> cause !== it } }.take(MAX_CAUSES).firstNotNullOfOrNull {
            when (it) {
                is CommandBusyException -> ResultCodes.BUSY
                is WowProblemException -> it.code
                else -> null
            }
        } ?: failure.javaClass.name

    /** One attempt of the handler, or of [work] in its place, within the budget's timeout when it has one. */
    private suspend fun attempt(
        sourced: SourcedEntry,
        slot: AttemptSlot,
        grant: RecordBudget.Grant?,
        parkedRetry: Boolean,
        awaitCommands: (suspend (Set<String>) -> Unit)?,
        work: (suspend (AggregateRef) -> Unit)?,
    ): HandledEntry =
        timed(slot, grant) { decodeAndHandle(sourced, parkedRetry, awaitCommands, work) } ?: throw timeoutOf(sourced)

    /**
     * Runs [block] as one attempt recorded in [slot], in a scope of its own whether the budget has a timeout or not: a
     * coroutine the handler launched on its context that fails fails the attempt, never the lane (#10761). That scope
     * holds [grant], where a sink finds what its records may take. Null once the [watch], which sweeps [slot], timed it
     * out ([AttemptWatch.run]); that null is the attempt's end, never a reason to run [block] again. With no watch
     * nothing times it out.
     */
    private suspend inline fun <T : Any> timed(
        slot: AttemptSlot,
        grant: RecordBudget.Grant?,
        crossinline block: suspend () -> T,
    ): T? = AttemptWatch.watched(
        slot,
        watch?.nanos ?: AttemptWatch.SYSTEM_NANOS,
        grant ?: EmptyCoroutineContext,
    ) { block() }

    private fun timeoutOf(sourced: SourcedEntry) =
        HandlerTimeoutException(subscription.name, sourced.stream.ref, sourced.stream.version, retry.timeout)

    private suspend fun decodeAndHandle(
        sourced: SourcedEntry,
        parkedRetry: Boolean,
        awaitCommands: (suspend (Set<String>) -> Unit)?,
        work: (suspend (AggregateRef) -> Unit)?,
    ): HandledEntry {
        if (work != null) {
            work(sourced.stream.ref)
            return HandledEntry.NOTHING
        }
        val decoded = decode(sourced, parkedRetry).let {
            if (awaitCommands == null) it else it.copy(awaitCommands = awaitCommands)
        }
        val unit = subscription.unitHandler
        if (unit != null) {
            unit(decoded)
            return HandledEntry.NOTHING
        }
        return subscription.handle(decoded)
    }

    /**
     * [sourced] as its subscription's handler gets it: decoded, with its message, publication, import and replay marked,
     * and whether a [parkedRetry] hands it over.
     */
    suspend fun decode(sourced: SourcedEntry, parkedRetry: Boolean = false): SubscribedEntry {
        (sourced.message as? UndecodableMessage)?.let { throw UndecodableEntryException(it.failure) }
        val imported = sourced.published?.imported ?: (sourced.position.sequence <= importedThrough)
        val isReplayed = parkedRetry || imported || sourced.stream.commitTime < startedAt
        if (subscription.decoder === EntryDecoder.RECORDS) {
            return SubscribedEntry(
                stream = sourced.stream,
                position = sourced.position,
                events = sourced.stream.events,
                transport = sourced.transport,
                published = sourced.published,
                message = sourced.message,
                imported = imported,
                replayed = isReplayed,
                retried = parkedRetry,
                incarnation = source.incarnation,
            )
        }
        val decoded = subscription.decoder.decode(sourced.stream, sourced.position, sourced.transport)
        return if (sourced.published == null && sourced.message == null && !isReplayed) {
            decoded
        } else {
            decoded.copy(
                published = sourced.published,
                message = sourced.message,
                imported = imported,
                replayed = isReplayed,
                retried = parkedRetry,
                incarnation = source.incarnation,
            )
        }
    }
}

/**
 * What an attempt entered with, and gives back as it ends: a place under the partition's throttle, the pause's probe
 * when [probing], and what its records may take ([grant]), for a sink's.
 */
private class Entered(val probing: Boolean, val grant: RecordBudget.Grant?, val permit: AutoCloseable? = null)

/** Pre-attempt admission gate for a subscription: waits outside handler timeouts and gives up immediately on [stop]. */
@InternalWowApi
interface EntryAdmission {
    fun tryEnter(type: AggregateType): AutoCloseable?
    suspend fun enter(type: AggregateType, stop: Deferred<Unit>): AutoCloseable?
}

/** What an attempt that takes no record room enters with, as the pause's probe or not: shared, it allocates nothing. */
private val PLAIN = Entered(probing = false, grant = null)
private val PROBE = Entered(probing = true, grant = null)

/** The worker's: its handlings are logged as they were. */
private val logger = KotlinLogging.logger(SubscriptionWorker::class.java.name)

/** The causes [EntryHandling.codeOf] looks through at most. */
private const val MAX_CAUSES = 16

/**
 * Ends this observation of an entry's handling as skipped ([ObservedOutcome.SKIPPED]): the subscription passed over the
 * entry, behind its aggregate's park or as a copy of one it handled, instead of handling it.
 */
internal fun Observation.skipped() {
    outcome(ObservedOutcome.SKIPPED)
    end()
}

/**
 * What a stop tells the work it abandons: an entry's handling not finished. An operator's retry or skip answers as
 * stopped here instead (#9783).
 */
internal const val STOPPED = "The subscription runtime stopped."

/** Ends this observation of an entry's handling with the stop's cancellation: a stop abandoned the entry. */
internal fun Observation.abandoned() {
    failed(CancellationException(STOPPED))
    end()
}
