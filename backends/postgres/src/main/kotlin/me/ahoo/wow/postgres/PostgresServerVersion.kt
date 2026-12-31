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
    /** The documented minimum version, as startup warnings show it. */
    const val MIN_VERSION: String = "15"

    /** Read-only query returning PostgreSQL's `server_version` parameter (e.g. `17.0 (Debian ...)`). */
    const val VERSION_QUERY: String = "SELECT current_setting('server_version')"

    /** `server_version` as a server writes it: `17.0 (Debian ...)`, and `18beta1` before a release. */
    val VERSION_PATTERN: Regex = Regex("^(?:PostgreSQL\\s+)?(\\d+)(?:\\.(\\d+))?", RegexOption.IGNORE_CASE)
    private val log = LoggerFactory.getLogger(PostgresServerVersion::class.java)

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
        ServerVersionCheck.check(
            subject = "PostgreSQL server for store $storeName",
            target = storeName,
            observer = observer,
            minimum = MIN_VERSION,
            pattern = VERSION_PATTERN,
            debug = { msg, err -> if (err != null) log.debug(msg, err.redacted()) else log.debug(msg) },
            read = read,
        )?.let { detected -> log.warn(warningMessage(detected, storeName)) }
    }
}
