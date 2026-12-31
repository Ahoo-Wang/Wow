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

package me.ahoo.wow.runtime.subscription

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.FilteredTailLog
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.log.TailSignal
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.redacted
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.transport.AdvancedTo
import me.ahoo.wow.spi.transport.BoundedOffsets
import me.ahoo.wow.spi.transport.BoundedOffsetsSource
import me.ahoo.wow.spi.transport.OffsetGapException
import me.ahoo.wow.spi.transport.PartitionOffsets
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.RecreatedTopicException
import me.ahoo.wow.spi.transport.SourceGap
import me.ahoo.wow.spi.transport.SourceGapException
import me.ahoo.wow.spi.transport.SourceMessage
import me.ahoo.wow.spi.transport.TruncatedPartitionException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * One entry a [SubscriptionRuntime] hands its subscriptions: a committed [stream] at its [position] in the source's
 * partition, with its [transport]. [published] is the record it was read as when the source is another context's
 * topic; the stream is then that record's facts, its events' payloads as JSON text.
 *
 * [message] is what an entry of a topic that holds no state events was read as: a command of a context's command
 * topic, or a receipt of its receipts topic. Its [stream] then only names the aggregate whose
 * lane it runs in and the command it is about: nothing was committed.
 */
internal class SourcedEntry(
    val position: LogPosition,
    val stream: EventStreamRecord,
    val transport: Transport?,
    val published: StateEventRecord? = null,
    val message: Any? = null,
    val leaderEpoch: Int? = null,
    val clearLeaderEpoch: Boolean = false,
) {
    /**
     * A log entry, whole: its position, stream and transport, which the primary constructor takes apart, as a topic's
     * entries come.
     */
    constructor(entry: LogEntry) : this(entry.position, entry.stream, entry.decodedTransport)
}

/**
 * Where a [SubscriptionRuntime] reads: the partitions of the context's log
 * ([LogSource]), or those of another context's published topic (`me.ahoo.wow.runtime.source.TopicSource`). Both are
 * read the same way, so the shared tail, the lanes, the contiguous low watermark and the ledger serve either: a
 * position is a partition and a sequence from 1, and a checkpoint the sequence of the last entry completed, 0 before
 * the first.
 */
internal interface EntrySource {
    /** The source as messages name it: the context's log, or a topic. */
    val name: String

    /** The topic the source reads, null for the context's log: its entries are consumed messages. */
    val topic: String? get() = null

    /**
     * The incarnation of the [topic] it reads ([me.ahoo.wow.spi.transport.PartitionedSource.incarnation]), whose
     * offsets [sourcePosition] gives: what a park records with them ([ParkedAggregate.fromIncarnation]). Null for the
     * context's log, and for a source that tells none.
     */
    val incarnation: String? get() = null

    /**
     * Whether [parked] was parked in another incarnation of the topic than the one this source reads: its position
     * names other records, so it is neither held back nor retried here, only skipped ([ParkedAtStart],
     * [requireIncarnationOf]). One that records none counts as another: a broker without topic IDs (returning
     * `Uuid.ZERO_UUID`) or a `PartitionedSource` that reported no incarnation (`null`, the SPI default) leaves
     * `fromIncarnation` null, so once the source reports an incarnation its earlier unverified offset fails closed
     * instead of re-scanning an unknown topic creation (consistent with `TopicIncarnations.earlier`).
     */
    fun ofAnotherIncarnation(parked: ParkedAggregate): Boolean =
        incarnation != null && parked.fromIncarnation != incarnation

    /** Fails unless [partition] is one of the source's. */
    fun requirePartition(partition: Int)

    /**
     * The entries of [partition] starting from [from] (for the log, after `from.offset`, or from the beginning when 0);
     * it never completes.
     *
     * What a record of a topic holds never throws out of the flow, nor out of [retryEntries] (#8127): a failure there
     * stops the partition's read, every aggregate of it waiting on the one record, with nothing an operator can skip.
     * A record that cannot be read or built into an entry is the entry of an [UndecodableMessage] when its key names
     * an aggregate, which parks it there, and of a [PassedOverMessage] otherwise. The one exception is a record that is no Wow
     * envelope at all on a published topic ([me.ahoo.wow.runtime.source.ForeignTopicRecordException]): it says the
     * topic is the wrong one, which parking its aggregates one by one would hide, so that read fails loudly until the
     * configuration is fixed. On the context's log ([LogSource]), a non-systemic decode failure of a single entry
     * (such as its transport) is isolated to an [UndecodableMessage] for that aggregate at its version as well, so one
     * unreadable entry never stalls the partition for every other aggregate.
     */
    fun tail(partition: Int, from: ReadPosition): Flow<SourcedEntry>

