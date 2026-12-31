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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.AttemptSlot
import me.ahoo.wow.kernel.AttemptWatch
import me.ahoo.wow.runtime.health.launchWorker

/**
 * The lanes of one [SubscriptionWorker], [name]d: one per aggregate with items queued, drained in [scope] one item
 * after another, in their order, until the lane is empty; the aggregate's next item opens a new lane. Each item is run
 * by [handle], which handles its own failures. Whatever escapes it, but the scope's stop, is told to [stopped] with
 * the aggregate, and ends the lane as a loop of the node ends ([launchWorker]), the worker's lanes named once: the
 * node's liveness is `DOWN`, or the node fatal for a fatal error.
 * The lane stays active, so the aggregate's later entries wait behind the one it did not settle rather than run past
 * it, until a restart reads the partition again from its checkpoint. Every section runs under [monitor], the worker's.
 *
 * Each lane has a coroutine of its own, launched as it opens and ended once it is empty. No attempt runs on its lane's
 * own job: each has a scope of its own ([AttemptWatch.watched]), so a coroutine a handler launched that fails ends that
 * attempt, not the lane and the items it would run next (#10761).
 *
 * Each lane is its running attempt's record ([AttemptSlot]): with a [watch], a loop of [scope] sweeps the lanes
 * ([attempts]) every [AttemptWatch.period], timing out an attempt that ran past its timeout.
 */
internal class AggregateLanes<I : Any>(
    private val name: String,
    private val monitor: Any,
    private val scope: CoroutineScope,
    private val handle: suspend (ref: AggregateRef, lane: Lane<I>, item: I) -> Unit,
    private val stopped: (ref: AggregateRef, item: I, failure: Throwable) -> Unit,
    /** What times out the lanes' attempts; null when they have no timeout. */
    watch: AttemptWatch?,
    /** Optional hook invoked under [monitor] immediately after popping [item] from [lane]. */
    private val onPopLocked: ((lane: Lane<I>, item: I) -> Unit)? = null,
) {
    private val active = HashMap<AggregateRef, Lane<I>>()

    /** The lanes [clear] forgot while an item of theirs ran, until it ends: their attempts are still swept. */
    private val draining = HashSet<Lane<I>>()

    /** The loop name of every lane, made once: a lane opens for nearly every entry. */
    private val loop = "lanes of $name"

    init {
        watch?.let { watched ->
            scope.launchWorker("attempt watch of $name") {
                delay(watched.period)
                watched.sweep(attempts())
                true
            }
        }
    }

    /** One aggregate's ([ref]) queued items, and the attempt it runs. */
    class Lane<I>(
        val ref: AggregateRef,
        val items: ArrayDeque<I>,
    ) : AttemptSlot()

    /** Called under [monitor]: queues [item] on [ref]'s lane, [first] or last, opening the lane when it has none. */
    fun enqueue(ref: AggregateRef, item: I, first: Boolean) {
        val open = active[ref]
        if (open != null) {
            if (first) open.items.addFirst(item) else open.items.addLast(item)
            return
        }
        val lane = Lane(ref, ArrayDeque<I>())
        lane.items.addLast(item)
        active[ref] = lane
        scope.launchWorker(loop) { next(ref, lane) }
    }

    /** Called under [monitor]: whether [ref] has a lane, an item of it queued or running. */
    fun busyLocked(ref: AggregateRef): Boolean = ref in active

    /** Called under [monitor]: the items queued in [ref]'s lane, to change in place; null when it has none. */
    fun itemsLocked(ref: AggregateRef): ArrayDeque<I>? = active[ref]?.items

    /**
     * Called under the monitor: forgets every lane and empties it, returning the items still queued in them; a lane
     * running ends after the item it runs, its attempt swept until then.
     */
    fun clear(): List<I> {
        val queued = active.values.flatMap { it.items }
        active.values.forEach { it.items.clear() }
        draining += active.values
        active.clear()
        return queued
    }

    /** The lanes whose attempts may run now: those active, and those [clear] forgot whose item has not ended. */
    fun attempts(): List<Lane<I>> = synchronized(monitor) { active.values + draining }

    /**
     * The lane whose running attempt has run longest at [now] ([System.nanoTime]), with how long, null while none runs:
     * what reports a stalled partition reads.
     */
    fun oldestAttempt(now: Long): Pair<Lane<I>, Long>? {
        var oldest: Lane<I>? = null
        var longest = Long.MIN_VALUE
        for (lane in attempts()) {
            val since = lane.runningSince() ?: continue
            val age = now - since
            if (oldest == null || age > longest) {
                oldest = lane
                longest = age
            }
        }
        return oldest?.let { it to longest }
    }

    /** Runs the next item of [ref]'s [lane]; false once it has none left, the lane forgotten. */
    @Suppress("TooGenericExceptionCaught") // Whatever escaped the item ends the lane, its action answered first.
    private suspend fun next(ref: AggregateRef, lane: Lane<I>): Boolean {
        val item = synchronized(monitor) {
            val popped = lane.items.removeFirstOrNull()
            if (popped == null) {
                // This lane alone: the aggregate may have opened another since [clear] forgot this one.
                active.remove(ref, lane)
                draining.remove(lane)
            } else {
                onPopLocked?.invoke(lane, popped)
            }
            popped
        } ?: return false
        try {
            handle(ref, lane, item)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            stopped(ref, item, failure)
            throw failure
        }
        return true
    }
}
