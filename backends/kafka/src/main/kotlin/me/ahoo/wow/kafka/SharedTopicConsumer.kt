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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.wow.spi.transport.AdvancedTo
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.SourceGapException
import me.ahoo.wow.spi.transport.SourceSignal
import org.apache.kafka.clients.consumer.CloseOptions
import org.apache.kafka.clients.consumer.Consumer
import org.apache.kafka.clients.consumer.ConsumerRecords
import org.apache.kafka.clients.consumer.LogTruncationException
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.clients.consumer.OffsetOutOfRangeException
import org.apache.kafka.common.KafkaException
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.errors.WakeupException
import org.slf4j.LoggerFactory
import java.util.Optional
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/**
 * The tails of one [topic] that a node reads, through one consumer (one consumer per node and topic):
 * each partition [join]s with the [ReadPosition] to read from and gets a channel its [SourceSignal]s are put in, in
 * offset order.
 *
 * One coroutine owns the consumer, which is not safe for concurrent use: it applies the joins and leaves as a manual
 * `assign()`, seeks each partition that joined (with its leader epoch when resuming with one), polls, and moves each
 * partition's signals into its channel. A join or non-last leave wakes the consumer only while it polls, and the next
 * round applies every change made meanwhile at once so active partitions' placements are not disturbed and partitions
 * joining or leaving as leases settle assign once; the last [leave] wakes the consumer whatever it waits in (just as
 * [close] does), so a hung placement ends immediately and releases the lease hand-over. A partition whose channel is
 * full keeps what did not fit and is paused until it has room, so a slow reader never holds up the others. The
 * coroutine runs while some partition is joined: the last [leave] stops it and closes the consumer. When broker
 * unavailability fails the offset lookups of partitions being placed in a round, only those partitions fail and leave
 * the assignment so already-placed partitions keep reading without re-seeking; when other partitions are already
 * placed, those lookups use a bounded timeout ([PLACEMENT_TIMEOUT]) and a failed placement is followed by a poll turn
 * before draining queued joins so slow lookups cannot starve healthy partitions (#10713). Any other failure, a topic
 * that is gone ([KafkaFailures.isTopicGone]) among them, since no offset read of it holds any longer, closes every
 * joined channel with the failure; their readers read again.
 *
 * A partition that no longer holds the offset its reader is to read from, when it joins or later (the retention
 * deleted what a paused partition had yet to read; the consumers reset no offset on their own), is handled by [gaps]:
 * a [ReadPosition.First] emits a [me.ahoo.wow.spi.transport.SourceGap] without counting an error, while a
 * [ReadPosition.Resume] fails with an [me.ahoo.wow.spi.transport.OffsetGapException] or emits a
 * [me.ahoo.wow.spi.transport.SourceGap] from the earliest offset retained. A partition that ends before the offset,
 * truncates across a leader change ([LogTruncationException]), or delivers a record at a lower leader epoch than one
 * already observed ends that reader alone, whatever the policy.
 *
 * Each run of the coroutine is a [Session] of its own: the last [leave] ends the session at once, so a partition that
 * joins right after it starts a new session, with a consumer of its own, instead of reviving the one stopping, which
 * the leave waits for.
 */
