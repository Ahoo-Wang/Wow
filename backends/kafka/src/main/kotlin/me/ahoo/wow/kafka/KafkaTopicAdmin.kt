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
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.transport.BoundedOffsets
import me.ahoo.wow.spi.transport.PartitionOffsets
import me.ahoo.wow.spi.transport.TopicAdmin
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.apache.kafka.clients.CommonClientConfigs
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.ListOffsetsOptions
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.admin.OffsetSpec
import org.apache.kafka.common.IsolationLevel
import org.apache.kafka.common.KafkaFuture
import org.apache.kafka.common.Node
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.Uuid
import org.apache.kafka.common.config.ConfigResource
import org.apache.kafka.common.config.TopicConfig
import org.apache.kafka.common.errors.TopicExistsException
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException
import org.slf4j.LoggerFactory
import java.util.Optional
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.toJavaDuration

/**
 * The [TopicAdmin] over a Kafka [admin] client, made by [create] from [KafkaOptions]:
 *
 * - [partitions] describes the topics, a topic the broker does not know left out; it never creates one.
 * - [create] creates the missing topics with [replicationFactor] (the broker's `default.replication.factor` when
 *   null) and the topic [configs] (`retention.ms`, `min.insync.replicas`, ...); a topic that exists already is left
 *   as it is. It then waits, at most [visibleWithin], until every topic can be described, as metadata reaches the
 *   brokers a moment after the controller created it.
 * - [topicId], [offsets] and [offsetsWithin] read, for [KafkaPartitionedSource], a topic's incarnation and how far its
 *   partitions reach.
 * - [durability] reads what a topic's writes survive: its replication factor and its
 *   `min.insync.replicas`, which an `acks=all` producer's acknowledgement rests on.
 *
 * The admin's blocking futures are awaited on virtual threads; Kafka being unreachable, or refusing the node's
 * credentials, fails a call as a [me.ahoo.wow.spi.transport.TransportUnavailableException] ([KafkaFailures]). [close]
 * closes the admin client, waiting at most [closeTimeout] ([KafkaOptions.CLOSE_TIMEOUT]) for its calls in flight; past
 * it, the client fails them, and a warning says so.
 *
 * **Adjacent-minor partition-count invariants**: published state-topic partition counts must remain a power of two
 * dividing `4096` (at least the context's log partition count); command-topic partition counts must equal the context's
 * log partition count and never change over the cluster's lifetime.
 */
