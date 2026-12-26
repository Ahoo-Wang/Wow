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

package me.ahoo.wow.runtime.source

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.TrimmedStart
import me.ahoo.wow.spi.transport.EnvelopeKind
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.TransportUnavailableException
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Where a subscription without a checkpoint starts when it reads [topic], of messages of [kind], from its beginning: at
 * the first offset the partition still retains (#10336). What was deleted before that was never the subscription's to
 * read, so it is no offset gap, and the transport's policy for one is not asked. It is told, once a partition: a
 * warning, and a [TrimmedStart] to [observer]. The warning is given again when the offset moved on before the
 * partition opened. A search for an instant that ends at that offset is told of the same way ([instantAt], #10654).
 *
 * The caller saves that offset as the subscription's checkpoint before it reads, and starts its first read with
 * [me.ahoo.wow.spi.transport.ReadPosition.First]: if retention trims further before reading begins, the source emits a
 * [me.ahoo.wow.spi.transport.SourceGap] which [trimmedTo] warns and observes without counting an offset gap. Once the
 * partition receives its first signal, or after a restart, a deleted record is one the subscription lost, a gap for the
 * transport to stop at: only a partition without a checkpoint is asked for here, and a checkpoint of 0 is one like any
 * other.
 *
 * So an offset the broker does not tell within [READ_WITHIN], for want of a leader say, is never taken for 0: once the
 * first records are deleted, that would be a gap for good, though nothing was lost. It is a
 * [TransportUnavailableException], on which the partition starts all the same, and asks again until it is told before
 * it reads anything ([me.ahoo.wow.runtime.subscription.WorkerStarts.opening]).
 */
internal class TopicBeginnings(
    private val topic: String,
    private val source: PartitionedSource,
    private val observer: Observer,
    private val kind: EnvelopeKind,
) {
    /** The offset told of each partition, to those that start from its beginning (null) or at an instant. */
    private val told = ConcurrentHashMap<Pair<Int, Instant?>, Long>()

    /** The partitions observed, each once however many starts were trimmed there. */
    private val observed = ConcurrentHashMap.newKeySet<Int>()

    /** The checkpoint a subscription starts from at the beginning of [partition]. */
    suspend fun checkpointIn(partition: Int): Long {
        val start = firstRetainedIn(partition)
        if (start == 0L) {
            return start
        }
        tell(partition, start, null) {
            "that start from its beginning: the records before it were deleted before they first read it"
        }
        return start
    }

    /**
     * Tells that a [me.ahoo.wow.spi.transport.ReadPosition.First] read of [partition] met a
     * [me.ahoo.wow.spi.transport.SourceGap] up to [start]: retention trimmed the partition before reading reached it.
     */
    fun trimmedTo(partition: Int, start: Long) {
        if (start > 0L) {
            tell(partition, start, null) {
                "that first read it: the records before it were deleted before their read reached them"
            }
        }
    }

    /**
     * Tells that a first read of [partition] starting at [instant] begins at [start], the first offset it still
     * retains, when that is above 0 and either the search saw no decodable record before the instant or retention
     * moved past the found offset before reading began: any record written since the instant and deleted before then is
     * missing, and nothing else would say so. A search that passed a decodable record written before the instant and
     * stayed retained knows the start is whole.
     */
    fun instantAt(partition: Int, instant: Instant, start: Long) {
        if (start > 0L) {
            tell(partition, start, instant) {
                "that start at $instant: the records before it, any written since that instant among them, were " +
                    "deleted before they first read it"
            }
        }
    }

    /** Warns of a trimmed [start] of [partition], once for those that start [at] one place, and observes it. */
    private fun tell(partition: Int, start: Long, at: Instant?, whose: () -> String) {
        if (told.put(partition to at, start) != start) {
            logger.warn {
                "Partition $partition of $topic is read from offset $start, the first it still retains, by the " +
                    "subscriptions ${whose()}, which is no offset gap. ${lost()}"
            }
        }
        if (observed.add(partition)) {
            observer.observed(TrimmedStart(topic, partition, start))
        }
    }

    /** What becomes of the records deleted before a first read. */
    private fun lost(): String = when (kind) {
        EnvelopeKind.STATE_EVENT -> "What they build from the topic lacks them."
        EnvelopeKind.COMMAND -> "The commands among them never run, though their senders were told accepted."
        EnvelopeKind.COMMAND_RECEIPT -> "The receipts among them never reach the handlers that wait for them."
    }

    @Suppress("TooGenericExceptionCaught") // Whatever the read fails with, the offset is not told.
    private suspend fun firstRetainedIn(partition: Int): Long {
        val failure = try {
            // Asked as the node's sampler asks it: no partition waits for one whose broker does not answer.
            withTimeoutOrNull(READ_WITHIN) { source.offsets(topic, listOf(partition)).getValue(partition).start }
                ?.let { return it }
            null
        } catch (failure: Exception) {
            // The start's own cancellation ends it; one the read ended with is a failure of the read.
            currentCoroutineContext().ensureActive()
            failure
        }
        throw TransportUnavailableException(
            "The broker did not tell the first offset partition $partition of $topic retains" +
                (if (failure == null) " within $READ_WITHIN" else "") +
                ", where a subscription without a checkpoint starts to read it" +
                (failure?.message?.let { ": $it" } ?: "."),
            failure,
        )
    }

    companion object {
        private val logger = KotlinLogging.logger {}

        /**
         * How long a partition's start waits for its first offset: past Kafka's fail-over of a lost broker (its session
         * lasts 9 seconds by default), and well within the reconcile timeout that fences the partition's lease group.
         */
        val READ_WITHIN: Duration = 10.seconds
    }
}
