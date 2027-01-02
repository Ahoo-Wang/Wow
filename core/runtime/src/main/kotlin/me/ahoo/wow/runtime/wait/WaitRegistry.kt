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
 * It also counts and bounds the sends to a command topic currently in flight on this node ([sendsInFlight]), apart from
 * its waits.
 */
@InternalWowApi
class WaitRegistry {
    private val waits = ConcurrentHashMap<String, Waiting>()
    private val registered = AtomicInteger()
    private val sends = AtomicInteger()

    /** The waits registered now. */
    val size: Int get() = registered.get()

    /**
     * The sends to a command topic currently in flight on this node, whether their waits are still active or ended
     * before the send returned (#7496): each holds its command and, while the producer cannot hand it over, a thread.
     * [RelayedSends] acquires a permit here before starting each send, bounded by [WaitOptions.maxRegistered] apart
     * from the waits: at it a command for a command topic is refused at once as busy, and no other.
     */
    val sendsInFlight: Int get() = sends.get()

    /** Acquires a permit to start a send to a command topic while fewer than [max] sends are in flight. */
    internal fun tryAcquireSend(max: Int): Boolean {
        var count = sends.get()
        while (count < max) {
            if (sends.compareAndSet(count, count + 1)) {
                return true
            }
            count = sends.get()
        }
        return false
    }

    /** Releases a permit acquired by [tryAcquireSend]. */
    internal fun releaseSend() {
        sends.decrementAndGet()
    }

    /**
     * Applies [signal] to its wait.
     *
     * @return true when a wait took it; false when there is no such wait, it already ended, or the signal is a
     * duplicate.
     */
    fun signal(signal: WaitSignal): Boolean = waits[signal.waitId]?.offer(signal.result) ?: false

    /**
     * Applies [signals], sent together ([SignalSender.sendAll]), each wait's in their order and as one
     * ([Waiting.offerAll]).
     */
    @InternalWowApi
    fun signalAll(signals: List<WaitSignal>) {
        when (signals.size) {
            0 -> return
            1 -> {
                val single = signals[0]
                waits[single.waitId]?.offer(single.result)
                return
            }
            2 -> {
                val first = signals[0]
                val second = signals[1]
                if (first.waitId == second.waitId) {
                    waits[first.waitId]?.offerPair(first.result, second.result)
                } else {
                    waits[first.waitId]?.offer(first.result)
                    waits[second.waitId]?.offer(second.result)
                }
                return
            }
        }
        val grouped = LinkedHashMap<String, Any>(signals.size)
        for (signal in signals) {
            val id = signal.waitId
            when (val existing = grouped[id]) {
                null -> grouped[id] = signal.result
                is CommandResult -> grouped[id] = ArrayList<CommandResult>(2).apply {
                    add(existing)
                    add(signal.result)
                }
                is MutableList<*> -> {
                    @Suppress("UNCHECKED_CAST")
                    (existing as MutableList<CommandResult>).add(signal.result)
                }
            }
        }
        for ((waitId, entry) in grouped) {
            val waiting = waits[waitId] ?: continue
            if (entry is CommandResult) {
                waiting.offer(entry)
            } else {
                @Suppress("UNCHECKED_CAST")
                waiting.offerAll(entry as List<CommandResult>)
            }
        }
    }

    /**
     * Reserves a slot against [max] for a local COMMITTED-only wait that receives no asynchronous subscription signals,
     * avoiding map entry and [Waiting] channel allocation while enforcing [WaitOptions.maxRegistered] and [size].
     */
    internal fun tryReserve(max: Int): Boolean {
        var count = registered.get()
        while (count < max) {
            if (registered.compareAndSet(count, count + 1)) {
                return true
            }
            count = registered.get()
        }
        return false
    }

    /** Releases a slot reserved by [tryReserve]. */
    internal fun releaseReservation() {
        registered.decrementAndGet()
    }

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

/** Where a wait ending at [deadline] schedules the ends of its holds for a commit, through [deadlines]. */
internal class Grace(private val deadlines: WaitDeadlines, private val deadline: Long, private val clock: Clock) {
    fun now(): Long = clock.millis()

    /** Whether a hold that began at [since] ends at the deadline, which comes before its grace is up. */
    fun endsAtDeadline(since: Long): Boolean = since + HOLD_GRACE_MILLIS >= deadline

    /**
     * Runs [task] when a hold that began at [since] ends: at its grace ([HOLD_GRACE_MILLIS]) or the deadline,
     * whichever comes first. Cancelling the future unschedules it.
     */
    fun schedule(since: Long, task: Runnable): Future<*> =
        deadlines.schedule((minOf(since + HOLD_GRACE_MILLIS, deadline) - clock.millis()).coerceAtLeast(0), task)
}

/**
 * One registered wait: its [WaitState], guarded by this object's monitor, and the channel its hop results go out
 * through, closed after the final one.
 *
 * Each command whose later hop its state holds for the command's commit ([WaitState.holders]) has its own grace, from
 * when its hold began: one task of its [Grace] is scheduled for the earliest to end, and [release][WaitState.release]s
 * the commands whose grace is up, then is scheduled for the next. It is cancelled when no command is held any more
 * (their commits came), when the wait ends by any path, and when it is closed; a task that runs after it was replaced
 * or cancelled does nothing. So no task acts past its wait, and a wait has at most one scheduled.
 */
internal class Waiting(private val waitId: String, private val state: WaitState, private val grace: Grace? = null) {
    val results = Channel<CommandResult>(Channel.UNLIMITED)

