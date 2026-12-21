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

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.Closing
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.config.ProviderOption
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.config.configCheck
import me.ahoo.wow.spi.config.shownAddress
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.transport.TopicTransport
import me.ahoo.wow.spi.transport.TopicTransportOptions
import me.ahoo.wow.spi.transport.TransportConfig
import me.ahoo.wow.spi.transport.TransportProvider
import org.apache.kafka.clients.CommonClientConfigs
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.common.KafkaException
import org.apache.kafka.common.config.ConfigException
import org.apache.kafka.common.config.TopicConfig
import org.slf4j.LoggerFactory
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The Kafka transport, type `kafka`: available once `bootstrap-servers` is set.
 * Its settings, relative to its configuration (`wow.kafka.*`), are its [options]:
 *
 * - `bootstrap-servers`, `properties.*` (passed to every client as they are) and `poll-timeout`, with the topic
 *   transports' `topics.partition-refresh-interval` as the clients' metadata age: [KafkaOptions];
 * - `offset-gap`: what a read does with an offset its partition no longer holds ([OffsetGapPolicy], `fail` by default);
 * - `topics.replication-factor`, `topics.min-insync-replicas`, `topics.allow-single-replica` and `topics.configs.*`:
 *   what the topics it creates get, and whether production startup allows single-replica command topics.
 *
 * The producer is idempotent with `acks=all`; the source reads with no consumer group ([KafkaPartitionedSource]).
 * Outside development ([TransportConfig.development]), startup refuses a configuration or existing command topic that
 * does not survive the loss of one broker unless `topics.allow-single-replica` is set to `true` (which logs warnings
 * instead), and [TopicTransport.warnings] warns about brokers running with `auto.create.topics.enable=true`.
 */
class KafkaTransportProvider : TransportProvider {
    override val type: String = TYPE

    override val requirement: String = "bootstrap-servers, the Kafka brokers"

    override val options: List<ProviderOption<*>> = listOf(
        BOOTSTRAP_SERVERS,
        PROPERTIES,
        POLL_TIMEOUT,
        OFFSET_GAP,
        REPLICATION_FACTOR,
        MIN_INSYNC_REPLICAS,
        ALLOW_SINGLE_REPLICA,
        TOPIC_CONFIGS,
    )

    override fun available(config: TransportConfig): Boolean = config.settings.option(BOOTSTRAP_SERVERS) != null

    /**
     * The transport of [config]: its producer and admin built now, its consumers as its subscriptions read. A node
     * whose bootstrap names do not resolve cannot build them, and does not start: that is reported as what it is
     * ([unresolved]), the bootstrap hosts and the setting they come from, not as a client that failed to construct.
     */
    override fun open(config: TransportConfig): TopicTransport = open(
        config = config,
        producerOf = KafkaTopicProducer::create,
        adminOf = KafkaTopicAdmin::create,
        sourceOf = KafkaPartitionedSource::create,
    )

    internal fun open(
        config: TransportConfig,
        producerOf: (KafkaOptions, suspend (String) -> Boolean) -> KafkaTopicProducer,
        adminOf: (KafkaOptions, Short?, Map<String, String>) -> KafkaTopicAdmin,
        sourceOf: (KafkaOptions, OffsetGapPolicy, Observer, suspend (String) -> String?) -> KafkaPartitionedSource,
    ): TopicTransport {
        val options = options(config)
        val replicationFactor = replicationFactor(config)
        val creationConfigs = creationConfigs(config)
        val durability = durability(config)
        val admin = built(config, options) { adminOf(options, replicationFactor, creationConfigs) }
        val producer = Closing.onFailure(listOf(admin)) {
            built(config, options) { producerOf(options, admin::exists) }
        }
        val source = Closing.onFailure(listOf(admin, producer)) {
            sourceOf(options, config.settings.option(OFFSET_GAP), config.observer, admin::topicId)
        }
        return KafkaTopicTransport(producer, source, admin, durability)
    }