@InternalWowApi
class KafkaTopicAdmin(
    private val admin: Admin,
    private val replicationFactor: Short? = null,
    private val configs: Map<String, String> = emptyMap(),
    private val visibleWithin: Duration = DEFAULT_VISIBLE_WITHIN,
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
    private val closeTimeout: Duration = KafkaOptions.CLOSE_TIMEOUT,
) : TopicAdmin, AutoCloseable {

    init {
        require(replicationFactor == null || replicationFactor > 0) { "A topic has at least one replica." }
        require(!isCompacting(configs[TopicConfig.CLEANUP_POLICY_CONFIG])) {
            "A compacting ${TopicConfig.CLEANUP_POLICY_CONFIG} cannot be applied to every topic auto creates."
        }
    }

    override suspend fun partitions(topics: Set<String>): Map<String, Int> {
        if (topics.isEmpty()) {
            return emptyMap()
        }
        return runInterruptible(dispatcher) {
            admin.describeTopics(topics).topicNameValues().mapNotNull { (topic, description) ->
                try {
                    topic to description.get().partitions().size
                } catch (failure: ExecutionException) {
                    if (failure.cause !is UnknownTopicOrPartitionException) {
                        throw KafkaFailures.translate(failure.cause ?: failure)
                    }
                    null
                }
            }.toMap()
        }
    }

    /**
     * How many partitions [topic] has, null when it does not exist: read via `describeTopics`, so the broker never
     * auto-creates it.
     */
    internal suspend fun partitionCount(topic: String): Int? = partitions(setOf(topic))[topic]

    /**
     * Whether any broker in the cluster has `auto.create.topics.enable=true`. Requires `DESCRIBE_CONFIGS` on the
     * cluster; fails as a [me.ahoo.wow.spi.transport.TransportUnavailableException] when unreachable or refused.
     */
    internal suspend fun autoCreateTopicsEnabled(): Boolean = runInterruptible(dispatcher) {
        val nodes = try {
            admin.describeCluster().nodes().get()
        } catch (failure: ExecutionException) {
            throw KafkaFailures.translate(failure.cause ?: failure)
        }
        if (nodes.isEmpty()) {
            return@runInterruptible false
        }
        val resources = nodes.map { ConfigResource(ConfigResource.Type.BROKER, it.idString()) }
        val configs = try {
            admin.describeConfigs(resources).all().get()
        } catch (failure: ExecutionException) {
            throw KafkaFailures.translate(failure.cause ?: failure)
        }
        configs.values.any { config ->
            config.get(AUTO_CREATE_TOPICS_ENABLE)?.value()?.trim().equals("true", ignoreCase = true)
        }
    }

    /**
     * Reads the cluster's Kafka version from `describeFeatures` (`metadata.version`, KIP-778) when present, falling
     * back to a broker's `inter.broker.protocol.version` config for ZooKeeper clusters. Returns null when the cluster
     * answered both and neither names a version; when the features could not be read and the config names none, fails
     * with what the read of the features failed with.
     */
    internal suspend fun brokerVersion(): String? = runInterruptible(dispatcher) {
        var featuresFailure: Throwable? = null
        val fromFeatures = try {
            val metadata = admin.describeFeatures().featureMetadata().get()
            val level = metadata.finalizedFeatures()[KafkaServerVersion.METADATA_VERSION_FEATURE]?.maxVersionLevel()
                ?: metadata.supportedFeatures()[KafkaServerVersion.METADATA_VERSION_FEATURE]?.maxVersion()
            level?.let(KafkaServerVersion::fromMetadataVersionLevel)
        } catch (failure: ExecutionException) {
            log.debug("Kafka describeFeatures did not yield metadata.version; falling back to broker config.", failure)
            featuresFailure = failure.cause ?: failure
            null
        }
        if (fromFeatures != null) {
            return@runInterruptible fromFeatures
        }
        val nodes = try {
            admin.describeCluster().nodes().get()
        } catch (failure: ExecutionException) {
            throw KafkaFailures.translate(failure.cause ?: failure)
        }
        val fromConfig = nodes.firstOrNull()?.let(::interBrokerProtocolVersion)
        if (fromConfig == null) {
            featuresFailure?.let { throw KafkaFailures.translate(it) }
        }
        fromConfig
    }

    /** The `inter.broker.protocol.version` the config of [broker] sets, null when it sets none. */
    private fun interBrokerProtocolVersion(broker: Node): String? {
        val resource = ConfigResource(ConfigResource.Type.BROKER, broker.idString())
        val configs = try {
            admin.describeConfigs(listOf(resource)).all().get()
        } catch (failure: ExecutionException) {
            throw KafkaFailures.translate(failure.cause ?: failure)
        }
        return configs[resource]?.get(KafkaServerVersion.INTER_BROKER_PROTOCOL_VERSION)?.value()?.trim()
            ?.takeIf(String::isNotEmpty)
    }

    /**
     * The id the broker gave [topic] when it was created (KIP-516), another once the topic is deleted and created again;
     * null from a broker that keeps none (the zero id). A topic the broker does not know fails, as a read of it does.
     */
    suspend fun topicId(topic: String): String? = runInterruptible(dispatcher) {
        try {
            admin.describeTopics(setOf(topic)).topicNameValues().getValue(topic).get().topicId()
                .takeUnless { it == Uuid.ZERO_UUID }?.toString()
        } catch (failure: ExecutionException) {
            throw KafkaFailures.translate(failure.cause ?: failure)
        }
    }

    /**
     * What each of [partitions] of [topic] holds now, by partition, at [IsolationLevel.READ_COMMITTED] to match the
     * consumers' isolation: in two requests to each of their leaders, however many there are. No call waits for
     * another's, unlike a consumer's. It waits for every partition, and fails when one cannot be read.
     */
    internal suspend fun offsets(topic: String, partitions: Collection<Int>): Map<Int, PartitionOffsets> {
        if (partitions.isEmpty()) {
            return emptyMap()
        }
        return runInterruptible(dispatcher) {
            val starts = listed(topic, partitions, OffsetSpec.earliest())
            // After the starts, which only grow: never an end before its start.
            val ends = listed(topic, partitions, OffsetSpec.latest())
            starts.mapValues { (partition, start) -> PartitionOffsets.of(start, ends.getValue(partition)) }
        }
    }

    private fun listed(topic: String, partitions: Collection<Int>, spec: OffsetSpec): Map<Int, Long> = try {
        admin.listOffsets(
            partitions.associate { TopicPartition(topic, it) to spec },
            ListOffsetsOptions(IsolationLevel.READ_COMMITTED),
        ).all().get()
            .entries.associate { (partition, listed) -> partition.partition() to listed.offset() }
    } catch (failure: ExecutionException) {
        throw offsetsFailure(topic, failure)
    }

    /**
     * What each of [partitions] of [topic] holds now, as [offsets] reads it, but for those that failed or did not
     * answer within [timeout]: a partition without a leader never answers, and hides none of the others. The starts
     * take at most half of [timeout], so that the ends of the partitions that told theirs have the rest.
     */
    internal suspend fun offsetsWithin(
        topic: String,
        partitions: Collection<Int>,
        timeout: Duration,
    ): BoundedOffsets {
        if (partitions.isEmpty()) {
            return BoundedOffsets(emptyMap())
        }
        val asked = TimeSource.Monotonic.markNow()
        return runInterruptible(dispatcher) {
            val starts = listedWithin(topic, partitions, OffsetSpec.earliest(), asked + timeout / 2)
            if (starts.offsets.isEmpty()) {
                return@runInterruptible BoundedOffsets(emptyMap(), starts.failures)
            }
            // After the starts, which only grow: never an end before its start.
            val ends = listedWithin(topic, starts.offsets.keys, OffsetSpec.latest(), asked + timeout)
            val failures = LinkedHashMap<Int, Exception>(starts.failures)
            ends.failures.forEach { (partition, error) -> failures.putIfAbsent(partition, error) }
            val resolved = LinkedHashMap<Int, PartitionOffsets>(ends.offsets.size)
            ends.offsets.forEach { (partition, end) ->
                val start = starts.offsets.getValue(partition)
                if (end < start) {
                    failures.putIfAbsent(
                        partition,
                        IllegalStateException(
                            "Partition $partition of $topic ended at $end before its start $start.",
                        ),
                    )
                } else {
                    resolved[partition] = PartitionOffsets.of(start, end)
                }
            }
            BoundedOffsets(resolved, failures)
        }
    }

    /** The offsets some partitions told, by partition, and the [failures] of those that failed, by partition. */
    private class ListedOffsets(val offsets: Map<Int, Long>, val failures: Map<Int, Exception>)

    /** The offset [spec] asks for, of each of [partitions] of [topic] that tells it by [deadline]. */
    private fun listedWithin(
        topic: String,
        partitions: Collection<Int>,
        spec: OffsetSpec,
        deadline: TimeSource.Monotonic.ValueTimeMark,
    ): ListedOffsets {
        val requestTimeout = millisLeft(deadline).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        val result = admin.listOffsets(
            partitions.associate { TopicPartition(topic, it) to spec },
            ListOffsetsOptions(IsolationLevel.READ_COMMITTED).timeoutMs(requestTimeout),
        )
        val offsets = LinkedHashMap<Int, Long>()
        val failures = LinkedHashMap<Int, Exception>()
        for (partition in partitions) {
            try {
                answeredBy(result.partitionResult(TopicPartition(topic, partition)), deadline)
                    ?.let { offsets[partition] = it.offset() }
            } catch (refused: ExecutionException) {
                val translated = offsetsFailure(topic, refused)
                // An error of the JVM is no answer of the broker's: it ends the call.
                if (translated !is Exception) throw translated
                failures.putIfAbsent(partition, translated)
            }
        }
        return ListedOffsets(offsets, failures)
    }

    /**
     * What [future] answers by [deadline], null when it does not. Past the deadline an answer already there still
     * counts: the partitions asked together with one that used the time up lose nothing to it.
     */
    private fun <T : Any> answeredBy(future: KafkaFuture<T>, deadline: TimeSource.Monotonic.ValueTimeMark): T? {
        val left = millisLeft(deadline)
        return try {
            when {
                left > 0L -> future.get(left, TimeUnit.MILLISECONDS)
                future.isDone -> future.get()
                else -> null
            }
        } catch (_: TimeoutException) {
            null
        }
    }

    private fun millisLeft(deadline: TimeSource.Monotonic.ValueTimeMark): Long =
        (deadline - TimeSource.Monotonic.markNow()).inWholeMilliseconds

    /** What [failure] of an offsets request of [topic] says: a partition the broker does not know is unavailable. */
    private fun offsetsFailure(topic: String, failure: ExecutionException): Throwable {
        val cause = failure.cause ?: failure
        if (cause is UnknownTopicOrPartitionException) {
            return TransportUnavailableException(
                "Topic $topic or its partition is not available yet; retry later.",
                cause,
            )
        }
        return KafkaFailures.translate(cause)
    }

    override suspend fun create(topics: Map<String, Int>) {
        if (topics.isEmpty()) {
            return
        }
        val requested = topics.map { (topic, partitions) ->
            NewTopic(topic, Optional.of(partitions), Optional.ofNullable(replicationFactor)).configs(configs)
        }
        runInterruptible(dispatcher) {
            admin.createTopics(requested).values().values.forEach { created ->
                try {
                    created.get()
                } catch (failure: ExecutionException) {
                    if (failure.cause !is TopicExistsException) {
                        throw KafkaFailures.translate(failure.cause ?: failure)
                    }
                }
            }
        }
        awaitVisible(topics.keys)
    }

    /**
     * The replication factor and `min.insync.replicas` of each of [topics] the broker knows: what an
     * `acks=all` write to it survives. A topic the broker does not know is left out.
     */
    internal suspend fun durability(topics: Set<String>): Map<String, TopicDurability> {
        if (topics.isEmpty()) {
            return emptyMap()
        }
        return runInterruptible(dispatcher) {
            val replicas = admin.describeTopics(topics).topicNameValues().mapNotNull { (topic, description) ->
                try {
                    topic to description.get().partitions().minOf { it.replicas().size }
                } catch (failure: ExecutionException) {
                    if (failure.cause !is UnknownTopicOrPartitionException) {
                        throw KafkaFailures.translate(failure.cause ?: failure)
                    }
                    null
                }
            }.toMap()
            val resources = replicas.keys.map { ConfigResource(ConfigResource.Type.TOPIC, it) }
            val configs = if (resources.isEmpty()) {
                emptyMap()
            } else {
                try {
                    admin.describeConfigs(resources).all().get()
                } catch (failure: ExecutionException) {
                    throw KafkaFailures.translate(failure.cause ?: failure)
                }
            }
            replicas.mapValues { (topic, factor) ->
                val config = configs[ConfigResource(ConfigResource.Type.TOPIC, topic)]
                val minInsync = config?.get(MIN_INSYNC_REPLICAS)?.value()?.toIntOrNull()
                val compacting = isCompacting(config?.get(TopicConfig.CLEANUP_POLICY_CONFIG)?.value())
                TopicDurability(factor, minInsync ?: 1, compacting)
            }
        }
    }

    /**
     * Reads [TopicDurability] per topic for [topics] so that an authorization refusal on one topic (for example
     * missing `DESCRIBE_CONFIGS` on a receipts topic) never hides durability results for other readable topics in the
     * same batch. Unknown topics are omitted; non-authorization failures still fail the call.
     */
    internal suspend fun durabilityPerTopic(topics: Set<String>): PartialDurability {
        if (topics.isEmpty()) {
            return PartialDurability(emptyMap())
        }
        return runInterruptible(dispatcher) {
            val denied = LinkedHashSet<String>()
            var firstAuthFailure: Throwable? = null
            val replicas = LinkedHashMap<String, Int>()
            admin.describeTopics(topics).topicNameValues().forEach { (topic, description) ->
                val factor = readTopicFuture(topic, denied, { firstAuthFailure = firstAuthFailure ?: it }) {
                    description.get().partitions().minOf { it.replicas().size }
                }
                if (factor != null) {
                    replicas[topic] = factor
                }
            }
            val readable = LinkedHashMap<String, TopicDurability>()
            if (replicas.isNotEmpty()) {
                val resources = replicas.keys.map { ConfigResource(ConfigResource.Type.TOPIC, it) }
                admin.describeConfigs(resources).values().forEach { (resource, future) ->
                    val topic = resource.name()
                    val config = readTopicFuture(topic, denied, { firstAuthFailure = firstAuthFailure ?: it }) {
                        future.get()
                    }
                    if (config != null) {
                        val minInsync = config.get(MIN_INSYNC_REPLICAS)?.value()?.toIntOrNull() ?: 1
                        val compacting = isCompacting(config.get(TopicConfig.CLEANUP_POLICY_CONFIG)?.value())
                        readable[topic] = TopicDurability(replicas.getValue(topic), minInsync, compacting)
                    }
                }
            }
            PartialDurability(readable, denied, firstAuthFailure)
        }
    }

    private inline fun <T> readTopicFuture(
        topic: String,
        denied: MutableSet<String>,
        onAuthFailure: (Throwable) -> Unit,
        read: () -> T,
    ): T? = try {
        read()
    } catch (failure: ExecutionException) {
        val cause = failure.cause ?: failure
        when {
            cause is UnknownTopicOrPartitionException -> null
            causesOf(cause).any(KafkaFailures::isAuthFailure) -> {
                denied += topic
                onAuthFailure(KafkaFailures.translate(cause))
                null
            }
            else -> throw KafkaFailures.translate(cause)
        }
    }

    private suspend fun awaitVisible(topics: Set<String>) {
        val deadline = TimeSource.Monotonic.markNow() + visibleWithin
        while (partitions(topics).keys != topics && deadline.hasNotPassedNow()) {
            delay(VISIBLE_POLL)
        }
    }

    override fun close() {
        val closing = TimeSource.Monotonic.markNow()
        admin.close(closeTimeout.toJavaDuration())
        if (closing.elapsedNow() >= closeTimeout) {
            log.warn(
                "The Kafka admin's close took its whole bound of {}: it failed the calls still in flight.",
                closeTimeout,
            )
        }
    }

    @InternalWowApi
    companion object {
        /** Whether a topic `cleanup.policy` value enables log compaction. */
        internal fun isCompacting(cleanupPolicy: String?): Boolean =
            cleanupPolicy != null && cleanupPolicy.split(',').any {
                it.trim().equals(TopicConfig.CLEANUP_POLICY_COMPACT, ignoreCase = true)
            }

        /** The topic config an `acks=all` write waits for that many replicas by. */
        const val MIN_INSYNC_REPLICAS: String = "min.insync.replicas"

        /** The broker config that auto-creates missing topics on metadata requests. */
        internal const val AUTO_CREATE_TOPICS_ENABLE: String = "auto.create.topics.enable"

        val DEFAULT_VISIBLE_WITHIN: Duration = 30.seconds
        private val log = LoggerFactory.getLogger(KafkaTopicAdmin::class.java)
        private val VISIBLE_POLL = 100.milliseconds

        /**
         * An admin of [options]' bootstrap servers and properties, creating topics with [replicationFactor] and
         * [configs].
         */
        fun create(
            options: KafkaOptions,
            replicationFactor: Short? = null,
            configs: Map<String, String> = emptyMap(),
        ): KafkaTopicAdmin = KafkaTopicAdmin(
            Admin.create(
                buildMap<String, Any> {
                    putAll(options.properties)
                    put(CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG, options.bootstrapServers)
                },
            ),
            replicationFactor,
            configs,
        )
    }
}

