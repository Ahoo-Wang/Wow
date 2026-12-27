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

import kotlinx.coroutines.flow.Flow
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.annotation.WowSpi
import kotlin.time.Duration

/**
 * Where a [PartitionedSource.read] begins in a partition: either a brand-new subscription's first read ([First]) or a
 * continuation from an already-established checkpoint ([Resume]).
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
@WowSpi
sealed interface ReadPosition {
    /** The non-negative partition offset to read from. */
    val offset: Long

    /**
     * A subscription's first read of a partition from [offset] (0 by default). History already deleted by retention
     * before this read reaches it was never the subscription's to read: the source emits a [SourceGap] and continues
     * from the earliest offset retained without counting an offset-gap error, then treats subsequent offsets as
     * [Resume].
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    @Poko
    class First @InternalWowApi constructor(override val offset: Long = 0L) : ReadPosition {
        init {
            require(offset >= 0L) { "An offset is never negative: $offset." }
        }

        companion object {
            /** A [First] position at [offset] (0 by default). */
            @JvmStatic
            @JvmOverloads
            fun of(offset: Long = 0L): First = First(offset)
        }
    }

    /**
     * A resumed read from an already-established [offset], optionally validated against the broker [leaderEpoch] of the
     * record before [offset] (null when unknown or when the topic reports no incarnation). Retention deletion past
     * [offset] is governed by [OffsetGapPolicy]; truncation past [offset] or epoch divergence fails with a
     * [SourceGapException] regardless of policy.
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    @Poko
    class Resume @InternalWowApi constructor(
        override val offset: Long,
        val leaderEpoch: Int? = null,
    ) : ReadPosition {
        init {
            require(offset >= 0L) { "An offset is never negative: $offset." }
            require(leaderEpoch == null || leaderEpoch >= 0) { "A leader epoch is never negative: $leaderEpoch." }
        }

        companion object {
            /** A [Resume] position at [offset] with optional [leaderEpoch]. */
            @JvmStatic
            @JvmOverloads
            fun of(offset: Long, leaderEpoch: Int? = null): Resume = Resume(offset, leaderEpoch)
        }
    }
}

/**
 * One item emitted by [PartitionedSource.read]: either a record ([SourceMessage]), a clean advance past non-message
 * positions such as aborted transactions or control records ([AdvancedTo]), or a retention-trimmed range
 * ([SourceGap]). Every signal carries [next], the next partition offset after it, and an optional broker [leaderEpoch].
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
@WowSpi
sealed interface SourceSignal {
    /** The next partition offset after this signal. */
    val next: Long

    /** The broker leader epoch associated with this signal, or null when none is known. */
    val leaderEpoch: Int?
}

/**
 * A message read from a partition of a topic at its [offset], with its [key] (null when it has none) and optional
 * broker [leaderEpoch] (null when the source reports none).
 */
@WowSpi
class SourceMessage @InternalWowApi constructor(
    val offset: Long,
    val key: String?,
    val headers: Map<String, String>,
    val value: ByteArray,
    override val leaderEpoch: Int? = null,
) : SourceSignal {
    init {
        require(offset >= 0L) { "An offset is never negative: $offset." }
        require(leaderEpoch == null || leaderEpoch >= 0) { "A leader epoch is never negative: $leaderEpoch." }
    }

    override val next: Long get() = offset + 1L

    override fun equals(other: Any?): Boolean =
        this === other || other is SourceMessage && offset == other.offset && key == other.key &&
            headers == other.headers && value.contentEquals(other.value) && leaderEpoch == other.leaderEpoch

    override fun hashCode(): Int = listOf(offset, key, headers, value.contentHashCode(), leaderEpoch).hashCode()

    override fun toString(): String = buildString {
        append("SourceMessage(offset=").append(offset)
        append(", key=").append(key)
        append(", headers=").append(headers)
        append(", ").append(value.size).append(" bytes")
        if (leaderEpoch != null) {
            append(", leaderEpoch=").append(leaderEpoch)
        }
        append(')')
    }

    companion object {
        /** The message read at [offset], keyed [key], with [headers], [value] and optional [leaderEpoch]. */
        @JvmStatic
        @JvmOverloads
        fun of(
            offset: Long,
            key: String?,
            headers: Map<String, String>,
            value: ByteArray,
            leaderEpoch: Int? = null,
        ): SourceMessage = SourceMessage(offset, key, headers, value, leaderEpoch)
    }
}

/**
 * The partition's read position advanced cleanly to [next] without delivering a record (for example past aborted
 * transactions or control batches): nothing was lost, and the reader may advance its checkpoint to [next] with
 * [leaderEpoch].
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
@Poko
class AdvancedTo @InternalWowApi constructor(
    override val next: Long,
    override val leaderEpoch: Int? = null,
) : SourceSignal {
    init {
        require(next >= 0L) { "An offset is never negative: $next." }
        require(leaderEpoch == null || leaderEpoch >= 0) { "A leader epoch is never negative: $leaderEpoch." }
    }

    companion object {
        /** An [AdvancedTo] signal at [next] with optional [leaderEpoch]. */
        @JvmStatic
        @JvmOverloads
        fun of(next: Long, leaderEpoch: Int? = null): AdvancedTo = AdvancedTo(next, leaderEpoch)
    }
}

