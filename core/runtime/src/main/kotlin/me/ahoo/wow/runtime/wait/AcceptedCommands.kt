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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.runtime.ledger.SkipLedger
import me.ahoo.wow.runtime.subscription.RuntimeFailures
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.ledger.ParkAttempt
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkingToken
import me.ahoo.wow.spi.ledger.placedAs
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.FailureClass
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.truncateUtf16
import java.time.Clock
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Runs detached commands answered at `accepted` (without a command topic) for one bounded context: retries failed
 * commands with the same request id within a bounded window and concurrency cap, and records commands that still fail
 * as `skipOnly` entries in the aggregate's failure ledger under [SUBSCRIPTION] (`wow.commands.accepted`) (#10414).
 *
 * A rejection that settles the command ([Settlement.rejection]) ends it, logged at DEBUG alone. A refusal made before
 * the aggregate's lane ([Settlement.unprovenRejection]: a partition's owner that does not read the body, say, amid a
 * rolling upgrade) proves no outcome, and no caller is left to hear of it: it is retried, and recorded, as a failure
 * whose outcome is unknown, the entry naming the code it was refused with.
 *
 * No worker handles [SUBSCRIPTION], so entries hold up no other command or subscription; an operator lists and skips
 * them via [me.ahoo.wow.runtime.node.ParkedOps], and the sender must re-send the command. Multiple lost commands for
 * the same aggregate merge into one entry via conditional `replace` fenced on the standing entry, up to [MAX_REASON]
 * characters and then as a trailing count. While the ledger store is unavailable, lost entries wait in memory within
 * [Options.maxWaitingForLedger], reporting pending and overflow counts to node health.
 */
