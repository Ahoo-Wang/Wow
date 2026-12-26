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
import me.ahoo.wow.spi.transport.OffsetGapException
import me.ahoo.wow.spi.transport.OffsetGapPolicy
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.RecreatedTopicException
import me.ahoo.wow.spi.transport.SourceGap
import me.ahoo.wow.spi.transport.TruncatedPartitionException
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicLong

/** Where a partition placement landed: [next] offset to seek to, and an optional [gap] to emit first. */
internal class OffsetPlacement(val next: Long, val gap: SourceGap? = null)

/** Applies [policy] to the offsets reads start from, counting the gaps met and telling [observer] of each. */
internal class OffsetGaps(
    private val policy: OffsetGapPolicy = OffsetGapPolicy.FAIL,
    private val observer: Observer = Observer.NONE,
) {
    private val gaps = AtomicLong()

    /** The gaps met so far. */
    val count: Long get() = gaps.get()

    /**
     * Resolves [from] in [partition] of [topic] when the partition holds `[start, end)`:
     * - within `[start, end]`: seeks to `from.offset` with no gap;
     * - past `end`: throws [OffsetGapException] whatever [policy] or [ReadPosition] says;
     * - before `start` on [ReadPosition.First]: steps to `start` with a [SourceGap] without counting an offset gap;
     * - before `start` on [ReadPosition.Resume]: counts and logs an error, then fails ([OffsetGapPolicy.FAIL]) or steps
     *   to `start` with a [SourceGap] ([OffsetGapPolicy.EARLIEST]).
     */
    fun resolve(topic: String, partition: Int, from: ReadPosition, start: Long, end: Long): OffsetPlacement {
        val offset = from.offset
        if (offset in start..end) {
            return OffsetPlacement(offset)
        }
        if (offset > end) {
            throw pastEnd(topic, partition, offset, start, end)
        }
        if (from is ReadPosition.First) {
            return OffsetPlacement(start, SourceGap.of(offset, start))
        }
        gaps.incrementAndGet()
        observer.observed(ObservedEvent.OffsetGap(topic, partition))
        val gap = OffsetGapException.of(topic, partition, offset, start, end)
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
                OffsetPlacement(start, SourceGap.of(offset, start))
            }
        }
    }

    /**
     * Records and returns the [OffsetGapException] for a partition that ends at [end] (starting at [start]), before
     * [offset], whether [offset] is where a read was placed or the target of a bounded read: whatever [policy] says,
     * the read ends.
     */
    fun pastEnd(topic: String, partition: Int, offset: Long, start: Long, end: Long): OffsetGapException {
        gaps.incrementAndGet()
        observer.observed(ObservedEvent.OffsetGap(topic, partition))
        val gap = OffsetGapException.of(topic, partition, offset, start, end)
        logger.error(
            "{} The read ends, whatever wow.kafka.offset-gap says. A topic created again is read from its start " +
                "once its subscriptions join it; for a truncated partition, see the Kafka operations guide " +
                "(operate/kafka.md) to recover after broker log truncation.",
            gap.message,
        )
        return gap
    }

    /**
     * Records and returns a [TruncatedPartitionException] when Kafka reports log truncation across a leader change for
     * [partition] of [topic] at [offset] (expected [leaderEpoch], diverged at [divergedAt]): whatever [policy] says,
     * the read ends.
     */
    fun truncated(
        topic: String,
        partition: Int,
        offset: Long,
        leaderEpoch: Int?,
        divergedAt: Long?,
    ): TruncatedPartitionException {
        gaps.incrementAndGet()
        observer.observed(ObservedEvent.OffsetGap(topic, partition))
        val gap = TruncatedPartitionException.of(topic, partition, offset, leaderEpoch, divergedAt)
        logger.error(
            "{} The read ends, whatever wow.kafka.offset-gap says; see the Kafka operations guide (operate/kafka.md) " +
                "to recover after broker log truncation.",
            gap.message,
        )
        return gap
    }

    /**
     * The leader epochs a read of [partition] of [topic] compares, optionally seeded with [initialEpoch] from a
     * resumed checkpoint, counting here what they find ([LeaderEpochs]).
     */
    fun epochsOf(topic: String, partition: Int, initialEpoch: Int? = null): LeaderEpochs =
        LeaderEpochs(this, topic, partition, initialEpoch)

    /**
     * A read of [partition] of [topic] met the record at [offset] at leader epoch [epoch], below [previous]: counted
     * and told as a gap, logged, and answered as the [RecreatedTopicException] that ends the read, whatever the policy.
     */
    fun recreated(topic: String, partition: Int, offset: Long, epoch: Int, previous: Int): RecreatedTopicException {
        gaps.incrementAndGet()
        observer.observed(ObservedEvent.OffsetGap(topic, partition))
        val gap = RecreatedTopicException.of(topic, partition, offset, epoch, previous)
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

/**
 * The leader epochs one read of [partition] of [topic] meets, compared record by record. A partition's epochs never
 * decrease along its offsets, so a record at a lower epoch than the one before it is of another topic of the same name,
 * created again while the read ran (#7399). A record that carries no epoch is left alone.
 */
internal class LeaderEpochs(
    private val gaps: OffsetGaps,
    private val topic: String,
    private val partition: Int,
    initialEpoch: Int? = null,
) {
    private var previous: Int? = initialEpoch

    /** The [RecreatedTopicException] when [record]'s epoch is below the one before it; null otherwise. */
    fun recreatedAt(record: ConsumerRecord<*, *>): RecreatedTopicException? =
        recreatedAt(record.offset(), record.leaderEpoch().orElse(null))

    /** The [RecreatedTopicException] when [epoch] at [offset] is below the one before it; null otherwise. */
    fun recreatedAt(offset: Long, epoch: Int?): RecreatedTopicException? {
        if (epoch == null) {
            return null
        }
        val before = previous
        if (before != null && epoch < before) {
            return gaps.recreated(topic, partition, offset, epoch, before)
        }
        previous = epoch
        return null
    }
}
