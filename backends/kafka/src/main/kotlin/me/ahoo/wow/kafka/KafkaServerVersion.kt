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
    /** Documented minimum Apache Kafka major version (`documentation/docs/en/operate/kafka.md`). */
    const val MIN_MAJOR: Int = 3

    /** Documented minimum Apache Kafka minor version (`documentation/docs/en/operate/kafka.md`). */
    const val MIN_MINOR: Int = 4

    /** Human-readable minimum version string shown in startup warnings. */
    const val MIN_VERSION: String = "3.4"

    /** Cluster feature reporting the finalized KRaft metadata version (KIP-778, Kafka 3.0+). */
    const val METADATA_VERSION_FEATURE: String = "metadata.version"

    /** Broker configuration reporting the inter-broker protocol version on ZooKeeper clusters. */
    const val INTER_BROKER_PROTOCOL_VERSION: String = "inter.broker.protocol.version"

    val DEFAULT_TIMEOUT: Duration = 10.seconds

    private val VERSION_PATTERN = Regex("^(\\d+)\\.(\\d+)(?:\\.(\\d+))?")
    private val log = LoggerFactory.getLogger(KafkaServerVersion::class.java)

    internal data class Parsed(val major: Int, val minor: Int)

    /** Parses the leading `major.minor` numbers from a Kafka version string (e.g. `3.4-IV0`, `2.8`, `2.7-IV2`); null if unrecognized. */
    fun parse(raw: String?): Parsed? {
        val text = raw?.trim().takeUnless { it.isNullOrEmpty() } ?: return null
        val match = VERSION_PATTERN.find(text) ?: return null
        val major = match.groupValues[1].toIntOrNull() ?: return null
        val minor = match.groupValues[2].toIntOrNull() ?: return null
        return Parsed(major, minor)
    }

    /** Maps an Apache Kafka `metadata.version` feature level (KIP-778) to its release version string. */
    @Suppress("MagicNumber") // Standard Apache Kafka MetadataVersion feature-level table (KIP-778).
    fun fromMetadataVersionLevel(level: Short): String? = when (level.toInt()) {
        in Int.MIN_VALUE..0 -> null
        1 -> "3.0"
        in 2..3 -> "3.1"
        4 -> "3.2"
        in 5..7 -> "3.3"
        8 -> "3.4"
        in 9..11 -> "3.5"
        in 12..14 -> "3.6"
        in 15..19 -> "3.7"
        20 -> "3.8"
        21 -> "3.9"
        else -> "4.0+"
    }

    /** Whether [version] meets or exceeds the documented minimum Kafka version ([MIN_MAJOR].[MIN_MINOR]). */
    fun isSupported(version: Parsed): Boolean =
        version.major > MIN_MAJOR || (version.major == MIN_MAJOR && version.minor >= MIN_MINOR)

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
    ): String? {
        val raw = ServerVersionCheck.probeSuspend(
            target = target,
            observer = observer,
            timeout = timeout,
            onFailure = { failure -> log.debug("Unable to probe Kafka broker version.", failure.redacted()) },
            onTimeout = { timedOut ->
                log.debug("Timed out probing Kafka broker version after {}.", timeout, timedOut.redacted())
            },
            read = read,
        ) ?: return null
        val parsed = parse(raw)
        if (parsed == null) {
            log.debug("Unrecognized Kafka broker version [{}].", raw)
            return null
        }
        val detected = raw.trim()
        return if (!isSupported(parsed)) {
            warningMessage(detected)
        } else {
            log.debug("Kafka broker reports supported version {}.", detected)
            null
        }
    }
}