    /** [client], or, when its bootstrap servers do not resolve or are malformed, the failure that says so. */
    private inline fun <T> built(config: TransportConfig, options: KafkaOptions, client: () -> T): T = try {
        client()
    } catch (failure: KafkaException) {
        throw unresolved(config, options, failure) ?: invalidBootstrap(config, options, failure) ?: failure
    }

    private class KafkaTopicTransport(
        override val producer: KafkaTopicProducer,
        override val source: KafkaPartitionedSource,
        override val admin: KafkaTopicAdmin,
        private val durability: Durability,
    ) : TopicTransport {
        private val versionChecked = AtomicBoolean(false)

        override suspend fun warnings(topics: Set<String>): List<String> = coroutineScope {
            val topicDurability = async { durability.checkQuietly(topics = topics) { admin.durability(topics) } }
            val brokerAutoCreate = async { durability.checkAutoCreateQuietly { admin.autoCreateTopicsEnabled() } }
            val brokerVersion = async {
                KafkaServerVersion.checkOnce(versionChecked, CHECK_TIMEOUT) { admin.brokerVersion() }
            }
            durability.configured() + topicDurability.await() + brokerAutoCreate.await() +
                listOfNotNull(brokerVersion.await())
        }

        override fun close() {
            listOf<AutoCloseable>(producer, source, admin).forEach { closeable ->
                runCatching { closeable.close() }.onFailure { logger.warn("Closing {} failed.", closeable, it) }
            }
        }

        override fun toString(): String = "KafkaTopicTransport"
    }

