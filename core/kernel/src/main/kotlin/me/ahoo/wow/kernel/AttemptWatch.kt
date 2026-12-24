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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.Fatals
import java.util.function.LongSupplier
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * The attempt a lane runs, as what owns the lane knows it: one per lane, written by the lane alone and read by an
 * [AttemptWatch], which times the attempt out, and by what reports the attempts in flight. A subscription worker's lanes
 * are ones (`AggregateLanes.Lane`), and so are an executor's, whose attempt is a command's decision ([DecideSlot]).
 *
 * Which attempt the record holds is the attempt's own [Job], never reused: the watch cancels the job it read, so a
 * cancel that comes late, after the attempt ended, reaches that attempt's finished job and nothing else, never the
 * lane's next attempt.
 */
@InternalWowApi
open class AttemptSlot {
    /** When the attempt running in the lane started ([System.nanoTime]); read while one is [running]. */
    var startedAt: Long = 0L
        private set

    /**
     * The running attempt's own job, which the watch cancels ([UNWATCHED] for one no watch times); null while none
     * runs. Written after [startedAt], which its write publishes.
     */
    @Volatile
    @PublishedApi
    internal var attempt: Job? = null

    /** What the lane's last attempt threw, as it threw it; the lane's alone. */
    private var thrown: Throwable? = null

    /** Whether the lane's last attempt threw with its scope cancelled already; the lane's alone. */
    private var cancelled = false

    /** Whether an attempt runs in the lane now. */
    val running: Boolean get() = attempt != null

    /**
     * When the attempt running now started ([System.nanoTime]), null while none runs: [startedAt] read between two
     * reads of the attempt, so it is the start of the attempt both name, never of one that just ended.
     */
    fun runningSince(): Long? {
        val job = attempt ?: return null
        val started = startedAt
        return started.takeIf { attempt === job }
    }

    /** The lane starts [job]'s attempt at [now] ([System.nanoTime]). */
    @PublishedApi
    internal fun begin(job: Job, now: Long) {
        thrown = null
        cancelled = false
        startedAt = now
        attempt = job
    }

    /** The lane's attempt threw [failure], its scope [cancelled] already or not. */
    @PublishedApi
    internal fun failed(failure: Throwable, cancelled: Boolean) {
        thrown = failure
        this.cancelled = cancelled
    }

    /** The lane's attempt ended. */
    @PublishedApi
    internal fun end() {
        attempt = null
    }

    /**
     * The job of the attempt running at [now] for [timeoutNanos] or longer; null for none. [startedAt] is read between
     * two reads of the job, so it is the start of the attempt both name.
     */
    fun overdue(now: Long, timeoutNanos: Long): Job? {
        val job = attempt ?: return null
        val started = startedAt
        return job.takeIf { attempt === job && now - started >= timeoutNanos }
    }

    /**
     * After the lane's last attempt ended with [failure], the lane's own cancellation thrown on before: null when its
     * watch timed it out, else the failure as the attempt threw it, not the copy coroutines' stack-trace recovery (on
     * with assertions) makes of it as it leaves the attempt's scope.
     *
     * Only the watch and the lane cancel an attempt's scope, so a failure thrown with the scope cancelled is the
     * watch's timeout, whatever it is (a handler that wraps the cancellation in a failure of its own still timed out),
     * and so is a cancellation that came once the attempt had returned. A fatal error is never taken for a timeout: it
     * stops the lane.
     */
    @PublishedApi
    internal fun outcome(failure: Throwable): Nothing? {
        val cause = thrown ?: failure
        val timedOut = if (thrown == null) failure is CancellationException else cancelled
        thrown = null
        if (timedOut && !Fatals.isFatal(cause)) {
            return null
        }
        throw cause
    }

    @InternalWowApi
    companion object {
        /** The job of an attempt no watch times: recorded as running, never cancelled. */
        @PublishedApi
        internal val UNWATCHED: Job = Job().apply { complete() }
    }
}

/**
 * Times out the attempts of lanes that run [timeout] or longer: every [period] what owns the lanes runs [sweep] over
 * them (a subscription worker's lanes loop over its lanes), so no timer is set per attempt and nothing shared between
 * lanes is touched per attempt. An attempt is timed out no sooner than [timeout] after it started and no later than
 * [timeout] plus [period] ([periodOf]).
 *
 * An attempt [run] in a lane's [AttemptSlot] costs its own scope ([coroutineScope]: one job, which the watch cancels
 * alone) and one reading of [nanos], a monotonic clock: a timeout is time that passed, whatever the wall clock does.
 */
