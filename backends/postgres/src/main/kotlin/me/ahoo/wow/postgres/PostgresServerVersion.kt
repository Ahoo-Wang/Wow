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

package me.ahoo.wow.postgres

import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.redacted
import me.ahoo.wow.spi.store.ServerVersionCheck
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource

/**
 * Probes the PostgreSQL server version once at startup and warns once when it is below the documented minimum
 * (`documentation/docs/en/operate/postgresql.md`: PostgreSQL 15 or later).
 *
 * The probe is read-only (`SELECT current_setting('server_version')`) and never refuses startup: a read that fails is
 * told to the node's observer ([ServerVersionCheck]) and logged at `DEBUG`, a version it does not recognize logged at
 * `DEBUG`.
 */
internal object PostgresServerVersion {
    /** Documented minimum PostgreSQL major version (`documentation/docs/en/operate/postgresql.md`). */
    const val MIN_MAJOR: Int = 15

    /** Documented minimum PostgreSQL minor version (`documentation/docs/en/operate/postgresql.md`). */
    const val MIN_MINOR: Int = 0

    /** Human-readable minimum version string shown in startup warnings. */
    const val MIN_VERSION: String = "15"

    /** Read-only query returning PostgreSQL's `server_version` parameter (e.g. `17.0 (Debian ...)`). */
    const val VERSION_QUERY: String = "SELECT current_setting('server_version')"

    private val VERSION_PATTERN = Regex("^(?:PostgreSQL\\s+)?(\\d+)(?:\\.(\\d+))?", RegexOption.IGNORE_CASE)
    private val log = LoggerFactory.getLogger(PostgresServerVersion::class.java)

    internal data class Parsed(val major: Int, val minor: Int)

    /** Parses the leading major (and optional minor) numbers from a PostgreSQL version string; null if unrecognized. */
    fun parse(raw: String?): Parsed? {
        val text = raw?.trim().takeUnless { it.isNullOrEmpty() } ?: return null
        val match = VERSION_PATTERN.find(text) ?: return null
        val major = match.groupValues[1].toIntOrNull() ?: return null
        val minor = match.groupValues[2].takeIf(String::isNotEmpty)?.let { it.toIntOrNull() ?: return null } ?: 0
        return Parsed(major, minor)
    }

    /** Whether [version] meets or exceeds the documented minimum PostgreSQL version ([MIN_MAJOR].[MIN_MINOR]). */
    fun isSupported(version: Parsed): Boolean =
        version.major > MIN_MAJOR || (version.major == MIN_MAJOR && version.minor >= MIN_MINOR)

    /** Formats the startup warning for an unsupported PostgreSQL version. */
    fun warningMessage(detected: String, storeName: String): String =
        "PostgreSQL server for store $storeName reports version $detected, which is below the minimum supported " +
            "version $MIN_VERSION: query features such as SQL/JSON path functions may fail."

    /** Reads `server_version` from [dataSource] with one read-only statement. */
    fun readVersion(dataSource: DataSource): String? = dataSource.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(VERSION_QUERY).use { rs ->
                if (rs.next()) rs.getString(1) else null
            }
        }
    }

    /**
     * Probes [dataSource] at most once per [checked] guard and logs a `WARN` if below [MIN_VERSION]; a failed probe is
     * told to [observer].
     */
    fun checkOnce(
        checked: AtomicBoolean,
        dataSource: DataSource,
        storeName: String,
        observer: Observer = Observer.NONE,
    ) {
        if (!checked.compareAndSet(false, true)) return
        check(storeName, observer) { readVersion(dataSource) }
    }

    /**
     * Evaluates the version returned by [read] for [storeName], logging a `WARN` once when below [MIN_VERSION]; a
     * [read] that fails is told to [observer].
     */
    fun check(storeName: String, observer: Observer = Observer.NONE, read: () -> String?) {
        val raw = ServerVersionCheck.probe(
            target = storeName,
            observer = observer,
            onFailure = { failure ->
                log.debug("Unable to probe PostgreSQL server version for store {}.", storeName, failure.redacted())
            },
            read = read,
        ) ?: return
        val parsed = parse(raw)
        if (parsed == null) {
            log.debug("Unrecognized PostgreSQL server version [{}] for store {}.", raw, storeName)
            return
        }
        val detected = raw.trim()
        if (!isSupported(parsed)) {
            log.warn(warningMessage(detected, storeName))
        } else {
            log.debug("PostgreSQL server for store {} reports supported version {}.", storeName, detected)
        }
    }
}
