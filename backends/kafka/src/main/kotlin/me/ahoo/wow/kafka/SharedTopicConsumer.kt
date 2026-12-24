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
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.spi.transport.SourceMessage
import org.apache.kafka.clients.consumer.CloseOptions
import org.apache.kafka.clients.consumer.Consumer
import org.apache.kafka.clients.consumer.ConsumerRecords
import org.apache.kafka.clients.consumer.OffsetOutOfRangeException
import org.apache.kafka.common.KafkaException
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.errors.WakeupException
import org.slf4j.LoggerFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.toJavaDuration

/**
 * The tails of one [topic] that a node reads, through one consumer (one consumer per node and topic):
 * each partition [join]s with the offset to read from and gets a channel its messages are put in, in offset order.
 *
 * One coroutine owns the consumer, which is not safe for concurrent use: it applies the joins and leaves as a manual
 * `assign()`, seeks each partition that joined, polls, and moves each partition's records into its channel. A join or
 * non-last leave wakes the consumer only while it polls, and the next round applies every change made meanwhile at
 * once so active partitions' placements are not disturbed and partitions joining or leaving as leases settle assign
 * once; the last [leave] wakes the consumer whatever it waits in (just as [close] does), so a hung placement ends
 * immediately and releases the lease hand-over. A partition whose channel is full keeps what did not fit and is paused
 * until it has room, so a slow reader never holds up the others. The coroutine runs while some partition is joined:
 * the last [leave] stops it and closes the consumer. When broker unavailability fails the offset lookups of partitions
 * being placed, only those partitions fail and leave the assignment so already-placed partitions keep reading without
 * re-seeking; transient broker unavailability during polling is retried up to [MAX_TRANSIENT_POLL_FAILURES] times with
 * bounded wakeable backoff before ending the session (#10713). Non-unavailable failures and sustained poll failures
 * close every joined channel with the failure; their readers read again.
 *
 * A partition that no longer holds the offset its reader is to read from, when it joins or later (the retention
 * deleted what a paused partition had yet to read; the consumers reset no offset on their own), is handled by [gaps]'
 * policy: that reader alone fails with an [OffsetGapException], or reads on from the earliest offset retained. A
 * partition that ends before the offset, and a record at a lower leader epoch than the one before it, end that reader
 * alone, whatever the policy, with an [OffsetGapException] or a [RecreatedTopicException]: the topic was created again
 * while it was read ([OffsetGaps.resolve], [LeaderEpochs]), the rule a read of its own applies too.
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
    private val pollRetryBackoff: (Int) -> Duration = ::transientPollBackoff,
) : AutoCloseable {
    private val scope = CoroutineScope(dispatcher + SupervisorJob())

    /** Guards [readers], [session] and each session's changes and consumer. */
    private val lock = Any()
    private val readers = HashMap<Int, Reader>()
    private var session: Session? = null

    /** Whether it was closed ([close]): a join after that is refused. Guarded by `lock`. */
    private var closed = false

    /** One joined partition: the channel its reader takes from, and the records polled that did not fit yet. */
    inner class Reader(val partition: Int, from: Long) {
        val channel = Channel<SourceMessage>(buffer)
        internal val pending = ArrayDeque<SourceMessage>()

        /** The next offset to move into [pending]; what lies before it was taken or is skipped. */
        internal var next: Long = from

        /** Whether the consumer was sought to [next] since the partition joined: assigned again, it keeps its place. */
        internal var placed = false

        /** The leader epochs of the records moved into [pending]: a lower one is of another topic ([deliver]). */
        internal val epochs = gaps.epochsOf(topic, partition)

        /** Why the read ends once what [pending] holds is handed on: a record of another incarnation was met. */
        internal var ending: Exception? = null

        @Volatile
        internal var left = false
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

        /** Completed when the last reader leaves or the source closes, waking any transient poll retry wait. */
        val stopped = CompletableDeferred<Unit>()

        /** Wakes the consumer when it polls, so that the change just made is applied; called under `lock`. */
        fun wake() {
            if (polling) consumer?.wakeup()
        }
        lateinit var job: Job
    }

    /** Joins [partition] from offset [from]; null when it is joined already, so its reader needs a consumer of its own. */
    fun join(partition: Int, from: Long): Reader? = synchronized(lock) {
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
            current.stopped.complete(Unit)
            current.consumer?.wakeup()
            current.job
        }
        withContext(NonCancellable) { stopping.join() }
    }

    /**
     * Polls for [session] until it ends. Whatever fails, making the consumer included (a bootstrap address that does
     * not resolve yet), ends the session: every joined reader fails with it and reads again, which joins
     * a new session with a new consumer.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever the consumer throws ends every read, which reads again.
    private suspend fun run(session: Session) {
        var consumer: Consumer<String, ByteArray>? = null
        try {
            consumer = consumers()
            synchronized(lock) { session.consumer = consumer }
            loop(session, consumer)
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

    /** Polls [consumer] for [session] until the session ends or an unrecoverable/sustained failure escapes. */
    private suspend fun loop(session: Session, consumer: Consumer<String, ByteArray>) {
        val assigned = HashMap<Int, Reader>()
        // Whether the assignment is to be applied again: a wakeup interrupted it.
        var reassigning = false
        var pollFailures = 0
        while (true) {
            val changed = takeChanges(session) ?: return
            try {
                if (changed.isNotEmpty() || reassigning) {
                    reassigning = true
                    reassign(consumer, assigned, changed)
                    reassigning = false
                }
                val polled = poll(consumer, session)
                if (polled != null) {
                    pollFailures = 0
                    deliver(polled, assigned)
                }
                flush(consumer, assigned)
            } catch (_: WakeupException) {
                // Another join or leave woke the consumer: the next round applies it.
            } catch (outOfRange: OffsetOutOfRangeException) {
                pollFailures = 0
                if (!placeOutOfRange(consumer, assigned, outOfRange)) {
                    reassigning = true
                }
            } catch (failure: KafkaException) {
                pollFailures = handleTransientPollFailure(session, consumer, assigned, pollFailures, failure)
            }
            if (endedEmpty(session)) {
                return
            }
        }
    }

    private fun takeChanges(session: Session): List<Reader>? = synchronized(lock) {
        if (this.session !== session) {
            null
        } else {
            session.changes.toList().also { session.changes.clear() }
        }
    }

    /**
     * Retries transient broker unavailability during polling up to [MAX_TRANSIENT_POLL_FAILURES] times with wakeable
     * backoff while still flushing buffered records; rethrows non-unavailable errors and sustained failures (#10713).
     */
    private suspend fun handleTransientPollFailure(
        session: Session,
        consumer: Consumer<String, ByteArray>,
        assigned: HashMap<Int, Reader>,
        previousFailures: Int,
        failure: KafkaException,
    ): Int {
        val attempt = previousFailures + 1
        if (!KafkaFailures.isUnavailable(failure) || attempt > MAX_TRANSIENT_POLL_FAILURES) {
            throw failure
        }
        logTransientPollFailure(attempt, failure)
        flush(consumer, assigned)
        if (!endedEmpty(session)) {
            withTimeoutOrNull(pollRetryBackoff(attempt)) { session.stopped.await() }
        }
        return attempt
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
     * one to where it was ([place]).
     */
    private fun reassign(consumer: Consumer<String, ByteArray>, assigned: HashMap<Int, Reader>, changed: List<Reader>) {
        changed.forEach { reader ->
            if (reader.left) {
                assigned.remove(reader.partition, reader)
            } else {
                assigned[reader.partition] = reader
            }
        }
        consumer.assign(assigned.keys.map { TopicPartition(topic, it) })
        // A partition kept in the assignment keeps its position: only those that joined are sought.
        place(consumer, assigned, assigned.values.filterNot { it.placed })
    }

    /**
     * Seeks each of [placing] to its next offset, when its partition holds it; otherwise [gaps] decides
     * ([OffsetGaps.resolve]): the reader reads on from the earliest offset retained, or fails alone and leaves the
     * assignment, as it does whatever the policy when the partition ends before its offset. When broker unavailability
     * fails the offset lookup itself, only [placing] fail and leave the assignment so already-placed partitions read
     * on without re-seeking (#10713).
     */
    private fun place(consumer: Consumer<String, ByteArray>, assigned: HashMap<Int, Reader>, placing: List<Reader>) {
        if (placing.isEmpty()) {
            return
        }
        val partitions = placing.map { TopicPartition(topic, it.partition) }
        val (starts, ends) = try {
            consumer.beginningOffsets(partitions) to consumer.endOffsets(partitions)
        } catch (failure: KafkaException) {
            if (!KafkaFailures.isUnavailable(failure)) {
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
            return
        }
        val failed = ArrayList<Pair<Reader, Exception>>()
        placing.forEach { reader ->
            val partition = TopicPartition(topic, reader.partition)
            try {
                reader.next = gaps.resolve(
                    topic,
                    reader.partition,
                    reader.next,
                    starts.getValue(partition),
                    ends.getValue(partition),
                )
                consumer.seek(partition, reader.next)
                reader.placed = true
            } catch (gap: OffsetGapException) {
                failed += reader to gap
            }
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
     * Polls [consumer] for [session], waking to a change only now: returns null without polling when nothing is
     * assigned or a change is waiting already, which the next round applies first.
     */
    private fun poll(consumer: Consumer<String, ByteArray>, session: Session): ConsumerRecords<String, ByteArray>? {
        if (consumer.assignment().isEmpty()) return null
        val waiting = synchronized(lock) {
            session.changes.isNotEmpty().also { if (!it) session.polling = true }
        }
        if (waiting) return null
        return try {
            consumer.poll(pollTimeout.toJavaDuration())
        } finally {
            synchronized(lock) { session.polling = false }
        }
    }

    private fun logTransientPollFailure(attempt: Int, failure: KafkaException) {
        if (attempt == 1) {
            logger.warn(
                "The consumer of {} hit a transient poll error (attempt {}/{}); keeping joined partitions and " +
                    "retrying: {}",
                topic,
                attempt,
                MAX_TRANSIENT_POLL_FAILURES,
                failure.toString(),
            )
        } else {
            logger.debug(
                "The consumer of {} hit a transient poll error (attempt {}/{}); retrying: {}",
                topic,
                attempt,
                MAX_TRANSIENT_POLL_FAILURES,
                failure.toString(),
            )
        }
    }

    /**
     * Moves each partition's new records into its reader's [Reader.pending]. A record at a lower leader epoch than the
     * one its reader took before it ends that read as a gap ([LeaderEpochs]) once what it took before is handed on
     * ([flush]), the record and what follows it not handed on: the topic was created again while it was read, and the
     * new partition already held the read's offset.
     */
    private fun deliver(records: ConsumerRecords<String, ByteArray>, assigned: Map<Int, Reader>) {
        for (partition in records.partitions()) {
            val reader = assigned[partition.partition()]?.takeIf { it.ending == null } ?: continue
            for (record in records.records(partition)) {
                if (record.offset() >= reader.next) {
                    val recreated = reader.epochs.recreatedAt(record)
                    if (recreated != null) {
                        reader.ending = recreated
                        break
                    }
                    reader.pending += sourceMessageOf(record)
                    reader.next = record.offset() + 1
                }
            }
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
                ending.stopped.complete(Unit)
                ending.consumer?.wakeup()
            }
        }
        stopping?.let { runBlocking { it.job.join() } }
        scope.cancel()
    }

    private companion object {
        const val DEFAULT_BUFFER = 1_024
        const val MAX_TRANSIENT_POLL_FAILURES = 4
        val INITIAL_POLL_RETRY_BACKOFF = 100.milliseconds
        val logger = LoggerFactory.getLogger(SharedTopicConsumer::class.java)

        fun transientPollBackoff(attempt: Int): Duration =
            INITIAL_POLL_RETRY_BACKOFF * (1 shl (attempt - 1))
    }
}