    /**
     * [tail] for a reader that takes the entries of [aggregates] alone, every one's when empty: a source that can may
     * leave the others out, a [PassedOverMessage] at the last of each run it left out telling how far it read. By
     * default, the whole [tail]. A reader calls it through [tailOf].
     */
    fun tail(partition: Int, from: ReadPosition, aggregates: Set<String>): Flow<SourcedEntry> = tail(partition, from)

    /**
     * The checkpoint a subscription without one starts from in [partition], as [start] says. A
     * [me.ahoo.wow.spi.transport.TransportUnavailableException] says that the source cannot tell it now: it is asked
     * again before the partition is read ([WorkerStarts.opening]). An instant may take reading the whole partition to
     * find: it is asked for only once the partition is read ([StartSearch]).
     */
    suspend fun checkpointOf(start: SubscriptionStart, partition: Int): Long

    /**
     * How far [partition] reaches now, 0 when it holds nothing: a figure, what a partition opening behind catches up to
     * ([PartitionRunner]), never a start: a log's head may lie above a sequence that can still commit (#8429).
     */
    suspend fun headOf(partition: Int): Long

    /**
     * What each of [partitions] holds now, by partition: from where on it is still retained, and how far it reaches
     * ([headOf]). What a node's sampler measures its subscriptions against, in as few calls as the source needs.
     */
    suspend fun offsetsOf(partitions: Collection<Int>): Map<Int, PartitionOffsets>

    /**
     * Whether [offsetsWithin] bounds the read itself and leaves out the partitions it could not read: a topic, whose
     * partitions each have a leader of their own. The context's log answers for all its partitions, or for none.
     */
    val perPartitionHeads: Boolean get() = false

    /**
     * [offsetsOf] of [partitions] for a sampler that gives them [timeout]. With [perPartitionHeads] it takes no longer,
     * and tells the first failure beside the offsets of the partitions that answered; without, it is one plain call,
     * whose failure is thrown and which the caller bounds.
     */
    suspend fun offsetsWithin(partitions: Collection<Int>, timeout: Duration): BoundedOffsets =
        BoundedOffsets(offsetsOf(partitions))

    /**
     * The heads of the valid partitions among [partitions] (0 when empty; a partition this source does not have is
     * omitted), or null when this source does not check saved checkpoints against its head (topics, whose transport
     * guards offsets per partition).
     */
    suspend fun verifiedHeads(partitions: Collection<Int>): Map<Int, Long>? = null

    /**
     * The partition [ref]'s entries are in, which no growth of the source moves; null where the source cannot place an
     * aggregate without its record: a state topic, whose records name their partition (`wow-partitions`). A parked
     * aggregate's are where it was read ([ParkedAggregate.partition]).
     */
    suspend fun partitionOf(ref: AggregateRef): Int?

    /** Where [entry] lies in the source when it cannot be read by aggregate: what a park records to retry from. */
    fun sourcePosition(entry: SourcedEntry): Long?

    /**
     * The sequence, in its partition, of the entry [parked] is parked from; null when the source holds none: a version
     * the log does not have, or an offset the topic's retention dropped, or past the partition's end. A topic is asked
     * what it holds for an offset after [read] alone, and each time, since its retention goes on (#10793).
     */
    suspend fun sequenceOf(parked: ParkedAggregate, read: Long): Long? {
        val offset = parked.fromPosition ?: return null
        if (offset < read) return offset + 1
        val held = offsetsOf(listOf(parked.partition)).getValue(parked.partition)
        return (offset + 1).takeIf { offset in held.start until held.end }
    }

