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

package me.ahoo.wow.analytics.catalog.server

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.suspendCancellableCoroutine
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableName
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import kotlin.coroutines.resumeWithException

/** Lightweight table metadata captured during a batched `system.tables` scan for read-mode evaluation. */
internal data class ScannedTableMeta(
    val engine: String,
    val engineFull: String,
    val sortingKey: String,
)

/**
 * A `Distributed` table and the table of this server it reads. Of which cluster's nodes is not asked: one over another
 * cluster's table of the same name counts as over this server's, the side that protects more.
 */
internal data class WarehouseSpread(val whole: WarehouseTableName, val local: WarehouseTableName)

internal object ClickHouseWarehouseSpreads {
    private val logger = KotlinLogging.logger {}

    fun spreadOf(
        database: String,
        name: String,
        engineFull: String,
        unreadDefinitions: MutableSet<String>,
    ): WarehouseSpread? {
        val whole = WarehouseTableName(database, name)
        val local = DistributedTable.localOf(whole.database, engineFull)
        if (local == null && unreadDefinitions.add("${whole.database}.${whole.table}")) {
            logger.warn {
                "The catalog cannot tell which table ${whole.database}.${whole.table} is over: what a wow_catalog row says " +
                    "of either holds for that one alone. Its reviewer has to look."
            }
        }
        return local?.let { WarehouseSpread(whole, it) }
    }

    /** The tables [spreads] links to [table], over it or under it, through any number of them; not itself. */
    fun sameRows(
        table: WarehouseTableName,
        spreads: List<WarehouseSpread>,
        databases: List<String>,
    ): List<WarehouseTableName> {
        val found = linkedSetOf(table)
        val next = ArrayDeque(listOf(table))
        while (next.isNotEmpty()) {
            val at = next.removeFirst()
            spreads.forEach { (whole, local) ->
                val other = if (whole == at) local else whole.takeIf { local == at }
                if (other != null && found.add(other)) next += other
            }
        }
        return found.filter { it != table && it.database in databases }
    }

    fun changesFor(
        database: String,
        listingsByDb: Map<String, Map<String, String>>,
        spreads: List<WarehouseSpread>,
        databases: List<String>,
    ): Map<String, String> {
        val listing = listingsByDb[database].orEmpty()
        // What changes of the rows of a table changes what is said of each one that has the same rows.
        val linked = spreads.flatMap { listOf(it.whole, it.local) }.filter { it.database == database }.distinct()
        val said = linked.associate { table ->
            table.table to sameRows(table, spreads, databases).mapNotNull { other ->
                val token = listingsByDb[other.database]?.get(other.table) ?: return@mapNotNull null
                if (other.database == database) "${other.table}=$token" else "${other.database}.${other.table}=$token"
            }.sorted()
        }.filterValues { it.isNotEmpty() }
        return listing + said.mapValues { (table, others) -> (listOfNotNull(listing[table]) + others).joinToString("|") }
    }
}

/**
 * Waits for the client's response, which the caller closes; one that arrives after the wait was cancelled is closed
 * here, since nothing else holds it, which releases its HTTP connection to the client's pool (#5796, #9303).
 *
 * The client's future is not cancelled: cancelled, it would drop the response its request still returns. A client
 * with synchronous operations (client-v2's default) answers with a future already completed, so the response is the
 * caller's at once.
 */
internal suspend fun <R : AutoCloseable> CompletableFuture<R>.awaitResponse(): R =
    suspendCancellableCoroutine { continuation ->
        whenComplete { response, failure ->
            if (failure == null) {
                // Nobody waits for a late response: closing it is cleanup, never a failure of its own.
                continuation.resume(response) { _, late, _ -> runCatching { late.close() } }
            } else {
                continuation.resumeWithException((failure as? CompletionException)?.cause ?: failure)
            }
        }
    }
