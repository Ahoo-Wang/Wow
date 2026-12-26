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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.spi.config.shownAddress
import org.apache.kafka.clients.CommonClientConfigs
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.common.serialization.ByteArrayDeserializer
import org.apache.kafka.common.serialization.ByteArraySerializer
import org.apache.kafka.common.serialization.StringDeserializer
import org.apache.kafka.common.serialization.StringSerializer
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * How Wow reaches Kafka (`kafka-clients` only): the [bootstrapServers], and [properties] passed to
 * every producer and consumer as they are (security, client id, timeouts, batching, ...).
 *
 * A few settings are Wow's and win over [properties], since the transport's guarantees rest on them:
 * - the producer is idempotent with `acks=all` ([producerConfig]): an acknowledged message is on every in-sync
 *   replica, and a retry within the producer writes no duplicate;
 * - a consumer has no group, uses the classic consumer protocol (`group.protocol=classic`, stripping `group.id` and
 *   `group.remote.assignor` so `wakeup()` interrupts placement offsets too), and commits nothing ([consumerConfig]):
 *   the runtime assigns partitions by its leases and keeps the offsets in its checkpoint store; it resets no offset on
 *   its own (`auto.offset.reset=none`): a read whose offset is no longer retained is an offset gap, which the source
 *   handles by its [me.ahoo.wow.spi.transport.OffsetGapPolicy];
 *   asking about a topic never creates it (`allow.auto.create.topics=false`), so a topic is made only by its owner,
 *   by an operator or by `wow.kafka.ddl=auto`, with the partitions it needs;
 *   it reads only committed records (`isolation.level=read_committed`), so aborted transactions of foreign
 *   transactional producers are ignored;
 * - keys are strings, values bytes; custom partitioners (`partitioner.class`), ignoring keys
 *   (`partitioner.ignore.keys=true`) and `transactional.id` are refused because they break the transport's placement
 *   and producer guarantees.
 *
 * [pollTimeout] bounds one poll of a source's read (a cancelled dedicated read also interrupts its blocking calls
 * immediately). [metadataMaxAge] is the
 * consumers' `metadata.max.age.ms` unless [properties] set it: the longest before a consumer sees partitions added to
 * a topic it reads, 30 seconds instead of Kafka's 5 minutes. Producers default `batch.size` to [DEFAULT_BATCH_SIZE]
 * (64 KiB instead of Kafka's 16 KiB) unless [properties] set it, so batched sink writes pack cleanly into broker
 * partition batches.
 *
 * Internal to Wow, as the transport's other parts are: [KafkaTransportProvider] builds it from the host's
 * configuration, and an application configures `wow.kafka.*` instead.
 */
@InternalWowApi
@Poko
class KafkaOptions(
    val bootstrapServers: String,
    val properties: Map<String, String> = emptyMap(),
    val pollTimeout: Duration = DEFAULT_POLL_TIMEOUT,
    val metadataMaxAge: Duration = DEFAULT_METADATA_MAX_AGE,
) {
    init {
        require(bootstrapServers.isNotBlank()) { "Kafka needs its bootstrap servers." }
        require(pollTimeout.isPositive()) { "The poll timeout is positive." }
        require(metadataMaxAge.isPositive()) { "The metadata's maximum age is positive." }
        require(ProducerConfig.PARTITIONER_CLASS_CONFIG !in properties) {
            "A custom ${ProducerConfig.PARTITIONER_CLASS_CONFIG} is not allowed: " +
                "Wow names every record's partition explicitly by its log's partitioner."
        }
        require(!ignoresKeys(properties)) {
            "${ProducerConfig.PARTITIONER_IGNORE_KEYS_CONFIG} cannot be enabled: " +
                "Wow names every record's partition explicitly by its log's partitioner."
        }
        require(ProducerConfig.TRANSACTIONAL_ID_CONFIG !in properties) {
            "${ProducerConfig.TRANSACTIONAL_ID_CONFIG} is not allowed: " +
                "Wow's producer does not run Kafka transactions."
        }
    }

    /** The configuration of a producer. */
    fun producerConfig(): Map<String, Any> = buildMap {
        put(ProducerConfig.BATCH_SIZE_CONFIG, DEFAULT_BATCH_SIZE)
        putAll(properties)
        put(CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers)
        put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true)
        put(ProducerConfig.ACKS_CONFIG, "all")
        put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer::class.java)
        put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer::class.java)
    }

    /**
     * The configuration of a consumer, named [clientId] (`client.id`) when given: after the `client.id` of [properties]
     * when that is set, so an operator's prefix stays, else after `wow`.
     */
    @JvmOverloads
    fun consumerConfig(clientId: String? = null): Map<String, Any> = buildMap {
        put(CommonClientConfigs.METADATA_MAX_AGE_CONFIG, metadataMaxAge.inWholeMilliseconds)
        putAll(properties)
        remove(ConsumerConfig.GROUP_ID_CONFIG)
        remove(ConsumerConfig.GROUP_REMOTE_ASSIGNOR_CONFIG)
        put(ConsumerConfig.GROUP_PROTOCOL_CONFIG, CLASSIC_PROTOCOL)
        put(CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers)
        put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false)
        put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "none")
        put(ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG, false)
        put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, READ_COMMITTED)
        put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer::class.java)
        put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer::class.java)
        if (clientId != null) {
            val prefix = properties[CommonClientConfigs.CLIENT_ID_CONFIG] ?: "wow"
            put(CommonClientConfigs.CLIENT_ID_CONFIG, "$prefix.$clientId")
        }
    }

    override fun toString(): String =
        "KafkaOptions(bootstrapServers=${shownAddress(bootstrapServers) ?: "(not shown)"}, " +
            "properties=${properties.keys}, pollTimeout=$pollTimeout, metadataMaxAge=$metadataMaxAge)"

    @InternalWowApi
    companion object {
        internal const val READ_COMMITTED: String = "read_committed"
        internal const val CLASSIC_PROTOCOL: String = "classic"

        internal fun ignoresKeys(properties: Map<String, String>): Boolean =
            properties[ProducerConfig.PARTITIONER_IGNORE_KEYS_CONFIG]
                ?.let { !it.trim().equals("false", ignoreCase = true) }
                ?: false

        const val DEFAULT_BATCH_SIZE: Int = 65_536
        val DEFAULT_POLL_TIMEOUT: Duration = 200.milliseconds
        val DEFAULT_METADATA_MAX_AGE: Duration = 30.seconds

        /**
         * How long the transport's producer and its admin each wait, when closed, for what they still have in flight;
         * past it, the client fails what is left. The transport closes once the node has stopped, so every sender is
         * done: a send it no longer waits for was never acknowledged to it, and a caller moves its checkpoint only once
         * its send returns ([me.ahoo.wow.spi.transport.TopicProducer]), so it sends that message again. Unbounded,
         * the closes wait for a broker that does not answer as long as `delivery.timeout.ms` (two minutes by default)
         * and `default.api.timeout.ms` (one), inside Spring's destroy phase, which
         * `spring.lifecycle.timeout-per-shutdown-phase` does not bound: five seconds lets a reachable broker take
         * every acknowledgement in flight, and a node shut down during an outage stop at once.
         */
        internal val CLOSE_TIMEOUT: Duration = 5.seconds
    }
}
