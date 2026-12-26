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
import me.ahoo.wow.spi.timer.Timer
import java.util.TreeSet
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * One partition's timers of a [TimerRunner]: those loaded and not sent yet ([wheel]), and those being sent or written
 * ([sending]).
 */
internal class TimerPart(val partition: Int, loop: TimerLoop, private val timeSource: TimeSource) {
    val job = SupervisorJob(loop.scope.coroutineContext[Job])
    val scope = CoroutineScope(loop.scope.coroutineContext + job)
    val wheel = TreeSet(DUE_ORDER)
    val sending: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The due timers out of the [wheel] whose sending is not settled, by id, as loaded ([due]). */
    private val taken = ConcurrentHashMap<String, Timer>()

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

    /** Puts [due], the timers of this partition the store just listed, in the [wheel], but those being sent. */
    fun load(due: List<Timer>): Unit = synchronized(this) {
        wheel.clear()
        // What the store lists is due from the wheel again: only what is being sent is out of it.
        taken.keys.retainAll(sending)
        due.filterNot { it.id in sending }.forEach(wheel::add)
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
    }

    /** The timer [id] is not sent, for the store failed its claim: still due, until the store lists it again ([load]). */
    fun missed(id: String) {
        sending.remove(id)
    }

    /** The timers due by [now] whose sending is not settled: in the [wheel], being sent, or [missed]. */
    fun due(now: Long): List<Timer> =
        synchronized(this) { wheel.takeWhile { it.dueAt <= now } } + taken.values.filter { it.dueAt <= now }

    private companion object {
        val DUE_ORDER: Comparator<Timer> = compareBy<Timer>({ it.dueAt }, { it.id })
        const val NANOS_PER_SECOND = 1_000_000_000.0
    }
}
