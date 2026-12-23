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
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Where a subscription without a checkpoint starts when it reads [topic], of messages of [kind], from its beginning: at
 * the first offset the partition still retains (#10336). What was deleted before that was never the subscription's to
 * read, so it is no offset gap, and the transport's policy for one is not asked. It is told, once a partition: a
 * warning, and a [TrimmedStart] to [observer].
 *
 * The caller saves that offset as the subscription's checkpoint before it reads. From then on a deleted record is one
 * the subscription lost, a gap for the transport to stop at, whether it had handled any or not: only a partition
 * without a checkpoint is asked for here, and a checkpoint of 0 is one like any other.
 *
 * So an offset the broker does not tell within [READ_WITHIN], for want of a leader say, is never taken for 0 and
 * saved: once the first records are deleted, that would be a gap for good, though nothing was lost. The partition's
 * start fails, its lease is given back, and the next reconcile asks again. A command intake's partitions are its log's,
 * whose commands and subscriptions do not wait for a leader of the command topic: it starts all the same, reading from
 * 0 with no checkpoint, so the next start of the partition asks again.
 */
internal class TopicBeginnings(
    private val topic: String,
    private val source: PartitionedSource,
    private val observer: Observer,
    private val kind: EnvelopeKind,
) {
    /** The partitions told of. */
    private val told = ConcurrentHashMap.newKeySet<Int>()

    /**
     * The checkpoint a subscription starts from at the beginning of [partition]; null for a command intake the broker
     * does not tell it, any other failing with a [TransportUnavailableException].
     */
    suspend fun checkpointIn(partition: Int): Long? {
        val start = try {
            firstRetainedIn(partition)
        } catch (untold: TransportUnavailableException) {
            if (kind != EnvelopeKind.COMMAND) {
                throw untold
            }
            logger.warn(untold) {
                "The intake reads partition $partition of $topic from offset 0, and saves no checkpoint for it: if " +
                    "its first records are deleted already, the read stops as at an offset gap until the partition " +
                    "starts again, on this node or another."
            }
            return null
        }
        if (start > 0L && told.add(partition)) {
            logger.warn {
                "Partition $partition of $topic is read from offset $start, the first it still retains, by the " +
                    "subscriptions that start from its beginning: the records before it were deleted before they " +
                    "first read it, which is no offset gap. ${lost()}"
            }
            observer.observed(TrimmedStart(topic, partition, start))
        }
        return start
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
                ", where a subscription without a checkpoint starts to read it.",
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