/**
 * What a write to a topic survives: its partitions' fewest replicas ([replicationFactor]), the replicas an `acks=all`
 * write waits for ([minInsyncReplicas], the broker's 1 when the topic sets none), and whether the topic enables log
 * compaction ([compacting]). A record acknowledged on a topic is durable once acknowledged only when both replica
 * counts are at least 2: then losing one broker loses no acknowledged write.
 */
@Poko
internal class TopicDurability(
    val replicationFactor: Int,
    val minInsyncReplicas: Int,
    val compacting: Boolean = false,
) {
    /** Whether an acknowledged write survives the loss of one broker. */
    val survivesOneBroker: Boolean get() = replicationFactor >= DURABLE && minInsyncReplicas >= DURABLE

    companion object {
        /** A TopicDurability of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(
            replicationFactor: Int,
            minInsyncReplicas: Int,
            compacting: Boolean = false,
        ): TopicDurability = TopicDurability(
            replicationFactor,
            minInsyncReplicas,
            compacting,
        )

        /** The replication factor and `min.insync.replicas` that "accepted is durable" rests on, at least. */
        const val DURABLE: Int = 2
    }
}

/**
 * Per-topic durability read result for advisory checks: [durability] holds every readable topic, while [denied] names
 * topics whose metadata or configs Kafka refused with an authorization failure ([failure]).
 */
internal class PartialDurability(
    val durability: Map<String, TopicDurability>,
    val denied: Set<String> = emptySet(),
    val failure: Throwable? = null,
)
