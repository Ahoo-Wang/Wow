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

package me.ahoo.wow.kernel.memory

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.transport.AdvancedTo
import me.ahoo.wow.spi.transport.OffsetGapException
import me.ahoo.wow.spi.transport.OffsetGapPolicy
import me.ahoo.wow.spi.transport.PartitionOffsets
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.RecreatedTopicException
import me.ahoo.wow.spi.transport.SourceGap
import me.ahoo.wow.spi.transport.SourceMessage
import me.ahoo.wow.spi.transport.SourceSignal
import me.ahoo.wow.spi.transport.TopicAdmin
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TopicProducer
import me.ahoo.wow.spi.transport.TransportUnavailableException
import me.ahoo.wow.spi.transport.TruncatedPartitionException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Topics in memory, a [TopicProducer] and a [PartitionedSource] at once, for tests and samples, as the other
 * in-memory backends: a topic is [create]d, or created with [partitions] partitions when it is first written or read;
 * a message goes to the partition it names, and a send naming one the topic lacks fails as unavailable, writing nothing.
 * Every partition keeps what it was sent, from offset 0, up to its last [retention] messages, until [retain] drops its
 * oldest messages as a broker's retention would.
 *
 * Resumed reads behind the earliest retained offset follow [offsetGap] ([OffsetGapPolicy.FAIL] by default, matching
 * Kafka): [OffsetGapPolicy.FAIL] ends the read with [OffsetGapException], while [OffsetGapPolicy.EARLIEST] emits a
 * [SourceGap] and continues from the earliest retained offset. First reads ([ReadPosition.First]) emit a [SourceGap]
 * when retention trimmed history before placement, then continue as resumed reads.
 *
 * [failure], when set, makes every [send] throw it without writing anything, as a broker that does not acknowledge.
 *
 * As a [TopicAdmin], it describes the topics created so far and creates the ones asked for; [grow]
 * adds partitions to a topic, as an operator does to a Kafka topic.
 *
 * Public, unlike the other in-memory backends: the test server takes one to share between the nodes it starts
 * (`wowServer(topics = …)`) and gives each node's (`server.bean<InMemoryTopics>()`), so a test reads what the sagas sent
 * and the streams published.
 */
