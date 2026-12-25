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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.Fatals
import java.util.Collections
import java.util.IdentityHashMap
import java.util.function.LongSupplier
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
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
     * The running attempt's own job, which the watch cancels; null while none runs. Written after [startedAt], which
     * its write publishes.
     */
    @Volatile
    @PublishedApi
    internal var attempt: Job? = null

    /** Whether the lane's last attempt threw once its watch had timed it out; the lane's alone. */
    private var timedOut = false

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
        timedOut = false
        startedAt = now
        attempt = job
    }

    /**
     * The lane's attempt threw: whether its watch had timed it out by then is read now, while its scope still runs. A
     * scope that ended names the failure it ended with, no longer what cancelled it first.
     */
    @PublishedApi
    internal fun threw(job: Job) {
        timedOut = isOwnTimeout(cancellationOf(job), job)
    }

    /**
     * What the lane's attempt ended with, its scope having thrown [failure] ([failureOf]). A fatal error is thrown at
     * once: it stops the lane, and never passes for a timeout, for another child's failure or for the lane's stop.
     */
    @PublishedApi
    internal fun ended(failure: Throwable): Throwable {
        val ended = attempt?.let { failureOf(it, failure) } ?: failure
        if (Fatals.isFatal(ended)) {
            throw ended
        }
        return ended
    }

    /** The lane's attempt ended, and so did every coroutine it launched on its context. */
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
     * After the lane's last attempt [ended] with a failure, the lane's own cancellation thrown on before: null when its
     * watch timed it out, else that failure, thrown.
     *
     * The watch timed it out when it threw after the watch's cancel, whatever it threw (a handler, or a coroutine it
     * launched, that wraps the cancellation in a failure of its own still timed out), or when that cancel is what it
     * ended with, having thrown nothing itself: it came as the attempt ended. Any other failure is the attempt's own,
     * its scope cancelled or not: a coroutine it launched on its context that fails cancels the scope too (#10761), and
     * so may the attempt itself. So is another attempt's [TimedOutAttempt], met by waiting for that one's work.
     */
    @PublishedApi
    internal fun outcome(ended: Throwable): Nothing? =
        if (timedOut || isOwnTimeout(ended, attempt)) null else throw ended

    private fun isOwnTimeout(failure: Throwable?, job: Job?): Boolean =
        failure is TimedOutAttempt && failure.attempt === job
}

/** What cancelled [job], or ended it with a failure, as its cancellation; null while it is active. */
@InternalWowApi
fun cancellationOf(job: Job): CancellationException? = try {
    job.ensureActive()
    null
} catch (cancelled: CancellationException) {
    cancelled
}

/**
 * What the scope of [job] ended with, once it threw [failure]: the instance the work in it threw, a coroutine launched
 * in it included, not the copy coroutines' stack-trace recovery (on with assertions) makes of it as it leaves the
 * scope. A fatal error comes first wherever it is in `cause` or `suppressed` ([fatalIn]): a scope ends with the
 * failure that came first, and only suppresses in it one that came second, which recovery may place under its copy's
 * cause (#11166).
 */
@InternalWowApi
fun failureOf(job: Job, failure: Throwable): Throwable {
    val cancellation = cancellationOf(job)
    val ended = (if (failure is CancellationException) cancellation else cancellation?.cause) ?: failure
    // Check ended before failure so the original instance is returned ahead of a recovery copy.
    return fatalIn(ended, failure) ?: ended
}

private const val MAX_FATAL_WALK = 256

/**
 * The nearest fatal error reachable from [failures] across `cause` and `suppressed` (BFS with identity cycle
 * detection, #11166), or null when there is none. Every root and every neighbor of an expanded node is checked before
 * enqueueing; [MAX_FATAL_WALK] bounds only further expansion so wide direct `suppressed` fan-outs never drop a fatal
 * error while cyclic or freshly generated cause graphs always terminate. Does not follow a [CancellationException]'s
 * non-cancellation cause, which normally names what cancelled a parent job rather than a failure this work met (a
 * self-cancel with a fatal cause is intentionally left unwalked).
 */
