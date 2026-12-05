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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitSignal
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The waits started on this node: a wait is registered before its command is executed, takes the
 * signals of its hops as they arrive, and is removed when its caller has its answer or gives up. A signal for a wait
 * this node does not hold (ended, timed out, or never here) is dropped. It holds at most the bound each registration
 * names: a registration beyond it is refused.
 *
 * It also counts the sends to a command topic that outlived their waits ([sendsLeft]), which the node bounds apart from
 * its waits.
 */
@InternalWowApi
class WaitRegistry {
    private val waits = ConcurrentHashMap<String, Waiting>()
    private val registered = AtomicInteger()
    private val left = AtomicInteger()

    /** The waits registered now. */
    val size: Int get() = registered.get()

    /**
     * The sends to a command topic whose waits ended (at their deadline, or with their caller) before the send
     * returned, and that have not returned yet (#7496): each holds its command and, while the producer cannot hand it
     * over, a thread. [RelayedSends] bounds them by the waits' own limit ([WaitOptions.maxRegistered]), apart from the
     * waits: at it a command for a command topic is refused as busy, and no other.
     */
    val sendsLeft: Int get() = left.get()

    /** Whether fewer than [max] sends outlived their waits ([sendsLeft]). */
    internal fun sendsBelow(max: Int): Boolean = left.get() < max

    /** Counts [send], a send to a command topic its wait left before it returned ([sendsLeft]), until it completes. */
    internal fun left(send: Job) {
        left.incrementAndGet()
        send.invokeOnCompletion { left.decrementAndGet() }
    }

    /**
     * Applies [signal] to its wait.
     *
     * @return true when a wait took it; false when there is no such wait, it already ended, or the signal is a
     * duplicate.
     */
    fun signal(signal: WaitSignal): Boolean = waits[signal.waitId]?.offer(signal.result) ?: false

    /**
     * Registers the wait [waitId] unless [max] waits are registered already: null then. [grace] schedules the end of a
     * hold for a commit ([Waiting]); without it, a hold ends at the deadline only.
     */
    internal fun register(
        waitId: String,
        hops: List<Hop>,
        rootCommandId: String,
        max: Int = Int.MAX_VALUE,
        grace: Grace? = null,
    ): Waiting? {
        while (true) {
            val count = registered.get()
            if (count >= max) {
                return null
            }
            if (registered.compareAndSet(count, count + 1)) {
                break
            }
        }
        val waiting = Waiting(waitId, WaitState(hops, rootCommandId), grace)
        if (waits.putIfAbsent(waitId, waiting) != null) {
            registered.decrementAndGet()
            error("Wait $waitId is already registered.")
        }
        return waiting
    }

    internal fun remove(waitId: String) {
        waits.remove(waitId)?.let { waiting ->
            registered.decrementAndGet()
            waiting.close()
        }
    }
}

/** Where a wait ending at [deadline] schedules the end of a hold for a commit, through [deadlines]. */
internal class Grace(private val deadlines: WaitDeadlines, private val deadline: Long, private val clock: Clock) {
    /** Runs [task] at the grace ([HOLD_GRACE_MILLIS]) or the deadline, whichever comes first; cancelling unschedules. */
    fun schedule(task: Runnable): Future<*> =
        deadlines.schedule(minOf(HOLD_GRACE_MILLIS, (deadline - clock.millis()).coerceAtLeast(0)), task)
}

/**
 * One registered wait: its [WaitState], guarded by this object's monitor, and the channel its hop results go out
 * through, closed after the final one.
 *
 * While its state holds a later hop for its command's commit ([WaitState.holding]), one task of [grace] is scheduled
 * to [release][WaitState.release] it: cancelled when the commit comes, when the wait ends by any path, and when it is
 * closed, so no task outlives the wait. There is at most one per registered wait.
 */
internal class Waiting(private val waitId: String, private val state: WaitState, private val grace: Grace? = null) {
    val results = Channel<CommandResult>(Channel.UNLIMITED)

