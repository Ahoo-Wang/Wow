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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TopicProducer
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.Producer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.errors.InterruptException
import org.apache.kafka.common.errors.TimeoutException
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.TimeSource
import kotlin.time.toJavaDuration

/**
 * The [TopicProducer] over a Kafka [producer]: made by [create] from [KafkaOptions], an
 * idempotent producer with `acks=all` and a 64 KiB default `batch.size` ([KafkaOptions.DEFAULT_BATCH_SIZE]).
 *
 * [send] hands each key's messages to the broker one at a time (#6782): a key's next message goes only once its
 * previous one was acknowledged, so a message Kafka refuses for good is never overtaken by its key's later ones,
 * which neither the idempotent producer nor `max.in.flight` keeps from being written after a refusal. When every
 * message in a call carries a distinct key ([allKeysDistinct]), [sendDistinct] dispatches the whole batch in one
 * virtual-thread handoff without grouping or per-key coroutines; otherwise the first message of every key is handed
 * at once, in the call's order, on a virtual thread since a send may block while the producer fetches metadata or its
 * buffer is full, and each key then goes on as its own acknowledgements come, whatever the others wait for. Blocking
 * hand-offs run inside [interruptibly] so coroutine cancellation interrupts `producer.send` immediately instead of
 * waiting out `max.block.ms` per record. A record refusal stops its key while the other keys go on; an unavailable or
 * auth failure stops submitting further records in the batch so an unreachable broker fails after one timeout rather
 * than one per message. [send] returns once every submitted record is settled, and throws an unavailable failure over
 * any per-record refusal (else the earliest-index failure), translated as the SPI's typed failure ([KafkaFailures]).
 * Messages of distinct keys go at once; a key costs one acknowledged step per message it has after its first, the
 * producer's `linger.ms` (5 ms by default) plus the round trip. Multi-message calls come from both published-stream
 * sinks (`TopicSink`, which batches up to 512 records per call with 4 batches in flight steadily and 8 during
 * catch-up) and a saga's derived commands (`CommandSender.sendAll`); a receipt, a timer's command or a routed command
 * sends one message.
 * A message goes to the partition it names ([TopicMessage.partition]), never to one the client's partitioner picks, so
 * the messages of an aggregate keep their order in one partition; the idempotent producer keeps that order through its
 * own retries. A send naming a partition the topic lacks fails at once, writing nothing ([requirePartitions]).
 *
 * [close] flushes what is in flight and closes the producer, waiting at most [closeTimeout]
 * ([KafkaOptions.CLOSE_TIMEOUT]); past it, the producer fails the records it has not delivered, and a warning says so.
 * Their senders had not had them acknowledged, so they send them again.
 */
