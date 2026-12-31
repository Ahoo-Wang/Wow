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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transform
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.runtime.subscription.EntrySource
import me.ahoo.wow.runtime.subscription.PassedOverMessage
import me.ahoo.wow.runtime.subscription.RetiredOnly
import me.ahoo.wow.runtime.subscription.SourcedEntry
import me.ahoo.wow.runtime.subscription.SubscriptionStart
import me.ahoo.wow.runtime.subscription.TimedEntry
import me.ahoo.wow.runtime.subscription.UndecodableMessage
import me.ahoo.wow.runtime.subscription.UnrecoverableException
import me.ahoo.wow.runtime.subscription.requireHeld
import me.ahoo.wow.runtime.subscription.requireIncarnationOf
import me.ahoo.wow.runtime.subscription.topicOffsetsWithin
import me.ahoo.wow.runtime.subscription.topicRetryEntries
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.redacted
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.transport.AdvancedTo
import me.ahoo.wow.spi.transport.BoundedOffsets
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.EnvelopeHeaders
import me.ahoo.wow.spi.transport.EnvelopeKind
import me.ahoo.wow.spi.transport.PartitionOffsets
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.SourceGap
import me.ahoo.wow.spi.transport.SourceMessage
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration

/**
 * The partitions of another context's published [topic] as a subscription runtime reads them: each
 * message decoded into the [StateEventRecord] its envelope holds ([EnvelopeCodec]), at the position (partition,
 * offset + 1), so a checkpoint is the offset to read next, and one before the first offset retained, 0 included, an
 * offset gap the source meets.
 *
 * - An envelope that holds no state event this version reads (another format or kind, a payload it cannot read) is
 *   reported to [observer] and logged. When its key names an aggregate, it is the entry of an
 *   [UndecodableMessage] there, on which the aggregate's subscriptions fail and park it, at its offset, for an
 *   operator to retry once a version reads it, or to skip; its order is after every entry of the aggregate handled
 *   ([ordinalOf]). Otherwise no aggregate can be parked for it: it is passed over, the checkpoint moving past it.
 * - A message that is no envelope at all ([EnvelopeCodec.isEnvelope]) was written by another producer, a 9.x service
 *   on a topic of the same name most likely: the topic is the wrong one, which no parking fixes. The read fails with a
 *   [ForeignTopicRecordException], as a read of a partition that lost its offset does, so the subscriptions of the
 *   partition stay before it and retry their read with its backoff, logging the outage once (WARN, then ERROR after
 *   `error-after-attempts`, DEBUG between), until the configuration gives the services their own topics.
 * - A start from the beginning is the first offset retained ([TopicBeginnings]); from the end, the partition's end
 *   offset; from an instant, the offset of the first record retained, in offset order, committed at or after it, found
 *   by reading the partition forward ([SubscriptionStart.At.firstAt]), then opened as a [ReadPosition.First] read
 *   (#11056). When that is the first offset retained, the records before it are gone, which is told as for the
 *   beginning ([TopicBeginnings.instantAt]).
 * - A Wow publisher puts an aggregate's records in the partition its context's log gives it, and says so on each
 *   (`wow-partitions`, [EnvelopeHeaders.PARTITIONS], the log's count): they never move when the topic gains
 *   partitions. A state event without the header, or with one that names no partition count, holds no placement this
 *   version reads: it is undecodable, parked as any other is. A partition holding a record not in the partition its
 *   header gives is warned of once.
 * - A park records the partition and the offset of the record it failed at; a retry re-scans that partition from it
 *   up to the end the partition has when the retry runs, keeping the records keyed by the ref, of its version or later,
 *   and every undecodable message of the ref: its entry has no version of its own, and it is after the parked one. The
 *   aggregate's later records are in that partition ([partitionOf]). When the partition no longer retains that offset,
 *   the retry fails with an [UnrecoverableException].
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
    private val beginnings = TopicBeginnings(topic, source, observer, EnvelopeKind.STATE_EVENT)

    override val name: String get() = "topic $topic"

    override val repeats: Boolean get() = true

    override val contiguous: Boolean get() = true

    override fun requirePartition(partition: Int) =
        require(partition in 0 until partitions) { "Topic $topic has $partitions partitions." }

    override fun tail(partition: Int, from: ReadPosition): Flow<SourcedEntry> = flow {
        var first = from is ReadPosition.First
        source.read(topic, partition, positioned(from)).collect { signal ->
            when (signal) {
                is SourceMessage -> {
                    first = false
                    emit(entryOf(partition, signal))
                }
                is AdvancedTo -> {
                    first = false
                    if (signal.next > 0L) {
                        emit(PassedOverMessage.entryOf(LogPosition(partition, signal.next), signal.leaderEpoch))
                    }
                }
                is SourceGap -> {
                    if (first) {
                        first = false
                        beginnings.trimmedTo(partition, signal.next)
                    }
                    emit(PassedOverMessage.entryOf(LogPosition(partition, signal.next), null, clearLeaderEpoch = true))
                }
            }
        }
    }

    /** Strips any persisted leader epoch when the source reports no topic incarnation, avoiding broker stalls. */
    private fun positioned(from: ReadPosition): ReadPosition = when (from) {
        is ReadPosition.First -> from
        is ReadPosition.Resume ->
            if (incarnation != null || from.leaderEpoch == null) from else ReadPosition.Resume.of(from.offset)
    }

    override suspend fun checkpointOf(start: SubscriptionStart, partition: Int): Long = when (start) {
        SubscriptionStart.Beginning -> beginnings.checkpointIn(partition)
        SubscriptionStart.End -> source.offsets(topic, partition).end
        is SubscriptionStart.At -> {
            val offsets = source.offsets(topic, partition)
            val millis = start.instant.toEpochMilli()
            var passedBeforeInstant = false
            var trimmedTo = offsets.start
            var undecodable = 0
            // One this version cannot decode is reported and passed over: a partition of nothing else starts at its end.
            val commits = source.read(topic, partition, ReadPosition.First.of(offsets.start), offsets.end)
                .transform { signal ->
                    when (signal) {
                        is SourceGap -> trimmedTo = maxOf(trimmedTo, signal.next)
                        is AdvancedTo -> Unit
                        is SourceMessage -> {
                            val writtenAt = decodedOrNull(partition, signal, warns = undecodable == 0)?.writtenAt
                            if (writtenAt == null) {
                                undecodable++
                            } else if (writtenAt < millis) {
                                passedBeforeInstant = true
                            }
                            emit(TimedEntry(signal.offset + 1, writtenAt))
                        }
                    }
                }
            maxOf(start.firstAt(commits, offsets.end, "partition $partition of $topic"), trimmedTo).also {
                // Warn whenever retention already dropped earlier offsets and no retained record before the instant was seen.
                if (!passedBeforeInstant && trimmedTo > 0L) {
                    beginnings.instantAt(partition, start.instant, trimmedTo)
                }
                if (undecodable > 1) {
                    logger.warn {
                        "Passed over $undecodable undecodable records in partition $partition of $topic while searching " +
                            "for a start instant (first logged above)."
                    }
                }
            }
        }
    }

    override suspend fun headOf(partition: Int): Long = source.offsets(topic, partition).end

    override suspend fun offsetsOf(partitions: Collection<Int>): Map<Int, PartitionOffsets> =
        source.offsets(topic, partitions)

    override val perPartitionHeads: Boolean get() = true

    override suspend fun offsetsWithin(partitions: Collection<Int>, timeout: Duration): BoundedOffsets =
        topicOffsetsWithin(topic, source, partitions, timeout)

    /**
     * None: a record names its partition (`wow-partitions`), which no ref alone gives, since the topic's partitions need
     * not be its publisher's log's. A parked aggregate's later ones are where it was read ([ParkedAggregate.partition]).
     */
    override suspend fun partitionOf(ref: AggregateRef): Int? = null

    override fun sourcePosition(entry: SourcedEntry): Long = entry.position.sequence - 1

    /** An undecodable message's entry comes after every entry of its aggregate handled: it is never dropped as a copy. */
    override fun ordinalOf(entry: SourcedEntry): Long =
        if (UndecodableMessage.isUndecodable(entry)) Long.MAX_VALUE else entry.stream.version.toLong()

    /** The log's partition count [message] names (`wow-partitions`), or null when it names none this version reads. */
    private fun logPartitionsOf(message: SourceMessage): Int? =
        message.headers[EnvelopeHeaders.PARTITIONS]?.toIntOrNull()?.takeIf(Partitioner::isValidPartitions)

    override suspend fun retryEntries(parked: ParkedAggregate): Flow<SourcedEntry> {
        requireIncarnationOf(parked)
        val ref = parked.ref
        val fromVersion = parked.fromVersion
        val partition = parked.partition
        val fromPosition = parked.fromPosition
            ?: throw UnrecoverableException("Its ledger entry records no offset of $topic to re-scan from.")
        val offsets = source.offsets(topic, partition)
        requireHeld(topic, partition, fromPosition, offsets)
        return topicRetryEntries(
            topic = topic,
            source = source,
            partition = partition,
            parked = parked,
            fromPosition = fromPosition,
            end = offsets.end,
            entryOf = { entryOf(partition, it) },
            accept = {
                it.stream.ref == ref && (UndecodableMessage.isUndecodable(it) || it.stream.version >= fromVersion)
            },
        )
    }

    override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? = null

    @Suppress("TooGenericExceptionCaught") // Whatever cannot be decoded is parked, or passed over.
    private fun entryOf(partition: Int, message: SourceMessage): SourcedEntry {
        // A state event that is no stream (an event stream checks more) cannot be decoded either. One that holds no
        // event, a commit its model retired every event of, stands for its version alone.
        val (record, stream) = try {
            EnvelopeCodec.checkHeaders(message.headers, EnvelopeKind.STATE_EVENT)
            EnvelopeCodec.stateEventOf(message.value).let {
                it to if (it.events.isEmpty()) RetiredOnly.streamOf(it) else streamOf(it)
            }
        } catch (failure: Exception) {
            if (!EnvelopeCodec.hasEnvelopeHeader(message.headers) && !EnvelopeCodec.isEnvelope(message.value)) {
                throw ForeignTopicRecordException(topic, partition, message.offset, failure)
            }
            return undecodable(partition, message, failure)
        }
        val partitions = logPartitionsOf(message) ?: return undecodable(partition, message, UnplacedRecordException(message.offset))
        checkPlaced(partition, message, record.ref, partitions)
        return SourcedEntry(
            LogPosition(partition, message.offset + 1),
            stream,
            record.transport,
            record,
            leaderEpoch = message.leaderEpoch,
        )
    }

    /** The partitions of [topic] warned of a record not in the partition its header gives. */
    private val warned = ConcurrentHashMap.newKeySet<Int>()

    /**
     * Warns, once per partition, of a record of [ref] in [partition] that is not in the partition of the [partitions]
     * its header names: another producer placed it, so its aggregate's other records may be elsewhere.
     */
    private fun checkPlaced(partition: Int, message: SourceMessage, ref: AggregateRef, partitions: Int) {
        val placed = Partitioner.partitionOf(ref, partitions)
        if (placed == partition || !warned.add(partition)) return
        logger.warn {
            "Partition $partition of $topic holds a record of $ref at offset ${message.offset} that is not in " +
                "partition $placed of the $partitions its header names; warned once per partition."
        }
    }

    /**
     * The state event [message] of [partition] holds, or null when it holds none this version reads, which is reported
     * ([reportUndecodableSearch]), and logged when it [warns].
     */
    @Suppress("TooGenericExceptionCaught") // A search passes over what it cannot decode.
    private fun decodedOrNull(partition: Int, message: SourceMessage, warns: Boolean): StateEventRecord? = try {
        EnvelopeCodec.checkHeaders(message.headers, EnvelopeKind.STATE_EVENT)
        EnvelopeCodec.stateEventOf(message.value)
    } catch (failure: Exception) {
        reportUndecodableSearch(partition, message, failure, warns)
        null
    }

    /**
     * Tells [observer] of an undecodable [message] that a search for a start instant passes over, and the log when it
     * [warns]: of a search's first one, since a partition may hold any number of them, which its end counts. It parks
     * nothing: a read from the start found meets the message as any other, when it is not before that start.
     */
    private fun reportUndecodableSearch(partition: Int, message: SourceMessage, failure: Exception, warns: Boolean) {
        observer.observed(ObservedEvent.Undecodable(topic, partition, message.offset, parked = false))
        if (!warns) return
        // The failure is a codec's, whose message may quote the record.
        logger.warn(failure.redacted()) {
            "Passing over offset ${message.offset} of partition $partition of $topic while searching for a start " +
                "instant: it holds no state event this version reads (${FailureReasons.DEFAULT.reasonOf(failure)})."
        }
    }

    /** The entry of an undecodable [message]: its aggregate's when its key names one, else a [PassedOverMessage]'s. */
    private fun undecodable(partition: Int, message: SourceMessage, failure: Exception): SourcedEntry {
        val ref = UndecodableMessage.refOf(message.key)
        observer.observed(ObservedEvent.Undecodable(topic, partition, message.offset, parked = ref != null))
        val at = "offset ${message.offset} of partition $partition of $topic"
        val position = LogPosition(partition, message.offset + 1)
        // No application code runs here: the failure is a codec's, whose message may quote the record.
        val logged = failure.redacted()
        val reason = FailureReasons.DEFAULT.reasonOf(failure)
        if (ref == null) {
            logger.error(
                logged
            ) { "Passing over $at: it holds no state event this version reads, nor a key ($reason)." }
            return PassedOverMessage.entryOf(position, message.leaderEpoch)
        }
        logger.error(logged) { "Parking $ref at $at: it holds no state event this version reads ($reason)." }
        return UndecodableMessage.entryOf(ref, position, failure, leaderEpoch = message.leaderEpoch)
    }

    internal companion object {
        private val logger = KotlinLogging.logger {}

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
            accessEpoch = record.accessEpoch,
            appendId = record.appendId,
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

/**
 * A state event at [offset] that names no log partition count (`wow-partitions`, [EnvelopeHeaders.PARTITIONS]), which
 * every Wow publisher writes: it holds no placement this version reads, so its aggregate is parked as undecodable.
 */
internal class UnplacedRecordException(val offset: Long) : IllegalStateException(
    "The record at offset $offset names no log partition count (${EnvelopeHeaders.PARTITIONS}), which every Wow " +
        "publisher writes: it holds no placement this version reads.",
)