    /**
     * Whether the topics carry the promise "accepted is durable": a command topic keeps at
     * least two replicas and acknowledges a write only once two have it ([TopicDurability.survivesOneBroker]), else an
     * acknowledged command is lost with one broker. A node that runs for development ([dev]), on a single broker, gives
     * no refusals or warnings. Outside development, startup refuses non-durable settings or existing command topics
     * unless [allowSingleReplica] is set, in which case warnings are logged instead.
     */
    internal class Durability(
        private val replicationFactor: Int?,
        private val minInsyncReplicas: Int?,
        private val dev: Boolean,
        private val allowSingleReplica: Boolean = false,
        private val configKey: String = "wow.$TYPE",
    ) {
        /** The warnings about the configuration topics are created with: none in development. */
        fun configured(): List<String> = if (dev) {
            emptyList()
        } else {
            buildList {
                if (replicationFactor != null && replicationFactor < TopicDurability.DURABLE) {
                    add(
                        "$configKey.${REPLICATION_FACTOR.key} is $replicationFactor: topics created with fewer than " +
                            "${TopicDurability.DURABLE} replicas lose the commands they accepted with one broker."
                    )
                }
                if (minInsyncReplicas != null && minInsyncReplicas < TopicDurability.DURABLE) {
                    add(
                        "$configKey.${MIN_INSYNC_REPLICAS.key} is $minInsyncReplicas: an acknowledged command may be " +
                            "on one replica only."
                    )
                }
            }
        }

        /**
         * Checks the command topics [durability] reads: outside development, refuses startup when any topic does not
         * survive one broker's loss unless [allowSingleReplica] is enabled, in which case warnings are returned.
         */
        fun warnings(durability: Map<String, TopicDurability>): List<String> {
            if (dev) {
                return emptyList()
            }
            val messages = durability.filterValues { !it.survivesOneBroker }.map { (topic, it) ->
                "Command topic $topic has replication factor ${it.replicationFactor} and min.insync.replicas " +
                    "${it.minInsyncReplicas}: a command accepted on it is lost with one broker. A command topic " +
                    "needs both at least ${TopicDurability.DURABLE}."
            }
            if (messages.isEmpty() || allowSingleReplica) {
                return messages
            }
            val overrideKey = "$configKey.${ALLOW_SINGLE_REPLICA.key}"
            throw WowConfigurationException(
                overrideKey,
                false,
                messages.joinToString(" "),
                "Raise each command topic's replication factor and min.insync.replicas to at least " +
                    "${TopicDurability.DURABLE}, activate a development profile (wow.dev-profiles), or set " +
                    "$overrideKey=true for a deliberate single-replica deployment.",
            )
        }

        /**
         * Checks what [read] reads, within [timeout]; none in development, and none when the broker cannot be asked
         * (logged; an authorization refusal at WARN, since missing `DESCRIBE_CONFIGS` repeats at every start). Once
         * read, non-durable command topics refuse startup outside development unless [allowSingleReplica] is enabled.
         */
        suspend fun checkQuietly(
            timeout: Duration = CHECK_TIMEOUT,
            topics: Set<String> = emptySet(),
            read: suspend () -> Map<String, TopicDurability>,
        ): List<String> = runQuietly(
            what = topics.takeIf { it.isNotEmpty() }?.sorted()?.joinToString()?.let { "The durability of $it" }
                ?: "The durability of the command topics",
            grant = "grant DESCRIBE_CONFIGS on the service's command topics so startup can verify their " +
                "replication factor and min.insync.replicas",
            timeout = timeout,
            warnOnFailure = !allowSingleReplica,
            read = read,
            toWarnings = ::warnings,
        )

        /** Warns when any broker has `auto.create.topics.enable=true`, within [timeout]; advice only. */
        suspend fun checkAutoCreateQuietly(
            timeout: Duration = CHECK_TIMEOUT,
            read: suspend () -> Boolean,
        ): List<String> = runQuietly(
            what = "The broker's ${KafkaTopicAdmin.AUTO_CREATE_TOPICS_ENABLE} setting",
            grant = "grant DESCRIBE_CONFIGS on the cluster so startup can verify topic auto-creation is disabled",
            timeout = timeout,
            warnOnFailure = false,
            read = read,
            toWarnings = { enabled -> if (enabled) listOf(AUTO_CREATE_WARNING) else emptyList() },
        )

        @Suppress("TooGenericExceptionCaught") // Reading broker metadata never stops startup; enforcing the answer may.
        private suspend fun <T> runQuietly(
            what: String,
            grant: String,
            timeout: Duration,
            warnOnFailure: Boolean,
            read: suspend () -> T,
            toWarnings: (T) -> List<String>,
        ): List<String> {
            if (dev) return emptyList()
            val value = try {
                withTimeout(timeout) { read() }
            } catch (timedOut: TimeoutCancellationException) {
                if (warnOnFailure) {
                    logger.warn("$what could not be read in {}; durability was not verified.", timeout, timedOut)
                } else {
                    logger.info("$what could not be read in {}.", timeout, timedOut)
                }
                return emptyList()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                when {
                    causesOf(failure).any(KafkaFailures::isAuthFailure) ->
                        logger.warn("$what could not be read because Kafka refused the request: $grant.", failure)
                    warnOnFailure -> logger.warn("$what could not be read; durability was not verified.", failure)
                    else -> logger.info("$what could not be read.", failure)
                }
                return emptyList()
            }
            return toWarnings(value)
        }
    }