/**
 * Offsets `[from, next)` were no longer retained by the partition when read (either on a [ReadPosition.First] read or
 * on a [ReadPosition.Resume] read under [OffsetGapPolicy.EARLIEST]): reading continues from [next]. Carries no leader
 * epoch because the epoch of offset `next - 1` was not observed.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
@Poko
class SourceGap @InternalWowApi constructor(
    val from: Long,
    override val next: Long,
) : SourceSignal {
    init {
        require(from >= 0L && next > from) { "A source gap advances past its start: $from..$next." }
    }

    override val leaderEpoch: Int? get() = null

    companion object {
        /** A [SourceGap] covering `[from, next)`. */
        @JvmStatic
        fun of(from: Long, next: Long): SourceGap = SourceGap(from, next)
    }
}

/**
 * The offsets a partition holds: from [start], the first one still retained, to before [end], the offset the next
 * message written will get. A partition holds nothing when they are equal.
 */
@WowSpi
class PartitionOffsets @InternalWowApi constructor(val start: Long, val end: Long) {
    init {
        require(start in 0..end) { "A partition's offsets run from 0 up: $start..$end." }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is PartitionOffsets && start == other.start && end == other.end

    override fun hashCode(): Int = 31 * start.hashCode() + end.hashCode()

    override fun toString(): String = "PartitionOffsets(start=$start, end=$end)"

    companion object {
        /** The offsets from [start] to before [end]. */
        @JvmStatic
        fun of(start: Long, end: Long): PartitionOffsets = PartitionOffsets(start, end)
    }
}

/**
 * Reads the partitions of a topic from a [ReadPosition]: the port a topic-sourced subscription or intake reads
 * through. The runtime assigns the partitions to nodes by its own leases and keeps the offsets in its checkpoint
 * store, so a source has no consumer group, commits nothing and keeps no position: each [read] starts where it is
 * told.
 *
 * - [partitions] are the topic's partitions, in order. Which one a message is in is its sender's choice
 *   ([TopicMessage.partition]): a source never works it out from a key.
 * - [offsets] are what a partition holds now: where a subscription that starts from the beginning or from the end
 *   starts, and whether an offset is still retained.
 * - [read] emits [SourceSignal]s of one partition from [ReadPosition] in offset order: [SourceMessage] for records,
 *   [AdvancedTo] when the read position moves past non-record offsets (such as aborted transactions) without loss, and
 *   [SourceGap] when retention trimmed the start of a [ReadPosition.First] read or a [ReadPosition.Resume] read under
 *   [OffsetGapPolicy.EARLIEST]. Unbounded (`until == null`), the flow does not complete until cancelled; bounded
 *   (`until != null`), it emits signals before `until` and completes once the partition reaches `until` (or emits
 *   nothing and completes immediately when `from.offset >= until`). Any gap that cannot be stepped over (retention under
 *   [OffsetGapPolicy.FAIL], partition end before `from` or `until`, truncation across a leader change, or leader-epoch
 *   regression) ends the flow with a [SourceGapException].
 * - [incarnation] tells one creation of a topic from another of the same name.
 */
@WowSpi
interface PartitionedSource {
    /**
     * The incarnation of [topic] its partitions hold now: one name for everything the topic has held since it was
     * created, and another once it is deleted and created again under the same name, whose offsets then name other
     * messages; null when the source cannot tell any, the default. A name is never blank: a blank one is taken for
     * none. A source that tells them fails for a topic that does not exist, as [partitions] does, rather than answer
     * null. A subscription keeps its offsets per incarnation, and asks when it joins the topic, when it places a read
     * and when it reads the topic's partitions again; never per message.
     */
    suspend fun incarnation(topic: String): String? = null

    suspend fun partitions(topic: String): List<Int>

    suspend fun offsets(topic: String, partition: Int): PartitionOffsets

    /**
     * The [offsets] of each of [partitions], by partition, none for no partitions: it fails when one of them cannot be
     * read, such as one the topic lacks, rather than leave it out. A node asks it of every partition it reads, every
     * few seconds. One read after the other by default; a source whose broker answers for several partitions at once
     * overrides it, as Wow's Kafka source does.
     *
     * It need not fail at once: a broker client may wait up to its own timeout, a minute say, before it fails for a
     * partition that is not available, such as one without a leader or one the topic lacks. A caller that cannot wait
     * that long bounds the call itself, as a node does.
     */
    suspend fun offsets(topic: String, partitions: Collection<Int>): Map<Int, PartitionOffsets> =
        partitions.associateWith { offsets(topic, it) }

    /**
     * Signals of [partition] of [topic] starting at [from] in offset order. When [until] is null, waits for new
     * records until cancelled; when [until] is non-null, stops once the partition reaches [until] (emitting nothing
     * when `from.offset >= until`).
     */
    fun read(topic: String, partition: Int, from: ReadPosition, until: Long? = null): Flow<SourceSignal>
}

/**
 * What a [BoundedOffsetsSource] read of a topic's partitions by its deadline: the [offsets] of each partition that
 * answered, by partition, the [failures] of those that failed, by partition, and the first [failure] met. A partition
 * missing from both [offsets] and [failures] did not answer in time; [failure] is null when none failed.
 */
@InternalWowApi
class BoundedOffsets(
    val offsets: Map<Int, PartitionOffsets>,
    val failures: Map<Int, Exception> = emptyMap(),
    val failure: Exception? = failures.values.firstOrNull(),
)

/**
 * Implemented beside [PartitionedSource] by a source that reads the offsets of several partitions together and still
 * bounds each of them, so one that does not answer, such as a partition without a leader, hides none of the others.
 */
@InternalWowApi
interface BoundedOffsetsSource {
    /**
     * What each of [partitions] of [topic] holds, as far as it was read within [timeout]: a partition that fails or
     * does not answer is left out of the [BoundedOffsets], unlike [PartitionedSource.offsets], which fails for it.
     */
    suspend fun offsetsWithin(topic: String, partitions: Collection<Int>, timeout: Duration): BoundedOffsets
}
