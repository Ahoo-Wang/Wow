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

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.redacted
import me.ahoo.wow.spi.store.ServerVersionCheck
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Probes the Kafka broker version once at startup and returns a warning once when it is below the documented minimum
 * (`documentation/docs/en/operate/kafka.md`: Apache Kafka 3.4 or later).
 *
 * The probe uses read-only cluster metadata (`describeFeatures`, falling back to broker config
 * `inter.broker.protocol.version`) and never refuses startup: a read that fails or times out is told to the node's
 * observer ([ServerVersionCheck]) and logged at `DEBUG`, a version it does not recognize logged at `DEBUG`.
 */
internal object KafkaServerVersion {
    /** The documented minimum version, as startup warnings show it. */
    const val MIN_VERSION: String = "3.4"

    /** Cluster feature reporting the finalized KRaft metadata version (KIP-778, Kafka 3.0+). */
    const val METADATA_VERSION_FEATURE: String = "metadata.version"

    /** The level of [METADATA_VERSION_FEATURE] that is [MIN_VERSION]'s first, `3.4-IV0`. */
    const val MIN_METADATA_VERSION_LEVEL: Int = 8

    /** Broker configuration reporting the inter-broker protocol version on ZooKeeper clusters. */
    const val INTER_BROKER_PROTOCOL_VERSION: String = "inter.broker.protocol.version"

    val DEFAULT_TIMEOUT: Duration = 10.seconds

    private val log = LoggerFactory.getLogger(KafkaServerVersion::class.java)

    /**
     * The version [level] of [METADATA_VERSION_FEATURE] tells, no closer than the check needs it: whether it is
     * [MIN_VERSION] or later. Null for a [level] of none, so that the inter-broker protocol version is asked.
     */
    fun fromMetadataVersionLevel(level: Short): String? = when {
        level <= 0 -> null
        level < MIN_METADATA_VERSION_LEVEL -> "3.0 to 3.3 ($METADATA_VERSION_FEATURE $level)"
        else -> "$MIN_VERSION or later ($METADATA_VERSION_FEATURE $level)"
    }

    /** Formats the startup warning for an unsupported Kafka broker version. */
    fun warningMessage(detected: String): String =
        "Kafka broker reports version $detected, which is below the minimum supported version $MIN_VERSION: " +
            "Wow is tested against Apache Kafka $MIN_VERSION and later; older brokers are not tested."

    /**
     * Probes the broker version at most once per [checked] guard, returning a warning string if below [MIN_VERSION]; a
     * failed probe is told to [observer] as [target]'s.
     */
    suspend fun checkOnce(
        checked: AtomicBoolean,
        timeout: Duration = DEFAULT_TIMEOUT,
        target: String = KafkaTransportProvider.TYPE,
        observer: Observer = Observer.NONE,
        read: suspend () -> String?,
    ): String? {
        if (!checked.compareAndSet(false, true)) return null
        return check(timeout, target, observer, read)
    }

    /**
     * Evaluates the version returned by [read], returning a warning string when below [MIN_VERSION] and null otherwise;
     * a [read] that fails, or takes longer than [timeout], is told to [observer] as [target]'s.
     */
    suspend fun check(
        timeout: Duration = DEFAULT_TIMEOUT,
        target: String = KafkaTransportProvider.TYPE,
        observer: Observer = Observer.NONE,
        read: suspend () -> String?,
    ): String? = ServerVersionCheck.check(
        subject = "Kafka broker",
        target = target,
        observer = observer,
        minimum = MIN_VERSION,
        ensureActive = { currentCoroutineContext().ensureActive() },
        debug = { msg, err -> if (err != null) log.debug(msg, err.redacted()) else log.debug(msg) },
    ) { withTimeout(timeout) { read() } }?.let { detected -> warningMessage(detected) }
}