    /** Completed once the wait's deadline has passed ([expire]), whether or not the wait had ended. */
    val deadlinePassed = CompletableDeferred<Unit>()

    /** Whether the wait ended. */
    val ended: Boolean get() = synchronized(this) { state.outcome != null }

    /** Whether a result reached the wait ([WaitState.heard]). */
    val heard: Boolean get() = synchronized(this) { state.heard }

    // Under the monitor: when each held command's hold began (made on first use, as most waits hold nothing); the
    // task that ends the earliest, the hold it ends, and its token, which a task replaced or cancelled no longer holds.
    private var holdSince: MutableMap<String, Long>? = null
    private var holdEnd: Future<*>? = null
    private var holdFrom = 0L
    private var holdToken = 0L
    private var closed = false

    fun offer(result: CommandResult): Boolean = synchronized(this) { publish(state.offer(result)).also { hold() } }

    fun offerPair(first: CommandResult, second: CommandResult) {
        synchronized(this) {
            publish(state.offer(first))
            publish(state.offer(second))
            hold()
        }
    }

    /**
     * Offers [results] in their order, as one: a settlement's hops reached at once and its commit, or the signals sent
     * together to this node by its own [LocalSignalSender]. What a later one of them lets apply is not held for its
     * grace in between ([hold] runs once, at the end).
     */
    fun offerAll(results: List<CommandResult>) {
        synchronized(this) {
            results.forEach { publish(state.offer(it)) }
            hold()
        }
    }

    /**
     * Follows the commands held now: notes when each new hold began, and keeps one task scheduled for the earliest
     * hold's end; cancels it when nothing is held any more, the wait ended, or it was closed. Under the monitor.
     */
    private fun hold() {
        val holders = if (closed || state.outcome != null) emptySet() else state.holders()
        val grace = grace
        if (holders.isEmpty() || grace == null) {
            holdSince?.clear()
            cancelHoldEnd()
            return
        }
        val since = holdSince ?: HashMap<String, Long>().also { holdSince = it }
        since.keys.retainAll(holders)
        val now = grace.now()
        holders.forEach { since.putIfAbsent(it, now) }
        val earliest = since.values.min()
        if (holdEnd != null && earliest == holdFrom) {
            return
        }
        cancelHoldEnd()
        val token = ++holdToken
        holdFrom = earliest
        holdEnd = grace.schedule(earliest) { endHold(token) }
    }

    /** Cancels the task, if any; one that runs all the same no longer holds the token, and does nothing. */
    private fun cancelHoldEnd() {
        holdEnd?.let {
            it.cancel(false)
            holdToken++
        }
        holdEnd = null
    }

    /**
     * The task of [token] ran: unless it was replaced or cancelled since, releases the commands whose grace is up
     * ([WaitState.release]), every held one when it ran at the deadline.
     */
    private fun endHold(token: Long) {
        var released: Set<String> = emptySet()
        var atDeadline = false
        synchronized(this) {
            if (token != holdToken) {
                return
            }
            holdEnd = null
            atDeadline = checkNotNull(grace).endsAtDeadline(holdFrom)
            released = holdSince.orEmpty().filterValues { atDeadline || it <= holdFrom }.keys.toSet()
            publish(state.release(released))
            hold()
        }
        logReleased(released, if (atDeadline) "its deadline" else "its grace")
    }

    /**
     * The deadline passed: applies the hops held for a commit that did not come ([WaitState.release]), then ends the
     * wait, unless it already ended, FAILED with [ResultCodes.WAIT_TIMEOUT]
     * at the last hop it reached, its [message] about that hop, at [now]; then completes [deadlinePassed]. Never runs
     * the waiter: it resumes in its own context.
     */
    fun expire(now: Long, message: (Hop) -> String) {
        val released = HashSet<String>()
        synchronized(this) {
            // What arrived ahead of a commit that did not come is reached all the same, each generation's in turn.
            while (state.outcome == null) {
                // A command released once is not held again: the loop ends with the commands held.
                val holders = state.holders() - released
                if (holders.isEmpty()) break
                released += holders
                publish(state.release(holders))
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

    /**
     * Logs the holds of [released] that ended at [end]: as a dropped signal is logged, never a line per wait of a
     * burst.
     */
    private fun logReleased(released: Set<String>, end: String) {
        if (released.isEmpty()) {
            return
        }
        // As HttpSignalSender logs a drop: the first and every LOG_EVERY-th at INFO, the others at DEBUG.
        val count = held.incrementAndGet()
        val message = {
            "Wait $waitId held the later hops of commands ${released.sorted()} for their commits, which did not come " +
                "by $end: they no longer wait for them, and are answered without the results the commands' decide " +
                "functions put; $count such holds so far."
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
