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
import me.ahoo.wow.spi.transport.PartitionedSource
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Where a subscription without a checkpoint starts when it reads [topic] from its beginning: at the first offset the
 * partition still retains, whichever kind of messages the topic holds (#10336). What was deleted before that was never
 * the subscription's to read, so it is no offset gap, and the transport's policy for one is not asked. It is told,
 * once a partition: a warning, and a [TrimmedStart] to [observer].
 *
 * The caller saves that offset as the subscription's checkpoint before it reads. From then on a deleted record is one
 * the subscription lost, a gap for the transport to stop at, whether it had handled any or not: only a partition
 * without a checkpoint is asked for here, and a checkpoint of 0 is one like any other.
 *
 * When that offset cannot be read within [READ_WITHIN], for want of a leader say, the subscription starts at 0, and a
 * warning says so: a start that failed instead would release the partition, and an intake's is its log's, whose
 * commands and subscriptions do not wait for a broker. A partition that lost its first records then stops at a gap,
 * for an operator to see, rather than have the loss pass.
 */
internal class TopicBeginnings(
    private val topic: String,
    private val source: PartitionedSource,
    private val observer: Observer,
) {
    /** The partitions told of. */
    private val told = ConcurrentHashMap.newKeySet<Int>()

    /** The checkpoint a subscription starts from at the beginning of [partition]. */
    suspend fun checkpointIn(partition: Int): Long {
        val start = firstRetainedIn(partition) ?: return 0L
        if (start > 0L && told.add(partition)) {
            logger.warn {
                "Partition $partition of $topic is read from offset $start, the first it still retains, by the " +
                    "subscriptions that start from its beginning: the records before it were deleted before they " +
                    "first read it, which is no offset gap."
            }
            observer.observed(TrimmedStart(topic, partition, start))
        }
        return start
    }

    @Suppress("TooGenericExceptionCaught") // Whatever the read fails with, the partition starts.
    private suspend fun firstRetainedIn(partition: Int): Long? {
        val start = try {
            // Asked as the node's sampler asks it: no partition waits for one whose broker does not answer.
            withTimeoutOrNull(READ_WITHIN) { source.offsets(topic, listOf(partition)).getValue(partition).start }
        } catch (failure: Exception) {
            // The start's own cancellation ends it; one the read ended with is a failure of the read.
            currentCoroutineContext().ensureActive()
            unread(partition, failure)
            return null
        }
        if (start == null) {
            unread(partition, null)
        }
        return start
    }

    private fun unread(partition: Int, failure: Exception?) = logger.warn(failure) {
        "The first offset partition $partition of $topic retains could not be read" +
            (if (failure == null) " within $READ_WITHIN" else "") +
            ": it is read from offset 0, and stops as at an offset gap should its first records be deleted."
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