    /**
     * The entries of [parked]'s aggregate from where it is parked on, as they stand now, for a retry: streamed by
     * version page from the log, or by re-scanning the topic's partition from its position. It completes, and its
     * collector handles entries as they arrive and stops early on failure rather than materializing the flow
     * ([RetryWalk]). Throws an [UnrecoverableException] when the source no longer holds them, or when the entry is parked
     * in another partition than its aggregate's ([requirePlaced]).
     */
    suspend fun retryEntries(parked: ParkedAggregate): Flow<SourcedEntry>

    /** The log position of [ref]'s stream at [version], for a duplicate request; null for a topic. */
    suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition?

    /** Whether the source may deliver an entry twice, so a subscription drops the copies it can recognize. */
    val repeats: Boolean get() = false

    /**
     * Whether an aggregate's entries come at every version, in order: a state topic, whose transport sink publishes
     * every commit, so an entry above the version after the last one seen is a record not delivered ([VersionGaps]).
     */
    val contiguous: Boolean get() = false

    /** Whether [retryEntries] reads the history itself: every version once, in order (the context's log). */
    val holdsHistory: Boolean get() = false

    /**
     * Where [entry] stands among the entries of its aggregate, the order a subscription runs them in: its version,
     * unless the source orders them otherwise (a topic of commands or receipts: by offset). While the aggregate is
     * parked, an entry at or after the parked one's ordinal is skipped; one at or before the last a retry handled is
     * a copy.
     */
    fun ordinalOf(entry: SourcedEntry): Long = entry.stream.version.toLong()

    /** The ordinal ([ordinalOf]) of the entry [parked] is parked from. */
    fun ordinalOf(parked: ParkedAggregate): Long = parked.fromVersion.toLong()
}

/**
 * What [worker] catches up on in [partition], from where it stands: the entries of the aggregates its filter names. One
 * whose filter names none reads the plain [EntrySource.tail], so a source that wraps another (`EntrySource by inner`)
 * and overrides that alone is not read past.
 */
internal fun EntrySource.tailOf(worker: SubscriptionWorker, partition: Int): Flow<SourcedEntry> {
    val aggregates = worker.subscription.filter.aggregates
    val from = worker.readPosition()
    return if (aggregates.isEmpty()) tail(partition, from) else tail(partition, from, aggregates)
}

/**
 * Whether a reader of the log now at [position] went past the shared tail's [head] in one step from [before], null when
 * it took none: a filtered tail tells a run of other aggregates as its last position alone, so its reader may never
 * stand at [head].
 *
 * Never on a topic, with leader epochs or without: a first read goes past a retention gap there that the shared tail of
 * a resuming reader is stopped at, so joining it would stop the first read too. The log has no such gap: what stops one
 * of its tails, a missing sequence, stops them all.
 */
internal fun EntrySource.steppedPast(position: ReadPosition, head: ReadPosition, before: Long?): Boolean =
    topic == null &&
        before != null &&
        before <= head.offset &&
        position.offset > head.offset &&
        position.resumesWithoutEpoch() &&
        head.resumesWithoutEpoch()

private fun ReadPosition.resumesWithoutEpoch(): Boolean = this is ReadPosition.Resume && leaderEpoch == null

/**
 * The source no longer holds what a parked aggregate is retried from: it can only be skipped.
 *
 * Its message is the skip-only entry's reason as it is ([ParkWrites.unrecoverable]), the one reason that does not go
 * through `FailureReasons` (#6588): Wow writes it itself, from where the source stands (its topic, its partition, an
 * offset), and it holds no value of any message. A new place that throws one writes its message so too: positions and
 * names, never a value read from a record.
 */
internal class UnrecoverableException(message: String) : IllegalStateException(message)

/** Refuses a retry of [parked] parked in another incarnation of the topic ([EntrySource.ofAnotherIncarnation]). */
internal fun EntrySource.requireIncarnationOf(parked: ParkedAggregate) {
    if (ofAnotherIncarnation(parked)) {
        throw UnrecoverableException(anotherIncarnationOf(parked))
    }
}

/** Why [parked], of another incarnation of the topic, can only be skipped: names and positions, no value. */
internal fun EntrySource.anotherIncarnationOf(parked: ParkedAggregate): String =
    "Its position is an offset of an earlier incarnation of topic $topic " +
        "(${parked.fromIncarnation ?: "none named"}), " +
        "not of the topic it is now ($incarnation): it can only be skipped, and its skip drops nothing read since."

