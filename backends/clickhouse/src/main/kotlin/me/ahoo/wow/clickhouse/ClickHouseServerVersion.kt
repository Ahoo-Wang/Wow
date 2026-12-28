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

package me.ahoo.wow.clickhouse

import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.redacted
import me.ahoo.wow.spi.store.ServerVersionCheck
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Probes the ClickHouse server version once at first use and warns once when it is below the documented minimum
 * (`documentation/docs/en/operate/clickhouse.md`: ClickHouse 25.3 or later).
 *
 * The probe is a single read-only `SELECT version() AS version` query and never refuses startup or fails writes and
 * queries: a read that fails is told to the node's observer ([ServerVersionCheck]) and logged at `DEBUG`, a version it
 * does not recognize logged at `DEBUG`.
 */
internal object ClickHouseServerVersion {
    /** Documented minimum ClickHouse major version (`documentation/docs/en/operate/clickhouse.md`). */
    const val MIN_MAJOR: Int = 25

    /** Documented minimum ClickHouse minor version (`documentation/docs/en/operate/clickhouse.md`). */
    const val MIN_MINOR: Int = 3

    /** Human-readable minimum version string shown in startup warnings. */
    const val MIN_VERSION: String = "25.3"

    /** Read-only query returning ClickHouse's server version string (e.g. `25.3.14.14`). */
    const val VERSION_QUERY: String = "SELECT version() AS version"

    /** The target a failed probe is reported under when its caller names none. */
    private const val DEFAULT_TARGET: String = "clickhouse"

    private val VERSION_PATTERN = Regex("^(\\d+)\\.(\\d+)(?:\\.(\\d+))?(?:\\.(\\d+))?")
    private val log = LoggerFactory.getLogger(ClickHouseServerVersion::class.java)

    internal data class Parsed(val major: Int, val minor: Int)

    /** Parses the leading `major.minor` numbers from a ClickHouse version string (e.g. `25.3.14.14`, `25.2.9-rc1`); null if unrecognized. */
    fun parse(raw: String?): Parsed? {
        val text = raw?.trim().takeUnless { it.isNullOrEmpty() } ?: return null
        val match = VERSION_PATTERN.find(text) ?: return null
        val major = match.groupValues[1].toIntOrNull() ?: return null
        val minor = match.groupValues[2].toIntOrNull() ?: return null
        return Parsed(major, minor)
    }

    /** Whether [version] meets or exceeds the documented minimum ClickHouse version ([MIN_MAJOR].[MIN_MINOR]). */
    fun isSupported(version: Parsed): Boolean =
        version.major > MIN_MAJOR || (version.major == MIN_MAJOR && version.minor >= MIN_MINOR)

    /** Formats the startup warning for an unsupported ClickHouse version. */
    fun warningMessage(detected: String): String =
        "ClickHouse server reports version $detected, which is below the minimum supported version $MIN_VERSION: " +
            "dataset queries over FINAL sources may not push down tenant filters."

    /**
     * Probes the server version at most once per [checked] guard and logs a `WARN` if below [MIN_VERSION]; a failed
     * probe is told to [observer] as [target]'s.
     */
    suspend fun checkOnce(
        checked: AtomicBoolean,
        target: String = DEFAULT_TARGET,
        observer: Observer = Observer.NONE,
        read: suspend () -> String?,
    ) {
        if (!checked.compareAndSet(false, true)) return
        check(target, observer, read)
    }

    /**
     * Evaluates the version returned by [read], logging a `WARN` once when below [MIN_VERSION]; a [read] that fails is
     * told to [observer] as [target]'s.
     */
    suspend fun check(
        target: String = DEFAULT_TARGET,
        observer: Observer = Observer.NONE,
        read: suspend () -> String?,
    ) {
        val raw = ServerVersionCheck.probeSuspend(
            target = target,
            observer = observer,
            onFailure = { failure -> log.debug("Unable to probe ClickHouse server version.", failure.redacted()) },
            read = read,
        ) ?: return
        val parsed = parse(raw)
        if (parsed == null) {
            log.debug("Unrecognized ClickHouse server version [{}].", raw)
            return
        }
        val detected = raw.trim()
        if (!isSupported(parsed)) {
            log.warn(warningMessage(detected))
        } else {
            log.debug("ClickHouse server reports supported version {}.", detected)
        }
    }
}
