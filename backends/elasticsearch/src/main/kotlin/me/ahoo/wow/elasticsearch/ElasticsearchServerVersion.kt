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

package me.ahoo.wow.elasticsearch

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Probes the Elasticsearch server version once at startup and warns once when it is below the documented minimum
 * (`documentation/docs/en/operate/elasticsearch.md`: Elasticsearch 9.5 or later 9.x).
 *
 * The probe is a single read-only `GET /` (`info`) request and never refuses startup: connection, timeout,
 * permission, or format failures are logged at `DEBUG` and ignored.
 */
internal object ElasticsearchServerVersion {
    /** Documented minimum Elasticsearch major version (`documentation/docs/en/operate/elasticsearch.md`). */
    const val MIN_MAJOR: Int = 9

    /** Documented minimum Elasticsearch minor version (`documentation/docs/en/operate/elasticsearch.md`). */
    const val MIN_MINOR: Int = 5

    /** Human-readable minimum version string shown in startup warnings. */
    const val MIN_VERSION: String = "9.5"

    /** Upper bound on the startup version probe so an unreachable server never stalls startup. */
    val PROBE_TIMEOUT: Duration = 5.seconds

    private val VERSION_PATTERN = Regex("^(\\d+)\\.(\\d+)(?:\\.(\\d+))?")
    private val log = LoggerFactory.getLogger(ElasticsearchServerVersion::class.java)

    internal data class Parsed(val major: Int, val minor: Int)

    /** Parses the leading `major.minor` numbers from an Elasticsearch version string (e.g. `9.5.6`, `9.5.0-rc1`); null if unrecognized. */
    fun parse(raw: String?): Parsed? {
        val text = raw?.trim().takeUnless { it.isNullOrEmpty() } ?: return null
        val match = VERSION_PATTERN.find(text) ?: return null
        val major = match.groupValues[1].toIntOrNull() ?: return null
        val minor = match.groupValues[2].toIntOrNull() ?: return null
        return Parsed(major, minor)
    }

    /** Whether [version] meets or exceeds the documented minimum Elasticsearch version ([MIN_MAJOR].[MIN_MINOR]). */
    fun isSupported(version: Parsed): Boolean =
        version.major > MIN_MAJOR || (version.major == MIN_MAJOR && version.minor >= MIN_MINOR)

    /** Formats the startup warning for an unsupported Elasticsearch version. */
    fun warningMessage(detected: String, storeName: String): String =
        "Elasticsearch server for store $storeName reports version $detected, which is below the minimum supported " +
            "version $MIN_VERSION: the Elasticsearch Java client is supported only against a server of the same or " +
            "a later minor version."

    /** Probes the server version at most once per [checked] guard and logs a `WARN` if below [MIN_VERSION]. */
    suspend fun checkOnce(
        checked: AtomicBoolean,
        storeName: String,
        timeout: Duration = PROBE_TIMEOUT,
        read: suspend () -> String?,
    ) {
        if (!checked.compareAndSet(false, true)) return
        check(storeName, timeout, read)
    }

    /** Evaluates the version returned by [read] for [storeName], logging a `WARN` once when below [MIN_VERSION]. */
    @Suppress("TooGenericExceptionCaught") // Version probing is advisory and must never block startup.
    suspend fun check(
        storeName: String,
        timeout: Duration = PROBE_TIMEOUT,
        read: suspend () -> String?,
    ) {
        val raw = try {
            withTimeout(timeout) { read() }
        } catch (timedOut: TimeoutCancellationException) {
            log.debug(
                "Timed out probing Elasticsearch server version for store {} after {}.",
                storeName,
                timeout,
                timedOut,
            )
            return
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            log.debug("Unable to probe Elasticsearch server version for store {}.", storeName, failure)
            return
        }
        val parsed = parse(raw)
        if (parsed == null) {
            log.debug("Unrecognized Elasticsearch server version [{}] for store {}.", raw, storeName)
            return
        }
        val detected = raw!!.trim()
        if (!isSupported(parsed)) {
            log.warn(warningMessage(detected, storeName))
        } else {
            log.debug("Elasticsearch server for store {} reports supported version {}.", storeName, detected)
        }
    }
}