internal class SharedTopicConsumer(
    private val topic: String,
    private val consumers: () -> Consumer<String, ByteArray>,
    private val pollTimeout: Duration,
    dispatcher: CoroutineDispatcher,
    private val buffer: Int = DEFAULT_BUFFER,
    private val gaps: OffsetGaps = OffsetGaps(),
    private val placementTimeout: Duration = PLACEMENT_TIMEOUT,
) : AutoCloseable {
    private val scope = CoroutineScope(dispatcher + SupervisorJob())

    /** Guards [readers], [session] and each session's changes and consumer. */
    private val lock = Any()
    private val readers = HashMap<Int, Reader>()
    private var session: Session? = null

    /** Whether it was closed ([close]): a join after that is refused. Guarded by `lock`. */
    private var closed = false

    /** One joined partition: the channel its reader takes from, and the signals polled that did not fit yet. */
    inner class Reader(val partition: Int, from: ReadPosition) {
        val channel = Channel<SourceSignal>(buffer)
        internal val pending = ArrayDeque<SourceSignal>()

        /** The next offset to move into [pending]; what lies before it was taken or is skipped. */
        internal var next: Long = from.offset

        /** Whether this reader has not yet emitted its first signal from a [ReadPosition.First]. */
        internal var first: Boolean = from is ReadPosition.First

        /** The leader epoch associated with [next] (null when unknown or after a gap skip). */
        internal var leaderEpoch: Int? = (from as? ReadPosition.Resume)?.leaderEpoch

        /** Whether the consumer was sought to [next] since the partition joined: assigned again, it keeps its place. */
        internal var placed = false

        /** The leader epochs of the records moved into [pending]: a lower one is of another topic ([deliver]). */
        internal val epochs = gaps.epochsOf(topic, partition, leaderEpoch)

        /** Why the read ends once what [pending] holds is handed on: a record of another incarnation was met. */
        internal var ending: Exception? = null

        @Volatile
        internal var left = false

        internal fun currentPosition(): ReadPosition =
            if (first) ReadPosition.First.of(next) else ReadPosition.Resume.of(next, leaderEpoch)
    }

    /**
     * One run of the polling coroutine, from the first join to the last leave: the joins and leaves it has yet to
     * apply, and its consumer once made. Guarded by `lock`.
     */
    private class Session {
        val changes = ArrayList<SharedTopicConsumer.Reader>()
        var consumer: Consumer<String, ByteArray>? = null

        /** Whether the consumer is in a poll: only then does a change wake it. */
        var polling = false

        /** Wakes the consumer when it polls, so that the change just made is applied; called under `lock`. */
        fun wake() {
            if (polling) consumer?.wakeup()
        }
        lateinit var job: Job
    }

    /** Joins [partition] from [from]; null when it is joined already, so its reader needs a consumer of its own. */
    fun join(partition: Int, from: ReadPosition): Reader? = synchronized(lock) {
        check(!closed) { "The source of $topic is closed." }
        if (partition in readers) {
            return null
        }
        val reader = Reader(partition, from)
        readers[partition] = reader
        val current = session ?: Session().also { started ->
            session = started
            started.job = scope.launch { run(started) }
        }
        current.changes += reader
        current.wake()
        reader
    }

    /**
     * Leaves [reader]'s partition; when no partition is left, ends the session, wakes the consumer out of whatever it
     * waits in (a poll or a placement's offsets), and waits until its consumer is closed.
     */
    suspend fun leave(reader: Reader) {
        val stopping = synchronized(lock) {
            if (readers[reader.partition] !== reader) {
                return
            }
            readers.remove(reader.partition)
            reader.left = true
            val current = checkNotNull(session) { "A joined partition of $topic has no session." }
            current.changes += reader
            if (readers.isNotEmpty()) {
                current.wake()
                return
            }
            session = null
            current.consumer?.wakeup()
            current.job
        }
        withContext(NonCancellable) { stopping.join() }
    }

    /**
     * Polls for [session] until it ends. Broker unavailability during placement offset lookups fails only the
     * partitions being placed in that round ([place]); any other failure, a topic that is gone and making the consumer
     * included (a bootstrap address that does not resolve yet), ends the session so every joined reader fails with it
     * and reads again, joining a new session with a new consumer.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever the consumer throws ends every read, which reads again.
    private suspend fun run(session: Session) {
        var consumer: Consumer<String, ByteArray>? = null
        val assigned = HashMap<Int, Reader>()
        // Whether the assignment is to be applied again: a wakeup interrupted it.
        var reassigning = false
        // Whether healthy placed partitions get one poll turn before queued rejoins after a failed placement (#10713).
        var forcePoll = false
        try {
            consumer = consumers()
            synchronized(lock) { session.consumer = consumer }
            while (true) {
                val changed = takeChanges(session, forcePoll) ?: return
                try {
                    if (changed.isNotEmpty() || reassigning) {
                        reassigning = true
                        forcePoll = reassign(consumer, assigned, changed)
                        reassigning = false
                        flushPending(consumer, assigned)
                    }
                    val polled = poll(consumer, session, force = forcePoll)
                    forcePoll = false
                    deliver(polled, assigned)
                    flush(consumer, assigned)
                } catch (_: WakeupException) {
                    // Another join or leave woke the consumer: the next round applies it.
                } catch (truncated: LogTruncationException) {
                    forcePoll = false
                    failTruncated(consumer, assigned, truncated)
                } catch (outOfRange: OffsetOutOfRangeException) {
                    forcePoll = false
                    if (!placeOutOfRange(consumer, assigned, outOfRange)) {
                        reassigning = true
                    } else {
                        flushPending(consumer, assigned)
                    }
                }
                if (endedEmpty(session)) {
                    return
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val translated = KafkaFailures.translate(failure)
            logger.warn("The consumer of {} failed; its tails read again.", topic, translated)
            end(session, translated)
        } catch (failure: Error) {
            // Fails the readers too, which would wait forever otherwise, then goes on failing.
            end(session, failure)
            throw failure
        } finally {
            consumer?.let {
                withContext(NonCancellable) {
                    // With no group to leave and nothing to commit, close without waiting for a broker fetch-session
                    // teardown reply so a silent broker never stalls lease hand-over (#6869, #10555).
                    it.close(CloseOptions.timeout(Duration.ZERO.toJavaDuration()))
                }
            }
        }
    }

    /** Drains queued joins/leaves for [session], returning null once stopped or empty while [defer] holds a poll. */
    private fun takeChanges(session: Session, defer: Boolean): List<Reader>? = synchronized(lock) {
        when {
            this.session !== session -> null
            defer -> emptyList()
            else -> session.changes.toList().also { session.changes.clear() }
        }
    }

    /** Ends [session], if it is still the current one: every joined reader fails with [failure]. */
    private fun end(session: Session, failure: Throwable) = synchronized(lock) {
        if (this.session === session) {
            readers.values.forEach { it.channel.close(failure) }
            readers.clear()
            this.session = null
        }
    }

    /**
     * Assigns the joined partitions and seeks each one to its next offset: a new one to the offset it joined at, a kept
     * one to where it was ([place]). Returns true when placement failed due to broker unavailability while other
     * partitions remain assigned.
     */
    private fun reassign(
        consumer: Consumer<String, ByteArray>,
        assigned: HashMap<Int, Reader>,
        changed: List<Reader>,
    ): Boolean {
        changed.forEach { reader ->
            if (reader.left) {
                assigned.remove(reader.partition, reader)
            } else {
                assigned[reader.partition] = reader
            }
        }
        consumer.assign(assigned.keys.map { TopicPartition(topic, it) })
        // A partition kept in the assignment keeps its position: only those that joined are sought.
        return place(consumer, assigned, assigned.values.filterNot { it.placed })
    }

    /**
     * Seeks each of [placing] to its next offset (carrying its leader epoch when resuming with one), when its
     * partition holds it; otherwise [gaps] decides ([OffsetGaps.resolve]): the reader emits a
     * [me.ahoo.wow.spi.transport.SourceGap] and reads on from the earliest offset retained, or fails alone and leaves
     * the assignment, as it does whatever the policy when the partition ends before its offset. When broker
     * unavailability fails the offset lookup itself, only the [placing] batch fails and leaves the assignment so
     * already-placed partitions read on without re-seeking; when other partitions are already placed, the lookup uses
     * [placementTimeout] so a slow leader cannot block healthy partitions for `default.api.timeout.ms` (#10713).
     * Returns true when [placing] failed due to broker unavailability while other partitions remain assigned. A lookup
     * that says the topic is gone ([KafkaFailures.isTopicGone]) is thrown, as one that is no unavailability is: the
     * placed partitions' positions are of the topic that was, which one made again under the name may hold too.
     */
    private fun place(
        consumer: Consumer<String, ByteArray>,
        assigned: HashMap<Int, Reader>,
        placing: List<Reader>,
    ): Boolean {
        if (placing.isEmpty()) {
            return false
        }
        val partitions = placing.map { TopicPartition(topic, it.partition) }
        val placingSet = placing.toSet()
        val hasOtherPlaced = assigned.values.any { it.placed && it !in placingSet }
        val (starts, ends) = try {
            if (hasOtherPlaced) {
                val timeout = placementTimeout.toJavaDuration()
                consumer.beginningOffsets(partitions, timeout) to consumer.endOffsets(partitions, timeout)
            } else {
                consumer.beginningOffsets(partitions) to consumer.endOffsets(partitions)
            }
        } catch (failure: KafkaException) {
            if (KafkaFailures.isTopicGone(failure) || !KafkaFailures.isUnavailable(failure)) {
                throw failure
            }
            logger.warn(
                "Kafka did not tell the offsets of partitions {} of {}; their tails read again, the others read on: {}",
                placing.map { it.partition },
                topic,
                failure.toString(),
            )
            val unavailable = KafkaFailures.translate(failure) as Exception
            fail(consumer, assigned, placing.map { it to unavailable })
            return assigned.isNotEmpty()
        }
        val failed = ArrayList<Pair<Reader, Exception>>()
        placing.forEach { reader ->
            val partition = TopicPartition(topic, reader.partition)
            try {
                val placement = gaps.resolve(
                    topic,
                    reader.partition,
                    reader.currentPosition(),
                    starts.getValue(partition),
                    ends.getValue(partition),
                )
                reader.next = placement.next
                if (placement.gap != null) {
                    reader.first = false
                    reader.leaderEpoch = null
                    reader.pending += placement.gap
                }
                seek(consumer, partition, reader.next, reader.leaderEpoch)
                reader.placed = true
            } catch (gap: SourceGapException) {
                failed += reader to gap
            }
        }
        fail(consumer, assigned, failed)
        return false
    }

    /** Fails only the partitions named in [truncated] whose current offset matches, leaving healthy partitions intact. */
    private fun failTruncated(
        consumer: Consumer<String, ByteArray>,
        assigned: HashMap<Int, Reader>,
        truncated: LogTruncationException,
    ) {
        val divergent = truncated.divergentOffsets()
        val fetchOffsets = truncated.offsetOutOfRangePartitions()
        val failed = truncated.partitions().mapNotNull { tp ->
            val reader = assigned[tp.partition()] ?: return@mapNotNull null
            val failedOffset = fetchOffsets[tp]
            if (failedOffset != null && failedOffset != reader.next) {
                logger.warn(
                    "Ignoring stale LogTruncationException on {} partition {} at offset {} (reader is at {}).",
                    topic,
                    reader.partition,
                    failedOffset,
                    reader.next,
                )
                return@mapNotNull null
            }
            val divergedAt = divergent[tp]?.offset()
            reader to gaps.truncated(topic, reader.partition, reader.next, reader.leaderEpoch, divergedAt)
        }
        fail(consumer, assigned, failed)
    }

    /** Ends each of [failed]'s readers with its failure, alone: it leaves the assignment, the others read on. */
    private fun fail(
        consumer: Consumer<String, ByteArray>,
        assigned: HashMap<Int, Reader>,
        failed: List<Pair<Reader, Exception>>,
    ) {
        if (failed.isEmpty()) {
            return
        }
        failed.forEach { (reader, failure) ->
            assigned.remove(reader.partition, reader)
            synchronized(lock) { readers.remove(reader.partition, reader) }
            reader.channel.close(failure)
        }
        consumer.assign(assigned.keys.map { TopicPartition(topic, it) })
    }

    /**
     * Places the partitions [outOfRange] names again ([place]); false when a join or leave woke the consumer meanwhile,
     * so that the next round assigns and places every partition again, as for any other wakeup,
     * instead of ending the session.
     */
    private fun placeOutOfRange(
        consumer: Consumer<String, ByteArray>,
        assigned: HashMap<Int, Reader>,
        outOfRange: OffsetOutOfRangeException,
    ): Boolean = try {
        place(consumer, assigned, outOfRange.partitions().mapNotNull { assigned[it.partition()] })
        true
    } catch (_: WakeupException) {
        false
    }

    /** Ends [session] when its readers have all failed alone ([place]): nothing is left to poll for. */
    private fun endedEmpty(session: Session): Boolean = synchronized(lock) {
        if (this.session === session && readers.isEmpty() && session.changes.isEmpty()) {
            this.session = null
            true
        } else {
            false
        }
    }

    /**
     * Polls [consumer] for [session], waking to a change only now: none when a change is waiting already, which the
     * next round applies first — unless [force] is true after a failed placement, so queued rejoins cannot starve
     * already-placed partitions (#10713).
     */
    private fun poll(
        consumer: Consumer<String, ByteArray>,
        session: Session,
        force: Boolean = false,
    ): ConsumerRecords<String, ByteArray> {
        if (consumer.assignment().isEmpty()) return ConsumerRecords.empty()
        if (!force) {
            val waiting = synchronized(lock) {
                session.changes.isNotEmpty().also { if (!it) session.polling = true }
            }
            if (waiting) return ConsumerRecords.empty()
        }
        return try {
            consumer.poll(pollTimeout.toJavaDuration())
        } finally {
            if (!force) {
                synchronized(lock) { session.polling = false }
            }
        }
    }

    /**
     * Moves each partition's new records and empty-offset advances ([AdvancedTo]) into its reader's [Reader.pending].
     * A record or advance at a lower leader epoch than one already observed ends that read as a gap ([LeaderEpochs])
     * once what it took before is handed on ([flush]), the record and what follows it not handed on.
     */
    private fun deliver(
        records: ConsumerRecords<String, ByteArray>,
        assigned: Map<Int, Reader>,
    ) {
        deliverRecords(records, assigned)
        deliverAdvances(records.nextOffsets(), assigned)
    }

    private fun deliverRecords(records: ConsumerRecords<String, ByteArray>, assigned: Map<Int, Reader>) {
        for (partition in records.partitions()) {
            val reader = assigned[partition.partition()]?.takeIf { it.ending == null } ?: continue
            for (record in records.records(partition)) {
                if (record.offset() < reader.next) continue
                val recreated = reader.epochs.recreatedAt(record)
                if (recreated != null) {
                    reader.ending = recreated
                    break
                }
                val message = sourceMessageOf(record)
                reader.pending += message
                reader.next = record.offset() + 1
                reader.first = false
                message.leaderEpoch?.let { reader.leaderEpoch = it }
            }
        }
    }

    private fun deliverAdvances(
        nextOffsets: Map<TopicPartition, OffsetAndMetadata>,
        assigned: Map<Int, Reader>,
    ) {
        for ((tp, nextMeta) in nextOffsets) {
            val reader = assigned[tp.partition()] ?: continue
            if (!reader.placed || reader.ending != null) continue
            val advanced = nextMeta.offset()
            if (advanced <= reader.next) continue
            val epoch = nextMeta.leaderEpoch().orElse(null)
            val recreated = reader.epochs.recreatedAt(advanced - 1, epoch)
            if (recreated != null) {
                reader.ending = recreated
                continue
            }
            reader.pending += AdvancedTo.of(advanced, epoch)
            reader.next = advanced
            reader.first = false
            epoch?.let { reader.leaderEpoch = it }
        }
    }

    private fun flushPending(consumer: Consumer<String, ByteArray>, assigned: HashMap<Int, Reader>) {
        if (assigned.values.any { it.pending.isNotEmpty() }) {
            flush(consumer, assigned)
        }
    }

    /**
     * Moves what fits into each channel; pauses the partitions that keep some, resumes the others. A reader that is
     * [Reader.ending] is ended once it holds nothing more, its partition paused until then.
     */
    private fun flush(consumer: Consumer<String, ByteArray>, assigned: HashMap<Int, Reader>) {
        val full = ArrayList<TopicPartition>()
        val free = ArrayList<TopicPartition>()
        val ended = ArrayList<Pair<Reader, Exception>>()
        assigned.values.forEach { reader ->
            while (reader.pending.isNotEmpty() && reader.channel.trySend(reader.pending.first()).isSuccess) {
                reader.pending.removeFirst()
            }
            val ending = reader.ending
            when {
                ending != null && reader.pending.isEmpty() -> ended += reader to ending
                ending != null || reader.pending.isNotEmpty() -> full += TopicPartition(topic, reader.partition)
                else -> free += TopicPartition(topic, reader.partition)
            }
        }
        fail(consumer, assigned, ended)
        consumer.pause(full)
        consumer.resume(free)
    }

    /**
     * Stops the consumer and returns once it is closed: the readers still joined fail, and the session's consumer is
     * woken out of whatever it waits in (a poll, a placement's offsets), so its session ends and closes it at once. A
     * join after that is refused.
     */
    override fun close() {
        val stopping = synchronized(lock) {
            closed = true
            readers.values.forEach { it.channel.close(IllegalStateException("The source of $topic is closed.")) }
            readers.clear()
            session?.also { ending ->
                session = null
                ending.consumer?.wakeup()
            }
        }
        stopping?.let { runBlocking { it.job.join() } }
        scope.cancel()
    }

    private companion object {
        const val DEFAULT_BUFFER = 1_024
        val PLACEMENT_TIMEOUT = 5.seconds
        val logger = LoggerFactory.getLogger(SharedTopicConsumer::class.java)
    }
}

/** Seeks [consumer] on [partition] to [offset], carrying [leaderEpoch] for KIP-320 truncation detection when known. */
internal fun seek(
    consumer: Consumer<String, ByteArray>,
    partition: TopicPartition,
    offset: Long,
    leaderEpoch: Int?,
) {
    if (leaderEpoch != null) {
        consumer.seek(partition, OffsetAndMetadata(offset, Optional.of(leaderEpoch), ""))
    } else {
        consumer.seek(partition, offset)
    }
}