/**
 * Fails with an [UnrecoverableException] unless [partition] of [topic], which holds [held] now, holds [offset]: its
 * retention dropped it, or the partition ends before it, cut short by its broker.
 */
internal fun requireHeld(topic: String, partition: Int, offset: Long, held: PartitionOffsets) {
    if (offset < held.start) {
        throw UnrecoverableException(
            "Partition $partition of $topic no longer retains offset $offset; it starts at ${held.start}.",
        )
    }
    if (offset >= held.end) {
        throw UnrecoverableException(
            "Partition $partition of $topic does not hold offset $offset; it ends at ${held.end}.",
        )
    }
}

/**
 * Fails with an [UnrecoverableException] when [parked]'s entry is parked in another partition of [topic] than
 * [partition], the one the log's partitioner gives its aggregate. Wow writes every record of a command or receipts topic
 * to that partition, which no growth of the topic changes, so another producer, or an earlier pre-release of Wow,
 * misplaced this one: the aggregate's own records are in [partition], its misplaced ones not, so no re-scan of either
 * partition holds them all, and the entry can only be skipped.
 */
internal fun requirePlaced(topic: String, parked: ParkedAggregate, partition: Int) {
    if (parked.partition != partition) {
        throw UnrecoverableException(
            "The record of ${parked.ref} at offset ${parked.fromPosition} of partition ${parked.partition} of $topic " +
                "is misplaced: its log's partitioner gives the aggregate partition $partition, so another producer, " +
                "or an earlier pre-release of Wow, wrote it. It cannot be retried: skip it once what the record asks " +
                "for is dealt with.",
        )
    }
}

/**
 * Re-scans [partition] of [topic] from [fromPosition] to before [end] for [parked]'s aggregate, requiring the exact
 * parked record at [fromPosition] to still be present before decoding or version filtering. A missing starting offset
 * (compaction, retention, or truncation affecting [fromPosition]), [SourceGap], or [SourceGapException] proving
 * [fromPosition] is lost fails with [UnrecoverableException] so [ParkedRetryRun] marks the entry skip-only instead of
 * silently dropping it; mid-scan gaps past an intact [fromPosition] are rethrown as retriable.
 */
internal fun topicRetryEntries(
    topic: String,
    source: PartitionedSource,
    partition: Int,
    parked: ParkedAggregate,
    fromPosition: Long,
    end: Long,
    entryOf: (SourceMessage) -> SourcedEntry,
    accept: (SourcedEntry) -> Boolean,
): Flow<SourcedEntry> = flow {
    val key = parked.ref.toString()
    var matchedStart = false
    try {
        source.read(topic, partition, ReadPosition.Resume.of(fromPosition), end).collect { signal ->
            when (signal) {
                is SourceGap -> throw UnrecoverableException(
                    "Partition $partition of $topic no longer retains offset $fromPosition of ${parked.ref} " +
                        "(gap ${signal.from}..${signal.next}): the parked record is gone.",
                )
                is AdvancedTo -> Unit
                is SourceMessage -> {
                    if (signal.key == key) {
                        if (!matchedStart) {
                            if (signal.offset != fromPosition) {
                                throw UnrecoverableException(
                                    "Partition $partition of $topic no longer holds offset $fromPosition of " +
                                        "${parked.ref} (first record for it is at offset ${signal.offset}): " +
                                        "the parked record was compacted or deleted.",
                                )
                            }
                            matchedStart = true
                        }
                        val entry = entryOf(signal)
                        if (accept(entry)) {
                            emit(entry)
                        }
                    } else if (!matchedStart && signal.offset == fromPosition) {
                        throw UnrecoverableException(
                            "Offset $fromPosition of partition $partition of $topic no longer belongs to " +
                                "${parked.ref}: the parked record is gone.",
                        )
                    }
                }
            }
        }
    } catch (gap: SourceGapException) {
        if (!isLostFromPosition(gap, fromPosition, matchedStart)) {
            throw gap
        }
        throw UnrecoverableException(
            "Partition $partition of $topic lost offset $fromPosition of ${parked.ref}: ${gap.message}",
        ).apply { initCause(gap) }
    }
    if (!matchedStart) {
        throw UnrecoverableException(
            "Partition $partition of $topic no longer holds offset $fromPosition of ${parked.ref}: " +
                "the parked record was compacted or deleted.",
        )
    }
}

