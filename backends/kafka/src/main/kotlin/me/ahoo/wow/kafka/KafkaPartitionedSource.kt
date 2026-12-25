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

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.Closing
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.transport.PartitionOffsets
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.SourceMessage
import org.apache.kafka.clients.consumer.CloseOptions
import org.apache.kafka.clients.consumer.Consumer
import org.apache.kafka.clients.consumer.ConsumerRecords
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.consumer.OffsetOutOfRangeException
import org.apache.kafka.common.KafkaException
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.errors.InterruptException
import org.apache.kafka.common.errors.WakeupException
import org.apache.kafka.common.utils.Utils
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.toJavaDuration

/**
 * The [PartitionedSource] over Kafka consumers: made by [create] from [KafkaOptions],
 * consumers without a group that commit nothing, since the runtime assigns the partitions and keeps the offsets.
 *
 * - [incarnation], [partitions] and [offsets] (of one or several partitions) ask [admin], whose calls do not wait for
 *   each other and end when they are cancelled: a topic that does not answer holds up no other's. Without an [admin],
 *   [partitions] and [offsets] fall back to one consumer of their own ([consumers] makes it on the first call), one
 *   call at a time, interrupted when the caller is cancelled so the lock is freed at once.
 * - [partitionOf] is the producer's default partitioner: murmur2 of the key over the partition count.
 * - [read] of a partition the source does not read yet joins the topic's shared consumer ([SharedTopicConsumer]): the
 *   tails of every partition of a topic this node owns go through one consumer, assigned those partitions by hand.
 *   A second read of a partition already joined, such as a subscription catching up, and a bounded
 *   read run a consumer of their own for as long as their flow is collected: assigned the one partition, it seeks to
 *   `from` and polls, each blocking call interruptible on cancellation and each poll at most [pollTimeout] on a virtual
 *   thread, emitting what it got; the consumer closes when the flow ends or is cancelled, without waiting for a fetch
 *   still in flight.
 *
 * Either way, an offset before the partition's earliest retained offset is a gap: the read never steps over it
 * silently, but logs an error, counts it in [offsetGaps] and does what [offsetGap] says, by default failing with an
 * [OffsetGapException]. A partition that ends before the read's offset, and a record at a lower leader epoch than the
 * one before it, are another topic of the same name: whatever [offsetGap] says, the read ends, counted and logged the
 * same way ([OffsetGapPolicy]), the shared tail and a read of its own alike ([LeaderEpochs]).
 *
 * Each consumer is named after what it does ([consumers] takes the name, `client.id` with [KafkaOptions]): `metadata`
 * for fallback [partitions] and [offsets] when no [admin] is given, `tail.<topic>` for a topic's shared consumer and
 * `read.<topic>-<partition>` for a read of its own, each with a number unique in the process, so an operator tells
 * them apart in the client's logs and metrics, and the client registers each once.
 *
 * [close] closes the shared consumers and the fallback `metadata` consumer, each before it returns: an in-flight
 * fallback metadata call is woken out of its wait so the consumer closes under its lock once the call ends (in-flight
 * [admin] calls end within `admin.close()`'s bound). The other reads close their own. Every call after [close] is
 * refused, and opens nothing.
 */
