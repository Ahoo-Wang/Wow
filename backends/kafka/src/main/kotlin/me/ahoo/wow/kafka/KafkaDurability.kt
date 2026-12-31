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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.redacted
import org.apache.kafka.common.config.TopicConfig
import org.slf4j.LoggerFactory
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Whether a node's owned topics carry the promise "acknowledged is durable": a topic keeps at least two replicas and
 * acknowledges a write only once two have it ([TopicDurability.survivesOneBroker]), else an acknowledged record is
 * lost with one broker. A node that runs for development ([dev]), on a single broker, gives no refusals or warnings.
 * Outside development, startup refuses non-durable creation settings or existing command topics unless
 * [allowSingleReplica] is set (which logs warnings instead), and warns without refusing startup for existing
 * receipts and published state topics (even when [allowSingleReplica] is set). A check whose answer the broker does not
 * give is told to [observer] for each topic it was about ([NodeStepFailed.Step.TOPIC_DURABILITY]) and logged, and the
 * start goes on.
 */
internal class KafkaDurability(
    private val replicationFactor: Int?,
    private val minInsyncReplicas: Int?,
    private val dev: Boolean,
    private val allowSingleReplica: Boolean = false,
    private val configKey: String = "wow.${KafkaTransportProvider.TYPE}",
    private val observer: Observer = Observer.NONE,
) {
    /** The warnings about the configuration topics are created with: none in development. */
    fun configured(): List<String> = if (dev) {
        emptyList()
    } else {
        buildList {
            if (replicationFactor != null && replicationFactor < TopicDurability.DURABLE) {
                add(
                    "$configKey.${KafkaTransportProvider.REPLICATION_FACTOR.key} is $replicationFactor: topics " +
                        "created with fewer than ${TopicDurability.DURABLE} replicas lose the records they " +
                        "acknowledged with one broker.",
                )
            }
            if (minInsyncReplicas != null && minInsyncReplicas < TopicDurability.DURABLE) {
                add(
                    "$configKey.${KafkaTransportProvider.MIN_INSYNC_REPLICAS.key} is $minInsyncReplicas: an " +
                        "acknowledged record may be on one replica only.",
                )
            }
        }
    }

    /**
     * Checks the command topics [durability] reads: outside development, refuses startup when any topic enables log
     * compaction (never overridable by [allowSingleReplica]) or does not survive one broker's loss unless
     * [allowSingleReplica] is enabled, in which case warnings are returned.
     */
    fun warnings(durability: Map<String, TopicDurability>): List<String> {
        if (dev) {
            return emptyList()
        }
        val compacting = durability.filterValues { it.compacting }.keys.sorted()
        if (compacting.isNotEmpty()) {
            val detail = compacting.joinToString(" ") { topic ->
                "Command topic $topic has ${TopicConfig.CLEANUP_POLICY_CONFIG} containing compact: log compaction " +
                    "drops earlier commands for an aggregate without a gap, silently losing unread commands."
            }
            throw WowConfigurationException(
                TopicConfig.CLEANUP_POLICY_CONFIG,
                TopicConfig.CLEANUP_POLICY_COMPACT,
                detail,
                "Change ${TopicConfig.CLEANUP_POLICY_CONFIG} to delete on ${compacting.joinToString()} before " +
                    "starting the node.",
            )
        }
        val messages = durability.filterValues { !it.survivesOneBroker }.map { (topic, it) ->
            "Command topic $topic has replication factor ${it.replicationFactor} and min.insync.replicas " +
                "${it.minInsyncReplicas}: a command accepted on it is lost with one broker. A command topic " +
                "needs both at least ${TopicDurability.DURABLE}."
        }
        if (messages.isEmpty() || allowSingleReplica) {
            return messages
        }
        val overrideKey = "$configKey.${KafkaTransportProvider.ALLOW_SINGLE_REPLICA.key}"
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
     * Checks the receipts and published state topics [durability] reads: outside development, warns about each topic
     * that enables log compaction or does not survive one broker's loss, and never refuses startup.
     */
    fun advisoryWarnings(durability: Map<String, TopicDurability>): List<String> {
        if (dev) {
            return emptyList()
        }
        return buildList {
            durability.filterValues { !it.survivesOneBroker }.forEach { (topic, it) ->
                add(
                    "Topic $topic has replication factor ${it.replicationFactor} and min.insync.replicas " +
                        "${it.minInsyncReplicas}: what it acknowledged can be lost with one broker, and nobody sends " +
                        "it again. Raise its replication factor, then its min.insync.replicas, to at least " +
                        "${TopicDurability.DURABLE}.",
                )
            }
            durability.filterValues { it.compacting }.forEach { (topic, _) ->
                add(
                    "Topic $topic enables log compaction (${TopicConfig.CLEANUP_POLICY_CONFIG} contains compact): " +
                        "compaction drops earlier records of an aggregate without a gap, breaking contiguous " +
                        "state-event delivery, receipts, and parked retries. Set " +
                        "${TopicConfig.CLEANUP_POLICY_CONFIG}=delete on the topic.",
                )
            }
        }
    }

    /**
     * Checks the command [topics] [read] reads per topic, within [timeout]; none in development or when [topics] is
     * empty, and none when the broker cannot be asked at all (logged; an authorization refusal at WARN, since missing
     * `DESCRIBE_CONFIGS` repeats at every start). A topic that cannot be read, or not within the [readTimeout] that
     * [read] is given, is reported ([reportUnreadable]) and hides none of the others: outside development, a readable
     * command topic that enables log compaction, or that is not durable unless [allowSingleReplica] is enabled, refuses
     * startup.
     */
    suspend fun checkCommands(
        topics: Set<String>,
        timeout: Duration = CHECK_TIMEOUT,
        read: suspend (Set<String>, Duration) -> PartialDurability,
    ): List<String> {
        if (topics.isEmpty()) {
            return emptyList()
        }
        return runQuietly(
            what = "The durability of ${topics.sorted().joinToString()}",
            targets = topics.sorted(),
            grant = COMMAND_GRANT,
            timeout = timeout,
            warnOnFailure = !allowSingleReplica,
            read = { read(topics, readTimeout(timeout)) },
            toWarnings = { result ->
                // First: judging the readable topics may refuse the start.
                reportUnreadable(result.failures, COMMAND_GRANT, warnOnFailure = !allowSingleReplica)
                warnings(result.durability)
            },
        )
    }

    /**
     * Checks the receipts and published state [topics] [read] reads per topic, within [timeout]; none in development
     * or when [topics] is empty, and none when the broker cannot be asked at all. A topic that cannot be read, or not
     * within the [readTimeout] that [read] is given, is reported ([reportUnreadable]) and hides none of the others:
     * readable topics that are not durable, or that enable log compaction, still emit warnings without refusing
     * startup.
     */
    suspend fun checkAdvisory(
        topics: Set<String>,
        timeout: Duration = CHECK_TIMEOUT,
        read: suspend (Set<String>, Duration) -> PartialDurability,
    ): List<String> {
        if (topics.isEmpty()) {
            return emptyList()
        }
        return runQuietly(
            what = "The durability of ${topics.sorted().joinToString()}",
            targets = topics.sorted(),
            grant = ADVISORY_GRANT,
            timeout = timeout,
            warnOnFailure = !allowSingleReplica,
            read = { read(topics, readTimeout(timeout)) },
            toWarnings = { result ->
                reportUnreadable(result.failures, ADVISORY_GRANT, warnOnFailure = !allowSingleReplica)
                advisoryWarnings(result.durability)
            },
        )
    }

    /**
     * How long a read may wait for its topics when its check ends it at [timeout]: a small margin inside it, so that
     * what the read was told by its own deadline is back before the check is ended.
     */
    private fun readTimeout(timeout: Duration): Duration =
        (timeout - BOUNDED_MARGIN).coerceAtLeast(timeout / 2).coerceAtLeast(1.milliseconds)

    /**
     * Tells [observer] of each topic in [failures] with its own failure, then logs them by name: at WARN, with the
     * [grant] they need, those Kafka refused; at WARN when [warnOnFailure], else at INFO, those that failed otherwise.
     */
    private fun reportUnreadable(failures: Map<String, Throwable>, grant: String, warnOnFailure: Boolean) {
        val unreadable = failures.entries.sortedBy { it.key }
        unreadable.forEach { (topic, failure) ->
            observer.observed(NodeStepFailed.of(NodeStepFailed.Step.TOPIC_DURABILITY, topic, failure))
        }
        val (denied, otherFailed) = unreadable.partition { causesOf(it.value).any(KafkaFailures::isAuthFailure) }
        if (denied.isNotEmpty()) {
            val refusal = denied.first().value
            logger.warn(
                "The durability of {} could not be read because Kafka refused the request: {}.",
                denied.joinToString { it.key },
                grant,
                refusal.redacted(),
            )
        }
        if (otherFailed.isNotEmpty()) {
            val topics = otherFailed.joinToString { it.key }
            val failure = otherFailed.first().value
            if (warnOnFailure) {
                logger.warn(
                    "The durability of {} could not be read; durability was not verified.",
                    topics,
                    failure.redacted(),
                )
            } else {
                logger.info("The durability of {} could not be read.", topics, failure.redacted())
            }
        }
    }

    /** Warns when any broker has `auto.create.topics.enable=true`, within [timeout]; advice only. */
    suspend fun checkAutoCreateQuietly(
        timeout: Duration = CHECK_TIMEOUT,
        read: suspend () -> Boolean,
    ): List<String> = runQuietly(
        what = "The broker's ${KafkaTopicAdmin.AUTO_CREATE_TOPICS_ENABLE} setting",
        targets = listOf(KafkaTopicAdmin.AUTO_CREATE_TOPICS_ENABLE),
        grant = "grant DESCRIBE_CONFIGS on the cluster so startup can verify topic auto-creation is disabled",
        timeout = timeout,
        warnOnFailure = false,
        read = read,
        toWarnings = { enabled -> if (enabled) listOf(AUTO_CREATE_WARNING) else emptyList() },
    )

    @Suppress("TooGenericExceptionCaught") // Reading broker metadata never stops startup; enforcing the answer may.
    private suspend fun <T> runQuietly(
        what: String,
        targets: List<String>,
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
            // The time that ran out may be the caller's, not the read's: that is its cancellation, and no failed check.
            currentCoroutineContext().ensureActive()
            targets.forEach { observer.observed(NodeStepFailed.of(NodeStepFailed.Step.TOPIC_DURABILITY, it, timedOut)) }
            if (warnOnFailure) {
                logger.warn("$what could not be read in {}; durability was not verified.", timeout, timedOut)
            } else {
                logger.info("$what could not be read in {}.", timeout, timedOut)
            }
            return emptyList()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Fatals.fatalIn(failure)?.let { throw it }
            targets.forEach { observer.observed(NodeStepFailed.of(NodeStepFailed.Step.TOPIC_DURABILITY, it, failure)) }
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

    companion object {
        internal val CHECK_TIMEOUT: Duration = 10.seconds
        private val BOUNDED_MARGIN: Duration = 200.milliseconds
        private const val COMMAND_GRANT =
            "grant DESCRIBE_CONFIGS on the service's command topics so startup can verify their " +
                "replication factor, min.insync.replicas, and ${TopicConfig.CLEANUP_POLICY_CONFIG}"
        private const val ADVISORY_GRANT =
            "grant DESCRIBE_CONFIGS on the service's receipts and published state topics so startup can verify their " +
                "replication factor, min.insync.replicas, and ${TopicConfig.CLEANUP_POLICY_CONFIG}"
        private const val AUTO_CREATE_WARNING =
            "Kafka broker has auto.create.topics.enable=true: the broker auto-creates missing topics at " +
                "num.partitions, so any client can create a Wow topic with a non-Wow partition count. " +
                "Set auto.create.topics.enable=false on the brokers."

        // Keeps the logger name of KafkaTransportProvider so operator filters and alerts see no change.
        private val logger = LoggerFactory.getLogger(KafkaTransportProvider::class.java)
    }
}
