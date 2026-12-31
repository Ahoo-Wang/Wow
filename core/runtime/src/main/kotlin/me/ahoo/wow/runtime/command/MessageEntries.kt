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

package me.ahoo.wow.runtime.command

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.runtime.source.TopicBeginnings
import me.ahoo.wow.runtime.subscription.EntrySource
import me.ahoo.wow.runtime.subscription.PassedOverMessage
import me.ahoo.wow.runtime.subscription.SourcedEntry
import me.ahoo.wow.runtime.subscription.SubscriptionStart
import me.ahoo.wow.runtime.subscription.UndecodableMessage
import me.ahoo.wow.runtime.subscription.UnrecoverableException
import me.ahoo.wow.runtime.subscription.requireHeld
import me.ahoo.wow.runtime.subscription.requireIncarnationOf
import me.ahoo.wow.runtime.subscription.requirePlaced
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
import me.ahoo.wow.spi.transport.AdvancedTo
import me.ahoo.wow.spi.transport.BoundedOffsets
import me.ahoo.wow.spi.transport.Envelope
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.EnvelopeKind
import me.ahoo.wow.spi.transport.PartitionOffsets
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.SourceGap
import me.ahoo.wow.spi.transport.SourceMessage
import kotlin.time.Duration

/**
 * The partitions of a topic of commands or receipts as a subscription runtime reads them: each
 * message decoded from its envelope ([CommandMessages]) into the entry at the position (partition, offset + 1), so a
 * checkpoint is the offset to read next, carrying what it holds as its [SourcedEntry.message].
 *
 * Nothing in these topics is a commit, so an entry's stream only names the aggregate whose lane it runs in, at
 * version 1, and its order among that aggregate's entries is its offset ([ordinalOf]): parking, retrying and copies go
 * by the offset. A park records it ([sourcePosition]); a retry re-scans the aggregate's partition from it, keeping
 * the messages keyed by the aggregate; an offset no longer retained is unrecoverable.
 *
 * - A message of another kind, format or shape, or one whose entry cannot be built from it (a command of a blank
 *   type, #8127), is reported to [observer] and logged: when its key names an aggregate, it is the entry of an
 *   [UndecodableMessage] there, on which the aggregate's subscription fails and parks it at its offset; otherwise it
 *   is passed over, the checkpoint moving past it.
 * - [repeats] is false: a copy of a command is not decided twice by the kernel (its request id), and a copy of a
 *   receipt is dropped by its command id, so the subscriptions need not drop copies themselves.
 * - A subscription starts at the beginning of the topic, the first offset retained ([TopicBeginnings]), or at its end;
 *   a start at an instant cannot be searched for (the messages carry no commit time) and starts at the beginning.
 */