    /** Completed once the wait's deadline has passed ([expire]), whether or not the wait had ended. */
    val deadlinePassed = CompletableDeferred<Unit>()

    /** Whether the wait ended. */
    val ended: Boolean get() = synchronized(this) { state.outcome != null }

    /** Whether a result reached the wait ([WaitState.heard]). */
    val heard: Boolean get() = synchronized(this) { state.heard }

    /** The scheduled end of the hold, while there is one. Under the monitor. */
    private var holdEnd: Future<*>? = null
    private var closed = false

    fun offer(result: CommandResult): Boolean = synchronized(this) { publish(state.offer(result)).also { hold() } }

    /**
     * Schedules the end of the hold when the state holds a later hop and none is scheduled; cancels it when nothing is
     * held any more, the wait ended, or it was closed. Under the monitor.
     */
    private fun hold() {
        if (!closed && state.outcome == null && state.holding) {
            if (holdEnd == null && grace != null) holdEnd = grace.schedule(::endHold)
        } else {
            holdEnd?.cancel(false)
            holdEnd = null
        }
    }

    /** The grace passed: applies what was held, as reached ([WaitState.release]). */
    private fun endHold() {
        var released: List<CommandResult> = emptyList()
        synchronized(this) {
            holdEnd = null
            if (!closed && state.outcome == null) {
                released = state.release()
                publish(released)
            }
            hold()
        }
        logReleased(released, "its grace")
    }

    /**
     * The deadline passed: applies the hops held for a commit that did not come ([WaitState.release]), then ends the
     * wait, unless it already ended, FAILED with [ResultCodes.WAIT_TIMEOUT]
     * at the last hop it reached, its [message] about that hop, at [now]; then completes [deadlinePassed]. Never runs
     * the waiter: it resumes in its own context.
     */
    fun expire(now: Long, message: (Hop) -> String) {
        var released: List<CommandResult> = emptyList()
        synchronized(this) {
            // What arrived ahead of a commit that did not come is reached all the same (WaitState.release).
            if (state.outcome == null) {
                released = state.release()
                publish(released)
            }
            if (state.outcome == null) {
                val last = checkNotNull(state.lastReached) { "A registered wait has reached ACCEPTED." }
                publish(
                    state.finish(last.failed(ResultCodes.WAIT_TIMEOUT, message(last.hop)).copyWith(signalTime = now))
                )
            }
            hold()
        }
        deadlinePassed.complete(Unit)
        logReleased(released, "its deadline")
    }

    /** Logs a hold that ended at [end] with [released]: as a dropped signal is logged, never a line per wait of a burst. */
    private fun logReleased(released: List<CommandResult>, end: String) {
        if (released.isEmpty()) {
            return
        }
        // As HttpSignalSender logs a drop: the first and every LOG_EVERY-th at INFO, the others at DEBUG.
        val count = held.incrementAndGet()
        val message = {
            "Wait $waitId reached $end holding ${released.last().hop} for its command's commit, whose result never " +
                "came: the hop is reached without the results the command's decide function put; $count such holds " +
                "so far."
        }
        if (count == 1L || count % LOG_EVERY == 0L) logger.info(message) else logger.debug(message)
    }

    /** [result] with the results its command answered at COMMITTED ([WaitState.carry]), as known now. */
    fun carry(result: CommandResult): CommandResult = synchronized(this) { state.carry(result) }

    fun close() {
        synchronized(this) {
            closed = true
            hold()
        }
        results.close()
    }

    /** Called under the monitor. */
    private fun publish(completed: List<CommandResult>?): Boolean {
        if (completed == null) {
            return false
        }
        completed.forEach { results.trySend(it) }
        if (state.outcome != null) {
            results.close()
        }
        return true
    }

    private companion object {
        val logger = KotlinLogging.logger {}

        /** A hold that ended unanswered is logged at INFO the first time and every this many times after. */
        const val LOG_EVERY: Long = 100

        /** The holds that ended at their grace or deadline, over every wait of this process. */
        val held = AtomicLong()
    }
}
