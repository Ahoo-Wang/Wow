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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.runtime.subscription.EntrySource
import me.ahoo.wow.runtime.subscription.RetiredOnly
import me.ahoo.wow.runtime.subscription.SourcedEntry
import me.ahoo.wow.runtime.subscription.SubscriptionStart
import me.ahoo.wow.runtime.subscription.TimedEntry
import me.ahoo.wow.runtime.subscription.UndecodableMessage
import me.ahoo.wow.runtime.subscription.UnrecoverableException
import me.ahoo.wow.runtime.subscription.requireIncarnationOf
import me.ahoo.wow.runtime.subscription.requireUnmoved
import me.ahoo.wow.runtime.wait.OriginAddresses
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.EnvelopeHeaders
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.SourceMessage
import java.util.concurrent.ConcurrentHashMap

/**
 * The partitions of another context's published [topic] as a subscription runtime reads them: each
 * message decoded into the [StateEventRecord] its envelope holds ([EnvelopeCodec]), at the position (partition,
 * offset + 1), so a checkpoint is the offset to read next and 0 reads from the first one retained.
 *
 * - An envelope that holds no state event this version reads (another format or kind, a payload it cannot read) is
 *   reported to [observer] and logged. When its key names an aggregate, it is the entry of an
 *   [UndecodableMessage] there, on which the aggregate's subscriptions fail and park it, at its offset, for an
 *   operator to retry once a version reads it, or to skip; its order is after every entry of the aggregate handled
 *   ([ordinalOf]). Otherwise no aggregate can be parked for it: it is passed over, the checkpoint moving past it.
 * - A message that is no envelope at all ([EnvelopeCodec.isEnvelope]) was written by another producer, a 9.x service
 *   on a topic of the same name most likely: the topic is the wrong one, which no parking fixes. The read fails with a
 *   [ForeignTopicRecordException], as a read of a partition that lost its offset does, so the subscriptions of the
 *   partition stay before it and retry their read with its backoff, logging each failure, until the configuration
 *   gives the services their own topics.
 * - A start from the end is the partition's end offset; from an instant, the offset of the first record retained, in
 *   offset order, committed at or after it, found by reading the partition forward ([SubscriptionStart.At.firstAt]).
 * - A Wow publisher puts an aggregate's records in the partition its context's log gives it, and says so on each
 *   (`wow-partitions`, [EnvelopeHeaders.PARTITIONS], the log's count): those never move when the topic gains
 *   partitions. A record without the header, an earlier publisher's or another producer's, is in the partition its key
 *   (the ref) maps to ([PartitionedSource.partitionOf]), which another may become when the topic gains partitions
 *   ([partitionsGrow]). A partition holding a record of either kind not where its rule puts it is warned of once.
 * - A park records the partition and the offset of the record it failed at; a retry re-scans that partition from it
 *   up to the end the partition has when the retry runs, keeping the records keyed by the ref, of its version or later,
 *   and every undecodable message of the ref: its entry has no version of its own, and it is after the parked one. A
 *   parked record placed by its log's partition stays where it was read ([partitionOf]); one placed by its key's hash
 *   is looked for where its key maps to now. When the partition no longer retains that offset, or the key maps to
 *   another partition now, the retry fails with an [UnrecoverableException].
 * - At least once: a record may be published twice, so the subscriptions drop the copies of a version
 *   they handled ([repeats]).
 */
