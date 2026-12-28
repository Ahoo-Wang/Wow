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

package me.ahoo.wow.mongo

import com.mongodb.client.MongoClient
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.redacted
import me.ahoo.wow.spi.store.ServerVersionCheck
import org.bson.Document
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration

/**
 * Probes the MongoDB server version once at startup and warns once when it is below the documented minimum
 * (`documentation/docs/en/operate/mongodb.md`: MongoDB 7.0 or later).
 *
 * The probe is a single read-only `buildInfo` command and never refuses startup: a read that fails is told to the
 * node's observer ([ServerVersionCheck]) and logged at `DEBUG`, a version it does not recognize logged at `DEBUG`.
 */
internal object MongoServerVersion {
    /** Documented minimum MongoDB major version (`documentation/docs/en/operate/mongodb.md`). */
    const val MIN_MAJOR: Int = 7

    /** Documented minimum MongoDB minor version (`documentation/docs/en/operate/mongodb.md`). */
    const val MIN_MINOR: Int = 0

    /** Human-readable minimum version string shown in startup warnings. */
    const val MIN_VERSION: String = "7.0"

    private const val FIELD_VERSION = "version"
    private const val FIELD_VERSION_ARRAY = "versionArray"

    private val VERSION_PATTERN = Regex("^(\\d+)\\.(\\d+)(?:\\.(\\d+))?")
    private val log = LoggerFactory.getLogger(MongoServerVersion::class.java)

    internal data class Parsed(val major: Int, val minor: Int)

    /** Parses the leading `major.minor` numbers from a MongoDB version string (e.g. `8.0.4`, `7.0.0-rc0`); null if unrecognized. */
    fun parse(raw: String?): Parsed? {
        val text = raw?.trim().takeUnless { it.isNullOrEmpty() } ?: return null
        val match = VERSION_PATTERN.find(text) ?: return null
        val major = match.groupValues[1].toIntOrNull() ?: return null
        val minor = match.groupValues[2].toIntOrNull() ?: return null
        return Parsed(major, minor)
    }

    /** Extracts the version string from a MongoDB `buildInfo` response document, falling back to `versionArray`. */
    fun extractVersion(buildInfo: Document): String? {
        val version = buildInfo.getString(FIELD_VERSION)?.trim()?.takeIf(String::isNotEmpty)
        if (version != null) return version
        val array = buildInfo[FIELD_VERSION_ARRAY] as? List<*> ?: return null
        if (array.size < 2) return null
        val major = (array[0] as? Number)?.toInt() ?: return null
        val minor = (array[1] as? Number)?.toInt() ?: return null
        val patch = (array.getOrNull(2) as? Number)?.toInt()
        return if (patch != null) "$major.$minor.$patch" else "$major.$minor"
    }

    /** Whether [version] meets or exceeds the documented minimum MongoDB version ([MIN_MAJOR].[MIN_MINOR]). */
    fun isSupported(version: Parsed): Boolean =
        version.major > MIN_MAJOR || (version.major == MIN_MAJOR && version.minor >= MIN_MINOR)

    /** Formats the startup warning for an unsupported MongoDB version. */
    fun warningMessage(detected: String, storeName: String): String =
        "MongoDB server for store $storeName reports version $detected, which is below the minimum supported " +
            "version $MIN_VERSION: aggregation features such as \$percentile may fail."

    /** Reads the server version from [client] via one read-only `buildInfo` command on [database]. */
    fun readVersion(client: MongoClient, database: String, operationTimeout: Duration): String? =
        extractVersion(MongoDatabases.of(client, database, operationTimeout).runCommand(Document("buildInfo", 1)))

    /**
     * Probes [client] at most once per [checked] guard and logs a `WARN` if below [MIN_VERSION]; a failed probe is told
     * to [observer].
     */
    fun checkOnce(
        checked: AtomicBoolean,
        client: MongoClient,
        database: String,
        operationTimeout: Duration,
        storeName: String,
        observer: Observer = Observer.NONE,
    ) {
        if (!checked.compareAndSet(false, true)) return
        check(storeName, observer) { readVersion(client, database, operationTimeout) }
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
                log.debug("Unable to probe MongoDB server version for store {}.", storeName, failure.redacted())
            },
            read = read,
        ) ?: return
        val parsed = parse(raw)
        if (parsed == null) {
            log.debug("Unrecognized MongoDB server version [{}] for store {}.", raw, storeName)
            return
        }
        val detected = raw.trim()
        if (!isSupported(parsed)) {
            log.warn(warningMessage(detected, storeName))
        } else {
            log.debug("MongoDB server for store {} reports supported version {}.", storeName, detected)
        }
    }
}
