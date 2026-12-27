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

package me.ahoo.wow.runtime.sink

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.runtime.subscription.FailingPartition
import me.ahoo.wow.runtime.subscription.RetryPolicy
import me.ahoo.wow.runtime.subscription.readBackoff
import me.ahoo.wow.spi.sink.CommitMark
import me.ahoo.wow.spi.sink.MarkingSink
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * Serializes post-start reads of a [MarkingSink]'s marks across a sink's unchecked partitions (#10784): while the
 * destination is away, partitions take turns (FIFO) asking one partition at a time at the sink's shared
 * backoff ([readBackoff]), logging the outage once when it starts and once when it ends. Every waiting partition is
 * listed under `failing` ([failing]) with the outage's latest failure class without making a call of its own.
 *
 * Any answer lifts the backoff so the next partition in turn probes without waiting; if one partition stays
 * unreadable for a reason of its own after another answered, its cause is logged once at WARN.
 */
internal class SinkMarks(
    private val name: String,
    private val sink: MarkingSink,
    private val nanos: () -> Long = System::nanoTime,
) {
    /** A partition currently waiting in [await]; [said] guards against logging the same waiter's failure twice. */
    private class Waiter(val partition: Int, val since: Long) {
        var said: Boolean = false
    }

    /** Active sink-wide outage since [since]; [askAt] is the earliest monotonic instant for the next probe. */
    private class Outage(
        val since: Long,
        var cause: Exception,
        var failures: Int = 0,
        var askAt: Long = since,
    )

    private val turn = Mutex()

    /** Guarded by `this`. */
    private val waiting = LinkedHashSet<Waiter>()

    /** Guarded by `this`. */
    private var outage: Outage? = null

    /**
     * Records that [SinkHistory.lost] already failed to read one or more partitions at startup and logged its WARN,
     * so post-start probes begin serialized without logging a duplicate WARN immediately.
     */
    fun unreadAtStart(cause: Exception) = synchronized(this) {
        if (outage == null) {
            outage = Outage(nanos(), cause, failures = 1)
        }
    }

    /**
     * Suspends until [sink] answers [MarkingSink.markIn] for [partition]. Only one partition probes at a time;
     * cancellation removes this waiter cleanly and passes the turn to the next waiting partition without logging
     * recovery while the destination is still failing.
     */
    @Suppress(
        "TooGenericExceptionCaught", // Non-fatal read failures retry; real cancellation exits via ensureActive.
    )
    suspend fun await(partition: Int, retry: RetryPolicy): CommitMark? {
        val waiter = Waiter(partition, nanos()).also { synchronized(this) { waiting += it } }
        var answered = false
        var mark: CommitMark? = null
        try {
            while (!answered) {
                turn.withLock {
                    val wait = untilNext()
                    if (wait.isPositive()) {
                        delay(wait)
                    }
                    try {
                        mark = sink.markIn(partition)
                        leave(waiter, answered = true)
                        answered = true
                    } catch (failure: Exception) {
                        currentCoroutineContext().ensureActive()
                        failed(waiter, failure, retry)
                    }
                }
            }
            return mark
        } finally {
            leave(waiter, answered = false)
        }
    }

    /** What [partition] cannot read of the destination at [now]; null when not waiting or no outage is active. */
    fun failing(partition: Int, now: Long): FailingPartition? = synchronized(this) {
        val current = outage ?: return null
        val waiter = waiting.firstOrNull { it.partition == partition } ?: return null
        val failingFor = minOf(now - waiter.since, now - current.since).coerceAtLeast(0L).nanoseconds
        FailingPartition(name, partition, failingFor, current.cause.javaClass.name)
    }

    private fun untilNext(): Duration = synchronized(this) {
        val current = outage ?: return Duration.ZERO
        (current.askAt - nanos()).coerceAtLeast(0L).nanoseconds
    }

    private fun failed(waiter: Waiter, failure: Exception, retry: RetryPolicy) {
        val say = synchronized(this) {
            val now = nanos()
            val current = outage ?: Outage(now, failure).also { outage = it }
            current.cause = failure
            current.askAt = now + readBackoff(retry, ++current.failures).inWholeNanoseconds
            (current.failures == 1 && !waiter.said).also { if (it) waiter.said = true }
        }
        val logged = FailureReasons.DEFAULT.forLog(failure)
        val detail = failure.message?.trimEnd('.')?.takeIf { logged === failure }
            ?: FailureReasons.DEFAULT.reasonOf(failure)
        if (say) {
            logger.warn(logged) {
                "The destination of the sink $name cannot be read (partition ${waiter.partition}): $detail. " +
                    "It asks for one partition at a time until the destination answers, and the subscriptions health " +
                    "lists every unread partition."
            }
        } else {
            logger.debug(logged) {
                "The destination of the sink $name still cannot be read (partition ${waiter.partition}): $detail."
            }
        }
    }

    private fun leave(waiter: Waiter, answered: Boolean) {
        val ended = synchronized(this) {
            if (!waiting.remove(waiter)) {
                return
            }
            val current = outage ?: return
            if (answered) {
                current.failures = 0
                current.askAt = nanos()
            }
            if (waiting.isNotEmpty()) {
                return
            }
            outage = null
            if (current.failures > 0) {
                return
            }
            current
        }
        val outageMillis = (nanos() - ended.since).coerceAtLeast(0L).nanoseconds.inWholeMilliseconds
        logger.info {
            "The destination of the sink $name answers again after ${outageMillis}ms: no partition here waits for it."
        }
    }

    private companion object {
        private val logger = KotlinLogging.logger(SinkSubscription::class.java.name)
    }
}