@InternalWowApi
class KafkaPartitionedSource(
    private val consumers: (String) -> Consumer<String, ByteArray>,
    private val pollTimeout: Duration = KafkaOptions.DEFAULT_POLL_TIMEOUT,
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
    /** What a read does when its partition does not hold the offset it is to read from. */
    val offsetGap: OffsetGapPolicy = OffsetGapPolicy.FAIL,
    /** The node's observer, told of every offset gap a read meets. */
    observer: Observer = Observer.NONE,
    /**
     * Tells a topic's id (KIP-516), its [incarnation], its [partitions] and how far they reach; without it, the source
     * tells no incarnation, falls back to one metadata consumer for [partitions] and [offsets], and may miss
     * partitions added to a topic whose [offsets] it read.
     */
    private val admin: KafkaTopicAdmin? = null,
) : PartitionedSource, AutoCloseable {

    private val gaps = OffsetGaps(offsetGap, observer)

    /** The offset gaps this source's reads met, each logged as an error: a counter to alert on. */
    val offsetGaps: Long get() = gaps.count

    /** Guards [metadata]: a Kafka consumer is not safe for concurrent use. */
    private val lock = Mutex()

    @Volatile
    private var metadata: Consumer<String, ByteArray>? = null

    /** Guards [shared] and the setting of [closed], so that no shared consumer is made once the source is closed. */
    private val sharing = Any()
    private val shared = HashMap<String, SharedTopicConsumer>()

    /** Whether it was closed ([close]): every call after that is refused. */
    @Volatile
    private var closed = false

    /** The topic's id, which the broker gives each creation of it: another once it is deleted and created again. */
    override suspend fun incarnation(topic: String): String? = admin?.topicId(topic)

    /**
     * The partitions the broker tells of [topic], none for one it does not know. The [admin] is asked: a consumer that
     * read the topic's [offsets] keeps its metadata, and answers with it for as long as it does not refresh it.
     */
    override suspend fun partitions(topic: String): List<Int> {
        check(!closed) { CLOSED }
        if (admin != null) {
            return List(admin.partitions(setOf(topic))[topic] ?: 0) { it }
        }
        return metadata { consumer -> consumer.partitionsFor(topic).map { it.partition() }.sorted() }
    }

    /**
     * The partition the producer's default partitioner puts a message keyed [key] in: murmur2 of the key's UTF-8
     * bytes over the topic's partition count, as [KafkaTopicProducer] sends with no partition of its own.
     */
    override suspend fun partitionOf(topic: String, key: String): Int {
        val count = partitions(topic).size
        check(count > 0) { "Topic $topic has no partitions." }
        return Utils.toPositive(Utils.murmur2(key.toByteArray(Charsets.UTF_8))) % count
    }

    override suspend fun offsets(topic: String, partition: Int): PartitionOffsets {
        check(!closed) { CLOSED }
        if (admin != null) {
            return admin.offsets(topic, listOf(partition)).getValue(partition)
        }
        return metadata { consumer ->
            val target = listOf(TopicPartition(topic, partition))
            // Assigned while it asks: the client takes the reply's offsets for an assigned partition without logging
            // unassigned-partition diagnostics.
            consumer.assign(target)
            val start = consumer.beginningOffsets(target).values.single()
            val end = consumer.endOffsets(target).values.single()
            PartitionOffsets.of(start, end)
        }
    }

    override suspend fun offsets(topic: String, partitions: Collection<Int>): Map<Int, PartitionOffsets> {
        check(!closed) { CLOSED }
        return admin?.offsets(topic, partitions) ?: super.offsets(topic, partitions)
    }

    override fun read(topic: String, partition: Int, from: Long): Flow<SourceMessage> = flow {
        require(from >= 0) { "An offset is never negative." }
        val topicConsumer = synchronized(sharing) {
            check(!closed) { CLOSED }
            shared.getOrPut(topic) {
                SharedTopicConsumer(topic, { consumers(named("tail.$topic")) }, pollTimeout, dispatcher, gaps = gaps)
            }
        }
        val reader = topicConsumer.join(partition, from)
        if (reader == null) {
            emitAll(poll(topic, partition, from, until = null))
            return@flow
        }
        try {
            for (message in reader.channel) {
                emit(message)
            }
        } finally {
            topicConsumer.leave(reader)
        }
    }

    /**
     * Polls a consumer of its own until its position reaches [until], so a partition ending in a gap completes too,
     * and ends as a gap if the partition ends before [until] (at placement or on an empty poll below [until]).
     */
    override fun read(topic: String, partition: Int, from: Long, until: Long): Flow<SourceMessage> =
        if (from >= until) emptyFlow() else poll(topic, partition, from, until)

    private fun poll(topic: String, partition: Int, from: Long, until: Long?): Flow<SourceMessage> = flow {
        require(from >= 0) { "An offset is never negative." }
        check(!closed) { CLOSED }
        val target = TopicPartition(topic, partition)
        withConsumer(topic, partition) { consumer ->
            var next = dispatcher.interruptibly {
                consumer.assign(listOf(target))
                place(consumer, target, from, until)
            }
            val epochs = gaps.epochsOf(topic, partition)
            val timeout = pollTimeout.toJavaDuration()
            var position = next
            while (until == null || position < until) {
                val records = dispatcher.interruptibly {
                    try {
                        consumer.poll(timeout).also { polled ->
                            position = consumer.position(target)
                            if (until != null && polled.isEmpty && position < until) {
                                verifyEnd(consumer, target, until)
                            }
                        }
                    } catch (_: OffsetOutOfRangeException) {
                        // The retention deleted what was still to be read, or the topic was created again, while it
                        // was being read: placed again forward, or ended ([OffsetGaps.resolve]).
                        next = place(consumer, target, next, until)
                        position = next
                        ConsumerRecords.empty<String, ByteArray>()
                    }
                }
                for (record in records) {
                    if (until != null && record.offset() >= until) {
                        return@withConsumer
                    }
                    if (record.offset() >= next) {
                        // Another topic of the same name: ended after what came before, as the shared tail ends it.
                        epochs.recreatedAt(record)?.let { throw it }
                        next = record.offset() + 1
                        emit(sourceMessageOf(record))
                    }
                }
            }
        }
    }

    /**
     * Opens a dedicated consumer for [topic]/[partition] inside the translated try/finally lifecycle, recording it
     * before [withContext] returns so cancellation during resume still closes it.
     */
    private suspend fun <T> withConsumer(
        topic: String,
        partition: Int,
        block: suspend (Consumer<String, ByteArray>) -> T,
    ): T {
        val opened = AtomicReference<Consumer<String, ByteArray>?>(null)
        return try {
            val consumer = withContext(dispatcher) {
                consumers(named("read.$topic-$partition")).also(opened::set)
            }
            block(consumer)
        } catch (failure: KafkaException) {
            throw KafkaFailures.translate(failure)
        } finally {
            opened.get()?.let { consumer ->
                withContext(NonCancellable + dispatcher) { closeAtOnce(consumer) }
            }
        }
    }

    /**
     * Closes [consumer], a read's own, without waiting for the fetch still in flight: with no group to leave and
     * nothing to commit, a close that waits for it only takes the broker's fetch wait (`fetch.max.wait.ms`, half a
     * second by default) once the partition has nothing more to return (#6869).
     */
    private fun closeAtOnce(consumer: Consumer<String, ByteArray>) =
        consumer.close(CloseOptions.timeout(Duration.ZERO.toJavaDuration()))

    /**
     * Seeks [consumer] to [from] in [target], or where [offsetGap] says when the partition does not hold it; a bounded
     * read ([until] non-null) ends as a gap if the partition already ends before [until].
     */
    private fun place(consumer: Consumer<String, ByteArray>, target: TopicPartition, from: Long, until: Long?): Long {
        val start = consumer.beginningOffsets(listOf(target)).values.single()
        val end = consumer.endOffsets(listOf(target)).values.single()
        if (from <= end && until != null && end < until) {
            throw gaps.pastEnd(target.topic(), target.partition(), until, start, end)
        }
        return gaps.resolve(target.topic(), target.partition(), from, start, end).also { consumer.seek(target, it) }
    }

    /** Ends a bounded read as a gap if [target] now ends before [until] (e.g. recreated shorter while reading). */
    private fun verifyEnd(consumer: Consumer<String, ByteArray>, target: TopicPartition, until: Long) {
        val end = consumer.endOffsets(listOf(target)).values.single()
        if (end < until) {
            val start = consumer.beginningOffsets(listOf(target)).values.single()
            throw gaps.pastEnd(target.topic(), target.partition(), until, start, end)
        }
    }

    private suspend fun <T> metadata(call: (Consumer<String, ByteArray>) -> T): T = lock.withLock {
        check(!closed) { CLOSED }
        try {
            dispatcher.interruptibly {
                val consumer = metadata ?: consumers(named("metadata")).also { metadata = it }
                check(!closed) { CLOSED }
                call(consumer)
            }
        } catch (woken: WakeupException) {
            // Only the close wakes this consumer, once the source is closed: the call fails as one after the close.
            throw IllegalStateException(CLOSED, woken)
        } catch (failure: KafkaException) {
            throw KafkaFailures.translate(failure)
        }
    }

    override fun close() {
        val tails = synchronized(sharing) {
            closed = true
            shared.values.toList().also { shared.clear() }
        }
        // Woken, a metadata call in flight ends at once; the consumer then closes under the lock its calls hold.
        val closeables = buildList<AutoCloseable>(tails.size + 2) {
            add(AutoCloseable(::closeMetadata))
            add(AutoCloseable { metadata?.wakeup() })
            addAll(tails)
        }
        Closing.inReverse(closeables)
    }

    /**
     * Closes [metadata] under [lock] even when the closing thread is interrupted while waiting for an in-flight call
     * to finish, restoring the interrupt flag before returning.
     */
    private fun closeMetadata() {
        var interrupted = Thread.interrupted()
        try {
            while (true) {
                try {
                    runBlocking {
                        lock.withLock {
                            val consumer = metadata ?: return@withLock
                            metadata = null
                            consumer.close()
                        }
                    }
                    return
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt()
            }
        }
    }

    @InternalWowApi
    companion object {
        private val made = AtomicLong()

        private const val CLOSED = "The Kafka source is closed."

        /** [role] with a number unique in the process: the client registers its metrics once per client id. */
        private fun named(role: String) = "$role-${made.incrementAndGet()}"

        /** A source whose consumers have [options]' configuration ([KafkaOptions.consumerConfig]). */
        fun create(options: KafkaOptions): KafkaPartitionedSource = create(options, OffsetGapPolicy.FAIL)

        /**
         * A source whose consumers have [options]' configuration, its reads meeting an offset gap as [offsetGap] says
         * and telling [observer] of it, each topic's incarnation the id [admin] reads.
         */
        fun create(
            options: KafkaOptions,
            offsetGap: OffsetGapPolicy,
            observer: Observer = Observer.NONE,
            admin: KafkaTopicAdmin? = null,
        ): KafkaPartitionedSource = KafkaPartitionedSource(
            { clientId -> KafkaConsumer<String, ByteArray>(options.consumerConfig(clientId)) },
            options.pollTimeout,
            VirtualThreads.dispatcher,
            offsetGap,
            observer,
            admin,
        )
    }
}

/**
 * Runs a blocking Kafka client [call] on this dispatcher so coroutine cancellation interrupts the thread and
 * converts Kafka's [InterruptException] into a cancellation inside [runInterruptible]. Converting inside the block
 * prevents coroutines' stack-trace recovery from cloning [InterruptException] (whose constructor re-sets the thread
 * interrupt flag) onto a pooled worker thread.
 */
internal suspend fun <T> CoroutineDispatcher.interruptibly(call: () -> T): T = runInterruptible(this) {
    try {
        call()
    } catch (interrupted: InterruptException) {
        Thread.interrupted()
        throw InterruptedException(interrupted.message).apply { initCause(interrupted) }
    }
}
