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
    /** The documented minimum version, as startup warnings show it. */
    const val MIN_VERSION: String = "7.0"

    private const val FIELD_VERSION = "version"
    private const val FIELD_VERSION_ARRAY = "versionArray"

    private val log = LoggerFactory.getLogger(MongoServerVersion::class.java)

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
        ServerVersionCheck.check(
            subject = "MongoDB server for store $storeName",
            target = storeName,
            observer = observer,
            minimum = MIN_VERSION,
            debug = { msg, err -> if (err != null) log.debug(msg, err.redacted()) else log.debug(msg) },
            read = read,
        )?.let { detected -> log.warn(warningMessage(detected, storeName)) }
    }
}