class InMemoryTopics @InternalWowApi constructor(
    private val partitions: Int,
    offsetGap: OffsetGapPolicy,
) : TopicProducer, PartitionedSource, TopicAdmin {
    @JvmOverloads
    constructor(partitions: Int = DEFAULT_PARTITIONS) : this(partitions, OffsetGapPolicy.FAIL)

    private val topics = ConcurrentHashMap<String, Topic>()

    /** What a resumed read does when retention deleted its offset ([OffsetGapPolicy.FAIL] by default). */
    @Volatile
    @property:WowSpi
    var offsetGap: OffsetGapPolicy = offsetGap

    /** Thrown by every [send] while set. */
    @Volatile
    var failure: Exception? = null

    /**
     * The most messages a partition keeps, at least one ([DEFAULT_RETENTION] unless set): once a write takes a
     * partition past it, the partition drops its oldest messages, as a broker's size retention drops them, and the
     * topic says so once, the first time.
     */
    @Volatile
    var retention: Int = DEFAULT_RETENTION
        set(value) {
            require(value >= 1) { "A partition keeps at least one message." }
            field = value
        }

    init {
        require(partitions >= 1) { "A topic has at least one partition." }
    }

    @WowSpi
    override suspend fun send(topic: String, messages: List<TopicMessage>) {
        failure?.let { throw it }
        val target = topicOf(topic)
        val kept = retention
        if (target.append(topic, messages, kept) && target.dropping.compareAndSet(false, true)) {
            logger.warn {
                "The in-memory topic $topic holds $kept messages in a partition, the most it keeps: it drops the " +
                    "oldest from now on, as a broker's retention would."
            }
        }
    }

    override suspend fun partitions(topic: String): List<Int> = (0 until topicOf(topic).size).toList()

    @WowSpi
    override suspend fun offsets(topic: String, partition: Int): PartitionOffsets = topicOf(topic).offsets(partition)

    @WowSpi
    override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> = flow {
        if (until != null && from.offset >= until) return@flow
        val cursor = InMemoryReadCursor(from)
        while (until == null || cursor.next < until) {
            val target = topicOf(topic)
            val seen = target.appended.value
            val step = target.readStep(topic, partition, cursor, until, offsetGap)
            when (step) {
                is ReadStep.Gap -> {
                    emit(step.gap)
                    cursor.onGap(step.gap.next)
                }
                is ReadStep.Batch -> {
                    val emitted = emitBatch(topic, partition, cursor, step)
                    if (!emitted && (until == null || cursor.next < until)) {
                        target.appended.first { it != seen || target.replaced }
                    }
                }
            }
        }
    }

    private suspend fun kotlinx.coroutines.flow.FlowCollector<SourceSignal>.emitBatch(
        topic: String,
        partition: Int,
        cursor: InMemoryReadCursor,
        step: ReadStep.Batch,
    ): Boolean {
        for (message in step.messages) {
            cursor.requireEpoch(topic, partition, message.offset, message.leaderEpoch)
            emit(message)
            cursor.advance(message.offset + 1, message.leaderEpoch)
        }
        val advanced = step.advancedTo
        if (advanced != null) {
            cursor.requireEpoch(topic, partition, advanced.next - 1, advanced.leaderEpoch)
            emit(advanced)
            cursor.advance(advanced.next, advanced.leaderEpoch)
        }
        return step.messages.isNotEmpty() || advanced != null
    }

    private class InMemoryReadCursor(from: ReadPosition) {
        var next: Long = from.offset
        var first: Boolean = from is ReadPosition.First
        var expectedEpoch: Int? = (from as? ReadPosition.Resume)?.leaderEpoch
        var previousEpoch: Int? = expectedEpoch

        fun onGap(target: Long) {
            next = target
            first = false
            expectedEpoch = null
        }

        fun advance(nextOffset: Long, epoch: Int?) {
            next = nextOffset
            first = false
            if (epoch != null) {
                expectedEpoch = epoch
                previousEpoch = epoch
            }
        }

        fun requireEpoch(topic: String, partition: Int, offset: Long, epoch: Int?) {
            val prev = previousEpoch
            if (prev != null && epoch != null && epoch < prev) {
                throw RecreatedTopicException.of(topic, partition, offset, epoch, prev)
            }
        }
    }

    override suspend fun partitions(topics: Set<String>): Map<String, Int> =
        topics.mapNotNull { topic -> this.topics[topic]?.let { topic to it.size } }.toMap()

    override suspend fun create(topics: Map<String, Int>) {
        topics.forEach { (topic, partitions) -> create(topic, partitions) }
    }

    /** Gives [topic] [partitions] partitions, the new ones empty; a topic never has fewer than it had. */
    fun grow(topic: String, partitions: Int) {
        topicOf(topic).grow(partitions)
    }

    /** Creates [topic] with [partitions] partitions, unless it exists. */
    fun create(topic: String, partitions: Int = this.partitions) {
        require(partitions >= 1) { "A topic has at least one partition." }
        topics.computeIfAbsent(topic) { Topic(partitions) }
    }

    /** Every message [topic] holds, partition by partition, each in offset order. */
    @WowSpi
    fun messages(topic: String): List<SourceMessage> = topicOf(topic).let { target ->
        (0 until target.size).flatMap { target.messages(it, 0) }
    }

    /**
     * Drops the messages of [partition] of [topic] before [from], as a broker's retention does: they are no longer
     * read, and the partition's offsets start at [from]. Offsets do not move.
     */
    fun retain(topic: String, partition: Int, from: Long) {
        topicOf(topic).retain(partition, from)
    }

    /**
     * Truncates [partition] of [topic] back to [toOffset] under [newEpoch], as an unclean leader election does:
     * records at or above [toOffset] are discarded and earlier epochs are bounded at [toOffset], so a later
     * [ReadPosition.Resume] carrying an older epoch past [toOffset] fails with [TruncatedPartitionException] even
     * after the partition regrows.
     */
    @InternalWowApi
    fun truncate(topic: String, partition: Int, toOffset: Long, newEpoch: Int) {
        topicOf(topic).truncate(partition, toOffset, newEpoch)
    }

    /**
     * Removes the single record at [offset] in [partition] of [topic] without advancing `start` or `end`, simulating
     * log compaction dropping an earlier record for a key.
     */
    @InternalWowApi
    fun remove(topic: String, partition: Int, offset: Long) {
        topicOf(topic).remove(partition, offset)
    }

    /** Sets the current broker leader epoch of [partition] of [topic] to [epoch] for subsequent writes. */
    @InternalWowApi
    fun setLeaderEpoch(topic: String, partition: Int, epoch: Int) {
        topicOf(topic).setLeaderEpoch(partition, epoch)
    }

    /**
     * Advances [partition] of [topic]'s end offset by [count] without writing messages (simulating aborted
     * transactions or control batches), so readers observe [AdvancedTo].
     */
    @InternalWowApi
    fun advanceEmpty(topic: String, partition: Int, count: Long = 1L) {
        topicOf(topic).advanceEmpty(partition, count)
    }

    /**
     * Deletes and recreates [topic] with [partitions] empty partitions at offset 0 and leader epoch 0, waking any live
     * readers so they observe the recreation.
     */
    @InternalWowApi
    fun recreate(topic: String, partitions: Int = topicOf(topic).size) {
        require(partitions >= 1) { "A topic has at least one partition." }
        val replaced = topics.put(topic, Topic(partitions))
        replaced?.markReplaced()
    }

    private fun topicOf(topic: String): Topic = topics.computeIfAbsent(topic) { Topic(partitions) }

    private sealed interface ReadStep {
        class Gap(val gap: SourceGap) : ReadStep

        class Batch(val messages: List<SourceMessage>, val advancedTo: AdvancedTo?) : ReadStep
    }

    private class Partition {
        val records = ArrayDeque<SourceMessage>()
        var start: Long = 0L
        var end: Long = 0L
        var epoch: Int = 0
        val epochEnds = HashMap<Int, Long>()
    }

    private class Topic(partitions: Int) {
        val lock = ReentrantLock()
        private val partitions: MutableList<Partition> = MutableList(partitions) { Partition() }
        val appended = MutableStateFlow(0L)

        @Volatile
        var replaced: Boolean = false
            private set

        /** Whether a partition of it has dropped a message for its [retention]: said once. */
        val dropping = AtomicBoolean()

        val size: Int get() = lock.withLock { partitions.size }

        fun markReplaced() = lock.withLock {
            replaced = true
            appended.value += 1
        }

        fun grow(count: Int) = lock.withLock {
            require(count >= partitions.size) { "A topic of ${partitions.size} partitions never has fewer." }
            while (partitions.size < count) {
                partitions.add(Partition())
            }
        }

        /**
         * Appends [messages] to the partitions of [topic] they name, each keeping its last [retention]; whether it
         * dropped any. Appends none of them when one names a partition the topic lacks.
         */
        fun append(topic: String, messages: List<TopicMessage>, retention: Int): Boolean = lock.withLock {
            messages.firstOrNull { it.partition !in partitions.indices }?.let { misplaced ->
                throw TransportUnavailableException(
                    "The in-memory topic $topic has ${partitions.size} partitions, so none numbered " +
                        "${misplaced.partition}, which the message keyed ${misplaced.key} names.",
                )
            }
            var dropped = false
            messages.forEach { message ->
                val part = partitions[message.partition]
                val offset = part.end
                part.records.addLast(SourceMessage.of(offset, message.key, message.headers, message.value, part.epoch))
                part.end = offset + 1
                part.epochEnds[part.epoch] = part.end
                while (part.records.size > retention) {
                    val removed = part.records.removeFirst()
                    part.start = maxOf(part.start, removed.offset + 1)
                    dropped = true
                }
            }
            appended.value += 1
            dropped
        }

        fun messages(partition: Int, from: Long): List<SourceMessage> = lock.withLock {
            requirePartition(partition)
            partitions[partition].records.filter { it.offset >= from }
        }

        fun offsets(partition: Int): PartitionOffsets = lock.withLock {
            requirePartition(partition)
            val part = partitions[partition]
            PartitionOffsets.of(part.start, part.end)
        }

        fun readStep(
            topic: String,
            partition: Int,
            cursor: InMemoryReadCursor,
            until: Long?,
            policy: OffsetGapPolicy,
        ): ReadStep = lock.withLock {
            requirePartition(partition)
            val part = partitions[partition]
            val next = cursor.next
            requireWithinBounds(topic, partition, part, next, until)
            if (next < part.start) {
                return resolveStartGap(topic, partition, part, next, cursor.first, policy)
            }
            checkTruncation(topic, partition, part, next, cursor.expectedEpoch)
            val limit = until ?: part.end
            val batch = part.records.filter { it.offset in next until limit }
            val afterBatch = batch.lastOrNull()?.let { it.offset + 1 } ?: next
            val targetEnd = minOf(part.end, limit)
            val advancedTo = if (targetEnd > afterBatch) {
                if (batch.isEmpty()) {
                    cursor.requireEpoch(topic, partition, targetEnd - 1, part.epoch)
                }
                AdvancedTo.of(targetEnd, part.epoch)
            } else {
                null
            }
            ReadStep.Batch(batch, advancedTo)
        }

        private fun requireWithinBounds(topic: String, partition: Int, part: Partition, next: Long, until: Long?) {
            if (next > part.end) {
                throw OffsetGapException.of(topic, partition, next, part.start, part.end)
            }
            if (until != null && part.end < until) {
                throw OffsetGapException.of(topic, partition, until, part.start, part.end)
            }
        }

        @Suppress("LongParameterList")
        private fun resolveStartGap(
            topic: String,
            partition: Int,
            part: Partition,
            next: Long,
            first: Boolean,
            policy: OffsetGapPolicy,
        ): ReadStep {
            if (first || policy == OffsetGapPolicy.EARLIEST) {
                return ReadStep.Gap(SourceGap.of(next, part.start))
            }
            throw OffsetGapException.of(topic, partition, next, part.start, part.end)
        }

        private fun checkTruncation(topic: String, partition: Int, part: Partition, next: Long, resumeEpoch: Int?) {
            val epochEnd = resumeEpoch?.let { part.epochEnds[it] } ?: return
            if (epochEnd < next) {
                throw TruncatedPartitionException.of(topic, partition, next, resumeEpoch, epochEnd)
            }
        }

        fun retain(partition: Int, from: Long) = lock.withLock {
            requirePartition(partition)
            val part = partitions[partition]
            val target = from.coerceIn(part.start, part.end)
            while (part.records.isNotEmpty() && part.records.first().offset < target) {
                part.records.removeFirst()
            }
            part.start = target
            appended.value += 1
        }

        fun truncate(partition: Int, toOffset: Long, newEpoch: Int) = lock.withLock {
            requirePartition(partition)
            require(newEpoch >= 0) { "A leader epoch is never negative: $newEpoch." }
            val part = partitions[partition]
            require(toOffset in part.start..part.end) {
                "Truncation offset $toOffset must lie within ${part.start}..${part.end}."
            }
            while (part.records.isNotEmpty() && part.records.last().offset >= toOffset) {
                part.records.removeLast()
            }
            part.end = toOffset
            part.epoch = newEpoch
            part.epochEnds.entries.removeIf { it.key > newEpoch }
            part.epochEnds.replaceAll { _, end -> minOf(end, toOffset) }
            appended.value += 1
        }

        fun remove(partition: Int, offset: Long) = lock.withLock {
            requirePartition(partition)
            val part = partitions[partition]
            part.records.removeIf { it.offset == offset }
            appended.value += 1
        }

        fun setLeaderEpoch(partition: Int, epoch: Int) = lock.withLock {
            requirePartition(partition)
            require(epoch >= 0) { "A leader epoch is never negative: $epoch." }
            partitions[partition].epoch = epoch
        }

        fun advanceEmpty(partition: Int, count: Long) = lock.withLock {
            requirePartition(partition)
            require(count > 0L) { "Empty advance count must be positive: $count." }
            val part = partitions[partition]
            part.end += count
            part.epochEnds[part.epoch] = part.end
            appended.value += 1
        }

        private fun requirePartition(partition: Int) =
            require(partition in partitions.indices) { "No partition $partition among ${partitions.size}." }
    }

    companion object {
        private val logger = KotlinLogging.logger {}
        private const val DEFAULT_PARTITIONS = 4

        /**
         * The messages a partition keeps unless [retention] says otherwise: enough for a subscription that catches up
         * after a pause or a restart in development, few enough that a long or fast stream does not fill the heap.
         */
        const val DEFAULT_RETENTION: Int = 1_000
    }
}