internal class TopicEntries(
    override val topic: String,
    private val source: PartitionedSource,
    private val partitions: Int,
    private val observer: Observer = Observer.NONE,
    /** The incarnation of [topic] its subscriptions read, recorded with each park; none if its source tells none. */
    override val incarnation: String? = null,
) : EntrySource {
    override val name: String get() = "topic $topic"

    override val repeats: Boolean get() = true

    override val contiguous: Boolean get() = true

    override fun requirePartition(partition: Int) =
        require(partition in 0 until partitions) { "Topic $topic has $partitions partitions." }

    override fun tail(partition: Int, after: Long?): Flow<SourcedEntry> =
        source.read(topic, partition, after ?: 0L).mapNotNull { entryOf(partition, it) }

    override suspend fun checkpointOf(start: SubscriptionStart, partition: Int): Long = when (start) {
        SubscriptionStart.Beginning -> 0L
        SubscriptionStart.End -> source.offsets(topic, partition).end
        is SubscriptionStart.At -> {
            val offsets = source.offsets(topic, partition)
            // A record this version cannot decode is passed over: a partition of nothing else starts at its end.
            val commits = source.read(topic, partition, offsets.start, offsets.end)
                .map { TimedEntry(it.offset + 1, decodedOrNull(it)?.writtenAt) }
            start.firstAt(commits, offsets.end, "partition $partition of $topic")
        }
    }

    override suspend fun headOf(partition: Int): Long = source.offsets(topic, partition).end

    override suspend fun partitionOf(ref: AggregateRef): Int = source.partitionOf(topic, ref.toString())

    override fun sourcePosition(entry: SourcedEntry): Long = entry.position.sequence - 1

    /** An undecodable message's entry comes after every entry of its aggregate handled: it is never dropped as a copy. */
    override fun ordinalOf(entry: SourcedEntry): Long =
        if (UndecodableMessage.isUndecodable(entry)) Long.MAX_VALUE else entry.stream.version.toLong()

    override val partitionsGrow: Boolean get() = true

    /**
     * Where [parked]'s later records are: the partition it was read from when its record names its log's partition
     * (`wow-partitions`) and is there, which no growth of the topic moves; else the one its key maps to now. Only an
     * entry whose key maps to another partition than its own needs its record, read again at its offset
     * ([PartitionedSource.readAt]): one the partition no longer retains, or does not hold (a topic created again),
     * counts as placed by its key.
     */
    override suspend fun partitionOf(parked: ParkedAggregate): Int = partitionsOf(listOf(parked)).single()

    /**
     * [partitionOf] of each of [entries]: the records of those that need theirs are read with one
     * [PartitionedSource.readAt] per partition, at most [READS_AT_ONCE] partitions at a time.
     */
    override suspend fun partitionsOf(entries: List<ParkedAggregate>): List<Int> {
        // One parked in another incarnation stays where it is parked: its position names other records.
        val byKey = entries.map { if (ofAnotherIncarnation(it)) it.partition else partitionOf(it.ref) }
        val reread = entries.indices.filter { entries[it].fromPosition != null && byKey[it] != entries[it].partition }
        if (reread.isEmpty()) {
            return byKey
        }
        val permits = Semaphore(READS_AT_ONCE)
        val records = coroutineScope {
            reread.groupBy { entries[it].partition }.map { (partition, indices) ->
                async {
                    val offsets = indices.map { checkNotNull(entries[it].fromPosition) }
                    partition to permits.withPermit { source.readAt(topic, partition, offsets) }
                }
            }.awaitAll().toMap()
        }
        return entries.mapIndexed { index, parked ->
            val record = parked.fromPosition?.let { records[parked.partition]?.get(it) }
            val placed = record?.let { logPartitionsOf(it) }?.let { Partitioner.partitionOf(parked.ref, it) }
            if (placed == parked.partition) parked.partition else byKey[index]
        }
    }

    /** The log's partition count [message] names (`wow-partitions`), or null when it names none this version reads. */
    private fun logPartitionsOf(message: SourceMessage): Int? =
        message.headers[EnvelopeHeaders.PARTITIONS]?.toIntOrNull()?.takeIf(Partitioner::isValidPartitions)

    override suspend fun retryEntries(parked: ParkedAggregate): Flow<SourcedEntry> {
        requireIncarnationOf(parked)
        val ref = parked.ref
        val fromVersion = parked.fromVersion
        val partition = partitionOf(parked)
        requireUnmoved(topic, parked, partition)
        val fromPosition = parked.fromPosition
            ?: throw UnrecoverableException("Its ledger entry records no offset of $topic to re-scan from.")
        val offsets = source.offsets(topic, partition)
        if (offsets.start > fromPosition) {
            throw UnrecoverableException(
                "Partition $partition of $topic no longer retains offset $fromPosition; it starts at ${offsets.start}.",
            )
        }
        val key = ref.toString()
        return source.read(topic, partition, fromPosition, offsets.end)
            .filter { it.key == key }
            .mapNotNull { entryOf(partition, it) }
            .filter { it.stream.ref == ref && (UndecodableMessage.isUndecodable(it) || it.stream.version >= fromVersion) }
    }

    override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? = null

    @Suppress("TooGenericExceptionCaught") // Whatever cannot be decoded is parked, or passed over.
    private fun entryOf(partition: Int, message: SourceMessage): SourcedEntry? {
        // A state event that is no stream (an event stream checks more) cannot be decoded either. One that holds no
        // event, a commit its model retired every event of, stands for its version alone.
        val (record, stream) = try {
            EnvelopeCodec.stateEventOf(message.value).let {
                it to if (it.events.isEmpty()) RetiredOnly.streamOf(it) else streamOf(it)
            }
        } catch (failure: Exception) {
            if (!EnvelopeCodec.isEnvelope(message.value)) {
                throw ForeignTopicRecordException(topic, partition, message.offset, failure)
            }
            return undecodable(partition, message, failure)
        }
        checkPlaced(partition, message, record.ref)
        val transport = OriginAddresses.addressed(record.transport) {
            "offset ${message.offset} of partition $partition of $topic"
        }
        return SourcedEntry(LogPosition(partition, message.offset + 1), stream, transport, record)
    }

    /** The partitions of [topic] warned of a record placed otherwise than by its log's partition. */
    private val warned = ConcurrentHashMap.newKeySet<Int>()

    /**
     * Warns, once per partition, of a record of [ref] in [partition] that names no log partition count, placed by its
     * key's hash, or that is not in the partition its count gives: its aggregate's records may move when the topic gains
     * partitions, so its retries look for them where its key maps to now.
     */
    private fun checkPlaced(partition: Int, message: SourceMessage, ref: AggregateRef) {
        val partitions = logPartitionsOf(message)
        if (partitions != null && Partitioner.partitionOf(ref, partitions) == partition) return
        if (!warned.add(partition)) return
        val why = if (partitions == null) {
            "names no log partition (${EnvelopeHeaders.PARTITIONS}): an earlier publisher or another producer placed " +
                "it by its key's hash"
        } else {
            "is not in partition ${Partitioner.partitionOf(ref, partitions)} of the $partitions its header names"
        }
        logger.warn {
            "Partition $partition of $topic holds a record of $ref at offset ${message.offset} that $why. Its " +
                "aggregate's records may move when the topic gains partitions; warned once per partition."
        }
    }

    /** The state event [message] holds, or null when it holds none this version reads. */
    @Suppress("TooGenericExceptionCaught") // A search passes over what it cannot decode.
    private fun decodedOrNull(message: SourceMessage): StateEventRecord? = try {
        EnvelopeCodec.stateEventOf(message.value)
    } catch (_: Exception) {
        null
    }

    /** The entry of an undecodable [message] when its key names an aggregate; null when it is passed over. */
    private fun undecodable(partition: Int, message: SourceMessage, failure: Exception): SourcedEntry? {
        val ref = UndecodableMessage.refOf(message.key)
        observer.observed(ObservedEvent.Undecodable(topic, partition, message.offset, parked = ref != null))
        val at = "offset ${message.offset} of partition $partition of $topic"
        if (ref == null) {
            logger.error(failure) { "Passing over $at: it holds no state event this version reads, nor a key." }
            return null
        }
        logger.error(failure) { "Parking $ref at $at: it holds no state event this version reads." }
        return UndecodableMessage.entryOf(ref, LogPosition(partition, message.offset + 1), failure)
    }

    internal companion object {
        private val logger = KotlinLogging.logger {}

        /** The partitions [partitionsOf] reads at once: each read holds a consumer of its own on Kafka. */
        const val READS_AT_ONCE: Int = 8

        /** The facts of [record] as a stream: each event's payload as JSON text. */
        fun streamOf(record: StateEventRecord): EventStreamRecord = EventStreamRecord(
            ref = record.ref,
            version = record.version,
            commandId = record.commandId,
            requestId = record.requestId,
            commandType = record.commandType,
            commitTime = record.commitTime,
            events = record.events.map { EventRecord(it.name, it.revision, it.body.toString()) },
            scope = record.scope,
            causation = record.causation,
            headers = record.headers,
            operator = record.operator,
            access = record.access,
            accessVersion = record.accessVersion,
        )
    }
}

/**
 * Offset [offset] of partition [partition] of [topic] holds a record that is no envelope: another producer writes the
 * topic, such as a 9.x service, whose state topics have the names Wow's published streams have by default. A wrong
 * topic is the configuration's to fix, so the read fails rather than parking the records.
 */
internal class ForeignTopicRecordException(
    val topic: String,
    val partition: Int,
    val offset: Long,
    cause: Throwable,
) : IllegalStateException(
    "Offset $offset of partition $partition of $topic holds a record that is not a Wow envelope: another producer " +
        "writes this topic, such as a 9.x service, whose state topics are named as Wow's published streams are by " +
        "default (wow.<context>.<aggregate>.state). The subscriptions of the topic stop before it. Give the Wow " +
        "services topics of their own with wow.kafka.topics.prefix, the same on the services that publish and on " +
        "those that read, or a broker of their own.",
    cause,
)
