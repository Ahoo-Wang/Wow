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
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.log.TransportCodec
import me.ahoo.wow.spi.observation.ObservedOutcome
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.observe

/**
 * How the [Kernel] appends a decided stream and settles what the append answered: the append observed, with what it
 * carries for delivery; an outcome that names this very append taken as committed, an unknown one settled by the
 * version slot it targeted, a conflict checked against the request key ([append]); and the command's outcome on
 * each, compensating an attempt whose events are surely not appended ([settleAppend]).
 */
internal class Appends(
    private val log: EventLog,
    private val observer: Observer,
) {
    /**
     * [appendObserved], compensating [attempt] when the append throws: a backend throws only what surely wrote
     * nothing, such as a store it could not reach before sending the append (the retryable storage error).
     */
    internal suspend fun appendCompensating(stream: EventStreamRecord, attempt: AttemptScope): AppendOutcome = try {
        appendObserved(stream, attempt)
    } catch (
        @Suppress("TooGenericExceptionCaught") // Compensates whatever failed, then rethrows it unchanged.
        failure: Throwable,
    ) {
        attempt.compensate(failure)
        throw failure
    }

    /**
     * [appendCompensating], whatever the caller's cancellation, then [settleAppend]: an append that throws, having
     * written nothing, fails as [RequestCheck.failed] answers its failure, a duplicate when the request is committed.
     */
    internal suspend fun appendSettled(
        stream: EventStreamRecord,
        evolved: CachedState,
        attempt: AttemptScope,
        commandType: CommandType,
        requests: RequestCheck,
    ): CommandOutcome? {
        val appended = try {
            withContext(NonCancellable) { appendCompensating(stream, attempt) }
        } catch (
            @Suppress("TooGenericExceptionCaught") // Compensated already: thrown unless its request is committed.
            failure: Throwable,
        ) {
            return requests.failed(failure)
        }
        return settleAppend(appended, stream, evolved, attempt, commandType, requests)
    }

    /** Appends [stream] of [attempt], observed: what it carries for delivery holds the append's trace. */
    private suspend fun appendObserved(stream: EventStreamRecord, attempt: AttemptScope): AppendOutcome {
        val appending = observer.appending(stream)
        return appending.observe {
            append(
                stream,
                attempt.transport(appending.trace, stream.rejection != null)?.let(TransportCodec::encode)
            ).also { appending.outcome(it.observedName) }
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
                withContext(NonCancellable) { attempt.afterAppend(stream.version) }
            } else {
                // The refused decision's reservations are released, as for a rejection that writes nothing.
                attempt.compensate()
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
            )
        }

        is AppendOutcome.AlreadyCommitted -> {
            attempt.compensate()
            // Answered as the request-id lookup answers it: within the scope that sent it. With the recent
            // requests, a request id reused on another aggregate of the type reaches only this key.
            requests.duplicateOf(appended.existing)
        }

        is AppendOutcome.Conflict -> {
            attempt.compensate()
            // Decided again only once compensated, and only while the caller still waits.
            currentCoroutineContext().ensureActive()
            null
        }

        is AppendOutcome.Unknown -> CommandOutcome.Unknown(appended.cause)
        is AppendOutcome.Rejected -> {
            // Nothing of this attempt was committed and nothing will be: compensated, and failed as a refusing backend
            // always failed, unless the request is committed (a retry decided again on a later state).
            attempt.compensate()
            requests.failed(appended.cause)
        }

        // The failure an append of the stream alone throws: settled as [appendSettled] settles that failure.
        is AppendOutcome.Unwritable -> {
            attempt.compensate(appended.cause)
            requests.failed(appended.cause)
        }

        // The request was voided: nothing of it is committed and nothing ever will be, so its retries meet the void too.
        AppendOutcome.Voided -> {
            attempt.compensate()
            requests.voided()
        }
    }

    /** [outcome] of [stream]'s append, settled as [append] settles it. */
    internal suspend fun settled(stream: EventStreamRecord, outcome: AppendOutcome): AppendOutcome = when (outcome) {
        is AppendOutcome.Unknown -> settleUnknown(stream, outcome)
        is AppendOutcome.AlreadyCommitted -> duplicateOf(stream, outcome)
        is AppendOutcome.Conflict -> settleConflict(stream, outcome)
        else -> outcome
    }

    /**
     * Appends [stream] with [transport]. An outcome that names this very append (the same command, request and commit
     * time at the same version) is this append committed: when the outcome is unknown, the version slot it targeted,
     * which only one stream can ever hold (the 9.3 rule), decides it (ours means committed, another stream of the
     * request a duplicate, another request a conflict, none stays unknown); and a duplicate the backend reports may be
     * its own retry of this append. Treating either as a duplicate would compensate what is a fact.
     * A conflict is checked against the request key before the command is decided again: a backend that
     * compares the version first reports a retry of the request at the same version as a conflict, and deciding it
     * again would run the decision's I/O twice.
     */
    private suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
        settled(stream, log.append(stream, transport).thrownWhenUnwritable())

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
            if (isFatal(failure)) throw failure
            logger.debug(failure) { "The request of ${stream.ref}@${stream.version} could not be looked up again." }
            null
        }
        return when (existing) {
            null -> conflict
            is EventStreamRecord -> duplicateOf(stream, AppendOutcome.AlreadyCommitted(existing))
            RequestLookup.Voided -> AppendOutcome.Voided
        }
    }

    /**
     * Reads the version slot an [unknown] append of [stream] targeted: its own stream there is committed, another of
     * its request a duplicate, another request's a conflict. An empty slot says only that nothing has landed yet: the
     * append may still be in flight. Its request is then voided ([EventLog.voidRequest], #8523), so that it never
     * commits: voided, nothing of the attempt is or ever will be appended, and its keys are given up at once instead of
     * at their ttl; a stream of the request found by the void is this append committed, or a duplicate. A key is never
     * given up while the append may still commit: a read or a void that fails leaves the outcome unknown, and the
     * attempt's holds kept until they expire.
     */
    private suspend fun settleUnknown(stream: EventStreamRecord, unknown: AppendOutcome.Unknown): AppendOutcome {
        val slot = settling(unknown) { log.readEntries(stream.ref, stream.version, stream.version).firstOrNull() }
            ?: return unknown
        return when (val entry = slot.getOrNull()) {
            null -> voided(stream, unknown)
            else -> when {
                entry.stream.isAppendOf(stream) -> AppendOutcome.Committed(entry.position)
                entry.stream.requestId == stream.requestId -> AppendOutcome.AlreadyCommitted(entry.stream)
                else -> AppendOutcome.Conflict(stream.version)
            }
        }
    }

    /**
     * [stream]'s request voided after its [unknown] append's slot was found empty: [AppendOutcome.Voided] when the void
     * holds its key; when a stream of the request does, this append committed or a duplicate, once a read of its
     * position finds it; else unknown. The void reads the key where an append meets it, on MongoDB its primary, which
     * may hold a stream a majority does not yet: one a failover may still roll back is never taken as committed.
     */
    private suspend fun voided(stream: EventStreamRecord, unknown: AppendOutcome.Unknown): AppendOutcome {
        val held = settling(unknown) { log.voidRequest(stream.ref, stream.requestId) } ?: return unknown
        return when (val lookup = held.getOrThrow()) {
            RequestLookup.Voided -> AppendOutcome.Voided
            is EventStreamRecord -> {
                val position = settling(unknown) { log.positionOf(lookup.ref, lookup.version) }?.getOrNull()
                    ?: return unknown
                if (lookup.isAppendOf(stream)) {
                    AppendOutcome.Committed(position)
                } else {
                    AppendOutcome.AlreadyCommitted(lookup)
                }
            }
        }
    }

    /**
     * [read]'s result, or null when it failed short of fatal, its failure suppressed in [unknown]'s cause: whatever
     * stops a read or a void of an unknown append, the outcome stays unknown.
     */
    private suspend fun <T> settling(unknown: AppendOutcome.Unknown, read: suspend () -> T): Result<T>? = try {
        Result.success(read())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") // Whatever stops the read, the outcome stays unknown.
        failure: Exception,
    ) {
        unknown.cause.addSuppressed(failure)
        null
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
        } catch (failure: Exception) {
            return AppendOutcome.Unknown(failure)
        }
        val existing = duplicate.existing
        return position?.let { AppendOutcome.Committed(it) } ?: AppendOutcome.Unknown(
            IllegalStateException("${existing.ref}@${existing.version} is committed without a position."),
        )
    }

    /** Whether this committed stream is the append of [stream] itself, not another append of its request. */
    private fun EventStreamRecord.isAppendOf(stream: EventStreamRecord): Boolean =
        ref == stream.ref &&
            version == stream.version &&
            commandId == stream.commandId &&
            requestId == stream.requestId &&
            commitTime == stream.commitTime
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
        // Observed as the failure it is: its append's observation ends with its cause, as a thrown one's does.
        is AppendOutcome.Unwritable -> ObservedOutcome.ERROR

        // Not appended, for good, as a refused stream is.
        AppendOutcome.Voided -> ObservedOutcome.REJECTED
    }

/**
 * This outcome, or its cause thrown when it is [AppendOutcome.Unwritable]: what an append of the stream alone throws,
 * so the append is observed and compensated as that failure is ([Appends.appendCompensating]).
 */
internal fun AppendOutcome.thrownWhenUnwritable(): AppendOutcome =
    if (this is AppendOutcome.Unwritable) throw cause else this
