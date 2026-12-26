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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.RequestLookup
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * [log] with a per-operation [timeout] bound on the point and stream reads used in the command and `/state` paths
 * ([read], [readEntries], [readTail], [findByRequestId], [positionOf]) (#8923, #9790). A read that gives no answer
 * within [timeout] is cancelled and throws [StorageUnavailableException], so a slow or hung store answers as
 * unavailable within the caller's wait instead of hanging the lane, even where the caller runs it non-cancellable (the
 * version slot that settles an unknown append), so long as the store's read ends when it is cancelled. For a stream
 * read, only time spent waiting on the upstream log counts toward [timeout]; downstream evolution and reflection work
 * in the collector is excluded. Caller cancellation still propagates unchanged. Writes (`append`, `appendAll`,
 * `voidRequest`, `claimCreation`) and infinite subscription [tail]s are delegated untouched.
 *
 * Each read has the whole [timeout], but those of one load, which share it ([forLoad]).
 */
internal class BoundedEventLog private constructor(
    private val log: EventLog,
    private val timeout: Duration,
    private val timeSource: TimeSource,
    /** What the reads of one load share ([sharing]); null when each read has its own. */
    private val shared: Budget?,
) : EventLog by log {
    constructor(log: EventLog, timeout: Duration, timeSource: TimeSource = TimeSource.Monotonic) :
        this(log, timeout, timeSource, shared = null)

    /** This log with one [timeout] for all the reads made of it together, for the reads of one load ([forLoad]). */
    fun sharing(): BoundedEventLog = BoundedEventLog(log, timeout, timeSource, Budget(timeout))

    /** What a read that starts now may wait. */
    private fun budget(): Budget = shared ?: Budget(timeout)

    /**
     * Never forwarded: [BoundedEventLog] bounds [read] and [positionOf] for command and `/state` paths, whereas
     * [AccessWalks.afterClaim] reads directly from the underlying log without these timeouts.
     */
    override val accessWalks: AccessWalks? get() = null

    override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
        boundedFlow("reading streams of $ref") { log.read(ref, fromVersion, toVersion) }

    override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
        boundedFlow("reading the entries of $ref") { log.readEntries(ref, fromVersion, toVersion) }

    /** [upstream]'s items, each waited for within what is left of the read's [budget]. */
    private fun <T : Any> boundedFlow(action: String, upstream: () -> Flow<T>): Flow<T> = flow {
        val outcome: Outcome<Unit> = coroutineScope {
            val pull = Channel<Unit>(Channel.RENDEZVOUS)
            val items = Channel<Any>(Channel.RENDEZVOUS)
            val producer = launchReader(upstream, pull, items)
            var producerDone = false
            try {
                val drained = drain(action, pull, items)
                producerDone = drained.producerDone
                drained.outcome
            } finally {
                if (!producerDone && producer.isActive) {
                    producer.cancel()
                }
                pull.close()
                items.close()
            }
        }
        outcome.unwrap()
    }

    private suspend fun <T : Any> FlowCollector<T>.drain(
        action: String,
        pull: Channel<Unit>,
        items: Channel<Any>,
    ): Drained {
        val budget = budget()
        while (true) {
            val waited = timeSource.markNow()
            val result = withTimeoutOrNull(budget.left) {
                pull.send(Unit)
                items.receiveCatching()
            } ?: return Drained(Outcome.Thrown(timedOut(action)), producerDone = false)
            budget.left -= waited.elapsedNow()
            if (result.isClosed) {
                currentCoroutineContext().ensureActive()
                val outcome = result.exceptionOrNull()?.let { Outcome.Thrown(it) } ?: Outcome.Value(Unit)
                return Drained(outcome, producerDone = true)
            }
            when (val item = result.getOrThrow()) {
                is Failure -> return Drained(Outcome.Thrown(item.cause), producerDone = true)
                else -> try {
                    @Suppress("UNCHECKED_CAST") // The channel carries only [Failure] and the upstream's items.
                    emit(item as T)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (
                    // Preserves the downstream exception instance across coroutineScope without copying.
                    @Suppress("TooGenericExceptionCaught")
                    failure: Throwable,
                ) {
                    return Drained(Outcome.Thrown(failure), producerDone = false)
                }
            }
        }
    }

    private fun <T : Any> CoroutineScope.launchReader(
        upstream: () -> Flow<T>,
        pull: Channel<Unit>,
        items: Channel<Any>,
    ) = launch {
        try {
            pull.receive()
            upstream().collect { record ->
                items.send(record)
                pull.receive()
            }
        } catch (cancelled: CancellationException) {
            items.close(cancelled)
            throw cancelled
        } catch (
            // Preserves the thrown instance across the channel without coroutine stack-trace copying.
            @Suppress("TooGenericExceptionCaught")
            failure: Throwable,
        ) {
            items.send(Failure(failure))
        } finally {
            pull.close()
            items.close()
        }
    }

    override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail =
        bounded("reading the tail of $ref") { log.readTail(ref, fromVersion, earlier) }

    override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? =
        bounded("looking up request $requestId on $ref") { log.findByRequestId(ref, requestId) }

    override suspend fun findByRequestId(type: AggregateType, tenantId: String, requestId: String): RequestLookup? =
        bounded("looking up request $requestId on $type") { log.findByRequestId(type, tenantId, requestId) }

    override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? =
        bounded("reading the position of $ref@$version") { log.positionOf(ref, version) }

    private suspend inline fun <T> bounded(action: String, crossinline block: suspend () -> T): T {
        val budget = budget()
        val waited = timeSource.markNow()
        val outcome = withTimeoutOrNull(budget.left) {
            try {
                Outcome.Value(block())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (
                // Preserves the thrown instance across withTimeoutOrNull without coroutine stack-trace copying.
                @Suppress("TooGenericExceptionCaught")
                failure: Throwable,
            ) {
                Outcome.Thrown(failure)
            }
        } ?: throw timedOut(action)
        budget.left -= waited.elapsedNow()
        return outcome.unwrap()
    }

    private fun timedOut(action: String) = StorageUnavailableException("Timed out after $timeout while $action.")

    /** What is [left] of the wait for the log, of one read or of all that share it; none once it is not positive. */
    private class Budget(var left: Duration)

    /** Result of [drain], noting whether the upstream producer already terminated so [read] avoids cancelling it. */
    private class Drained(val outcome: Outcome<Unit>, val producerDone: Boolean)

    /** Wraps an upstream non-cancellation failure sent across the untyped items channel. */
    private class Failure(val cause: Throwable)

    /** Distinguishes a returned nullable value, a thrown failure, and a timeout (`null` from [withTimeoutOrNull]). */
    private sealed interface Outcome<out T> {
        fun unwrap(): T

        class Value<T>(private val value: T) : Outcome<T> {
            override fun unwrap(): T = value
        }

        class Thrown(private val cause: Throwable) : Outcome<Nothing> {
            override fun unwrap(): Nothing = throw cause
        }
    }
}

/**
 * This log as one load of an aggregate reads it: what it reads, the first page of the tail, the streams after it, the
 * replay in place of a snapshot that does not fit, waits for the log within one timeout together. A load read in parts
 * then fails as unavailable within its caller's wait, where a timeout for each part would outlast it. A log without a
 * timeout is itself.
 */
internal fun EventLog.forLoad(): EventLog = (this as? BoundedEventLog)?.sharing() ?: this
