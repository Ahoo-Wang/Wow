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
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicLong

/**
 * What a read of a Kafka partition does when the offset it is to read from is before the partition's earliest retained
 * offset: the topic's retention deleted what the checkpoint had yet to read. Messages were lost, and the read never
 * steps over them silently: whatever the policy, it logs an error, counts the gap ([KafkaPartitionedSource.offsetGaps])
 * and tells the node's observer of it ([ObservedEvent.OffsetGap]).
 *
 * A subscription that starts from the beginning of a topic asks for no such offset: the runtime starts it at the
 * earliest offset retained and saves that as its checkpoint (#10336), so an offset before the earliest retained, 0
 * included, is a checkpoint's, and what was deleted after it is lost. Only a command intake the broker could not tell
 * that offset asks for 0 without one, until its partition starts again.
 *
 * It decides nothing else. A partition that ends before the offset, which retention never makes (it moves a partition's
 * start, not its end), ends the read whatever the policy, counted and logged the same way ([OffsetGapException]): the
 * topic was created again, or the partition truncated by an unclean leader election. A topic created again is read
 * from its start once its subscriptions join it, its next read refused by the incarnation guard until then; a
 * truncated partition keeps its topic id, so its read is placed again only once it holds the offset again, and what is
 * written below the offset meanwhile is not read. A record at a lower leader epoch than the one before it is a topic
 * created again, and ends the read the same way ([RecreatedTopicException]) (#7495).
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
 * [end] (exclusive). Before [start], [OffsetGapPolicy] decides whether it ends the read; past [end], it ends the read
 * whatever the policy says.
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
 * topic it is now is read from its start once its subscriptions join it. Every read of a partition compares its
 * epochs ([LeaderEpochs]).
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
     * when the partition holds it or it is the end. Past the end, an [OffsetGapException] whatever the policy: the
     * partition is another topic's, or truncated (#7495). Before the start, by the policy, an [OffsetGapException] or
     * [start].
     */
    fun resolve(topic: String, partition: Int, from: Long, start: Long, end: Long): Long {
        if (from in start..end) {
            return from
        }
        if (from > end) {
            throw pastEnd(topic, partition, from, start, end)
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
     * Records and returns the [OffsetGapException] for a partition that ends at [end] (starting at [start]), before
     * [offset], whether [offset] is where a read was placed or the target of a bounded read: whatever [policy] says,
     * the read ends.
     */
    fun pastEnd(topic: String, partition: Int, offset: Long, start: Long, end: Long): OffsetGapException {
        gaps.incrementAndGet()
        observer.observed(ObservedEvent.OffsetGap(topic, partition))
        val gap = OffsetGapException(topic, partition, offset, start, end)
        logger.error(
            "{} The read ends, whatever wow.kafka.offset-gap says. A topic created again is read from its start " +
                "once its subscriptions join it; a truncated partition is read on only once it holds this offset " +
                "again, and what is written below it meanwhile is not read.",
            gap.message,
        )
        return gap
    }

    /** The leader epochs a read of [partition] of [topic] compares, counting here what they find ([LeaderEpochs]). */
    fun epochsOf(topic: String, partition: Int): LeaderEpochs = LeaderEpochs(this, topic, partition)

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

/**
 * The leader epochs one read of [partition] of [topic] meets, compared record by record. A partition's epochs never
 * decrease along its offsets, so a record at a lower epoch than the one before it is of another topic of the same name,
 * deleted and created again while it was read, whose new partition already held the read's offset (#7399): the client's
 * own validation (KIP-320) finds only a new partition shorter than the offset, which [OffsetGaps.resolve] ends the read
 * on. Those two are the rule by which every read of a partition, a topic's shared tail ([SharedTopicConsumer]) and a
 * read of its own ([KafkaPartitionedSource]), finds that it reads another topic (#7495). A record that carries no epoch
 * compares nothing. A read that is placed again goes on only forward, so the epochs it took before still count.
 */
internal class LeaderEpochs(private val gaps: OffsetGaps, private val topic: String, private val partition: Int) {
    /** The epoch of the last record taken that carried one; null before any. */
    private var last: Int? = null

    /**
     * Takes [record]: null when the read goes on with it, else the [RecreatedTopicException] that ends the read before
     * it, counted and logged as a gap ([OffsetGaps.recreated]), whatever the policy.
     */
    fun recreatedAt(record: ConsumerRecord<*, *>): RecreatedTopicException? {
        val epoch = record.leaderEpoch().orElse(null) ?: return null
        val previous = last
        if (previous != null && epoch < previous) {
            return gaps.recreated(topic, partition, record.offset(), epoch, previous)
        }
        last = epoch
        return null
    }
}
