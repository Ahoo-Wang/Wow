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
import kotlinx.coroutines.withContext
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TopicProducer
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.Producer
import org.apache.kafka.clients.producer.ProducerRecord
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
 * buffer is full, and each key then goes on as its own acknowledgements come, whatever the others wait for. A failure
 * stops its key: its later messages of the call are not sent, while the other keys' go on. [send] returns once every
 * key is done, and throws the failure of the earliest message of the call that failed, Kafka being unreachable or
 * refusing a record for good as the SPI's typed failure ([KafkaFailures]).
 * Messages of distinct keys go at once; a key costs one acknowledged step per message it has after its first, the
 * producer's `linger.ms` (5 ms by default) plus the round trip. Multi-message calls come from both published-stream
 * sinks (`TopicSink`, which batches up to 512 records per call with 4 batches in flight steadily and 8 during
 * catch-up) and a saga's derived commands (`CommandSender.sendAll`); a receipt, a timer's command or a routed command
 * sends one message.
 * A message's partition is the one it names ([TopicMessage.partition]), else its key's (the producer's
 * default partitioner), so the messages of an aggregate keep their order in one partition; the idempotent producer
 * keeps that order through its own retries.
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
     * Checks whether a topic exists on the broker without triggering auto-creation (`AdminClient.describeTopics`),
     * verified once per topic before the first [send] and re-verified if a send fails with
     * [UnknownTopicOrPartitionException] or [TimeoutException]; null skips the check (direct test construction).
     */
    private val topicExists: (suspend (String) -> Boolean)? = null,
) : TopicProducer, AutoCloseable {
    private val verifiedTopics = ConcurrentHashMap.newKeySet<String>()

    override suspend fun send(topic: String, messages: List<TopicMessage>) {
        if (messages.isEmpty()) {
            return
        }
        ensureTopicExists(topic)
        if (messages.size == 1) {
            withContext(dispatcher) { write(topic, messages[0]) }.await()?.let { throw it }
            return
        }
        if (allKeysDistinct(messages)) {
            sendDistinct(topic, messages)
            return
        }
        val keys = messages.withIndex().groupBy { it.value.key }.values
        val firsts = withContext(dispatcher) { keys.map { write(topic, it.first().value) } }
        val failures = coroutineScope {
            keys.zip(firsts) { chain, first -> async { failureOf(topic, chain, first) } }.awaitAll()
        }
        failures.filterNotNull().minByOrNull { it.index }?.let { throw it.value }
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
     * Distinct-key fast path: hands every message to the producer in one [dispatcher] dispatch without grouping or
     * per-key coroutines, waits for every acknowledgement through a single completion barrier, and throws the
     * earliest-index failure if any failed.
     */
    private suspend fun sendDistinct(topic: String, messages: List<TopicMessage>) {
        val remaining = AtomicInteger(messages.size)
        val done = CompletableDeferred<Unit>()
        val earliestFailure = AtomicReference<IndexedFailure?>(null)
        withContext(dispatcher) {
            for (index in messages.indices) {
                writeIntoBatch(topic, messages[index], index, remaining, done, earliestFailure)
            }
        }
        done.await()
        earliestFailure.get()?.let { throw it.failure }
    }

    @Suppress("TooGenericExceptionCaught") // A synchronous producer failure ends this send, as a callback's does.
    private fun writeIntoBatch(
        topic: String,
        message: TopicMessage,
        index: Int,
        remaining: AtomicInteger,
        done: CompletableDeferred<Unit>,
        earliestFailure: AtomicReference<IndexedFailure?>,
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
                    evictIfUncertain(topic, failure)
                    recordEarliestFailure(earliestFailure, index, KafkaFailures.translate(failure))
                }
                if (remaining.decrementAndGet() == 0) {
                    done.complete(Unit)
                }
            }
        } catch (failure: Exception) {
            evictIfUncertain(topic, failure)
            recordEarliestFailure(earliestFailure, index, KafkaFailures.translate(failure))
            if (remaining.decrementAndGet() == 0) {
                done.complete(Unit)
            }
        }
    }

    private fun recordEarliestFailure(
        slot: AtomicReference<IndexedFailure?>,
        index: Int,
        failure: Throwable,
    ) {
        while (true) {
            val current = slot.get()
            if (current != null && current.index <= index) {
                return
            }
            if (slot.compareAndSet(current, IndexedFailure(index, failure))) {
                return
            }
        }
    }

    private class IndexedFailure(val index: Int, val failure: Throwable)

    /**
     * Verifies [topic] exists before the producer ever requests its metadata (which would trigger broker
     * auto-creation when `auto.create.topics.enable=true`). Cached per topic after the first confirmed send.
     */
    private suspend fun ensureTopicExists(topic: String) {
        val check = topicExists ?: return
        if (topic in verifiedTopics) {
            return
        }
        if (!check(topic)) {
            throw TransportUnavailableException(
                "Kafka topic $topic does not exist: a Wow producer never creates topics; " +
                    "create it through its owning service or an operator first.",
            )
        }
        verifiedTopics.add(topic)
    }

    /**
     * The failure of [chain], one key's messages with their places in the call, whose first was handed as [first]: each
     * next one is handed once the previous one was acknowledged, until one fails.
     */
    private suspend fun failureOf(
        topic: String,
        chain: List<IndexedValue<TopicMessage>>,
        first: Deferred<Throwable?>,
    ): IndexedValue<Throwable>? {
        var outcome = first.await()
        var index = chain.first().index
        for (next in chain.drop(1)) {
            if (outcome != null) {
                break
            }
            outcome = withContext(dispatcher) { write(topic, next.value) }.await()
            index = next.index
        }
        return outcome?.let { IndexedValue(index, it) }
    }

    /** Hands [message] to the producer: its outcome is null once the broker acknowledged it, else its failure. */
    @Suppress("TooGenericExceptionCaught") // A synchronous producer failure ends this send, as a callback's does.
    private fun write(topic: String, message: TopicMessage): Deferred<Throwable?> {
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
                    evictIfUncertain(topic, failure)
                    outcome.complete(KafkaFailures.translate(failure))
                } else {
                    outcome.complete(null)
                }
            }
        } catch (failure: Exception) {
            evictIfUncertain(topic, failure)
            outcome.complete(KafkaFailures.translate(failure))
        }
        return outcome
    }

    /** Evicts [topic] from [verifiedTopics] when [failure] may mean the topic was deleted or is absent from metadata. */
    private fun evictIfUncertain(topic: String, failure: Throwable) {
        if (causesOf(failure).any { it is UnknownTopicOrPartitionException || it is TimeoutException }) {
            verifiedTopics.remove(topic)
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
            topicExists: (suspend (String) -> Boolean)? = null,
        ): KafkaTopicProducer = KafkaTopicProducer(
            KafkaProducer<String, ByteArray>(options.producerConfig()),
            topicExists = topicExists,
        )
    }
}