internal fun fatalIn(vararg failures: Throwable): Throwable? {
    failures.firstOrNull(Fatals::isFatal)?.let { return it }
    if (failures.size == 1 && failures[0].cause == null && failures[0].suppressed.isEmpty()) {
        return null
    }
    val met = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    val waiting = ArrayDeque<Throwable>()
    failures.forEach { if (met.add(it)) waiting.addLast(it) }
    fun visit(candidate: Throwable): Throwable? {
        if (Fatals.isFatal(candidate)) return candidate
        if (met.size < MAX_FATAL_WALK && met.add(candidate)) waiting.addLast(candidate)
        return null
    }
    while (waiting.isNotEmpty()) {
        val failure = waiting.removeFirst()
        failure.walkableCause()?.let(::visit)?.let { return it }
        failure.suppressed.firstNotNullOfOrNull(::visit)?.let { return it }
    }
    return null
}

/**
 * The [cause] of this throwable when it belongs to this work's failure chain: why a [CancellationException] was
 * cancelled normally names a parent job's failure, not one this work met.
 */
private fun Throwable.walkableCause(): Throwable? =
    cause?.takeIf { this !is CancellationException || it is CancellationException }

/**
 * Runs [block] in its own [coroutineScope], isolating any coroutine launched on `currentCoroutineContext()` so a
 * failing child cannot cancel the caller's scope or sibling callbacks (#11061). Returns the failure [block] or a child
 * ended with — the original instance, with any fatal error surfaced first ([failureOf]) — or null on normal completion.
 */
@InternalWowApi
@Suppress("TooGenericExceptionCaught") // Every failure of the isolated callback is returned for its caller to handle.
suspend fun isolatedFailure(block: suspend () -> Unit): Throwable? {
    lateinit var scope: Job
    return try {
        coroutineScope {
            scope = coroutineContext.job
            block()
        }
        null
    } catch (failure: Throwable) {
        failureOf(scope, failure)
    }
}

/**
 * Waits, in the scope of [job], until every coroutine launched on its context ended, those launched meanwhile too, and
 * throws what cancelled the scope if anything did. The scope waits for them anyway as it ends, but then keeps only the
 * failure that wins: of a timeout, and a child that wrapped its cancellation in a failure of its own, the child's.
 *
 * With no child it costs the sequence of [Job.children], some 170 bytes, and returns without suspending. A child being
 * cancelled is no longer active but still runs, so it is waited for until it completed.
 */
@InternalWowApi
suspend fun awaitChildren(job: Job) {
    while (true) {
        // One at a time: a sequence read before a child ended may miss a sibling that child launched.
        val child = job.children.firstOrNull { !it.isCompleted } ?: break
        // Wait without calling child.join(), which starts an unstarted CoroutineStart.LAZY child.
        suspendCancellableCoroutine<Unit> { cont ->
            val handle = child.invokeOnCompletion { cont.resume(Unit) }
            cont.invokeOnCancellation { handle.dispose() }
        }
    }
    // A child may have failed, and ended, after the timeout but before the block returned.
    job.ensureActive()
}

