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
    /** Guarded by the monitor, as is everything below. */
    private var limit = max
    private var running = 0
    private var since: Long? = null
    private val waiting = ArrayDeque<CompletableDeferred<Unit>>()

    /** The throttle now, null while it holds nothing back. */
    val state: ThrottledPartition?
        get() = synchronized(this) {
            since?.let { ThrottledPartition(group, subscription, partition, limit, it) }
        }

    /** Takes room under the limit without waiting, true, when there is some and no attempt waits for it. */
    fun tryAcquireFast(): Boolean = synchronized(this) {
        if (running < limit && waiting.isEmpty()) {
            running++
            true
        } else {
            false
        }
    }

    /**
     * Waits for room under the limit, then takes it, true; [release] gives it back. False once [stop] completes first,
     * taking nothing: the attempt is given up.
     */
    suspend fun acquire(stop: Deferred<Unit>): Boolean {
        val turn = synchronized(this) {
            if (tryAcquireFast()) {
                return true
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
        val granted = synchronized(this) { !waiting.remove(turn) }
        if (granted) {
            release()
        }
    }

    /** Gives back the room [acquire] took, to the longest waiter while there is room under the limit. */
    fun release() = synchronized(this) {
        running--
        grant()
    }

    /** [ref]'s downstream pushed back: the limit halves, down to the minimum. */
    fun backpressure(ref: AggregateRef) {
        // The limit it entered at, taken under the monitor: a success on another handling may lift the throttle before
        // the line is written, and the state read then is gone.
        val entered = synchronized(this) {
            limit = (limit / 2).coerceAtLeast(options.minConcurrency.coerceAtMost(max))
            if (since == null && limit < max) {
                since = clock.millis()
                limit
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
        val left = synchronized(this) {
            if (limit >= max) {
                return
            }
            // Nothing held back: the backlog the limit protected the downstream from is gone.
            limit = if (waiting.isEmpty()) max else (limit + (limit / 2).coerceAtLeast(1)).coerceAtMost(max)
            grant()
            if (limit >= max) {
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
    private fun grant() {
        while (running < limit) {
            val next = waiting.removeFirstOrNull() ?: return
            running++
            next.complete(Unit)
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
