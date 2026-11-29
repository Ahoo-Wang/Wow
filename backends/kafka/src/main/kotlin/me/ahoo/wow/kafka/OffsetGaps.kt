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

package me.ahoo.wow.kafka

import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicLong

/**
 * What a read of a Kafka partition does when the offset it is to read from is not in the partition:
 * before its earliest retained offset (the topic's retention deleted what the checkpoint had yet to read), or past its
 * end (the topic was deleted and created again, or truncated). Either way messages were lost, and the read never steps
 * over them silently: whatever the policy, it logs an error, counts the gap ([KafkaPartitionedSource.offsetGaps]) and
 * tells the node's observer of it ([ObservedEvent.OffsetGap]).
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
enum class OffsetGapPolicy {
    /**
     * The read fails with an [OffsetGapException] (the default). A subscription retries its read with its backoff,
     * logging each failure, so it stays where it is, parked in effect. Once the loss is understood, the recovery is to
     * set `wow.kafka.offset-gap=earliest` and restart the node: the read resumes from the earliest retained offset,
     * and the skipped range is lost to that subscription and stays counted.
     */
    FAIL,

    /** The read goes on from the earliest offset the partition retains, knowingly skipping the messages lost. */
    EARLIEST,
}

/**
 * Partition [partition] of [topic] does not hold [offset], the offset a read is to start from: it holds [start] up to
 * [end] (exclusive). See [OffsetGapPolicy].
 */
class OffsetGapException(
    val topic: String,
    val partition: Int,
    val offset: Long,
    val start: Long,
    val end: Long,
) : IllegalStateException(
    if (offset < start) {
        "Partition $partition of $topic no longer retains offset $offset: it starts at $start, so the messages from " +
            "$offset to $start were deleted before they were read."
    } else {
        "Partition $partition of $topic ends at $end, before offset $offset: the topic was created again or truncated."
    },
)

/**
 * Partition [partition] of [topic] gave its read the record at [offset] at leader epoch [epoch], below [previous], the
 * epoch of the record the read took before it. A partition's leader epochs never decrease along its offsets, so the
 * topic was deleted and created again under its name while it was read, and the new partition already held the offset
 * (#7399). Whatever the [OffsetGapPolicy], the read ends: nothing of the topic it read is left to go on from, and the
 * topic it is now is read from its start once its subscriptions join it.
 */
class RecreatedTopicException(
    val topic: String,
    val partition: Int,
    val offset: Long,
    val epoch: Int,
    val previous: Int,
) : IllegalStateException(
    "Partition $partition of $topic gave offset $offset at leader epoch $epoch, below the epoch $previous of the " +
        "record before it: the topic was created again while it was read.",
)

/** Applies [policy] to the offsets reads start from, counting the gaps met and telling [observer] of each. */
internal class OffsetGaps(
    private val policy: OffsetGapPolicy = OffsetGapPolicy.FAIL,
    private val observer: Observer = Observer.NONE,
) {
    private val gaps = AtomicLong()

    /** The gaps met so far. */
    val count: Long get() = gaps.get()

    /**
     * The offset to read [partition] of [topic] from, asked for [from] when it holds [start] up to [end]: [from] itself
     * when the partition holds it or it is the end; otherwise, by the policy, an [OffsetGapException] or [start].
     */
    fun resolve(topic: String, partition: Int, from: Long, start: Long, end: Long): Long {
        if (from in start..end) {
            return from
        }
        gaps.incrementAndGet()
        observer.observed(ObservedEvent.OffsetGap(topic, partition))
        val gap = OffsetGapException(topic, partition, from, start, end)
        return when (policy) {
            OffsetGapPolicy.FAIL -> {
                logger.error(
                    "{} The read fails until the node restarts with wow.kafka.offset-gap=earliest, which resumes it " +
                        "from the earliest retained offset.",
                    gap.message,
                )
                throw gap
            }

            OffsetGapPolicy.EARLIEST -> {
                logger.error("{} Reading on from offset {}, as the offset gap policy says.", gap.message, start)
                start
            }
        }
    }

    /**
     * A read of [partition] of [topic] met the record at [offset] at leader epoch [epoch], below [previous]: counted
     * and told as a gap, logged, and answered as the [RecreatedTopicException] that ends the read, whatever the policy.
     */
    fun recreated(topic: String, partition: Int, offset: Long, epoch: Int, previous: Int): RecreatedTopicException {
        gaps.incrementAndGet()
        observer.observed(ObservedEvent.OffsetGap(topic, partition))
        val gap = RecreatedTopicException(topic, partition, offset, epoch, previous)
        logger.error(
            "{} The read ends; the topic it is now is read from its start once its subscriptions join it.",
            gap.message,
        )
        return gap
    }

    private companion object {
        val logger = LoggerFactory.getLogger(OffsetGaps::class.java)
    }
}
