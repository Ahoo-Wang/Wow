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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.AggregateOwnFailure
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.kernel.schedule.UnreadableScheduleRuleException
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.FailureClass
import java.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Whether one subscription's partition is paused on a systemic failure, and the gate its lanes pass
 * before each attempt of the handler.
 *
 * The partition pauses when an attempt fails with a [FailureClass.SYSTEMIC] failure, or when
 * [SystemicFailureOptions.failingAggregates] different aggregates failed with a [FailureClass.RECOVERABLE] one within
 * [SystemicFailureOptions.window] and no handling succeeded since: every aggregate would fail the same way, so none is
 * charged for it. While paused, the lanes take turns, first come first served, to run one attempt at a time (the
 * probe), each after the probe backoff ([SystemicFailureOptions.backoff], growing with each failed probe); the others
 * wait. Any failure meanwhile is the partition's: it spends no attempt of the aggregate's budget and parks nothing, an
 * unrecoverable one included, which parks once the partition runs again if it fails again. The first handling that
 * succeeds, or meets a rejection (the handler reached a decision), resumes the partition.
 *
 * A recoverable failure that Wow has established is its aggregate's own ([AggregateOwnFailure]), a handler's attempt
 * past its timeout among them, is its aggregate's whether the partition runs or is paused (#8467): it is retried within
 * its budget and parked, however many aggregates fail so; it counts toward no pause, is no failed probe, and neither
 * ends a pause nor holds it. A hung aggregate that gets the probe still holds it for its timeout, so it can keep a
 * paused partition's probe for its attempts times its timeout before it parks.
 *
 * No pause rests on inference alone for long: the same handler defect on several aggregates looks like an outage, and
 * once only their lanes are left (the in-flight window full behind them, or a quiet partition) no success can come to
 * end it. So a pause is held by its failures classified systemic: the first failure once
 * [SystemicFailureOptions.maxInferredPause] has passed with no success and no systemic failure (since the pause, or
 * since the last systemic one) ends it, and is charged to its aggregate, as every failure is from then on until a
 * handling succeeds: no count pauses the partition meanwhile, so a poison entry parks its own aggregate and the
 * watermark moves. An outage whose probes keep failing systemic stays paused as long as it lasts.
 *
 * There may be no next failure to end it: the last aggregate with entries may have spent its attempts on its own
 * failures, and wait for the partition to run to be parked (#10762). So that wait ([awaitRunning]) ends the pause at the
 * bound itself, unless something still holds it: an aggregate whose last failure in the pause was systemic, which is
 * always tried again and may find the outage still there, however long its probe runs; or a sink's preparation
 * ([failedPreparation]).
 *
 * A pause and a resume are logged once each and told to [observer]; [state] is what the health model reads
 * ([SubscriptionPauses]). What a pause tells of the failure it began on leaves the node, through the observer and the
 * ops routes: its reason as [classification] gives it ([FailureClassification.reasonOf]), as a parked aggregate records
 * it, never the failure's message, which may quote a value. The node's log takes the failure as
 * [FailureClassification.forLog] gives it.
 */
internal class PartitionPause(
    private val group: CheckpointGroup,
    private val subscription: String,
    private val partition: Int,
    private val options: SystemicFailureOptions,
    private val clock: Clock,
    private val observer: Observer = Observer.NONE,
    /** How the failures of the partition's handler are described: the node's. */
    private val classification: FailureClassification = RuntimeFailures.DEFAULT,
) {
    /** Whether a caller holds the probe while paused; guarded by the monitor. */
    private var probeHeld = false

    /**
     * The callers waiting for the probe, first come first served within a pause, so the lanes take turns; guarded by
     * the monitor.
     */
    private val probeTurns = ArrayDeque<CompletableDeferred<Unit>>()

    /** Guarded by the monitor; volatile so the unpaused hot path reads without acquiring the monitor. */
    @Volatile
    private var pause: Pause? = null

    /** Since the last success, when each aggregate that failed recoverably last failed. Guarded by the monitor. */
    private val failing = LinkedHashMap<AggregateRef, Long>()

    /**
     * Whether failing aggregates are counted toward a pause: not from a pause that ran out until the next success, so
     * its aggregates are charged and park. Guarded by the monitor.
     */
    private var counting = true

    /**
     * True while [pause] is null, [failing] is empty and [counting] is true: lets [succeeded] return without taking
     * the monitor on the steady-state hot path.
     */
    @Volatile
    private var clean = true

    /**
     * How many times another aggregate's success ended a systemic pause (#10337): read by [InPlaceBudget] so an
     * aggregate failing systemic while other aggregates keep resuming the partition parks instead of cycling forever,
     * while a real outage where nothing succeeds never moves this counter.
     */
    @Volatile
    private var _soloResumes = 0L

    /** Monotonic count of systemic pauses ended by another aggregate's success. */
    val soloResumes: Long get() = _soloResumes

    /** Whether the partition is paused now. */
    val isPaused: Boolean get() = pause != null

    /** Non-suspending fast check: true when the partition is not paused and the attempt proceeds without probing. */
    fun tryAdmitFast(): Boolean = pause == null

    /** The pause now, null when the partition runs. */
    val state: PausedPartition?
        get() = synchronized(this) {
            pause?.let { PausedPartition(group, subscription, partition, it.since, it.reason, it.failure) }
        }

    /**
     * Passes the gate before an attempt: at once while the partition runs (false); while it is paused, once it is
     * this caller's turn to probe and the probe backoff has passed (true: the caller holds the probe and [release]s
     * it after the attempt), or as soon as the partition resumes meanwhile (false, re-queuing behind callers already
     * waiting if a new pause begins before it proceeds); null once [stop] completes first, holding nothing: the
     * attempt is given up.
     */
    suspend fun admit(stop: Deferred<Unit>): Boolean? {
        while (isPaused) {
            when (takeProbe(stop)) {
                ProbeWait.STOPPED -> return null
                ProbeWait.RESUMED -> continue
                ProbeWait.TAKEN -> Unit
            }
            var probing = false
            try {
                val current = synchronized(this) { pause } ?: return false
                // Null once the backoff passed: the caller probes. True once the stop came first, false once resumed.
                val stopped = withTimeoutOrNull(options.backoff(current.probes + 1)) {
                    select<Boolean> {
                        stop.onAwait { true }
                        current.resumed.onAwait { false }
                    }
                }
                probing = stopped == null
                if (stopped == true) {
                    return null
                }
                if (probing) {
                    return true
                }
            } finally {
                if (!probing) {
                    giveProbe()
                }
            }
        }
        return false
    }

    /** Outcome of waiting for the turn to hold the probe ([takeProbe]). */
    private enum class ProbeWait { TAKEN, RESUMED, STOPPED }

    /**
     * Waits for the turn to hold the probe: [ProbeWait.TAKEN] once taken, [ProbeWait.RESUMED] once the partition
     * resumes meanwhile, or [ProbeWait.STOPPED] once [stop] completes first, taking nothing in the latter two.
     */
    private suspend fun takeProbe(stop: Deferred<Unit>): ProbeWait {
        val (current, turn) = synchronized(this) {
            val current = pause ?: return ProbeWait.RESUMED
            if (!probeHeld) {
                probeHeld = true
                return ProbeWait.TAKEN
            }
            current to CompletableDeferred<Unit>().also { probeTurns.addLast(it) }
        }
        val outcome = try {
            select<ProbeWait> {
                stop.onAwait { ProbeWait.STOPPED }
                current.resumed.onAwait { ProbeWait.RESUMED }
                turn.onAwait { ProbeWait.TAKEN }
            }
        } catch (cancelled: CancellationException) {
            leaveProbe(turn)
            throw cancelled
        }
        if (outcome != ProbeWait.TAKEN) {
            leaveProbe(turn)
        }
        return outcome
    }

    /** Leaves the wait for [turn]: the probe handed over as it left is passed on. */
    private fun leaveProbe(turn: CompletableDeferred<Unit>) {
        val handed = synchronized(this) { !probeTurns.remove(turn) }
        if (handed) {
            giveProbe()
        }
    }

    /** Gives the probe to the longest waiter, or frees it. */
    private fun giveProbe() {
        val next = synchronized(this) { probeTurns.removeFirstOrNull().also { if (it == null) probeHeld = false } }
        next?.complete(Unit)
    }

    /** Releases the probe [admit] gave, when it gave it. */
    fun release(probing: Boolean) {
        if (probing) {
            giveProbe()
        }
    }

    /** An attempt for [ref] succeeded: the partition runs, and the recoverable failures counted so far are forgotten. */
    fun succeeded(ref: AggregateRef) {
        if (clean) {
            return
        }
        val resumed = synchronized(this) {
            failing.clear()
            counting = true
            clean = true
            pause.also { current ->
                if (current != null && current.isSoloResumeBy(ref)) {
                    _soloResumes++
                }
                pause = null
            }
        } ?: return
        val pausedMillis = clock.millis() - resumed.since
        logger.info {
            "Subscription $subscription resumes partition $partition of group ${group.display}, paused ${pausedMillis}ms " +
                "(${resumed.probes} failed probes), as the handling of $ref succeeded."
        }
        resumed.resumed.complete(Unit)
        observer.observed(ObservedEvent.PartitionResumed(group, subscription, partition, pausedMillis))
    }

    /**
     * A [me.ahoo.wow.spi.sink.PreparableSink.prepare] call failed before this partition began taking entries: pauses
     * the partition as a systemic failure so it shows as paused in health and retries until preparation succeeds
     * without parking any aggregate.
     */
    fun failedPreparation(failure: Throwable) {
        val now = clock.millis()
        val reason = "sink preparation failed: ${classification.reasonOf(failure)}"
        val started = synchronized(this) {
            val current = pause
            if (current != null) {
                current.failedPreparation(now)
                false
            } else {
                pause = Pause(now, reason, failure.javaClass.name).also { it.preparing = true }
                failing.clear()
                clean = false
                true
            }
        }
        if (started) {
            logger.warn(classification.forLog(failure)) {
                "Subscription $subscription pauses partition $partition of group ${group.display} on $reason; " +
                    "it retries until sink preparation succeeds, saving no checkpoint above 0 meanwhile."
            }
            observer.observed(ObservedEvent.PartitionPaused(group, subscription, partition, reason))
        } else if (logger.isDebugEnabled()) {
            logger.debug(classification.forLog(failure)) {
                "Subscription $subscription keeps partition $partition paused: $reason."
            }
        }
    }

    /** [me.ahoo.wow.spi.sink.PreparableSink.prepare] succeeded: resumes the partition if preparation paused it. */
    fun prepared() {
        if (clean) {
            return
        }
        val resumed = synchronized(this) {
            failing.clear()
            counting = true
            clean = true
            pause.also { pause = null }
        } ?: return
        val pausedMillis = clock.millis() - resumed.since
        logger.info {
            "Subscription $subscription resumes partition $partition of group ${group.display}, paused ${pausedMillis}ms " +
                "(${resumed.probes} failed probes), as sink preparation succeeded."
        }
        resumed.resumed.complete(Unit)
        observer.observed(ObservedEvent.PartitionResumed(group, subscription, partition, pausedMillis))
    }

    /**
     * Removes [ref] from the current pause's outage set when [ref] is about to park on its own in-place budget
     * instead of retrying again, so [awaitRunning] is not held waiting for an attempt that will not come (#10337).
     */
    fun leaveOutage(ref: AggregateRef) {
        if (isPaused) {
            synchronized(this) { pause?.failedAlone(ref) }
        }
    }

    /**
     * An attempt for [ref] failed with [failure], of class [kind], as the probe when [probing]: whether the failure is
     * the partition's, so the caller tries again after [admit] and spends nothing. It is when the partition is paused
     * already, unless the pause ran out ([SystemicFailureOptions.maxInferredPause]), and when [failure] pauses it: a
     * systemic one, or the recoverable one of the last of [SystemicFailureOptions.failingAggregates] different
     * aggregates within the window. Otherwise it is the aggregate's own: retried within its budget, or, unrecoverable,
     * parked. A recoverable [AggregateOwnFailure] (including a `WowProblemException` answered with
     * `wow.aggregate.history-incomplete`, [AggregateOwnFailure.isOwn]) is always its aggregate's own: it neither ends
     * the pause nor defers its bound, and leaves the count as it was. [ref] only stands no more for the outage it met
     * before in the pause, for which a wait would hold on past the bound ([awaitRunning]).
     */
    fun failed(ref: AggregateRef, kind: FailureClass, failure: Throwable, probing: Boolean): Boolean {
        if (kind == FailureClass.RECOVERABLE && AggregateOwnFailure.isOwn(failure)) {
            if (isPaused) {
                synchronized(this) { pause?.failedAlone(ref) }
            }
            if (logger.isDebugEnabled()) {
                logger.debug(classification.forLog(failure)) {
                    "Subscription $subscription charges $ref its own failure in partition $partition: " +
                        "${classification.reasonOf(failure)}."
                }
            }
            return false
        }
        // How many probes failed when the pause goes on, null when it ran out: told outside the monitor.
        val (ended, probes) = synchronized(this) {
            val current = pause ?: return@synchronized null
            val now = clock.millis()
            current.failed(ref, kind, probing, now)
            if (current.left(now, options.maxInferredPause).isPositive()) {
                return@synchronized current to current.probes
            }
            runOut()
            current to null
        } ?: return pauses(ref, kind, failure)
        if (probes != null) {
            if (logger.isDebugEnabled()) {
                logger.debug(classification.forLog(failure)) {
                    "Subscription $subscription keeps partition $partition paused: $ref failed ($probes failed " +
                        "probes) with ${classification.reasonOf(failure)}."
                }
            }
            return true
        }
        ranOut(ended, "from $ref on")
        return false
    }

    /** [ref]'s failure in a running partition: whether it pauses the partition, which it then logs and tells. */
    private fun pauses(ref: AggregateRef, kind: FailureClass, failure: Throwable): Boolean {
        // Backpressure is the downstream's load, never a reason to pause, and an unrecoverable failure its aggregate's.
        if (kind == FailureClass.UNRECOVERABLE || kind == FailureClass.BACKPRESSURE) {
            // Unless paused meanwhile by another lane's failure, which holds this one too.
            return synchronized(this) { pause?.failed(ref, kind, probing = false, clock.millis()) != null }
        }
        // Asked outside the monitor: the describers are an application's too.
        val described = classification.reasonOf(failure)
        val reason = synchronized(this) {
            val now = clock.millis()
            // Paused meanwhile by another lane's failure: a pause just begun, which holds this one too.
            val meanwhile = pause
            if (meanwhile != null) {
                meanwhile.failed(ref, kind, probing = false, now)
                return true
            }
            val reason = pausing(ref, kind, described) ?: return false
            pause = Pause(now, reason, failure.javaClass.name).also { it.failed(ref, kind, probing = false, now) }
            failing.clear()
            clean = false
            reason
        }
        val until = "it retries until a handling succeeds, parking nothing, or until ${options.maxInferredPause} " +
            "passes with no failure classified systemic."
        if (failure is UnreadableScheduleRuleException) {
            logger.warn { "Subscription $subscription pauses partition $partition of group ${group.display} on $reason; $until" }
        } else {
            logger.warn(classification.forLog(failure)) {
                "Subscription $subscription pauses partition $partition of group ${group.display} on $reason; $until"
            }
        }
        observer.observed(ObservedEvent.PartitionPaused(group, subscription, partition, reason))
        return true
    }

    /**
     * Called under the monitor: why a failure of class [kind], systemic or recoverable and [described] so, pauses the
     * running partition, null when it does not.
     */
    private fun pausing(ref: AggregateRef, kind: FailureClass, described: String): String? = when {
        kind == FailureClass.SYSTEMIC -> "a systemic failure: $described"
        countFailing(ref) ->
            "${failing.size} aggregates failed within ${options.window}, the last ($ref) with $described"
        else -> null
    }

    /** Called under the monitor: ends the pause, which ran out, and counts no failing aggregate until a success. */
    private fun runOut() {
        pause = null
        counting = false
        clean = false
    }

    /**
     * Logs and tells that the pause [ended] ran out ([runOut]), with no handling succeeding and no failure classified
     * systemic for [SystemicFailureOptions.maxInferredPause]: the partition runs, its failures charged to their
     * aggregates until a handling succeeds; [from] says from where on, for the log.
     */
    private fun ranOut(ended: Pause, from: String) {
        val pausedMillis = clock.millis() - ended.since
        logger.warn {
            "Subscription $subscription resumes partition $partition of group ${group.display}, paused ${pausedMillis}ms " +
                "(${ended.probes} failed probes) on ${ended.reason}, as no handling succeeded and no failure was " +
                "classified systemic within ${options.maxInferredPause}: $from, each failure is charged to its " +
                "aggregate, which parks once its budget is spent, until a handling succeeds."
        }
        ended.resumed.complete(Unit)
        observer.observed(ObservedEvent.PartitionResumed(group, subscription, partition, pausedMillis))
    }

    /**
     * Waits until the partition runs, as a park and a repark do: the failure ledger may sit on what failed. Its lane
     * attempts nothing meanwhile, and may be the last one left, so the wait itself ends a pause that ran out and that
     * nothing holds any more ([Pause.held]).
     *
     * It asks at the bound, and at least every [SystemicFailureOptions.maxBackoff]: the bound starts anew with each
     * systemic failure, and runs by a clock that may be set.
     */
    suspend fun awaitRunning() {
        while (true) {
            val (current, recheck) = synchronized(this) {
                val current = pause ?: return
                val left = current.left(clock.millis(), options.maxInferredPause)
                when {
                    left.isPositive() -> current to minOf(left, options.maxBackoff)
                    current.held -> current to options.maxBackoff
                    else -> {
                        runOut()
                        current to null
                    }
                }
            }
            if (recheck == null) {
                ranOut(current, "from now on")
            } else {
                withTimeoutOrNull(recheck) { current.resumed.await() }
            }
        }
    }

    /** Called under the monitor: counts [ref]'s failure; whether the aggregates failing within the window are enough. */
    private fun countFailing(ref: AggregateRef): Boolean {
        if (options.failingAggregates == 0 || !counting) {
            return false
        }
        val now = clock.millis()
        val since = now - options.window.inWholeMilliseconds
        failing.remove(ref)
        failing[ref] = now
        failing.values.removeIf { it < since }
        clean = false
        return failing.size >= options.failingAggregates
    }

    /** A pause since [since], held from [heldSince] on by its failures classified systemic. Guarded by the monitor. */
    private class Pause(val since: Long, val reason: String, val failure: String) {
        val resumed = CompletableDeferred<Unit>()
        var probes = 0

        /** Whether a sink's preparation failed in this pause, which is tried again until it succeeds ([prepared]). */
        var preparing = false

        /** When the pause began, or the last failure classified systemic during it: the bound runs from there. */
        private var heldSince = since

        /** The aggregates whose last failure in this pause was classified systemic: each is tried again. */
        private val outage = HashSet<AggregateRef>()

        /** Every distinct aggregate that failed classified systemic during this pause. */
        private val systemic = HashSet<AggregateRef>()

        /** Whether an attempt that may find the outage still there is to come: a wait past the bound goes on. */
        val held: Boolean get() = preparing || outage.isNotEmpty()

        /**
         * Whether [ref]'s success ends a systemic pause held by other aggregates: not a sink preparation pause and not
         * one of the aggregates that failed systemic in this pause.
         */
        fun isSoloResumeBy(ref: AggregateRef): Boolean =
            !preparing && systemic.isNotEmpty() && ref !in systemic

        /** Records [ref]'s failure of class [kind] at [now], a failed probe when [probing]. */
        fun failed(ref: AggregateRef, kind: FailureClass, probing: Boolean, now: Long) {
            if (probing) {
                probes++
            }
            if (kind == FailureClass.SYSTEMIC) {
                heldSince = now
                outage += ref
                systemic += ref
            } else {
                outage -= ref
            }
        }

        /** Records [ref]'s own failure, no failed probe: whatever [ref] met before, it stands for no outage now. */
        fun failedAlone(ref: AggregateRef) {
            outage -= ref
        }

        /** Records a sink's preparation that failed at [now]: a failed probe, and systemic. */
        fun failedPreparation(now: Long) {
            probes++
            heldSince = now
            preparing = true
        }

        /** What is left of [bound] at [now] with no failure classified systemic: not positive once it has passed. */
        fun left(now: Long, bound: Duration): Duration =
            (bound.inWholeMilliseconds - (now - heldSince)).milliseconds
    }
}

private val logger = KotlinLogging.logger {}
