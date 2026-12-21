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

package me.ahoo.wow.postgres.subscription

import me.ahoo.wow.postgres.PostgresTimeouts
import me.ahoo.wow.postgres.suppressCleanup
import java.sql.Connection
import kotlin.time.Duration

/**
 * The connection a [PostgresLeaseStore] borrowed and keeps, with what it changed on it: the autocommit flag to restore
 * ([restoreAutoCommit]) and the isolation it had ([originalIsolation]).
 */
internal class PinnedLeaseConnection(
    val connection: Connection,
    val restoreAutoCommit: Boolean,
    val originalIsolation: Int?,
) {
    /** Restores the borrowed connection's isolation and autocommit (when still open) before returning it to the pool. */
    fun release() {
        var primary: Throwable? = null
        if (!connection.isClosed) {
            if (originalIsolation != null) {
                primary = suppressCleanup(primary) {
                    connection.transactionIsolation = originalIsolation
                }
            }
            if (restoreAutoCommit) {
                primary = suppressCleanup(primary) { connection.autoCommit = false }
            }
        }
        primary = suppressCleanup(primary) { connection.close() }
        if (primary != null) {
            throw primary
        }
    }
}

/**
 * Runs [block] with [connection] waiting at most [within] for a reply, when that is shorter than its own network
 * timeout, and gives it its own back after; a connection the timeout closed keeps none.
 */
internal inline fun <T> bounded(connection: Connection, within: Duration?, block: () -> T): T {
    val own = connection.networkTimeout
    val millis = within?.inWholeMilliseconds?.coerceIn(1, Int.MAX_VALUE.toLong())?.toInt()
    if (millis == null || own in 1..millis) {
        return block()
    }
    connection.setNetworkTimeout(PostgresTimeouts.DIRECT, millis)
    try {
        return block()
    } finally {
        // A connection whose timeout cannot be given back is closed: the next operation fails on it, gives it up.
        if (!connection.isClosed) {
            runCatching { connection.setNetworkTimeout(PostgresTimeouts.DIRECT, own) }
                .onFailure { runCatching { connection.close() } }
        }
    }
}
