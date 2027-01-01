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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withContext
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.log.TransportCodec
import me.ahoo.wow.spi.observation.ObservedOutcome
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.observe
import kotlin.coroutines.CoroutineContext

/**
 * How the [Kernel] appends a decided stream and settles what the append answered: the append observed, with what it
 * carries for delivery; an outcome that names this very append taken as committed, an unknown one settled by the
 * version slot it targeted, a conflict checked against the request key ([append]); and the command's outcome on
 * each, compensating an attempt whose events the log said it did not append ([settleAppend]). A log that throws said
 * nothing: its append is unknown, and gives nothing up.
 */
internal class Appends(
    private val log: EventLog,
    private val observer: Observer,
) {
    /**
     * Appends [stream] of [attempt], whatever the caller's cancellation, then [settleAppend]. A fatal error of the JVM
     * the append meets is thrown, and compensates nothing: the node is going down.
     */
    internal suspend fun appendSettled(
        stream: EventStreamRecord,
        evolved: CachedState,
        attempt: AttemptScope,
        commandType: CommandType,
        requests: RequestCheck,
    ): CommandOutcome? = try {
        val caller = currentCoroutineContext()
        val appended = withContext(NonCancellable) { appendObserved(stream, attempt, caller) }
        settleAppend(appended, stream, evolved, attempt, commandType, requests)
    } finally {
        attempt.close()
    }

    /**
     * Appends [stream] of [attempt], observed: what it carries for delivery holds the append's trace. When that cannot
     * be encoded, nothing was sent: the stream is [AppendOutcome.Unwritable]. [caller] is the context the command runs
     * in, which this is not: its cancellation does not reach here ([unknownOf]).
     */
    private suspend fun appendObserved(
        stream: EventStreamRecord,
        attempt: AttemptScope,
        caller: CoroutineContext,
    ): AppendOutcome {
        val appending = observer.appending(stream)
        return appending.observe {
            val transport = try {
                attempt.transport(appending.trace)?.let(TransportCodec::encode)
            } catch (
                @Suppress("TooGenericExceptionCaught") // Whatever failed, the append was not made.
                failure: Throwable,
            ) {
                Fatals.fatalIn(failure)?.let { throw it }
                appending.failed(failure)
                return@observe AppendOutcome.Unwritable(failure)
            }
            append(stream, transport, caller).also {
                if (it is AppendOutcome.Unwritable) appending.failed(it.cause) else appending.outcome(it.observedName)
            }
        }
    }

    /** The outcome of an attempt whose [stream] was [appended]; null on a version conflict, decided again. */
    internal suspend fun settleAppend(
        appended: AppendOutcome,
        stream: EventStreamRecord,
        evolved: CachedState,
        attempt: AttemptScope,
        commandType: CommandType,
        requests: RequestCheck,
    ): CommandOutcome? = when (appended) {
        is AppendOutcome.Committed -> {
            requests.committed(stream, evolved)
            val rejection = stream.rejection
            if (rejection == null) {
                attempt.afterAppend()
            } else {
                // The refused decision's reservations are released, as for a rejection that writes nothing.
                attempt.compensate(CompensationReason.REJECTED)
                observer.rejected(stream.ref.type, commandType.name, rejection, attempt.command, withEvents = true)
            }
            CommandOutcome.Committed(
                stream,
                appended.position,
                evolved.state,
                if (rejection == null) attempt.results() else emptyMap(),
                evolved.deleted,
                evolved.schedules,
                evolved.first,
                rejection,
                evolved.leftOut,
            )
        }

        is AppendOutcome.AlreadyCommitted -> {
            attempt.compensate(CompensationReason.DUPLICATE)
            // Answered as the request-id lookup answers it: within the scope that sent it. With the recent
            // requests, a request id reused on another aggregate of the type reaches only this key.
            requests.duplicateOf(appended.existing)
        }

        is AppendOutcome.Conflict -> {
            attempt.compensate(CompensationReason.CONFLICT)
            // Decided again only once compensated, and only while the caller still waits.
            currentCoroutineContext().ensureActive()
            null
        }

        is AppendOutcome.Unknown -> CommandOutcome.Unknown(appended.cause)
        is AppendOutcome.Rejected -> {
            // Nothing of this attempt was committed and nothing will be: compensated, and failed as a refusing backend
            // always failed, unless the request is committed (a retry decided again on a later state).
            attempt.compensate(CompensationReason.REFUSED)
            requests.failed(appended.cause)
        }

        // Surely not appended: the command fails with its cause, a duplicate instead when its request is committed. A
        // cause fatal to the JVM is the node's: thrown, and nothing compensated, as in a batch.
        is AppendOutcome.Unwritable -> {
            Fatals.fatalIn(appended.cause)?.let { throw it }
            attempt.compensate(appended.cause)
            requests.failed(appended.cause)
        }

        // The request was voided: nothing of it is committed and nothing ever will be, so its retries meet the void too.
        is AppendOutcome.Voided -> {
            attempt.compensate(CompensationReason.VOIDED)
            requests.voided(appended.sourceAppendId)
        }
    }

    /**
     * [settled], where no caller can cancel it: a read its backend cancels tells nothing, as one that fails, so the
     * [outcome] stands; one that names a commit of the request, this append itself perhaps, is unknown then.
     */
    internal suspend fun settledUncancelled(stream: EventStreamRecord, outcome: AppendOutcome): AppendOutcome = try {
        settled(stream, outcome)
    } catch (backend: CancellationException) {
        Fatals.fatalIn(backend)?.let { throw it }
        logger.debug(FailureReasons.DEFAULT.forLog(backend)) {
            "Settling the append of ${stream.ref}@${stream.version} was cancelled by its backend."
        }
        if (outcome is AppendOutcome.AlreadyCommitted) AppendOutcome.Unknown(backend) else outcome
    }

    /** [outcome] of [stream]'s append, settled as [append] settles it. */
    internal suspend fun settled(stream: EventStreamRecord, outcome: AppendOutcome): AppendOutcome = when (outcome) {
        is AppendOutcome.Unknown -> settleUnknown(stream, outcome)
        is AppendOutcome.AlreadyCommitted -> duplicateOf(stream, outcome)
        is AppendOutcome.Conflict -> settleConflict(stream, outcome)
        else -> outcome
    }

    /**
     * Appends [stream] with [transport]. An outcome that names this very append ([EventStreamRecord.appendId]) is this
     * append committed: when the outcome is unknown, the version slot it targeted,
     * which only one stream can ever hold (the 9.3 rule), decides it (ours means committed, another stream of the
     * request a duplicate, another request a conflict, none stays unknown); and a duplicate the backend reports may be
     * its own retry of this append. Treating either as a duplicate would compensate what is a fact.
     * A conflict is checked against the request key before the command is decided again: a backend that
     * compares the version first reports a retry of the request at the same version as a conflict, and deciding it
     * again would run the decision's I/O twice.
     *
     * A log that throws has said nothing of [stream], which may stand in it: an unknown outcome ([unknownOf]).
     */
    private suspend fun append(
        stream: EventStreamRecord,
        transport: ByteArray?,
        caller: CoroutineContext,
    ): AppendOutcome {
        val outcome = try {
            log.append(stream, transport)
        } catch (
            @Suppress("TooGenericExceptionCaught") // Whatever it threw, the stream may be in the log.
            failure: Throwable,
        ) {
            unknownOf(failure, caller)
        }
        return settledUncancelled(stream, outcome)
    }

    /**
     * What the log's throw of [failure] says of an append: nothing, so it is unknown, as a write a store threw may have
     * been written ([me.ahoo.wow.spi.store.Store]). A fatal error of the JVM is thrown on, and so is the caller's own
     * cancellation, which only [caller] tells, the context the command runs in: an append runs where no cancellation
     * reaches it, so its own context is always active. A cancellation the backend throws while the caller is active is
     * such a failure.
     */
    internal fun unknownOf(failure: Throwable, caller: CoroutineContext): AppendOutcome.Unknown {
        Fatals.fatalIn(failure)?.let { throw it }
        if (failure is CancellationException) caller.ensureActive()
        return AppendOutcome.Unknown(failure)
    }

    /** [duplicate] of [stream]: [stream] itself committed when it names this very append. */
    private suspend fun duplicateOf(
        stream: EventStreamRecord,
        duplicate: AppendOutcome.AlreadyCommitted
    ): AppendOutcome =
        if (duplicate.existing.isAppendOf(stream)) committedAt(stream, duplicate) else duplicate

    /**
     * The [conflict] of [stream], unless its request is committed: then a duplicate, or this append itself; or voided,
     * when the request was voided, which no decision on a later state changes. A failing lookup leaves the conflict,
     * decided again as before.
     */
    private suspend fun settleConflict(stream: EventStreamRecord, conflict: AppendOutcome.Conflict): AppendOutcome {
        val existing = try {
            log.findByRequestId(stream.ref, stream.requestId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // Whatever non-fatal failure stops the lookup, the conflict stands.
            failure: Throwable,
        ) {
            Fatals.fatalIn(failure)?.let { throw it }
            if (logger.isDebugEnabled()) {
                logger.debug(FailureReasons.DEFAULT.forLog(failure)) {
                    "The request of ${stream.ref}@${stream.version} could not be looked up again: " +
                        "${FailureReasons.DEFAULT.reasonOf(failure)}."
                }
            }
            null
        }
        return when (existing) {
            null -> conflict
            is EventStreamRecord -> duplicateOf(stream, AppendOutcome.AlreadyCommitted(existing))
            // With its source, which is compared once the attempt is compensated, never inside this lookup.
            is RequestLookup.Voided -> AppendOutcome.Voided.of(existing.sourceAppendId)
        }
    }

    /** Reads the version slot an [unknown] append of [stream] targeted; a failing read leaves it unknown. */
    private suspend fun settleUnknown(stream: EventStreamRecord, unknown: AppendOutcome.Unknown): AppendOutcome {
        val slot = try {
            log.readEntries(stream.ref, stream.version, stream.version).firstOrNull()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // Whatever non-fatal failure stops the read, it stays unknown.
            failure: Throwable,
        ) {
            Fatals.fatalIn(failure)?.let { throw it }
            unknown.cause.suppress(failure)
            return unknown
        }
        return when {
            slot == null -> unknown
            slot.stream.isAppendOf(stream) -> AppendOutcome.Committed(slot.position)
            slot.stream.requestId == stream.requestId -> AppendOutcome.AlreadyCommitted(slot.stream)
            else -> AppendOutcome.Conflict(stream.version)
        }
    }

    /**
     * [stream], which the backend reported [duplicate] of itself, committed at its position. Committed it is, so it is
     * never compensated: when its position cannot be read, the outcome is unknown, which compensates nothing either.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever stops the read, the commit stands; its outcome is unknown.
    private suspend fun committedAt(
        stream: EventStreamRecord,
        duplicate: AppendOutcome.AlreadyCommitted
    ): AppendOutcome {
        val position = try {
            log.positionOf(stream.ref, stream.version)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            Fatals.fatalIn(failure)?.let { throw it }
            return AppendOutcome.Unknown(failure)
        }
        val existing = duplicate.existing
        return position?.let { AppendOutcome.Committed(it) } ?: AppendOutcome.Unknown(
            IllegalStateException("${existing.ref}@${existing.version} is committed without a position."),
        )
    }

    /**
     * Whether this committed stream is the append of [stream] itself, not another append of its request: by the id of
     * the append alone, since two nodes may decide one command at one version in the same millisecond.
     */
    private fun EventStreamRecord.isAppendOf(stream: EventStreamRecord): Boolean = appendId == stream.appendId
}

private val logger = KotlinLogging.logger(Kernel::class.java.name)

/** How an append ended, as its observation names it. */
internal val AppendOutcome.observedName: ObservedOutcome
    get() = when (this) {
        is AppendOutcome.Committed -> ObservedOutcome.COMMITTED
        is AppendOutcome.AlreadyCommitted -> ObservedOutcome.DUPLICATE
        is AppendOutcome.Conflict -> ObservedOutcome.CONFLICT
        is AppendOutcome.Unknown -> ObservedOutcome.UNKNOWN
        is AppendOutcome.Rejected -> ObservedOutcome.REJECTED
        // Observed as the failure it is: its append's observation is told its cause instead.
        is AppendOutcome.Unwritable -> ObservedOutcome.ERROR

        // Not appended, for good, as a refused stream is.
        is AppendOutcome.Voided -> ObservedOutcome.REJECTED
    }

/** Adds [failure] to what this one suppresses, but for itself: a driver may throw one instance twice. */
internal fun Throwable.suppress(failure: Throwable) {
    if (failure !== this) addSuppressed(failure)
}
