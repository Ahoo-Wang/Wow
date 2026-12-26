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

package me.ahoo.wow.runtime.timer

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Semaphore
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.timer.Timer
import java.util.TreeSet
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * One partition's timers of a [TimerRunner]: those loaded and not sent yet ([wheel]), those being sent or written
 * ([sending]), and those settled back to retry beyond the lookahead.
 */
internal class TimerPart(val partition: Int, loop: TimerLoop, private val timeSource: TimeSource) {
    val job = SupervisorJob(loop.scope.coroutineContext[Job])
    val scope = CoroutineScope(loop.scope.coroutineContext + job)
    val wheel = TreeSet(DUE_ORDER)
    val sending: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Whether the store has returned at least one due-timer read for this partition. */
    @Volatile
    var loaded: Boolean = false
        private set

    /** The due timers out of the [wheel] whose sending is not settled, by id, as loaded ([due]). */
    private val taken = ConcurrentHashMap<String, Timer>()

    /** Due timers settled back to PENDING for retry beyond the loop's lookahead, by id, until reloaded or ended. */
    private val retrying = ConcurrentHashMap<String, Timer>()

    /** How many times in a row each timer's target refused it as busy, by timer id. */
    val busy = ConcurrentHashMap<String, Int>()
    val unknown = UnknownJobTicks.PartState()
    val permits = Semaphore(loop.options.parallelism)

    /** The time between two sends at the partition's rate, none without one. */
    private val interval: Duration =
        loop.options.maxFireRate?.let { (NANOS_PER_SECOND / it).roundToLong().coerceAtLeast(1).nanoseconds }
            ?: Duration.ZERO

    /** When the partition may send its next timer, by its rate. */
    private var next: TimeMark = timeSource.markNow()

    /**
     * Puts [due], the timers of this partition the store just listed up to [until], in the [wheel], but those being
     * sent or already settled to a later retry beyond [until]. Drops delayed-retry entries now back in the store's
     * list (with a non-older `dueAt`), or covered by [until] / the truncated page's horizon without being listed
     * (cancelled, fired, or parked since).
     */
    fun load(due: List<Timer>, until: Long, truncated: Boolean): Unit = synchronized(this) {
        loaded = true
        wheel.clear()
        // What the store lists is due from the wheel again: only what is being sent is out of it.
        taken.keys.retainAll(sending)
        val listed = due.associateBy { it.id }
        val coveredUntil = if (!truncated) until else due.maxOfOrNull { it.dueAt } ?: Long.MIN_VALUE
        retrying.entries.removeIf { (id, timer) ->
            val fresh = listed[id]
            when {
                fresh != null -> fresh.slot > timer.slot || (timer.dueAt <= until && fresh.dueAt >= timer.dueAt)
                id in sending -> false
                !truncated -> timer.dueAt <= until
                else -> timer.dueAt < coveredUntil
            }
        }
        // Never let retrying block a store-listed row from entering the wheel (e.g. a recurring slot advanced on
        // another node, a lapsed claim, or a failed put-back): retrying serves only the overdue gauge.
        due.filterNot { it.id in sending }.forEach(wheel::add)
    }

    /**
     * Puts [timer] into the [wheel] when its [Timer.dueAt] is within [until], or remembers it as retrying when it is
     * a delayed retry (`dueAt > slotDueAt`) past [until]. Drops any older retrying entry for the same `(owner, key)`
     * replaced by a reschedule. Returns true when [wheel] changed and the loop should wake.
     */
    fun offer(timer: Timer, until: Long): Boolean = synchronized(this) {
        if (timer.id in sending) return false
        retrying.values.removeIf { it.owner == timer.owner && it.key == timer.key && it.id != timer.id }
        wheel.removeIf { it.id == timer.id }
        if (timer.dueAt <= until) {
            retrying.remove(timer.id)
            wheel.add(timer)
            return true
        }
        if (timer.dueAt > timer.slotDueAt) {
            retrying[timer.id] = timer
        } else {
            retrying.remove(timer.id)
        }
        false
    }

    /**
     * The first timer of the wheel, out of it with a permit taken, when it is due by [now] and the rate lets it go
     * now; null otherwise. Called under the part's monitor.
     */
    fun take(now: Long): Timer? {
        val first = wheel.firstOrNull() ?: return null
        if (first.dueAt > now || next.hasNotPassedNow() || !permits.tryAcquire()) {
            return null
        }
        taken[first.id] = first
        return wheel.pollFirst()
    }

    /** One timer sent: the next one may go [interval] after the later of now and the previous allowance. */
    fun fired() {
        val now = timeSource.markNow()
        next = (if (next.hasPassedNow()) now else next) + interval
    }

    fun untilNextFire(): Duration = (-next.elapsedNow()).coerceAtLeast(Duration.ZERO)

    /** The timer [id] is being sent no more: written, or another's, or left to the next load. */
    fun done(id: String) {
        sending.remove(id)
        taken.remove(id)
        retrying.remove(id)
    }

    /** Reserves [timer] locally for an operator or manual run, keeping it in view while in flight. */
    fun reserve(timer: Timer): Boolean = synchronized(this) {
        if (!sending.add(timer.id)) {
            return false
        }
        taken[timer.id] = timer
        wheel.removeIf { it.id == timer.id }
        retrying.remove(timer.id)
        true
    }

    /** Releases a local reservation for [timerId] and atomically offers [offered] back into the wheel or retrying view. */
    fun release(timerId: String, offered: Timer?, until: Long): Boolean = synchronized(this) {
        done(timerId)
        offered != null && offer(offered, until)
    }

    /** Drops delayed-retry entries for [owner]'s cancelled timer (or all of [owner]'s timers when [key] is null). */
    fun cancelled(owner: AggregateRef, key: String?) {
        retrying.values.removeIf { it.owner == owner && (key == null || it.key == key) }
    }

    /**
     * The conditional claim for [loaded] lost its race: stops tracking it as in-flight, and clears any matching
     * retrying entry only if it is no newer than [loaded] (so a stale loaded row cannot drop a newer retry).
     */
    fun claimLost(loaded: Timer) {
        sending.remove(loaded.id)
        taken.remove(loaded.id)
        retrying.computeIfPresent(loaded.id) { _, held ->
            if (held.slot > loaded.slot || held.dueAt > loaded.dueAt) held else null
        }
    }

    /** The timer [id] is not sent, for the store failed its claim or settle: still due until the next [load]. */
    fun missed(id: String) {
        sending.remove(id)
    }

    /**
     * The timers whose slot was due by [now] and whose sending is not settled: in the [wheel] (including those
     * waiting for retry backoff), being sent, [missed], or retrying past the lookahead.
     */
    fun due(now: Long): List<Timer> = synchronized(this) {
        wheel.filter { it.slotDueAt <= now } +
            taken.values.filter { it.slotDueAt <= now } +
            retrying.values.filter { it.slotDueAt <= now }
    }

    private companion object {
        val DUE_ORDER: Comparator<Timer> = compareBy<Timer>({ it.dueAt }, { it.id })
        const val NANOS_PER_SECOND = 1_000_000_000.0
    }
}