@InternalWowApi
class AcceptedCommands internal constructor(
    val context: String,
    private val ledgers: (AggregateType) -> SkipLedger?,
    /** How the node classifies, describes and logs a failure, the application's classifiers and describers included. */
    internal val classification: FailureClassification = RuntimeFailures.DEFAULT,
    private val clock: Clock = Clock.systemUTC(),
    internal val options: Options = Options(),
) {
    /** Built-in subscription id under which lost accepted commands are parked (`wow.commands.accepted`). */
    val subscription: SubscriptionId = SubscriptionId(context, SUBSCRIPTION)

    private val retryingCount = AtomicInteger()
    private val waitingForLedgerCount = AtomicInteger()
    private val overflowCount = AtomicLong()
    private val stopping = CompletableDeferred<Unit>()

    /** Current counts exposed to node health: commands retrying, waiting for the ledger, and dropped by overflow. */
    internal fun stats(): Stats = Stats(retryingCount.get(), waitingForLedgerCount.get(), overflowCount.get())

    /**
     * Signals shutdown: wakes any sleeping retry or ledger backoff so failed commands attempt one ledger write while
     * stores are still open and exit promptly during `CommandGateway.close`.
     */
    internal fun stop() {
        stopping.complete(Unit)
    }

    /**
     * Executes a detached [command], retrying non-unrecoverable failures, an unproven refusal among them, and parking
     * unrecovered ones as `skipOnly`. A rejection that settles it ends it.
     */
    suspend fun run(model: AggregateModel<*>, command: Command<*>, execute: suspend () -> Settlement) {
        try {
            when (val first = attempt(execute)) {
                is AttemptOutcome.Succeeded -> return
                is AttemptOutcome.Rejected -> {
                    logger.debug {
                        "Detached command ${command.id} on ${command.ref} was rejected: ${first.error?.code}."
                    }
                    return
                }

                is AttemptOutcome.Failed -> {
                    val finalFailure = retryIfAllowed(command, first, execute) ?: return
                    recordLost(model, command, finalFailure)
                }
            }
        } catch (cancelled: CancellationException) {
            if (!currentCoroutineContext().isActive) {
                logger.error(cancelled) {
                    "Detached command ${command.id} (request ${command.requestId}) on ${command.ref} was cancelled " +
                        "before settling."
                }
            }
            throw cancelled
        }
    }

    /** Resolves a `skipOnly` entry for [ref] fenced on [parkingId]; returns true when resolved. */
    internal suspend fun skip(ref: AggregateRef, parkingId: String): Boolean {
        val ledger = ledgers(ref.type)?.ledger ?: return false
        return ParkedAggregates(ledger).resolve(ParkingToken(subscription, ref, parkingId)).changed
    }

    private suspend fun retryIfAllowed(
        command: Command<*>,
        first: AttemptOutcome.Failed,
        execute: suspend () -> Settlement,
    ): AttemptOutcome.Failed? {
        if (!first.retryable || stopping.isCompleted || !tryAcquire(retryingCount, options.maxRetrying)) {
            return first
        }
        try {
            val deadline = clock.millis() + options.retryWindow.inWholeMilliseconds
            var backoff = options.initialBackoff
            var last = first
            while (!stopping.isCompleted) {
                val remaining = deadline - clock.millis()
                if (remaining <= 0L) break
                val waitMillis = minOf(jitteredMillis(backoff), remaining)
                if (!awaitDelay(waitMillis)) break
                when (val next = attempt(execute)) {
                    is AttemptOutcome.Succeeded -> return null
                    is AttemptOutcome.Rejected -> {
                        logger.debug {
                            "Detached command ${command.id} on ${command.ref} was rejected: ${next.error?.code}."
                        }
                        return null
                    }

                    is AttemptOutcome.Failed -> {
                        last = next
                        if (!next.retryable) break
                        backoff = minOf(backoff * 2, options.maxBackoff)
                    }
                }
            }
            return last
        } finally {
            retryingCount.decrementAndGet()
        }
    }

    // Non-fatal throws become retryable failures; fatal errors and caller cancellation propagate.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun attempt(execute: suspend () -> Settlement): AttemptOutcome = try {
        val settlement = execute()
        val committed = settlement.committed
        when (committed.status) {
            CommandResult.Status.SUCCEEDED -> AttemptOutcome.Succeeded
            CommandResult.Status.REJECTED -> if (settlement.unprovenRejection) {
                AttemptOutcome.Failed(
                    retryable = true,
                    code = FrameworkCodes.COMMAND_UNKNOWN,
                    cause = null,
                    refusedCode = committed.error?.code,
                )
            } else {
                AttemptOutcome.Rejected(committed.error)
            }

            CommandResult.Status.FAILED -> {
                val code = checkNotNull(committed.error).code
                val cause = settlement.failure
                val retryable = code != FrameworkCodes.COMMAND_UNDECLARED_EVENT &&
                    (cause == null || classification.classify(cause, null) != FailureClass.UNRECOVERABLE)
                AttemptOutcome.Failed(retryable, code, cause)
            }

            CommandResult.Status.UNKNOWN ->
                AttemptOutcome.Failed(retryable = true, code = FrameworkCodes.COMMAND_UNKNOWN, cause = null)
        }
    } catch (failure: Throwable) {
        Fatals.fatalIn(failure)?.let { throw it }
        currentCoroutineContext().ensureActive()
        val retryable = classification.classify(failure, null) != FailureClass.UNRECOVERABLE
        val code = if (causesOf(failure).any { it is StorageUnavailableException }) {
            FrameworkCodes.STORAGE_UNAVAILABLE
        } else {
            FrameworkCodes.COMMAND_UNKNOWN
        }
        AttemptOutcome.Failed(retryable, code, failure)
    }

    private suspend fun recordLost(model: AggregateModel<*>, command: Command<*>, failure: AttemptOutcome.Failed) {
        val reason = formatReason(model, command, failure)
        val logged = failure.cause?.let(classification::forLog)
        val target = ledgers(command.ref.type)
        if (target == null) {
            logger.warn(logged) {
                "Detached command ${command.id} on ${command.ref} failed without a failure ledger: $reason"
            }
            return
        }
        val attempt = ParkAttempt()
        if (tryWriteOnce(target, command, reason, attempt)) {
            logger.warn(logged) {
                "Detached command ${command.id} on ${command.ref} failed and was parked under $SUBSCRIPTION: $reason"
            }
            return
        }
        if (stopping.isCompleted) {
            logger.error(logged) {
                "Detached command ${command.id} on ${command.ref} could not be recorded in the failure ledger while " +
                    "stopping: $reason"
            }
            return
        }
        if (!tryAcquire(waitingForLedgerCount, options.maxWaitingForLedger)) {
            val totalOverflow = overflowCount.incrementAndGet()
            logger.error(logged) {
                "Detached command ${command.id} on ${command.ref} could not be recorded in the failure ledger " +
                    "(pending limit ${options.maxWaitingForLedger} reached, overflow=$totalOverflow): $reason"
            }
            return
        }
        try {
            waitForLedger(target, command, reason, logged, attempt)
        } finally {
            waitingForLedgerCount.decrementAndGet()
        }
    }

    private suspend fun waitForLedger(
        target: SkipLedger,
        command: Command<*>,
        reason: String,
        logged: Throwable?,
        attempt: ParkAttempt,
    ) {
        var backoff = options.ledgerInitialBackoff
        while (!stopping.isCompleted) {
            val wokeByDelay = awaitDelay(jitteredMillis(backoff))
            if (tryWriteOnce(target, command, reason, attempt)) {
                logger.warn(logged) {
                    "Detached command ${command.id} on ${command.ref} was parked under $SUBSCRIPTION after the " +
                        "ledger recovered: $reason"
                }
                return
            }
            if (!wokeByDelay) break
            backoff = minOf(backoff * 2, options.ledgerMaxBackoff)
        }
        logger.error(logged) {
            "Detached command ${command.id} on ${command.ref} could not be recorded in the failure ledger before " +
                "stop: $reason"
        }
    }

    @Suppress("TooGenericExceptionCaught") // Any non-fatal ledger failure defers the write into bounded waiting.
    private suspend fun tryWriteOnce(
        target: SkipLedger,
        command: Command<*>,
        entryReason: String,
        attempt: ParkAttempt,
    ): Boolean = try {
        writeToLedger(target, command.ref, sanitizeControlChars(command.id), entryReason, attempt)
        true
    } catch (failure: Throwable) {
        Fatals.fatalIn(failure)?.let { throw it }
        currentCoroutineContext().ensureActive()
        logger.warn(classification.forLog(failure)) {
            "Failed to record lost detached command ${command.id} on ${command.ref} in failure ledger: " +
                "${classification.reasonOf(failure)}."
        }
        false
    }

    private suspend fun writeToLedger(
        target: SkipLedger,
        ref: AggregateRef,
        safeCommandId: String,
        entryReason: String,
        attempt: ParkAttempt,
    ) {
        val partition = Partitioner.partitionOf(ref, target.partitions)
        val entries = ParkedAggregates(target.ledger)
        attempt.run { id ->
            val fresh = ParkedAggregate.of(
                subscription = subscription,
                ref = ref,
                partition = partition,
                fromVersion = 1,
                reason = entryReason,
                failedAt = attempt.nextFailedAt(clock.millis()),
                skipOnly = true,
                parkingId = id,
            )
            entries.parkOver(fresh) { stored, incoming ->
                if (attempt.isEarlierTry(stored.parkingId, id) || containsCommand(stored.reason, safeCommandId)) {
                    null
                } else {
                    val merged = mergeReasons(stored.reason, entryReason)
                    stored.placedAs(
                        stored.copyWith(
                            parkingId = incoming.parkingId,
                            reason = merged,
                            failedAt = incoming.failedAt,
                            skipOnly = true,
                        ),
                    )
                }
            }
        }
    }

    private suspend fun awaitDelay(millis: Long): Boolean {
        if (stopping.isCompleted) return false
        if (millis <= 0L) return true
        return withTimeoutOrNull(millis) {
            stopping.await()
            false
        } ?: true
    }

    private fun jitteredMillis(duration: Duration): Long {
        val max = duration.inWholeMilliseconds
        if (max <= 1L) return max.coerceAtLeast(0L)
        val half = max / 2
        return half + Random.nextLong(max - half + 1)
    }

    private fun tryAcquire(counter: AtomicInteger, limit: Int): Boolean =
        counter.getAndUpdate { if (it < limit) it + 1 else it } < limit

    private sealed interface AttemptOutcome {
        data object Succeeded : AttemptOutcome
        class Rejected(val error: ErrorInfo?) : AttemptOutcome

        /** Failed with [code]; [refusedCode] is the unproven refusal's, null for any other failure. */
        class Failed(
            val retryable: Boolean,
            val code: String,
            val cause: Throwable?,
            val refusedCode: String? = null,
        ) : AttemptOutcome
    }

    /** Health counts for detached accepted commands in one context. */
    internal data class Stats(val retrying: Int, val waitingForLedger: Int, val overflow: Long)

    /** Internal bounds controlling retry duration, concurrency, and ledger-unavailable buffering. */
    internal data class Options(
        val retryWindow: Duration = DEFAULT_RETRY_WINDOW,
        val initialBackoff: Duration = DEFAULT_INITIAL_BACKOFF,
        val maxBackoff: Duration = DEFAULT_MAX_BACKOFF,
        val maxRetrying: Int = DEFAULT_MAX_RETRYING,
        val maxWaitingForLedger: Int = DEFAULT_MAX_WAITING,
        val ledgerInitialBackoff: Duration = DEFAULT_LEDGER_INITIAL_BACKOFF,
        val ledgerMaxBackoff: Duration = DEFAULT_LEDGER_MAX_BACKOFF,
    ) {
        init {
            require(retryWindow >= Duration.ZERO) { "retryWindow must be non-negative, not $retryWindow." }
            require(initialBackoff >= Duration.ZERO) { "initialBackoff must be non-negative, not $initialBackoff." }
            require(maxBackoff >= initialBackoff) { "maxBackoff $maxBackoff must be >= $initialBackoff." }
            require(maxRetrying >= 1) { "maxRetrying must be at least 1, not $maxRetrying." }
            require(maxWaitingForLedger >= 1) { "maxWaitingForLedger must be at least 1, not $maxWaitingForLedger." }
            require(ledgerInitialBackoff >= Duration.ZERO) {
                "ledgerInitialBackoff must be non-negative, not $ledgerInitialBackoff."
            }
            require(ledgerMaxBackoff >= ledgerInitialBackoff) {
                "ledgerMaxBackoff $ledgerMaxBackoff must be >= $ledgerInitialBackoff."
            }
        }
    }

    @InternalWowApi
    companion object {
        /** Built-in subscription name under which lost accepted commands are parked (`skipOnly`, no worker). */
        const val SUBSCRIPTION: String = "wow.commands.accepted"

        internal val DEFAULT_RETRY_WINDOW: Duration = 60.seconds
        internal val DEFAULT_INITIAL_BACKOFF: Duration = 200.milliseconds
        internal val DEFAULT_MAX_BACKOFF: Duration = 5.seconds
        internal const val DEFAULT_MAX_RETRYING: Int = 1_024
        internal const val DEFAULT_MAX_WAITING: Int = 1_024
        internal val DEFAULT_LEDGER_INITIAL_BACKOFF: Duration = 1.seconds
        internal val DEFAULT_LEDGER_MAX_BACKOFF: Duration = 30.seconds
        internal const val MAX_REASON: Int = 1_000

        private val MORE_SUFFIX = Regex("; and (\\d+) more$")
        private val logger = KotlinLogging.logger {}

        /**
         * Why [command] is recorded: its type, id and request id, then [code], the class of [cause] and the code an
         * unproven refusal had ([refusedCode]). Codes and names alone, never a message or a value of the command.
         */
        internal fun formatReason(
            model: AggregateModel<*>,
            command: Command<*>,
            code: String,
            cause: Throwable?,
            refusedCode: String? = null,
        ): String {
            val typeName = model.findCommandType(command.body.javaClass)?.name
                ?: command.body.javaClass.simpleName.ifBlank { command.body.javaClass.name }
            val safeId = sanitizeControlChars(command.id)
            val safeRequestId = sanitizeControlChars(command.requestId)
            val causePart = cause?.let { it::class.java.simpleName.ifBlank { it::class.java.name } }
                ?.let { ", $it" }
                .orEmpty()
            val refusedPart = refusedCode?.takeIf { it.isNotBlank() }
                ?.let { ", refused with ${sanitizeControlChars(it)}" }
                .orEmpty()
            return "$typeName $safeId (request $safeRequestId): $code$causePart$refusedPart".truncateUtf16(MAX_REASON)
        }

        private fun formatReason(model: AggregateModel<*>, command: Command<*>, failure: AttemptOutcome.Failed): String =
            formatReason(model, command, failure.code, failure.cause, failure.refusedCode)

        internal fun sanitizeControlChars(text: String): String = buildString(text.length) {
            text.forEach { ch -> append(if (ch.isISOControl()) ' ' else ch) }
        }

        internal fun containsCommand(reason: String, safeCommandId: String): Boolean =
            reason.contains(" $safeCommandId (request ")

        /**
         * Joins [addition] onto [existing] separated by `; ` while within [maxLength]; beyond that, ends with
         * `; and N more` and increments `N` on each further lost command.
         */
        internal fun mergeReasons(existing: String, addition: String, maxLength: Int = MAX_REASON): String {
            val match = MORE_SUFFIX.find(existing)
            if (match != null) {
                val nextCount = match.groupValues[1].toLong() + 1L
                val suffix = "; and $nextCount more"
                val base = existing.substring(0, match.range.first)
                return if (base.length + suffix.length <= maxLength) {
                    base + suffix
                } else {
                    base.truncateUtf16((maxLength - suffix.length).coerceAtLeast(0)) + suffix
                }
            }
            val joined = "$existing; $addition"
            if (joined.length <= maxLength) {
                return joined
            }
            val suffix = "; and 1 more"
            return if (existing.length + suffix.length <= maxLength) {
                existing + suffix
            } else {
                existing.truncateUtf16((maxLength - suffix.length).coerceAtLeast(0)) + suffix
            }
        }
    }
}