@InternalWowApi
class KafkaTopicProducer(
    private val producer: Producer<String, ByteArray>,
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
    private val closeTimeout: Duration = KafkaOptions.CLOSE_TIMEOUT,
    /**
     * How many partitions a topic has on the broker, null when it does not exist, read without triggering
     * auto-creation (`AdminClient.describeTopics`): once per topic before the first [send], again when a message names
     * a partition past the count, and after a send that failed with [UnknownTopicOrPartitionException],
     * [TimeoutException], or [InterruptException]; null skips the check (direct test construction).
     */
    private val partitionCount: (suspend (String) -> Int?)? = null,
) : TopicProducer, AutoCloseable {
    /** The partitions each topic had when it was last described. */
    private val partitionCounts = ConcurrentHashMap<String, Int>()

    override suspend fun send(topic: String, messages: List<TopicMessage>) {
        if (messages.isEmpty()) {
            return
        }
        requirePartitions(topic, messages)
        if (messages.size == 1) {
            dispatcher.interruptibly { write(topic, messages[0], 0, null) }.await()?.let { throw it }
            return
        }
        if (allKeysDistinct(messages)) {
            sendDistinct(topic, messages)
            return
        }
        val keys = messages.withIndex().groupBy { it.value.key }.values
        val batch = BatchFailure()
        val firsts = dispatcher.interruptibly {
            val handed = ArrayList<Deferred<Throwable?>>(keys.size)
            for (chain in keys) {
                if (batch.stopped) {
                    break
                }
                checkNotInterrupted()
                val head = chain.first()
                handed += write(topic, head.value, head.index, batch)
            }
            handed
        }
        coroutineScope {
            keys.zip(firsts) { chain, first -> async { followChain(topic, chain, first, batch) } }.awaitAll()
        }
        batch.failure()?.let { throw it }
    }

    /** Whether no key appears more than once in [messages] (at least two messages). */
    private fun allKeysDistinct(messages: List<TopicMessage>): Boolean {
        if (messages.size == 2) {
            return messages[0].key != messages[1].key
        }
        val seen = HashSet.newHashSet<String>(messages.size)
        for (message in messages) {
            if (!seen.add(message.key)) {
                return false
            }
        }
        return true
    }

    /**
     * Distinct-key fast path: hands every message to the producer in one interruptible [dispatcher] dispatch without
     * grouping or per-key coroutines, stops submitting once an unavailable or auth failure is observed, waits for every
     * submitted acknowledgement through a single completion barrier, and throws the winning failure if any failed.
     */
    private suspend fun sendDistinct(topic: String, messages: List<TopicMessage>) {
        // Guard token (+1) keeps the barrier open until the dispatch loop exits, even if stopped early.
        val remaining = AtomicInteger(1)
        val done = CompletableDeferred<Unit>()
        val batch = BatchFailure()
        dispatcher.interruptibly {
            try {
                for (index in messages.indices) {
                    if (batch.stopped) {
                        break
                    }
                    checkNotInterrupted()
                    remaining.incrementAndGet()
                    writeIntoBatch(topic, messages[index], index, remaining, done, batch)
                }
            } finally {
                if (remaining.decrementAndGet() == 0) {
                    done.complete(Unit)
                }
            }
        }
        done.await()
        batch.failure()?.let { throw it }
    }

    @Suppress("TooGenericExceptionCaught") // A synchronous producer failure ends this send, as a callback's does.
    private fun writeIntoBatch(
        topic: String,
        message: TopicMessage,
        index: Int,
        remaining: AtomicInteger,
        done: CompletableDeferred<Unit>,
        batch: BatchFailure,
    ) {
        val record = ProducerRecord(
            topic,
            message.partition,
            message.key,
            message.value,
            KafkaHeaders.of(message.headers),
        )
        try {
            producer.send(record) { _, failure ->
                if (failure != null) {
                    batch.record(index, translateFailure(topic, failure))
                }
                if (remaining.decrementAndGet() == 0) {
                    done.complete(Unit)
                }
            }
        } catch (interrupted: InterruptException) {
            partitionCounts.remove(topic)
            // Guard token (+1) is still held by sendDistinct's finally, so remaining cannot reach 0 here.
            remaining.decrementAndGet()
            throw interrupted
        } catch (failure: Exception) {
            batch.record(index, translateFailure(topic, failure))
            if (remaining.decrementAndGet() == 0) {
                done.complete(Unit)
            }
        }
    }

    /**
     * Tracks the winning failure of a multi-message send: any [TransportUnavailableException] (which stops submitting
     * further records in the batch) outranks per-record refusals so callers never fall back to per-record retries
     * against an unreachable broker; ties break by earliest message index.
     */
    private class BatchFailure {
        private val winner = AtomicReference<IndexedFailure?>(null)

        val stopped: Boolean get() = winner.get()?.failure is TransportUnavailableException

        fun record(index: Int, failure: Throwable) {
            val candidate = IndexedFailure(index, failure)
            while (true) {
                val current = winner.get()
                if (current != null && !outranks(candidate, current)) {
                    return
                }
                if (winner.compareAndSet(current, candidate)) {
                    return
                }
            }
        }

        fun failure(): Throwable? = winner.get()?.failure

        private fun outranks(candidate: IndexedFailure, current: IndexedFailure): Boolean {
            val candidateUnavailable = candidate.failure is TransportUnavailableException
            val currentUnavailable = current.failure is TransportUnavailableException
            return if (candidateUnavailable != currentUnavailable) {
                candidateUnavailable
            } else {
                candidate.index < current.index
            }
        }
    }

    private class IndexedFailure(val index: Int, val failure: Throwable)

    /**
     * Fails unless [topic] exists and has every partition [messages] name, before the producer ever requests its
     * metadata: that would trigger broker auto-creation (`auto.create.topics.enable=true`), and wait `max.block.ms`
     * for a partition the topic lacks. The count is cached per topic; a partition past it has the topic described once
     * more, since it may have gained partitions.
     */
    private suspend fun requirePartitions(topic: String, messages: List<TopicMessage>) {
        val describe = partitionCount ?: return
        var highest = 0
        for (message in messages) {
            highest = maxOf(highest, message.partition)
        }
        val cached = partitionCounts[topic]
        if (cached != null && highest < cached) {
            return
        }
        val count = describe(topic)
        if (count == null) {
            partitionCounts.remove(topic)
            throw TransportUnavailableException(
                "Kafka topic $topic does not exist: a Wow producer never creates topics; " +
                    "create it through its owning service or an operator first.",
            )
        }
        partitionCounts[topic] = count
        if (highest >= count) {
            throw TransportUnavailableException(
                "Kafka topic $topic has $count partitions, so no partition $highest, which a message names: give it " +
                    "at least as many partitions as the log its messages are placed by.",
            )
        }
    }

    /**
     * Advances [chain], one key's messages with their places in the call, whose first was handed as [first]: each next
     * message is handed once the previous one was acknowledged, until one fails or [batch] stops on an unavailable
     * failure.
     */
    private suspend fun followChain(
        topic: String,
        chain: List<IndexedValue<TopicMessage>>,
        first: Deferred<Throwable?>,
        batch: BatchFailure,
    ) {
        var outcome = first.await()
        for (next in chain.drop(1)) {
            if (outcome != null || batch.stopped) {
                break
            }
            outcome = dispatcher.interruptibly { write(topic, next.value, next.index, batch) }.await()
        }
    }

    /** Hands [message] to the producer: its outcome is null once the broker acknowledged it, else its failure. */
    @Suppress("TooGenericExceptionCaught") // A synchronous producer failure ends this send, as a callback's does.
    private fun write(
        topic: String,
        message: TopicMessage,
        index: Int,
        batch: BatchFailure?,
    ): Deferred<Throwable?> {
        val outcome = CompletableDeferred<Throwable?>()
        val record = ProducerRecord(
            topic,
            message.partition,
            message.key,
            message.value,
            KafkaHeaders.of(message.headers),
        )
        try {
            producer.send(record) { _, failure ->
                if (failure != null) {
                    val translated = translateFailure(topic, failure)
                    batch?.record(index, translated)
                    outcome.complete(translated)
                } else {
                    outcome.complete(null)
                }
            }
        } catch (interrupted: InterruptException) {
            partitionCounts.remove(topic)
            throw interrupted
        } catch (failure: Exception) {
            val translated = translateFailure(topic, failure)
            batch?.record(index, translated)
            outcome.complete(translated)
        }
        return outcome
    }

    private fun checkNotInterrupted() {
        if (Thread.interrupted()) {
            throw InterruptedException()
        }
    }

    private fun translateFailure(topic: String, failure: Throwable): Throwable {
        evictIfUncertain(topic, failure)
        return KafkaFailures.translate(failure)
    }

    /** Evicts [topic] from [partitionCounts] when [failure] may mean the topic was deleted or is absent from metadata. */
    private fun evictIfUncertain(topic: String, failure: Throwable) {
        if (causesOf(failure).any { it is UnknownTopicOrPartitionException || it is TimeoutException }) {
            partitionCounts.remove(topic)
        }
    }

    override fun close() {
        val closing = TimeSource.Monotonic.markNow()
        producer.close(closeTimeout.toJavaDuration())
        if (closing.elapsedNow() >= closeTimeout) {
            log.warn(
                "The Kafka producer's close took its whole bound of {}: it failed the records it had not delivered, " +
                    "which their senders send again.",
                closeTimeout,
            )
        }
    }

    @InternalWowApi
    companion object {
        private val log = LoggerFactory.getLogger(KafkaTopicProducer::class.java)

        /** A producer of [options]' configuration ([KafkaOptions.producerConfig]). */
        fun create(
            options: KafkaOptions,
            partitionCount: (suspend (String) -> Int?)? = null,
        ): KafkaTopicProducer = KafkaTopicProducer(
            KafkaProducer<String, ByteArray>(options.producerConfig()),
            partitionCount = partitionCount,
        )
    }
}
