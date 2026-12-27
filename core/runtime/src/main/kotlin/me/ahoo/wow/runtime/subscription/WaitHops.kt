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
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.kernel.HandlingRejectedException
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.runtime.wait.handledResult
import me.ahoo.wow.runtime.wait.rejectedResult
import me.ahoo.wow.spi.wait.WaitContext
import java.time.Clock

/**
 * The waits of a [SubscriptionWorker]'s entries whose next hop is its [subscription]: whether an entry carries one
 * ([waitsHere]), and the signal the worker sends through [signals] once the entry is done with ([signal]). A side path:
 * a signal never fails the entry nor holds the checkpoint. What fails is logged as the worker logs it
 * ([classification]), the application's describers asked too.
 */
internal class WaitHops(
    private val subscription: Subscription,
    private val signals: SignalSender,
    private val clock: Clock,
    private val classification: FailureClassification = RuntimeFailures.DEFAULT,
) {
    /** Whether the subscription is told of each entry its aggregate's park holds ([Subscription.held]). */
    val toldOfHeld: Boolean get() = subscription.held != null

    /** Whether a wait on [entry] waits for this subscription next. */
    fun waitsHere(entry: SourcedEntry): Boolean {
        val hop = entry.transport?.wait?.nextHandled ?: return false
        val sub = hop.subscription ?: return false
        return subscription.answersHop(entry.stream.ref.type, sub) &&
            (hop.context ?: subscription.context) == subscription.context
    }

    /**
     * Signals the wait on [entry], if it waits for this subscription next and is not over: SUCCEEDED with the
     * commands [handled] derived, REJECTED with the rejection it met, or FAILED when it failed or the aggregate is
     * [parked]. A FAILED signal carries the code and where the aggregate parked, never the handler's exception: its
     * class and message, which may name a database, an address or a third party's answer, go to the ledger and the
     * logs only.
     *
     * A stream that holds a rejection's events answers its command's rejection instead, whatever the subscription made
     * of it: the result the node that ran the command answers at COMMITTED ([rejectedResult]), so the wait ends with
     * the same result whichever of the two reaches it first, and with it even when the other never does (#7288).
     *
     * An entry that waits for no hop of this subscription and that its aggregate's park holds ([parked]) is told to a
     * subscription that asks ([held]): the command intake, whose waits name the hops after it, not its own.
     *
     * Called by whoever handles, passes over, or holds the entry — live or in a parked retry ([ParkedRetryRun]). A
     * skipped copy of an entry already handled (not held behind a park or active retry) never calls this, so it never
     * answers with an empty success (#10766).
     */
    @Suppress("TooGenericExceptionCaught") // A signal is best effort: whatever fails, the entry is done with.
    suspend fun signal(entry: SourcedEntry, handled: Result<HandledEntry>, parked: Boolean = false) {
        if (!waitsHere(entry)) {
            if (parked) held(entry)
            return
        }
        val wait = checkNotNull(entry.transport?.wait)
        val now = clock.millis()
        if (wait.expiredAt(now)) {
            return
        }
        val result = entry.stream.rejection?.let { entry.stream.rejectedResult(it, now) }
            ?: handlingResult(entry, wait, handled, parked, now)
        try {
            signals.send(wait.origin, WaitSignal(waitId = wait.waitId, result = result), wait.deadline)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn(classification.forLog(failure)) {
                "Failed to signal wait ${wait.waitId} from ${subscription.name}: " +
                    "${classification.reasonOf(failure)}."
            }
        }
    }

    /** What this subscription's handling of [entry] answers at the hop [wait] waits for, for a commit. */
    private fun handlingResult(
        entry: SourcedEntry,
        wait: WaitContext,
        handled: Result<HandledEntry>,
        parked: Boolean,
        now: Long,
    ): CommandResult {
        val failure = handled.exceptionOrNull()
        val rejection = (failure as? HandlingRejectedException)?.error ?: handled.getOrNull()?.rejection
        val error = when {
            rejection != null -> rejection
            failure != null || parked -> {
                // The handler's exception stays in the ledger and the logs; the caller learns only where.
                if (failure != null && logger.isDebugEnabled()) {
                    logger.debug(classification.forLog(failure)) {
                        "Wait ${wait.waitId} fails: ${subscription.name} parked."
                    }
                }
                ErrorInfo(
                    ResultCodes.SUBSCRIPTION_PARKED,
                    "${entry.stream.ref}@${entry.stream.version} is parked by ${subscription.name}; the failure " +
                        "ledger has the cause.",
                )
            }
            else -> null
        }
        val hop = checkNotNull(wait.nextHandled)
        return handledResult(
            entry.stream,
            hop,
            subscription.function,
            now,
            handled.getOrNull()?.derived.orEmpty(),
            error,
        ).let { if (rejection != null) it.copyWith(status = CommandResult.Status.REJECTED) else it }
    }

    /** Tells the subscription of [entry], held behind its aggregate's park ([Subscription.held]); a side path. */
    @Suppress("TooGenericExceptionCaught") // A signal is best effort: whatever fails, the entry is held.
    private suspend fun held(entry: SourcedEntry) {
        val told = subscription.held ?: return
        try {
            told(entry)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failed: Exception) {
            logger.warn(classification.forLog(failed)) {
                "Failed to tell ${subscription.name} of ${entry.stream.ref} held behind its park: " +
                    "${classification.reasonOf(failed)}."
            }
        }
    }

    /**
     * Tells the subscription that [entry]'s aggregate parked after [failure] ([Subscription.parked]): the command intake
     * answers the wait of the command it gave up on, which names no hop of the intake's own. A side path, as [signal]
     * is: whatever it throws, the entry is parked.
     */
    @Suppress("TooGenericExceptionCaught") // A signal is best effort: whatever fails, the entry is parked.
    suspend fun parked(entry: SourcedEntry, failure: Throwable) {
        val told = subscription.parked ?: return
        try {
            told(entry, failure)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failed: Exception) {
            logger.warn(classification.forLog(failed)) {
                "Failed to tell ${subscription.name} of the park of ${entry.stream.ref}: " +
                    "${classification.reasonOf(failed)}."
            }
        }
    }
}

/** The worker's: its signals are logged as they were. */
private val logger = KotlinLogging.logger(SubscriptionWorker::class.java.name)
