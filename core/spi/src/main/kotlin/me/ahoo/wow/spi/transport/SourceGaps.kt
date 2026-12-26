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

package me.ahoo.wow.spi.transport

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi

/**
 * What a resumed read ([ReadPosition.Resume]) of a partition does when the offset it is to read from is before the
 * partition's earliest retained offset: the topic's retention deleted what the checkpoint had yet to read. Messages
 * were lost, and the read never steps over them silently: whatever the policy, it logs an error, counts the gap, and
 * notifies the observer.
 *
 * A first read ([ReadPosition.First]) is not governed by this policy: history trimmed before a subscription first reads
 * a partition was never its to read, so the source emits a [SourceGap] and continues from the earliest offset retained.
 *
 * It decides nothing else. A partition that ends before the offset, a partition truncated across a leader change
 * ([TruncatedPartitionException]), or a record at a lower leader epoch than one already observed
 * ([RecreatedTopicException]) ends the read whatever the policy says.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
@WowSpi
enum class OffsetGapPolicy {
    /**
     * The read fails with an [OffsetGapException] (the default). A subscription retries its read with its backoff,
     * logging the outage once (`WARN`, then `ERROR` after `error-after-attempts`, `DEBUG` between), so it stays where
     * it is. Once the loss is understood, the recovery is to switch to [EARLIEST] and restart the node: the read
     * resumes from the earliest retained offset, emits a [SourceGap], and keeps the skipped range counted.
     */
    FAIL,

    /** The read goes on from the earliest offset the partition retains, emitting a [SourceGap] for the lost range. */
    EARLIEST,
}

/**
 * A partition read could not continue continuously from [offset] in [partition] of [topic]: retention deleted the
 * offset under [OffsetGapPolicy.FAIL] ([OffsetGapException]), the partition ended before [offset]
 * ([OffsetGapException]), the partition diverged across a leader change ([TruncatedPartitionException]), or the topic
 * was recreated under the same name ([RecreatedTopicException]).
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
@WowSpi
sealed class SourceGapException @InternalWowApi constructor(
    val topic: String,
    val partition: Int,
    val offset: Long,
    message: String,
) : IllegalStateException(message)

/**
 * Partition [partition] of [topic] does not hold [offset], the offset a read is to start from (or the bound of a
 * bounded read): it holds [start] up to [end] (exclusive). Before [start], [OffsetGapPolicy] decides whether a resumed
 * read ends with this exception or emits a [SourceGap]; past [end], the read ends whatever the policy says.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
class OffsetGapException @InternalWowApi constructor(
    topic: String,
    partition: Int,
    offset: Long,
    val start: Long,
    val end: Long,
) : SourceGapException(
    topic,
    partition,
    offset,
    if (offset < start) {
        "Partition $partition of $topic no longer retains offset $offset: it starts at $start, so the messages from " +
            "$offset to $start were deleted before they were read."
    } else {
        "Partition $partition of $topic ends at $end, before offset $offset: the topic was created again or truncated."
    },
) {
    companion object {
        /** An OffsetGapException for [offset] outside `[start, end)` in [partition] of [topic]. */
        @JvmStatic
        fun of(
            topic: String,
            partition: Int,
            offset: Long,
            start: Long,
            end: Long,
        ): OffsetGapException = OffsetGapException(topic, partition, offset, start, end)
    }
}

/**
 * Partition [partition] of [topic] truncated across a leader change before [offset] (expected at [leaderEpoch],
 * diverged at [divergedAt] when the broker reported it). Even when the partition has since regrown past [offset], the
 * records at and before [offset] are no longer the ones previously observed, so the read ends whatever
 * [OffsetGapPolicy] says.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
class TruncatedPartitionException @InternalWowApi constructor(
    topic: String,
    partition: Int,
    offset: Long,
    val leaderEpoch: Int? = null,
    val divergedAt: Long? = null,
) : SourceGapException(
    topic,
    partition,
    offset,
    buildString {
        append("Partition ").append(partition).append(" of ").append(topic)
            .append(" truncated before offset ").append(offset)
        if (leaderEpoch != null) {
            append(" (leader epoch ").append(leaderEpoch).append(')')
        }
        if (divergedAt != null) {
            append(", diverging at offset ").append(divergedAt)
        }
        append(": the log diverged across a leader change.")
    },
) {
    companion object {
        /** A TruncatedPartitionException for [offset] in [partition] of [topic]. */
        @JvmStatic
        @JvmOverloads
        fun of(
            topic: String,
            partition: Int,
            offset: Long,
            leaderEpoch: Int? = null,
            divergedAt: Long? = null,
        ): TruncatedPartitionException =
            TruncatedPartitionException(topic, partition, offset, leaderEpoch, divergedAt)
    }
}

/**
 * Partition [partition] of [topic] gave its read the record at [offset] at leader epoch [epoch], below [previous], the
 * epoch already observed. A partition's leader epochs never decrease along its offsets, so the topic was deleted and
 * created again under its name while it was read, and the new partition already held the offset (#7399). Whatever
 * [OffsetGapPolicy] says, the read ends: nothing of the topic it read is left to go on from, and the topic it is now
 * is read from its start once its subscriptions join it.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
class RecreatedTopicException @InternalWowApi constructor(
    topic: String,
    partition: Int,
    offset: Long,
    val epoch: Int,
    val previous: Int,
) : SourceGapException(
    topic,
    partition,
    offset,
    "Partition $partition of $topic gave offset $offset at leader epoch $epoch, below the epoch $previous of the " +
        "record before it: the topic was created again while it was read.",
) {
    companion object {
        /** A RecreatedTopicException for [offset] in [partition] of [topic]. */
        @JvmStatic
        fun of(
            topic: String,
            partition: Int,
            offset: Long,
            epoch: Int,
            previous: Int,
        ): RecreatedTopicException = RecreatedTopicException(topic, partition, offset, epoch, previous)
    }
}
