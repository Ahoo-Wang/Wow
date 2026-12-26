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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.selects.select
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * What the records of one sink subscription may hold in memory together, over all its partitions: those being built,
 * waiting for their write and being written, of live entries and of parked ones retried alike (#10807). The in-flight
 * bound and the batch size count records, which bounds no memory: a thousand states of megabytes each fill the heap.
 *
 * An attempt enters before it builds a record ([tryEnter], [enter]) and holds its [Grant] until its records are written
 * or it ends.
 *
 * - **A slot, then the weight**: what a record weighs is known once it is built, so an attempt reserves a slot and
 *   swaps it for the record's weight ([Grant.built]).
 * - **A slot as large as the records are**: a slot is the [limit] divided by [slots], or what the records built lately
 *   weigh where that is more (`learned`), at most the [limit]. So records of one size hold no more than the [limit]
 *   together, however many come; a lone one may outweigh it. Only records built at once before the budget knows their
 *   size, at most [slots] of them, pass it by what they outweigh their slots: the first, and the first large ones after
 *   small ones.
 * - **One record always goes through**: a slot is never above the [limit], so with nothing held an attempt enters,
 *   whatever its record then weighs.
 * - **Nothing waits for room while it holds some**: an attempt waits before it holds any, and a run that finds no room
 *   for its next record ends there ([Grant.next]). So no two attempts wait for each other's room.
 * - **First come, first served**: what makes room, by giving some back or by making a slot smaller, hands it to the
 *   longest waiters in the same critical section. So an attempt waits only while there is no room, and one that comes
 *   later finds none either.
 * - **Pressure** ([pressured]): once the records built leave no room for another, only writing them makes any, so a
 *   write that waits for more of them is told to start ([onPressure]).
 */
internal class RecordBudget(private val slots: Int = SLOTS, private val limitOf: () -> Long) {
    init {
        require(slots >= 1) { "A budget of records has at least one slot, not $slots." }
    }

    /** What the grants out hold: the records built, and the slots of those being built. Guarded by the monitor. */
    private var held = 0L

    /** What the records built hold of [held]. Guarded by the monitor. */
    private var builtBytes = 0L

    /**
     * What the next record is taken to weigh, by those built so far; 0 before the first. A heavier record raises it at
     * once, up to the [limit]; a lighter one takes an eighth of the difference off it, so a light record among heavy
     * ones does not let [slots] heavy ones in, and some twenty light ones bring it down to theirs. Guarded by the
     * monitor.
     */
    private var learned = 0L

    /** The attempts waiting for room, the longest first. Guarded by the monitor. */
    private val waiting = ArrayDeque<CompletableDeferred<Grant>>()

    @Volatile
    private var listener: () -> Unit = {}

    /** The bytes the records may hold together, read anew each time: a node's sinks share a part of the heap. */
    val limit: Long get() = limitOf().coerceAtLeast(1)

    /** What is held now, for a test. */
    val heldBytes: Long get() = synchronized(this) { held }

    /** How many attempts wait for room now, for a test. */
    val waiters: Int get() = synchronized(this) { waiting.size }

    /**
     * Whether the records built leave no room for another. The slots of those being built do not count: each is swapped
     * for its record's weight in a moment, and sixteen small records being built at once, with more attempts waiting
     * behind them, take no memory that an early write would have to give back.
     */
    val pressured: Boolean get() = synchronized(this) { isPressured() }

    /**
     * Has [listener] told when an attempt waits for room while [pressured], so that a write waiting for more records
     * starts. It is told outside the monitor, by the attempt that waits or the one whose record left no room.
     */
    fun onPressure(listener: () -> Unit) {
        this.listener = listener
    }

    /** Room for one record, without waiting; null when there is none. */
    fun tryEnter(): Grant? = synchronized(this) { if (hasRoom()) reserve() else null }

    /** Waits its turn for room for one record; null once [stop] completes first, holding nothing. */
    suspend fun enter(stop: Deferred<Unit>): Grant? {
        val turn = CompletableDeferred<Grant>()
        val pressing = synchronized(this) {
            if (hasRoom()) {
                return reserve()
            }
            waiting.addLast(turn)
            isPressured()
        }
        if (pressing) {
            listener()
        }
        val grant = try {
            select<Grant?> {
                stop.onAwait { null }
                turn.onAwait { it }
            }
        } catch (cancelled: CancellationException) {
            leave(turn)
            throw cancelled
        }
        if (grant == null) {
            leave(turn)
        }
        return grant
    }

    /** Leaves the wait for [turn]: the room handed over as it left is given back, to the next. */
    @OptIn(ExperimentalCoroutinesApi::class) // getCompleted: a turn no longer waiting was completed under the monitor.
    private fun leave(turn: CompletableDeferred<Grant>) {
        val handed = synchronized(this) { !waiting.remove(turn) }
        if (handed) {
            turn.getCompleted().close()
        }
    }

    /** Called under the monitor. */
    private fun hasRoom(): Boolean = fitsBeside(held)

    /** Called under the monitor ([pressured]). */
    private fun isPressured(): Boolean = !fitsBeside(builtBytes)

    /** Called under the monitor: whether one more slot fits beside [bytes]; beside none it always does. */
    private fun fitsBeside(bytes: Long): Boolean {
        val limit = limit
        return slotOf(limit) <= limit - bytes
    }

    /** Called under the monitor: a slot under a limit of [limit] bytes. */
    private fun slotOf(limit: Long): Long = maxOf(1L, limit / slots, minOf(learned, limit))

    /** Called under the monitor, with room for it: holds one more slot, and returns how large it is. */
    private fun takeSlot(): Long = slotOf(limit).also { held += it }

    /** Called under the monitor, with room for it: a grant of one slot. */
    private fun reserve(): Grant = Grant(this, takeSlot())

    /** Called under the monitor, with [changeHeld] after it, which hands over the room a smaller slot makes. */
    private fun learn(weight: Long) {
        val known = minOf(weight, limit)
        learned = if (known >= learned) known else learned - (learned - known + LEARNING - 1) / LEARNING
    }

    /** Called under the monitor: what is held changes by [bytes], and the longest waiters take the room there is. */
    private fun changeHeld(bytes: Long) {
        held += bytes
        while (waiting.isNotEmpty() && hasRoom()) {
            waiting.removeFirst().complete(reserve())
        }
    }

    /**
     * What one attempt holds of the budget: the records it built and, while it builds one, that one's slot. It is an
     * element of the attempt's context, where the sink that builds the records finds it.
     */
    class Grant internal constructor(
        private val budget: RecordBudget,
        /** The slot of the record being built; 0 once it is. Guarded by the budget's monitor, as all of its state. */
        private var slot: Long,
    ) : AbstractCoroutineContextElement(Grant), AutoCloseable {
        private var closed = false

        /** What the records built weigh together. */
        var bytes: Long = 0L
            private set

        /**
         * The record being built is, or was given up: it holds [weight], 0 for none, in place of its slot. What a
         * record weighs tells how large the next slots are (`learned`); none tells nothing of it.
         */
        fun built(weight: Long) {
            val pressing = synchronized(budget) {
                if (closed) {
                    return
                }
                val reserved = slot
                slot = 0L
                bytes += weight
                budget.builtBytes += weight
                if (weight > 0L) {
                    budget.learn(weight)
                }
                budget.changeHeld(weight - reserved)
                budget.waiting.isNotEmpty() && budget.isPressured()
            }
            if (pressing) {
                budget.listener()
            }
        }

        /** Reserves a slot for the run's next record, without waiting: false when there is no room, which ends it. */
        fun next(): Boolean = synchronized(budget) {
            val room = !closed && budget.hasRoom()
            if (room) {
                slot += budget.takeSlot()
            }
            room
        }

        /** Gives everything back, once: what the attempt built is written, or let go. */
        override fun close(): Unit = synchronized(budget) {
            if (!closed) {
                closed = true
                budget.builtBytes -= bytes
                budget.changeHeld(-(bytes + slot))
            }
        }

        companion object Key : CoroutineContext.Key<Grant>
    }

    companion object {
        /** The most records one budget lets be built at once: a slot is at least this share of its limit. */
        const val SLOTS: Int = 16

        /** A record lighter than the last ones takes one part in this many of the difference off `learned`. */
        private const val LEARNING = 8
    }
}
