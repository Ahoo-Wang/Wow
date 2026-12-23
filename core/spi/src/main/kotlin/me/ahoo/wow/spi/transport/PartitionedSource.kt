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
import me.ahoo.wow.api.annotation.WowSpi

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
    val leaderEpoch: Int? = null,
) {
    init {
        require(leaderEpoch == null || leaderEpoch >= 0) { "A leader epoch is never negative: $leaderEpoch." }
    }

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
 * Reads the partitions of a topic from an offset: the port a Kafka-sourced subscription reads
 * through. The runtime assigns the partitions to nodes by its own leases and keeps the offsets in its checkpoint
 * store, so a source has no consumer group, commits nothing and keeps no position: each [read] starts where it is
 * told.
 *
 * - [partitions] are the topic's partitions, in order.
 * - [partitionOf] is the partition a message keyed `key` lands in, as the [TopicProducer] of the same broker picks it
 *   for a message sent without a partition: a command receipt. A state event names its partition instead
 *   (`wow-partitions`, [EnvelopeHeaders.PARTITIONS]).
 * - [offsets] are what a partition holds now: where a subscription that starts from the beginning or from the end
 *   starts, and whether an offset is still retained.
 * - [read] emits the messages of one partition with an offset at or after `from`, in offset order. A message that is
 *   no longer retained is skipped, so the first one emitted may be later than `from`; offsets may also have gaps
 *   within a partition. The flow does not complete: after the messages written so far it waits for new ones, until
 *   it is cancelled. Bounded by `until`, it emits those before `until` only and completes once it has passed them.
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

    suspend fun partitionOf(topic: String, key: String): Int

    suspend fun offsets(topic: String, partition: Int): PartitionOffsets

    /**
     * The [offsets] of each of [partitions], by partition: it fails when one of them cannot be read. A node asks it of
     * every partition it reads, every few seconds. One read after the other by default; Wow's Kafka source asks its
     * broker for them together.
     */
    @InternalWowApi
    suspend fun offsets(topic: String, partitions: Collection<Int>): Map<Int, PartitionOffsets> =
        partitions.associateWith { offsets(topic, it) }

    fun read(topic: String, partition: Int, from: Long): Flow<SourceMessage>

    /**
     * The messages of [partition] from [from] to before [until], then completes, including when the partition ends in
     * a gap before [until] (such as transaction markers). Emits nothing and completes when [from] is at or past
     * [until].
     */
    fun read(topic: String, partition: Int, from: Long, until: Long): Flow<SourceMessage>
}