    companion object {
        /** The type of the Kafka transport. */
        const val TYPE: String = "kafka"

        /** The brokers, `host:port` separated by commas. */
        @JvmField
        val BOOTSTRAP_SERVERS: ProviderOption<String> = ProviderOption.string(
            "bootstrap-servers",
            "the Kafka brokers, host:port separated by commas; the transport, the transport sink and the " +
                "topic-sourced subscriptions are wired only when it is set. Unset, spring.kafka.bootstrap-servers " +
                "when the application sets that.",
        )

        /** What every producer and consumer is given as it is. */
        @JvmField
        val PROPERTIES: ProviderOption<Map<String, String>> = ProviderOption.map(
            "properties",
            "passed to every producer and consumer as they are (security.protocol, client.id, linger.ms, ...), except " +
                "the settings the transport's guarantees rest on (partitioner.class, partitioner.ignore.keys=true " +
                "and transactional.id are refused).",
        )

        /** The longest a consumer's poll waits. */
        @JvmField
        val POLL_TIMEOUT: ProviderOption.Defaulted<Duration> = ProviderOption.duration(
            "poll-timeout",
            "the longest a consumer's poll waits; a read that is cancelled, and a partition that joins or leaves a " +
                "topic's shared consumer, take effect within it.",
            KafkaOptions.DEFAULT_POLL_TIMEOUT,
        )

        /** What a read does with an offset its partition's retention deleted. */
        @JvmField
        val OFFSET_GAP: ProviderOption.Defaulted<OffsetGapPolicy> = ProviderOption.enumeration(
            "offset-gap",
            "what a topic read — of another context's topic or of the node's own command and receipts topics — does " +
                "when its partition no longer holds the offset to read from because the retention deleted it: fail " +
                "fails the read, so the subscription or intake stays where it is; earliest reads on from the " +
                "earliest offset retained, passing over the deleted range so those events or commands are lost to " +
                "that reader. A partition that ends before the offset (the topic was created again, or truncated) " +
                "ends the read whatever this says. Either way the gap is logged as an error and counted " +
                "(wow.subscription.offset.gaps).",
            OffsetGapPolicy::class.java,
            OffsetGapPolicy.FAIL,
        )

        /** The replication factor of the topics it creates. */
        @JvmField
        val REPLICATION_FACTOR: ProviderOption<Int> = ProviderOption.int(
            "topics.replication-factor",
            "the replication factor auto creates a topic with; the broker's default when not set. A command " +
                "accepted on a command topic is durable only when it and the minimum in-sync replicas are both at " +
                "least 2; below 2 refuses startup outside development unless topics.allow-single-replica is true.",
        )

        /** The `min.insync.replicas` of the topics it creates. */
        @JvmField
        val MIN_INSYNC_REPLICAS: ProviderOption<Int> = ProviderOption.int(
            "topics.min-insync-replicas",
            "the min.insync.replicas auto creates a topic with; the broker's default when not set. Must be at " +
                "least 1, above topics.replication-factor it refuses the start (every write that waits for all " +
                "replicas would fail), and below 2 refuses startup outside development unless " +
                "topics.allow-single-replica is true.",
        )

        /** Whether a non-development node may start when command topics or their creation settings do not survive one broker. */
        @JvmField
        val ALLOW_SINGLE_REPLICA: ProviderOption.Defaulted<Boolean> = ProviderOption.boolean(
            "topics.allow-single-replica",
            "whether a node outside development may start when topics.replication-factor, " +
                "topics.min-insync-replicas or an existing command topic is below 2 (which loses accepted commands " +
                "with one broker): false by default, so startup refuses non-durable configurations outside " +
                "wow.dev-profiles; set to true to warn instead on a deliberate single-replica deployment.",
            false,
        )

        /** Other configs of the topics it creates. */
        @JvmField
        val TOPIC_CONFIGS: ProviderOption<Map<String, String>> = ProviderOption.map(
            "topics.configs",
            "other topic configs auto creates every topic with (command, receipts and state topics alike), such as " +
                "retention.ms; cleanup.policy containing compact is refused because compacting a command or " +
                "receipts topic drops unread messages without a gap.",
        )

        private const val MIN_INSYNC = "min.insync.replicas"
        private const val AUTO_CREATE_WARNING =
            "Kafka broker has auto.create.topics.enable=true: the broker auto-creates missing topics at " +
                "num.partitions, so any client can create a Wow topic with a non-Wow partition count. " +
                "Set auto.create.topics.enable=false on the brokers."
        private val CHECK_TIMEOUT: Duration = 10.seconds

        // kafka-clients logs through SLF4J: so does its transport, with no logging dependency of its own.
        private val logger = LoggerFactory.getLogger(KafkaTransportProvider::class.java)

        /**
         * The failure of a node whose bootstrap names do not resolve, from [failure], a client's construction that
         * met none it could resolve (Kafka's `No resolvable bootstrap urls`); null for any other failure. It names the
         * hosts that do not resolve now and the setting they come from, and keeps [failure] as its cause. The node
         * exits, as before: its orchestrator restarts it, where a missing topic is waited for.
         */
        internal fun unresolved(
            config: TransportConfig,
            options: KafkaOptions,
            failure: Throwable,
        ): WowConfigurationException? {
            causesOf(failure).firstOrNull {
                it is ConfigException && it.message.orEmpty().startsWith(UNRESOLVABLE)
            } ?: return null
            val hosts = options.bootstrapServers.split(',').map(String::trim).filter(String::isNotEmpty)
            val unresolved = hosts.filterNot(::resolves).ifEmpty { hosts }
            return WowConfigurationException(
                "${config.key}.${BOOTSTRAP_SERVERS.key}",
                options.bootstrapServers,
                "The Kafka bootstrap hosts ${unresolved.joinToString()} do not resolve, and the node cannot start " +
                    "without its brokers.",
                "Check the host names and the DNS that resolves them; once they resolve, the node starts.",
            ).apply { initCause(failure) }
        }

        /** Whether the host of [address] (`host:port`) resolves now. */
        private fun resolves(address: String): Boolean = runCatching {
            InetAddress.getAllByName(address.substringBeforeLast(':').removePrefix("[").removeSuffix("]"))
        }.isSuccess

        /** The start of Kafka's message when none of the bootstrap names resolves. */
        private const val UNRESOLVABLE = "No resolvable bootstrap urls"

        /**
         * The failure of a node whose `bootstrap.servers` Kafka refused as malformed (`ConfigException` naming
         * `bootstrap.servers`, other than [UNRESOLVABLE]), from [failure]; null for any other failure. It names the
         * setting without repeating an entry that may hold user info or a credential, and keeps no cause whose message
         * would repeat it (#8070).
         */
        internal fun invalidBootstrap(
            config: TransportConfig,
            options: KafkaOptions,
            failure: Throwable,
        ): WowConfigurationException? {
            causesOf(failure).firstOrNull {
                it is ConfigException &&
                    CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG in it.message.orEmpty() &&
                    !it.message.orEmpty().startsWith(UNRESOLVABLE)
            } ?: return null
            val key = "${config.key}.${BOOTSTRAP_SERVERS.key}"
            return WowConfigurationException(
                key,
                shownAddress(options.bootstrapServers),
                "The Kafka bootstrap servers setting $key is not valid.",
                "Set it to the Kafka brokers as host:port separated by commas, with no scheme or user info.",
            )
        }

        /** The clients' options of [config]. */
        @InternalWowApi
        fun options(config: TransportConfig): KafkaOptions {
            val properties = config.settings.options(PROPERTIES)
            validateProperties(config, properties)
            return KafkaOptions(
                bootstrapServers = requireNotNull(config.settings.option(BOOTSTRAP_SERVERS)) {
                    "${config.key}.${BOOTSTRAP_SERVERS.key} is not set: set it to the Kafka brokers, host:port, " +
                        "separated by commas."
                },
                properties = properties,
                pollTimeout = config.settings.option(POLL_TIMEOUT).also { timeout ->
                    configCheck(
                        timeout.isPositive(),
                        "${config.key}.${POLL_TIMEOUT.key}",
                        timeout,
                        "Set it to a positive duration: the longest a consumer's poll waits.",
                    ) { "The poll timeout of the Kafka transport cannot be $timeout." }
                },
                metadataMaxAge = config.settings.option(TopicTransportOptions.PARTITION_REFRESH_INTERVAL),
            )
        }

        private fun validateProperties(config: TransportConfig, properties: Map<String, String>) {
            properties[ProducerConfig.PARTITIONER_CLASS_CONFIG]?.let { value ->
                configCheck(
                    false,
                    "${config.key}.${PROPERTIES.key}.${ProducerConfig.PARTITIONER_CLASS_CONFIG}",
                    value,
                    "Remove ${config.key}.${PROPERTIES.key}.${ProducerConfig.PARTITIONER_CLASS_CONFIG}: " +
                        "Wow's receipts and command routing assume Kafka's default murmur2 key partitioner.",
                ) {
                    "A custom Kafka partitioner (${ProducerConfig.PARTITIONER_CLASS_CONFIG}=$value) breaks " +
                        "the partition placement Wow assumes."
                }
            }
            if (KafkaOptions.ignoresKeys(properties)) {
                val value = properties[ProducerConfig.PARTITIONER_IGNORE_KEYS_CONFIG]
                configCheck(
                    false,
                    "${config.key}.${PROPERTIES.key}.${ProducerConfig.PARTITIONER_IGNORE_KEYS_CONFIG}",
                    value,
                    "Remove ${config.key}.${PROPERTIES.key}.${ProducerConfig.PARTITIONER_IGNORE_KEYS_CONFIG} " +
                        "(or set it to false): Wow routes messages by their key.",
                ) {
                    "Ignoring record keys (${ProducerConfig.PARTITIONER_IGNORE_KEYS_CONFIG}=$value) breaks " +
                        "aggregate ordering and the partition placement Wow assumes."
                }
            }
            properties[ProducerConfig.TRANSACTIONAL_ID_CONFIG]?.let { value ->
                configCheck(
                    false,
                    "${config.key}.${PROPERTIES.key}.${ProducerConfig.TRANSACTIONAL_ID_CONFIG}",
                    value,
                    "Remove ${config.key}.${PROPERTIES.key}.${ProducerConfig.TRANSACTIONAL_ID_CONFIG}: " +
                        "Wow uses an idempotent non-transactional producer.",
                ) {
                    "Setting ${ProducerConfig.TRANSACTIONAL_ID_CONFIG} makes every non-transactional send fail."
                }
            }
        }

        /** The replication factor the topics are created with; the broker's when not set. */
        internal fun replicationFactor(config: TransportConfig): Short? =
            config.settings.option(REPLICATION_FACTOR)?.let { factor ->
                require(factor in 1..Short.MAX_VALUE) {
                    "${config.key}.${REPLICATION_FACTOR.key} is $factor: set it to a replica count, 1 or more."
                }
                factor.toShort()
            }

        /** The topic settings the topics are created with: `topics.configs.*`, and `topics.min-insync-replicas`. */
        internal fun creationConfigs(config: TransportConfig): Map<String, String> = buildMap {
            val configured = config.settings.options(TOPIC_CONFIGS)
            val policy = configured[TopicConfig.CLEANUP_POLICY_CONFIG]
            if (policy != null) {
                configCheck(
                    !KafkaTopicAdmin.isCompacting(policy),
                    "${config.key}.${TOPIC_CONFIGS.key}.${TopicConfig.CLEANUP_POLICY_CONFIG}",
                    policy,
                    "Remove compact from ${config.key}.${TOPIC_CONFIGS.key}.${TopicConfig.CLEANUP_POLICY_CONFIG}; " +
                        "topics.configs applies to every topic auto creates, including command and receipts topics. " +
                        "Configure log compaction on state topics at the broker instead.",
                ) {
                    "Log compaction (${TopicConfig.CLEANUP_POLICY_CONFIG}=$policy) cannot be applied to every topic " +
                        "auto creates: compacting a command or receipts topic drops unread messages without a gap."
                }
            }
            putAll(configured)
            val explicitMinInsync = config.settings.option(MIN_INSYNC_REPLICAS)
            if (explicitMinInsync != null) {
                configCheck(
                    explicitMinInsync >= 1,
                    "${config.key}.${MIN_INSYNC_REPLICAS.key}",
                    explicitMinInsync,
                    "Set it to 1 or more (at least ${TopicDurability.DURABLE} for durability).",
                ) { "The minimum in-sync replicas of a Kafka topic cannot be $explicitMinInsync." }
                put(MIN_INSYNC, explicitMinInsync.toString())
            } else {
                configured[MIN_INSYNC]?.let { raw ->
                    val key = "${config.key}.${TOPIC_CONFIGS.key}.$MIN_INSYNC"
                    val fix = "Set it to 1 or more (at least ${TopicDurability.DURABLE} for durability)."
                    val parsed = raw.trim().toIntOrNull()
                    configCheck(parsed != null, key, null, fix) {
                        "The minimum in-sync replicas of a Kafka topic ($key) cannot be parsed as a positive " +
                            "integer; the value is not shown, as it may hold a credential."
                    }
                    configCheck(parsed >= 1, key, parsed, fix) {
                        "The minimum in-sync replicas of a Kafka topic cannot be $parsed."
                    }
                    put(MIN_INSYNC, parsed.toString())
                }
            }
        }

        /**
         * The durability check of [config]'s topics. A `min.insync.replicas` above the replication factor the topics are
         * created with always refuses the start: a topic created so has fewer replicas than every `acks=all` write
         * waits for, so each one would fail (`NOT_ENOUGH_REPLICAS`). Outside development, a configured replication
         * factor or `min.insync.replicas` below [TopicDurability.DURABLE] also refuses the start unless
         * [ALLOW_SINGLE_REPLICA] is set. Against the broker's defaults it is not checked here.
         */
        internal fun durability(config: TransportConfig): Durability {
            val factor = replicationFactor(config)?.toInt()
            val minInsync = creationConfigs(config)[MIN_INSYNC]?.toIntOrNull()
            val allowSingleReplica = config.settings.option(ALLOW_SINGLE_REPLICA)
            val minInsyncKey = if (config.settings.option(MIN_INSYNC_REPLICAS) != null) {
                "${config.key}.${MIN_INSYNC_REPLICAS.key}"
            } else {
                "${config.key}.${TOPIC_CONFIGS.key}.$MIN_INSYNC"
            }
            if (factor != null && minInsync != null) {
                configCheck(
                    minInsync <= factor,
                    minInsyncKey,
                    minInsync,
                    "Set it to $factor or less, or raise ${config.key}.${REPLICATION_FACTOR.key}.",
                ) {
                    "A topic created with $factor replicas cannot have $minInsync in sync: every write that waits " +
                        "for all of them would fail."
                }
            }
            if (!config.development && !allowSingleReplica) {
                val overrideKey = "${config.key}.${ALLOW_SINGLE_REPLICA.key}"
                if (factor != null) {
                    configCheck(
                        factor >= TopicDurability.DURABLE,
                        "${config.key}.${REPLICATION_FACTOR.key}",
                        factor,
                        "Set ${config.key}.${REPLICATION_FACTOR.key} to at least ${TopicDurability.DURABLE} " +
                            "(recommended: 3), activate a development profile (wow.dev-profiles), or set " +
                            "$overrideKey=true for a deliberate single-replica deployment.",
                    ) {
                        "${config.key}.${REPLICATION_FACTOR.key} is $factor: topics created with fewer than " +
                            "${TopicDurability.DURABLE} replicas lose the commands they accepted with one broker."
                    }
                }
                if (minInsync != null) {
                    configCheck(
                        minInsync >= TopicDurability.DURABLE,
                        minInsyncKey,
                        minInsync,
                        "Set $minInsyncKey to at least ${TopicDurability.DURABLE}, activate a development profile " +
                            "(wow.dev-profiles), or set $overrideKey=true for a deliberate single-replica deployment.",
                    ) {
                        "$minInsyncKey is $minInsync: an acknowledged command may be on one replica only."
                    }
                }
            }
            return Durability(factor, minInsync, config.development, allowSingleReplica, config.key)
        }
    }
}