internal class MessageEntries private constructor(
    override val topic: String,
    private val source: PartitionedSource,
    private val partitions: Int,
    private val kind: EnvelopeKind,
    /** The partition count of the log each aggregate's messages are placed by, which [partitions] may be more than. */
    private val logPartitions: Int,
    private val observer: Observer,
    /** The incarnation of [topic] its subscriptions read, recorded with each park; none if its source tells none. */
    private val incarnationOf: () -> String? = { null },
    private val decode: (Envelope) -> Decoded,
) : EntrySource {
    override val incarnation: String? get() = incarnationOf()

    /** What a message holds: the aggregate whose lane it runs in, the command it is about, and the [message]. */
    class Decoded(
        val ref: AggregateRef,
        val commandId: String,
        val requestId: String,
        val commandType: String,
        val scope: Scope,
        val causation: Causation?,
        val message: Any,
    )

    private val beginnings = TopicBeginnings(topic, source, observer, kind)

    override val name: String get() = "topic $topic"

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
        SubscriptionStart.End -> source.offsets(topic, partition).end
        else -> beginnings.checkpointIn(partition)
    }

    override suspend fun headOf(partition: Int): Long = source.offsets(topic, partition).end

    override suspend fun offsetsOf(partitions: Collection<Int>): Map<Int, PartitionOffsets> =
        source.offsets(topic, partitions)

    override val perPartitionHeads: Boolean get() = true

    override suspend fun offsetsWithin(partitions: Collection<Int>, timeout: Duration): BoundedOffsets =
        topicOffsetsWithin(topic, source, partitions, timeout)

    override suspend fun partitionOf(ref: AggregateRef): Int = Partitioner.partitionOf(ref, logPartitions)

    override fun sourcePosition(entry: SourcedEntry): Long = entry.position.sequence - 1

    override fun ordinalOf(entry: SourcedEntry): Long = entry.position.sequence

    /** The entry parked at the offset it records; one recording none was parked before every one. */
    override fun ordinalOf(parked: ParkedAggregate): Long = (parked.fromPosition ?: -1L) + 1

    override suspend fun retryEntries(parked: ParkedAggregate): Flow<SourcedEntry> {
        requireIncarnationOf(parked)
        val ref = parked.ref
        val partition = partitionOf(ref)
        requirePlaced(topic, parked, partition)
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
            accept = { it.stream.ref == ref },
        )
    }

    override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? = null

    /**
     * The entry [message] holds, or what a message this version cannot read is: the entry of an [UndecodableMessage]
     * when its key names an aggregate, else of a [PassedOverMessage]. Building the entry is part of reading it (#8127):
     * a field the entry's stream refuses (a blank command type) makes it undecodable, never a failure of the
     * partition's read.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever cannot be decoded is parked, or passed over.
    private fun entryOf(partition: Int, message: SourceMessage): SourcedEntry = try {
        EnvelopeCodec.checkHeaders(message.headers, kind)
        val envelope = EnvelopeCodec.decode(message.value)
        require(envelope.kind == kind) { "It holds a ${envelope.kind}, not a $kind." }
        built(partition, message, envelope, decode(envelope))
    } catch (failure: Exception) {
        undecodable(partition, message, failure)
    }

    /**
     * The entry of [decoded], read from [envelope] at [message]'s offset of [partition]. Its stream refuses a blank
     * command type, which nothing before it checks on the command topic: the only field of the record it can throw on.
     */
    private fun built(partition: Int, message: SourceMessage, envelope: Envelope, decoded: Decoded): SourcedEntry {
        val stream = EventStreamRecord(
            ref = decoded.ref,
            version = 1,
            commandId = decoded.commandId,
            requestId = decoded.requestId,
            commandType = decoded.commandType,
            commitTime = 0L,
            events = listOf(EventRecord(kind.wire, 1, EMPTY)),
            scope = decoded.scope,
            causation = decoded.causation,
            // It stands for a message, not a commit: no append wrote it.
            appendId = "",
        )
        return SourcedEntry(
            LogPosition(partition, message.offset + 1),
            stream,
            envelope.transport,
            message = decoded.message,
            leaderEpoch = message.leaderEpoch,
        )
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
            logger.error(logged) { "Passing over $at: it holds no $kind this version reads, nor a key ($reason)." }
            return PassedOverMessage.entryOf(position, message.leaderEpoch)
        }
        logger.error(logged) { "Parking $ref at $at: it holds no $kind this version reads ($reason)." }
        return UndecodableMessage.entryOf(ref, position, failure, leaderEpoch = message.leaderEpoch)
    }

    companion object {
        private val logger = KotlinLogging.logger {}
        private const val EMPTY = "{}"

        /**
         * The command topic [topic] of a context whose log has [partitions] partitions: an aggregate's
         * commands are in the partition the log's partitioner gives it, and each runs in its aggregate's lane.
         */
        fun commands(
            topic: String,
            source: PartitionedSource,
            partitions: Int,
            observer: Observer = Observer.NONE,
            incarnation: () -> String? = { null },
        ): MessageEntries = MessageEntries(
            topic,
            source,
            partitions,
            EnvelopeKind.COMMAND,
            logPartitions = partitions,
            observer,
            incarnationOf = incarnation,
        ) { envelope ->
            val wire = CommandMessages.commandOf(envelope)
            // A creation that names no aggregate runs, and parks, by its request.
            Decoded(CommandMessages.laneOf(wire), wire.id, wire.requestId, wire.type, wire.scope, wire.causation, wire)
        }

        /**
         * The receipts topic [topic] with [partitions] partitions, of a context whose log has [logPartitions]: a receipt,
         * of a rejection or of a commit, runs in the lane of the aggregate whose commit the saga handled, in the
         * partition the log's partitioner gives that aggregate, which the command's `replyTo` named. The partitions the
         * topic has past the log's stay empty.
         */
        fun receipts(
            topic: String,
            source: PartitionedSource,
            partitions: Int,
            logPartitions: Int,
            observer: Observer = Observer.NONE,
            incarnation: String? = null,
        ): MessageEntries = MessageEntries(
            topic,
            source,
            partitions,
            EnvelopeKind.COMMAND_RECEIPT,
            logPartitions,
            observer,
            incarnationOf = { incarnation },
        ) { envelope ->
            when (val receipt = CommandMessages.receiptOf(envelope)) {
                is CommandReceipt.Committed<*> -> Decoded(
                    receipt.executionId.ref,
                    receipt.commandId,
                    receipt.commandId,
                    receipt.commandType,
                    Scope.NONE,
                    receipt.causation,
                    receipt,
                )

                else -> (receipt as CommandReceipt.Rejected<*>).let { rejected ->
                    Decoded(
                        rejected.executionId.ref,
                        rejected.commandId,
                        rejected.commandId,
                        rejected.commandType,
                        Scope.NONE,
                        rejected.causation,
                        rejected,
                    )
                }
            }
        }
    }
}
