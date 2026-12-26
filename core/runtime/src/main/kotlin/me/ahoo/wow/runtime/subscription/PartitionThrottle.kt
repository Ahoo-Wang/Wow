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
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.CheckpointGroup
import java.time.Clock
import java.util.concurrent.atomic.AtomicLong

/**
 * How many handlings one subscription runs at once on one side (live entries or parked retries, [PartitionThrottles])
 * in one partition while its downstream pushes back: an additive-increase, multiplicative-decrease limit in front of
 * each attempt of the handler.
 *
 * It starts at [max], the in-flight bound, where it holds nothing back. Each backpressure ([backpressure]) halves it,
 * down to [BackpressureOptions.minConcurrency], and each attempt that succeeds ([succeeded]) raises it by half again
 * (at least one), back to [max], or at once to [max] when no attempt waits under it. An attempt over the limit waits,
 * first come first served, until one in flight ends.
 * Entering and leaving the throttle are logged once each (with [scope] distinguishing parked retries) and told to
 * [observer]; [state] is what the metrics read on the live throttle.
 */
internal class PartitionThrottle(
    private val group: CheckpointGroup,
    private val subscription: String,
    private val partition: Int,
    private val max: Int,
    private val options: BackpressureOptions,
    private val clock: Clock,
    private val observer: Observer = Observer.NONE,
    private val scope: String = "",
) {
    /** Guarded by the monitor for writes; volatile so [isThrottled] and [succeeded] fast-path without locking. */
    @Volatile
    private var limit = max

    /**
     * Packs `(fastLimit: Int, running: Int)` into one atomic word: `fastLimit` equals [limit] while [waiting] is empty
     * and [SLOW_PATH] while waiters exist, so uncontended [acquire] and [release] complete with one CAS and no monitor.
     */
    private val counters = AtomicLong(pack(max, 0))
    private var since: Long? = null
    private val waiting = ArrayDeque<CompletableDeferred<Unit>>()

    /** Whether the partition runs fewer handlings at once than its in-flight bound. */
    val isThrottled: Boolean get() = limit < max

    /** The throttle now, null while it holds nothing back. */
    val state: ThrottledPartition?
        get() = synchronized(this) {
            since?.let { ThrottledPartition(group, subscription, partition, limit, it) }
        }

    /** Non-suspending lock-free fast path: acquires a slot when room is available and no waiter is queued. */
    fun tryAcquireFast(): Boolean {
        var current = counters.get()
        while (unpackRunning(current) < unpackLimit(current)) {
            if (counters.compareAndSet(current, pack(unpackLimit(current), unpackRunning(current) + 1))) {
                return true
            }
            current = counters.get()
        }
        return false
    }

    /**
     * Waits for room under the limit, then takes it, true; [release] gives it back. False once [stop] completes first,
     * taking nothing: the attempt is given up.
     */
    suspend fun acquire(stop: Deferred<Unit>): Boolean {
        if (tryAcquireFast()) {
            return true
        }
        val turn = synchronized(this) {
            var current = counters.get()
            var markedSlow = false
            while (!markedSlow) {
                val running = unpackRunning(current)
                if (waiting.isEmpty() && running < limit) {
                    if (counters.compareAndSet(current, pack(limit, running + 1))) {
                        return true
                    }
                } else {
                    markedSlow = counters.compareAndSet(current, pack(SLOW_PATH, running))
                }
                if (!markedSlow) {
                    current = counters.get()
                }
            }
            CompletableDeferred<Unit>().also { waiting.addLast(it) }
        }
        val granted = try {
            select<Boolean> {
                stop.onAwait { false }
                turn.onAwait { true }
            }
        } catch (cancelled: CancellationException) {
            leave(turn)
            throw cancelled
        }
        if (!granted) {
            leave(turn)
        }
        return granted
    }

    /** Leaves the wait for [turn]: the room handed over as it left is passed on. */
    private fun leave(turn: CompletableDeferred<Unit>) {
        val granted = synchronized(this) {
            val removed = waiting.remove(turn)
            if (removed && waiting.isEmpty()) {
                updateFastLimitLocked(limit)
            }
            !removed
        }
        if (granted) {
            release()
        }
    }

    /** Gives back the room [acquire] took, to the longest waiter while there is room under the limit. */
    fun release() {
        var current = counters.get()
        while (unpackLimit(current) != SLOW_PATH) {
            if (counters.compareAndSet(current, pack(unpackLimit(current), unpackRunning(current) - 1))) {
                return
            }
            current = counters.get()
        }
        synchronized(this) {
            adjustRunningLocked(-1, if (waiting.isEmpty()) limit else SLOW_PATH)
            grantLocked()
        }
    }

    /** [ref]'s downstream pushed back: the limit halves, down to the minimum. */
    fun backpressure(ref: AggregateRef) {
        // The limit it entered at, taken under the monitor: a success on another handling may lift the throttle before
        // the line is written, and the state read then is gone.
        val entered = synchronized(this) {
            val nextLimit = (limit / 2).coerceAtLeast(options.minConcurrency.coerceAtMost(max))
            limit = nextLimit
            if (waiting.isEmpty()) {
                updateFastLimitLocked(nextLimit)
            }
            if (since == null && nextLimit < max) {
                since = clock.millis()
                nextLimit
            } else {
                null
            }
        }
        if (entered != null) {
            logger.warn {
                "Subscription $subscription throttles ${scope}partition $partition of group ${group.display}: " +
                    "the downstream of $ref pushed back; it runs at most $entered handlings at once until handlings " +
                    "succeed again."
            }
            observer.observed(ObservedEvent.PartitionThrottled(group, subscription, partition, true))
        }
    }

    /** An attempt succeeded: the limit rises by half again, back to the in-flight bound. */
    fun succeeded() {
        if (limit >= max) {
            return
        }
        val left = synchronized(this) {
            if (limit >= max) {
                return
            }
            // Nothing held back: the backlog the limit protected the downstream from is gone.
            val nextLimit = if (waiting.isEmpty()) max else (limit + (limit / 2).coerceAtLeast(1)).coerceAtMost(max)
            limit = nextLimit
            grantLocked()
            if (nextLimit >= max) {
                since.also { since = null }
            } else {
                null
            }
        } ?: return
        logger.info {
            "Subscription $subscription stops throttling ${scope}partition $partition of group ${group.display} after " +
                "${clock.millis() - left}ms: its handlings succeed again."
        }
        observer.observed(ObservedEvent.PartitionThrottled(group, subscription, partition, false))
    }

    /** Called under the monitor: hands the room under the limit to the longest waiters. */
    private fun grantLocked() {
        while (waiting.isNotEmpty() && unpackRunning(counters.get()) < limit) {
            val next = waiting.removeFirst()
            val nextFastLimit = if (waiting.isEmpty()) limit else SLOW_PATH
            adjustRunningLocked(1, nextFastLimit)
            next.complete(Unit)
        }
        if (waiting.isEmpty()) {
            updateFastLimitLocked(limit)
        }
    }

    private fun updateFastLimitLocked(fastLimit: Int) {
        var current = counters.get()
        while (unpackLimit(current) != fastLimit) {
            if (counters.compareAndSet(current, pack(fastLimit, unpackRunning(current)))) {
                return
            }
            current = counters.get()
        }
    }

    private fun adjustRunningLocked(delta: Int, fastLimit: Int) {
        var updated = false
        while (!updated) {
            val current = counters.get()
            updated = counters.compareAndSet(current, pack(fastLimit, unpackRunning(current) + delta))
        }
    }
}

/**
 * A subscription's partition throttled by backpressure: since [since] (epoch milliseconds),
 * [subscription] of the subscription [group] runs at most [limit] handlings at once in [partition].
 */
@InternalWowApi
data class ThrottledPartition(
    val group: CheckpointGroup,
    val subscription: String,
    val partition: Int,
    val limit: Int,
    val since: Long,
)

private val logger = KotlinLogging.logger {}

private const val SLOW_PATH = -1
private const val SHIFT_BITS = 32
private const val LOW_MASK = 0xFFFF_FFFFL

private fun pack(fastLimit: Int, running: Int): Long =
    (fastLimit.toLong() shl SHIFT_BITS) or (running.toLong() and LOW_MASK)

private fun unpackLimit(packed: Long): Int = (packed ushr SHIFT_BITS).toInt()

private fun unpackRunning(packed: Long): Int = packed.toInt()