private fun isLostFromPosition(gap: SourceGapException, fromPosition: Long, matchedStart: Boolean): Boolean =
    when (gap) {
        is RecreatedTopicException -> true
        is OffsetGapException -> fromPosition < gap.start || fromPosition >= gap.end
        is TruncatedPartitionException -> !matchedStart || gap.divergedAt?.let { it <= fromPosition } == true
    }

/**
 * What each of [partitions] of [topic] holds, as far as [source] tells it within [timeout]: a partition that fails or
 * does not answer, one without a leader say, is left out, and hides none of the others.
 *
 * A [BoundedOffsetsSource] tells its partitions apart itself. Any other source is asked for all of them in one call,
 * and for each on its own only when that call does not do ([HedgedOffsets]).
 */
internal suspend fun topicOffsetsWithin(
    topic: String,
    source: PartitionedSource,
    partitions: Collection<Int>,
    timeout: Duration,
): BoundedOffsets = when {
    partitions.isEmpty() -> BoundedOffsets(emptyMap())
    source is BoundedOffsetsSource || partitions.size == 1 ->
        withTimeoutOrNull(timeout) { askOnce(topic, source, partitions, timeout) } ?: BoundedOffsets(emptyMap())
    else -> HedgedOffsets(topic, source, partitions, timeout).read()
}

/**
 * One read of [partitions] of [topic] from a [source] that answers for all of them or for none. The joint call, for
 * them all, has the whole [timeout], so a source that is slow but healthy is asked once and read whole. The partitions
 * it has not told are asked for each on its own, all at once: as soon as the joint call fails or answers without them,
 * or beside it once half of [timeout] is gone, and then whichever is done first ends the other. What was told by
 * [timeout] is the answer, whatever is still running then.
 */
private class HedgedOffsets(
    private val topic: String,
    private val source: PartitionedSource,
    private val partitions: Collection<Int>,
    private val timeout: Duration,
) {
    private val told: MutableMap<Int, PartitionOffsets> = ConcurrentHashMap()
    private val failures: MutableMap<Int, Exception> = ConcurrentHashMap()
    private val jointFailure = AtomicReference<Exception?>()

    suspend fun read(): BoundedOffsets {
        withTimeoutOrNull(timeout) { ask() }
        // The end of the time leaves what was told; the caller's own cancellation leaves no answer.
        currentCoroutineContext().ensureActive()
        // A partition that failed on its own may still have been told by the joint call.
        val failed = failures.filterKeys { it !in told }
        return BoundedOffsets(told.toMap(), failed, failed.values.firstOrNull() ?: jointFailure.get())
    }

    private suspend fun ask(): Unit = coroutineScope {
        val joint = async { askOnce(topic, source, partitions, timeout) }
        val early = withTimeoutOrNull(timeout / 2) { joint.await() }
        if (early != null) {
            if (!completes(early)) askApart()
            return@coroutineScope
        }
        val apart = launch { askApart() }
        val late = select<BoundedOffsets?> {
            joint.onAwait { it }
            apart.onJoin { null }
        }
        if (late != null) {
            if (!completes(late)) apart.join()
        } else if (!told.keys.containsAll(partitions)) {
            completes(joint.await())
        }
        joint.cancel()
        apart.cancel()
    }

    /** Keeps what the joint call answered, [answer]: whether every partition is told now. */
    private fun completes(answer: BoundedOffsets): Boolean {
        told.putAll(answer.offsets)
        jointFailure.set(answer.failure)
        return told.keys.containsAll(partitions)
    }

    /** Asks for each partition not [told] yet on its own, all at once, until each has answered or failed. */
    private suspend fun askApart(): Unit = coroutineScope {
        partitions.filter { it !in told }.forEach { partition ->
            launch {
                val alone = askOnce(topic, source, listOf(partition), timeout)
                alone.offsets[partition]?.let { told[partition] = it }
                alone.failure?.let { failures[partition] = it }
            }
        }
    }
}

/**
 * One call of [source] for [partitions] of [topic], which its caller ends at [timeout]: what it answered, or its
 * failure alone. A [BoundedOffsetsSource] is given a small margin inside [timeout], so that what it read by its own
 * deadline is back before the call is ended.
 */
