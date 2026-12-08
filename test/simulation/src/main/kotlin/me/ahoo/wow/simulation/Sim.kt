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

package me.ahoo.wow.simulation

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.yield
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * The scheduler of a run: every node and caller runs on a dispatcher of one [TestCoroutineScheduler], so the run takes
 * place on the thread that drives it, in virtual time, one continuation at a time, and is a function of its [tape].
 *
 * The interleaving is chosen at the seams: each call into a fake (the log, the forward between nodes, the outside world
 * of a decide that does I/O) calls [seam], which draws a latency (none, short, around a bound the code waits on, past
 * it) and a number of yields (each puts the caller behind the other continuations runnable at that instant). Nothing is
 * added to the code under test: it is interleaved at the suspension points it already has.
 *
 * A node's clock is the virtual time plus an offset a fault may step ([stepClock]), and a frozen node's seams wait until
 * it is thawed ([freeze]): an I/O freeze, while its timers still run. A seam reached on any other thread is recorded in
 * [escapes] and fails: code that left the scheduler would make the run depend on real time.
 */
class Sim(val tape: Tape) {
    val scheduler = TestCoroutineScheduler()
    val history = History()
    private val thread: Thread = Thread.currentThread()
    private val offsets = HashMap<Int, Long>()
    private val freezes = HashMap<Int, CompletableDeferred<Unit>>()
    private val reported = ArrayList<String>()

    private val failures = ArrayList<String>()

    /** The seams reached off the scheduler's thread. */
    val escapes: List<String> get() = reported

    /** The failures nothing injected, which ended a coroutine of [node]'s or of the run's own. */
    val unexpected: List<String> get() = failures

    /** Records [failure], which nothing injected, on [node]. */
    fun unexpected(node: Int, failure: Throwable) {
        failures += "node $node: $failure"
    }

    /** The virtual time, in milliseconds from the run's start. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val now: Long get() = scheduler.currentTime

    /** A dispatcher of the run's scheduler, named [name] in its continuations' names. */
    fun dispatcher(name: String): CoroutineDispatcher = StandardTestDispatcher(scheduler, name)

    /** Records the event [make] builds from its step and the virtual time. */
    fun record(make: (step: Long, at: Long) -> Event) {
        val at = now
        history.record { make(it, at) }
    }

    /** [node]'s reading of the time: the run's epoch, the virtual time, and its clock's offset. */
    fun millisOf(node: Int): Long = EPOCH + now + (offsets[node] ?: 0L)

    /** [node]'s clock, for what takes a [Clock]. */
    fun clockOf(node: Int): Clock = NodeClock { millisOf(node) }

    /** Steps [node]'s clock by [by] milliseconds, forward or back. */
    fun stepClock(node: Int, by: Long) {
        offsets[node] = (offsets[node] ?: 0L) + by
        record { step, at -> Fault(step, at, node, "clock stepped by $by ms") }
    }

    /** Holds every seam of [node] until it is thawed. */
    fun freeze(node: Int) {
        if (freezes.containsKey(node)) return
        freezes[node] = CompletableDeferred()
        record { step, at -> Fault(step, at, node, "frozen") }
    }

    /** Lets [node]'s seams go on. */
    fun thaw(node: Int) {
        val frozen = freezes.remove(node) ?: return
        record { step, at -> Fault(step, at, node, "thawed") }
        frozen.complete(Unit)
    }

    /** Thaws every node: a run ends with no seam held. */
    fun thawAll() {
        freezes.keys.toList().forEach(::thaw)
    }

    /** A call into a fake on [node]: where the run chooses its latency and its yields. */
    suspend fun seam(node: Int, name: String) {
        onSchedulerThread(name)
        freezes[node]?.await()
        val latency = latency()
        val yields = tape.draw(MAX_YIELDS + 1)
        if (latency > 0 || yields > 0) {
            record { step, at -> Seam(step, at, node, name, latency, yields) }
        }
        if (latency > 0) delay(latency)
        repeat(yields) { yield() }
    }

    /** Whether the store fails the call [name] on [node] here: rare, and recorded when it does. */
    fun storeFails(node: Int, name: String): Boolean {
        val fails = tape.chance(STORE_FAILURE_PERCENT)
        if (fails) record { step, at -> Fault(step, at, node, "store failed at $name") }
        return fails
    }

    private fun onSchedulerThread(seam: String) {
        val current = Thread.currentThread()
        if (current !== thread) {
            val escape = "escaped the scheduler at $seam on thread ${current.name}"
            reported += escape
            error(escape)
        }
    }

    private fun latency(): Long = when (tape.draw(LATENCY_CLASSES)) {
        in 0..NO_LATENCY -> 0L
        SHORT, SHORT + 1 -> tape.between(1..SHORT_MAX).toLong()
        MEDIUM -> tape.between(SHORT_MAX + 1..MEDIUM_MAX).toLong()
        NEAR_BOUND -> NEAR_BOUNDS[tape.draw(NEAR_BOUNDS.size)] + tape.between(-1..1)
        else -> tape.between(LONG_MIN..LONG_MAX).toLong()
    }

    private class NodeClock(private val millis: () -> Long) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = Instant.ofEpochMilli(millis())

        override fun millis(): Long = millis.invoke()
    }

    companion object {
        /** When a run starts, by its nodes' clocks: 2026-01-01T00:00:00Z. */
        const val EPOCH: Long = 1_767_225_600_000L

        /** The most yields a seam draws. */
        const val MAX_YIELDS: Int = 3

        /** How often, in a hundred calls, a store fails one. */
        const val STORE_FAILURE_PERCENT: Int = 1

        private const val LATENCY_CLASSES = 10
        private const val NO_LATENCY = 4
        private const val SHORT = 5
        private const val SHORT_MAX = 9
        private const val MEDIUM = 7
        private const val MEDIUM_MAX = 199
        private const val NEAR_BOUND = 8
        private const val LONG_MIN = 1_000
        private const val LONG_MAX = 3_000

        /**
         * The waits of the code under test a latency lands around: a tail's probe interval (1 s) and backstop (10 s,
         * `HandoffOptions`), which is when another node's commit reaches the owner's cache.
         */
        val NEAR_BOUNDS: List<Long> = listOf(1_000L, 10_000L)
    }
}