/**
 * Times out the attempts of lanes that run [timeout] or longer: every [period] what owns the lanes runs [sweep] over
 * them (a subscription worker's lanes loop over its lanes), so no timer is set per attempt and nothing shared between
 * lanes is touched per attempt. An attempt is timed out no sooner than [timeout] after it started and no later than
 * [timeout] plus [period] ([periodOf]).
 *
 * An attempt [run] in a lane's [AttemptSlot] costs its own scope ([coroutineScope]: one job, which the watch cancels
 * alone) and one reading of [nanos], a monotonic clock: a timeout is time that passed, whatever the wall clock does.
 *
 * The scope is also what holds the coroutines an attempt launches on its own context (#10761): the attempt ends once
 * they ended, within its timeout, and one that fails fails the attempt, never the lane that runs it. One that ends with
 * a [CancellationException], its own `withTimeout` running out say, did not fail, by Kotlin's rule: the attempt goes on
 * without what it was to do. And what one does or throws is not the handler's own: a saga's call rejected in it does
 * not reach the `@OnRejected` handler, and a schedule it sets once the handler returned is lost. A handler that runs
 * work concurrently does so in a `coroutineScope { }` of its own, and awaits it (`async { }.await()`).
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
     * cancellation is thrown on; any other failure leaves as [block], or a coroutine it launched, threw it
     * ([AttemptSlot.outcome]). Inline, so the caller's [block] is not a lambda of its own on every entry.
     */
    suspend inline fun <T : Any> run(slot: AttemptSlot, crossinline block: suspend () -> T): T? =
        watched(slot, nanos, block = block)

    /** Times out each attempt of [slots] that has run [timeout] or longer by [now] ([nanos]). */
    fun sweep(slots: Collection<AttemptSlot>, now: Long = nanos.asLong) {
        slots.forEach { slot -> slot.overdue(now, timeoutNanos)?.let { it.cancel(TimedOutAttempt(it)) } }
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
         * it out. The lane's own cancellation is thrown on; any other failure leaves as [block], or a coroutine it
         * launched on its context, threw it ([AttemptSlot.outcome]). What [run] does, for a lane whose watch is not at
         * hand where its attempt runs: an executor's, whose decisions the kernel runs and whose node sweeps it. Where
         * no watch sweeps [slot], the attempt is recorded as running all the same, and nothing times it out.
         *
         * The attempt's scope holds [context] besides the lane's own: one scope for both, so that what [block] launches
         * is the attempt's child, and its failure leaves no second scope, which would throw a copy of it.
         */
        @Suppress("TooGenericExceptionCaught") // Each failure is the attempt's, rethrown as it is unless it timed out.
        suspend inline fun <T : Any> watched(
            slot: AttemptSlot,
            nanos: LongSupplier = SYSTEM_NANOS,
            context: CoroutineContext = EmptyCoroutineContext,
            crossinline block: suspend () -> T,
        ): T? = try {
            val attempt: suspend CoroutineScope.() -> T = {
                val job = coroutineContext.job
                slot.begin(job, nanos.asLong)
                try {
                    val result = block()
                    awaitChildren(job)
                    result
                } catch (failure: Throwable) {
                    slot.threw(job)
                    throw failure
                }
            }
            if (context === EmptyCoroutineContext) coroutineScope(attempt) else withContext(context, attempt)
        } catch (failure: Throwable) {
            val ended = slot.ended(failure)
            currentCoroutineContext().ensureActive()
            slot.outcome(ended)
        } finally {
            // Only now: the coroutines the block launched have ended too, timed as the block is.
            slot.end()
        }
    }
}

/**
 * The cancellation of an attempt its [AttemptWatch] timed out, naming its [attempt] job so another attempt never
 * mistakes it for its own.
 */
@InternalWowApi
class TimedOutAttempt(internal val attempt: Job? = null) : CancellationException("The attempt ran past its timeout.")

/**
 * An executor's lane as the kernel sees it: the [AttemptSlot] its commands' decisions run in, bounded by [timeout], the
 * aggregate type's `decide-timeout` ([Duration.INFINITE] for none: its decisions run in it alike, and no sweep ends
 * them, #11165). A decision that runs [timeout] or longer is ended by the watch that sweeps the executor's lanes
 * ([sweep]), and its command is answered `wow.command.decide-timeout` ([DecideTimeoutException]).
 */
@InternalWowApi
open class DecideSlot(
    val timeout: Duration = Duration.INFINITE,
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
        overdue(now, timeoutNanos)?.let { it.cancel(TimedOutAttempt(it)) }
    }
}

/**
 * Where a command's decision is bounded: an executor's lane, which gives its [DecideSlot] when a decision that is not
 * pure asks for it ([slot]), so a lane whose commands are all pure records nothing and allocates nothing for it.
 */
@InternalWowApi
fun interface DecideBound {
    /** The slot the decision runs in, made on its first use; null when the lane bounds none: the kernel makes one. */
    fun slot(): DecideSlot?
}