@Suppress("TooGenericExceptionCaught") // Told with what was read: the sampler names the partitions left out.
private suspend fun askOnce(
    topic: String,
    source: PartitionedSource,
    partitions: Collection<Int>,
    timeout: Duration,
): BoundedOffsets = try {
    if (source is BoundedOffsetsSource) {
        val inner = (timeout - BOUNDED_MARGIN).coerceAtLeast(timeout / 2).coerceAtLeast(1.milliseconds)
        source.offsetsWithin(topic, partitions, inner)
    } else {
        BoundedOffsets(source.offsets(topic, partitions))
    }
} catch (failure: Exception) {
    // A cancellation of this call, its caller's or its time's, ends it; one the read ended with is the read's failure.
    currentCoroutineContext().ensureActive()
    BoundedOffsets(emptyMap(), failure = failure)
}

private val BOUNDED_MARGIN: Duration = 200.milliseconds

/** The context's [log]. */
internal class LogSource(private val log: EventLog) : EntrySource {
    override val name: String get() = "the log"

    override val holdsHistory: Boolean get() = true

    override fun requirePartition(partition: Int) =
        require(partition in 0 until log.partitions) { "The log has ${log.partitions} partitions." }

    override fun tail(partition: Int, from: ReadPosition): Flow<SourcedEntry> =
        log.tail(partition, from.offset.takeIf { it > 0L }).map(::entryOf)

    override fun tail(partition: Int, from: ReadPosition, aggregates: Set<String>): Flow<SourcedEntry> {
        if (aggregates.isEmpty() || log !is FilteredTailLog) return tail(partition, from)
        return log.tail(partition, from.offset.takeIf { it > 0L }, aggregates).map { signal ->
            when (signal) {
                is LogEntry -> entryOf(signal)
                is TailSignal.Advanced -> PassedOverMessage.entryOf(signal.position, leaderEpoch = null)
            }
        }
    }

    override suspend fun checkpointOf(start: SubscriptionStart, partition: Int): Long = start.checkpointIn(
        log,
        partition
    )

    override suspend fun headOf(partition: Int): Long = log.head(partition) ?: 0L

    /** From the first entry on: a log drops none. */
    override suspend fun offsetsOf(partitions: Collection<Int>): Map<Int, PartitionOffsets> =
        log.heads(partitions).mapValues { PartitionOffsets.of(0L, it.value ?: 0L) }

    override suspend fun verifiedHeads(partitions: Collection<Int>): Map<Int, Long> {
        val valid = partitions.filter { it in 0 until log.partitions }
        return if (valid.isEmpty()) emptyMap() else log.heads(valid).mapValues { it.value ?: 0L }
    }

    override suspend fun partitionOf(ref: AggregateRef): Int = Partitioner.partitionOf(ref, log.partitions)

    override fun sourcePosition(entry: SourcedEntry): Long? = null

    override suspend fun sequenceOf(parked: ParkedAggregate, read: Long): Long? =
        log.positionOf(parked.ref, parked.fromVersion)?.sequence

    override suspend fun retryEntries(parked: ParkedAggregate): Flow<SourcedEntry> =
        log.readEntries(parked.ref, parked.fromVersion).map(::entryOf)

    override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? = log.positionOf(ref, version)

    @Suppress("TooGenericExceptionCaught") // A single log entry this version cannot decode parks its aggregate alone.
    private fun entryOf(entry: LogEntry): SourcedEntry = try {
        SourcedEntry(entry)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (unavailable: StorageUnavailableException) {
        throw unavailable
    } catch (timedOut: StorageTimeoutException) {
        throw timedOut
    } catch (failure: Exception) {
        val stream = entry.stream
        // No application code runs here: the failure is a codec's, whose message may quote the entry.
        val logged = failure.redacted()
        logger.error(logged) {
            "Parking ${stream.ref} at version ${stream.version} (sequence ${entry.position.sequence} of " +
                "partition ${entry.position.partition} of $name): it cannot be decoded by this version " +
                "(${FailureReasons.DEFAULT.reasonOf(failure)})."
        }
        UndecodableMessage.entryOf(stream.ref, entry.position, failure, version = stream.version)
    }

    private companion object {
        private val logger = KotlinLogging.logger {}
    }
}