@InternalWowApi
class AttemptWatch(
    val timeout: Duration,
    /**
     * The monotonic clock attempts are timed by: [System.nanoTime]; a test's own to time them by hand. A
     * [LongSupplier], whose reading is not boxed.
     */
    val nanos: LongSupplier = SYSTEM_NANOS,
) {
    init {
        require(timeout.isPositive() && timeout.isFinite()) { "A watched attempt has a positive, finite timeout." }
    }

    private val timeoutNanos = timeout.inWholeNanoseconds

    /** How often the lanes are swept: [periodOf] the [timeout]. */
    val period: Duration = periodOf(timeout)

    /**
     * Runs [block] as one attempt in [slot]: its result, or null once this watch timed it out. The lane's own
     * cancellation is thrown on; any other failure leaves as [block] threw it ([AttemptSlot.outcome]). Inline, so the
     * caller's [block] is not a lambda of its own on every entry.
     */
    suspend inline fun <T : Any> run(slot: AttemptSlot, crossinline block: suspend () -> T): T? =
        watched(slot, nanos, block)

    /** Times out each attempt of [slots] that has run [timeout] or longer by [now] ([nanos]). */
    fun sweep(slots: Collection<AttemptSlot>, now: Long = nanos.asLong) {
        slots.forEach { slot -> slot.overdue(now, timeoutNanos)?.cancel(TimedOutAttempt()) }
    }

    @InternalWowApi
    companion object {
        /** The shortest [period]: a watch of a tiny timeout does not spin. */
        val MIN_PERIOD: Duration = 100.milliseconds

        /** The share of its timeout an attempt may run past it at most: a tenth, so 10 seconds is ended by 11. */
        private const val SLACK = 10

        /** [System.nanoTime], unboxed. */
        val SYSTEM_NANOS: LongSupplier = LongSupplier(System::nanoTime)

        /**
         * How often the lanes of a [timeout] are swept: a tenth of it, at least [MIN_PERIOD]. A 10-second timeout is
         * answered within 11 seconds, a 5-minute one within 5 and a half minutes, a 50-millisecond one within 150.
         */
        fun periodOf(timeout: Duration): Duration = (timeout / SLACK).coerceAtLeast(MIN_PERIOD)

        /**
         * Runs [block] as one attempt in [slot], begun at a reading of [nanos]: its result, or null once a watch timed
         * it out. The lane's own cancellation is thrown on; any other failure leaves as [block] threw it
         * ([AttemptSlot.outcome]). What [run] does, for a lane whose watch is not at hand where its attempt runs: an
         * executor's, whose decisions the kernel runs and whose node sweeps it.
         */
        @Suppress("TooGenericExceptionCaught") // Each failure is the attempt's, rethrown as it is unless it timed out.
        suspend inline fun <T : Any> watched(
            slot: AttemptSlot,
            nanos: LongSupplier = SYSTEM_NANOS,
            crossinline block: suspend () -> T,
        ): T? = try {
            coroutineScope {
                slot.begin(coroutineContext.job, nanos.asLong)
                try {
                    block()
                } catch (failure: Throwable) {
                    slot.failed(failure, !isActive)
                    throw failure
                } finally {
                    slot.end()
                }
            }
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            slot.outcome(failure)
        }

        /**
         * Runs [block] as one attempt in [slot] that no watch times, recorded as running from one reading of
         * [SYSTEM_NANOS], so what reports the attempts in flight sees it too.
         */
        inline fun <T> unwatched(slot: AttemptSlot, block: () -> T): T {
            slot.begin(AttemptSlot.UNWATCHED, SYSTEM_NANOS.asLong)
            try {
                return block()
            } finally {
                slot.end()
            }
        }
    }
}

/** The cancellation of an attempt its [AttemptWatch] timed out. */
@InternalWowApi
class TimedOutAttempt : CancellationException("The attempt ran past its timeout.")

/**
 * An executor's lane as the kernel sees it: the [AttemptSlot] its commands' decisions run in, bounded by [timeout], the
 * aggregate type's `decide-timeout` ([Duration.INFINITE] for none: then the kernel runs its decisions unrecorded). A
 * decision that runs [timeout] or longer is ended by the watch that sweeps the executor's lanes ([sweep]), and its
 * command is answered `wow.command.decide-timeout` ([DecideTimeoutException]).
 */
@InternalWowApi
open class DecideSlot(
    val timeout: Duration,
    /**
     * The monotonic clock decisions are timed by: [AttemptWatch.SYSTEM_NANOS]; a test's own to time them by hand.
     */
    val nanos: LongSupplier = AttemptWatch.SYSTEM_NANOS,
) : AttemptSlot() {
    init {
        require(timeout.isPositive()) { "A decision's bound is positive, or infinite for none; not $timeout." }
    }

    /** Whether the lane's decisions are bounded: [timeout] is finite. */
    val bounded: Boolean = timeout.isFinite()

    /** [timeout] in nanoseconds, as a sweep compares it; one no decision reaches when there is none. */
    private val timeoutNanos: Long = if (bounded) timeout.inWholeNanoseconds else Long.MAX_VALUE

    /** Times out the decision running here if it has run its own [timeout] or longer by [now] ([nanos]). */
    fun sweep(now: Long = nanos.asLong) {
        overdue(now, timeoutNanos)?.cancel(TimedOutAttempt())
    }
}

/**
 * Where a command's decision is bounded: an executor's lane, which gives its [DecideSlot] when a decision that is not
 * pure asks for it ([slot]), so a lane whose commands are all pure records nothing and allocates nothing for it.
 */
@InternalWowApi
fun interface DecideBound {
    /** The slot the decision runs in, made on its first use; null when the lane bounds none. */
    fun slot(): DecideSlot?
}
