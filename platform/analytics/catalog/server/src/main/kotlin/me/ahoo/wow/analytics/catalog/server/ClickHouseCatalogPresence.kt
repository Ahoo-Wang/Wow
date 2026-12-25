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

import kotlinx.coroutines.CancellationException
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.clickhouse.ClickHouseMetadata
import me.ahoo.wow.clickhouse.ClickHouseSql
import me.ahoo.wow.clickhouse.ObjectLookup
import me.ahoo.wow.clickhouse.sink.ClickHouseCatalog
import me.ahoo.wow.clickhouse.sink.ClickHouseCatalogProtocol
import tools.jackson.databind.JsonNode
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * Raised when the analytics catalog's ClickHouse account lacks visibility on `<database>.wow_catalog`
 * (`EXISTS TABLE` failed with `ACCESS_DENIED` 497 or returned `1` while `system.tables` omitted the row),
 * distinguishing a grant-hidden catalog table from an absent one.
 */
class ClickHouseCatalogHiddenException(
    val database: String,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * Tracks per-database `wow_catalog` presence and trustworthiness with TTL caching for confirmed states (`ABSENT`,
 * `PRESENT`, `TRUSTWORTHY`), while refusing grant-hidden tables with [ClickHouseCatalogHiddenException] without
 * caching them.
 */
@OptIn(InternalWowApi::class)
internal class ClickHouseCatalogPresence(
    private val metadataTtl: Duration = ClickHouseWarehouseCatalog.DEFAULT_METADATA_TTL,
    private val clock: () -> Long = System::nanoTime,
    private val queryRows: suspend (sql: String, parameters: Map<String, Any>) -> List<JsonNode>,
) {
    private enum class CatalogState {
        ABSENT,
        PRESENT,
        TRUSTWORTHY,
    }

    private data class CachedCatalogState(
        val state: CatalogState,
        val checkedAtNanos: Long,
    )

    private val catalogStates = ConcurrentHashMap<String, CachedCatalogState>()
    private val hiddenTables = ConcurrentHashMap<Pair<String, String>, Long>()

    /**
     * Ensures [database] has a trustworthy `wow_catalog`, returning `true` when verified, `false` when confirmed
     * absent, or throwing [ClickHouseCatalogHiddenException] when hidden and [IllegalStateException] when untrusted.
     */
    suspend fun requireTrustworthy(database: String): Boolean {
        when (freshEntry(database)?.state) {
            CatalogState.ABSENT -> return false
            CatalogState.TRUSTWORTHY -> return true
            CatalogState.PRESENT, null -> Unit
        }
        return probing(database) {
            val lookup = ClickHouseMetadata.lookup(
                read = {
                    queryRows(ClickHouseCatalogProtocol.ENGINE_PROBE_SQL, mapOf("database" to database))
                        .firstOrNull()?.text("engine")
                },
                exists = { existsCatalog(database) },
            )
            when (lookup) {
                ObjectLookup.Absent -> {
                    cacheState(database, CatalogState.ABSENT)
                    false
                }
                ObjectLookup.Hidden -> throw hidden(database)
                is ObjectLookup.Present -> {
                    verifyWriter(database, lookup.value)
                    cacheState(database, CatalogState.TRUSTWORTHY)
                    true
                }
            }
        }
    }

    /**
     * Checks whether [database] has a `wow_catalog` table, returning `true` when present, `false` when confirmed
     * absent, or throwing [ClickHouseCatalogHiddenException] when hidden (never cached).
     */
    suspend fun isPresent(database: String): Boolean {
        freshEntry(database)?.let { return it.state != CatalogState.ABSENT }
        return probing(database) {
            val lookup = ClickHouseMetadata.lookup(
                read = {
                    queryRows(ClickHouseCatalogProtocol.EXISTS_PROBE_SQL, mapOf("database" to database))
                        .firstOrNull()?.text("name")
                },
                exists = { existsCatalog(database) },
            )
            when (lookup) {
                ObjectLookup.Absent -> {
                    cacheState(database, CatalogState.ABSENT)
                    false
                }
                ObjectLookup.Hidden -> throw hidden(database)
                is ObjectLookup.Present -> {
                    cacheState(database, CatalogState.PRESENT)
                    true
                }
            }
        }
    }

    /**
     * Reconciles a batched `system.tables` observation for [database]: when [listed] is `true`, preserves
     * `TRUSTWORTHY` or caches `PRESENT`; when `false`, reuses cached `ABSENT` within [metadataTtl] or verifies
     * absence via `EXISTS TABLE`, throwing [ClickHouseCatalogHiddenException] if hidden (never cached).
     */
    suspend fun observe(database: String, listed: Boolean): Boolean {
        if (listed) {
            if (freshEntry(database)?.state != CatalogState.TRUSTWORTHY) {
                cacheState(database, CatalogState.PRESENT)
            }
            return true
        }
        if (freshEntry(database)?.state == CatalogState.ABSENT) {
            return false
        }
        return probing(database) {
            when (ClickHouseMetadata.existence { existsCatalog(database) }) {
                ObjectLookup.Absent -> {
                    cacheState(database, CatalogState.ABSENT)
                    false
                }
                ObjectLookup.Hidden -> throw hidden(database)
                is ObjectLookup.Present -> {
                    val found = queryRows(ClickHouseCatalogProtocol.EXISTS_PROBE_SQL, mapOf("database" to database))
                        .isNotEmpty()
                    if (!found) throw hidden(database)
                    if (freshEntry(database)?.state != CatalogState.TRUSTWORTHY) {
                        cacheState(database, CatalogState.PRESENT)
                    }
                    true
                }
            }
        }
    }

    /** Clears cached `wow_catalog` presence state for [database]. */
    fun invalidate(database: String) {
        catalogStates.remove(database)
    }

    /**
     * Looks up a backing table's metadata with three-valued visibility ([ObjectLookup]), caching only real
     * `ACCESS_DENIED` (497) outcomes for [metadataTtl] (never caching an `EXISTS = 1` + empty re-read drop race).
     * When [prescanned] is provided, a hit avoids any query; when [queryOnMiss] is `false`, a miss in [prescanned]
     * proceeds directly to `EXISTS TABLE` without a redundant `system.tables` read.
     */
    suspend fun <T : Any> lookupTable(
        database: String,
        table: String,
        prescanned: T?,
        queryOnMiss: Boolean,
        read: suspend (String, String) -> T?,
    ): ObjectLookup<T> {
        val key = database to table
        val listed = prescanned ?: if (queryOnMiss) read(database, table) else null
        if (listed != null) {
            hiddenTables.remove(key)
            return ObjectLookup.Present(listed)
        }
        if (isHiddenTableCached(key)) return ObjectLookup.Hidden
        return when (ClickHouseMetadata.existence { existsTable(database, table) }) {
            ObjectLookup.Absent -> {
                hiddenTables.remove(key)
                ObjectLookup.Absent
            }
            ObjectLookup.Hidden -> {
                cacheHiddenTable(key)
                ObjectLookup.Hidden
            }
            is ObjectLookup.Present -> {
                val reread = read(database, table)
                if (reread != null) {
                    hiddenTables.remove(key)
                    ObjectLookup.Present(reread)
                } else {
                    // EXISTS=1 followed by an empty re-read may be a concurrent drop race; do not cache Hidden.
                    ObjectLookup.Hidden
                }
            }
        }
    }

    private fun isHiddenTableCached(key: Pair<String, String>): Boolean {
        if (metadataTtl.isZero) return false
        val checkedAt = hiddenTables[key] ?: return false
        return clock() - checkedAt < metadataTtl.toNanos()
    }

    private fun cacheHiddenTable(key: Pair<String, String>) {
        if (!metadataTtl.isZero) {
            hiddenTables[key] = clock()
        }
    }

    private suspend fun existsTable(database: String, table: String): Boolean = ClickHouseMetadata.decodeExists(
        queryRows(ClickHouseMetadata.existsTableSql(database, table), emptyMap()),
    )

    private suspend inline fun <T> probing(database: String, block: () -> T): T = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") // Any probe failure or refusal clears cached catalog metadata.
        failure: Exception,
    ) {
        invalidate(database)
        throw failure
    }

    private suspend fun verifyWriter(database: String, engine: String) {
        val columnRows = queryRows(ClickHouseCatalogProtocol.COLUMNS_PROBE_SQL, mapOf("database" to database))
        if (columnRows.isEmpty()) {
            throw hidden(database)
        }
        val writer = columnRows.singleOrNull { it.text("name") == ClickHouseCatalog.WRITER }
        ClickHouseCatalogProtocol.verifyTrustworthy(
            database = database,
            engine = engine,
            hasWriterColumn = writer != null,
            writerKind = writer?.text("default_kind").orEmpty(),
            writerExpression = writer?.text("default_expression").orEmpty(),
        )
    }

    private suspend fun existsCatalog(database: String): Boolean = existsTable(database, ClickHouseCatalog.TABLE)

    private fun freshEntry(database: String): CachedCatalogState? {
        if (metadataTtl.isZero) return null
        val entry = catalogStates[database] ?: return null
        return if (clock() - entry.checkedAtNanos < metadataTtl.toNanos()) entry else null
    }

    private fun cacheState(database: String, state: CatalogState) {
        if (!metadataTtl.isZero) {
            catalogStates[database] = CachedCatalogState(state, clock())
        }
    }

    private fun JsonNode.text(name: String): String = get(name)?.asString().orEmpty()

    internal companion object {
        fun hidden(database: String, cause: Throwable? = null): ClickHouseCatalogHiddenException =
            ClickHouseCatalogHiddenException(database, hiddenMessage(database), cause)

        fun hiddenMessage(database: String): String =
            "Cannot inspect $database.${ClickHouseCatalog.TABLE}: the analytics catalog's ClickHouse account lacks " +
                "visibility on it. Run `GRANT SELECT ON ${ClickHouseSql.qualified(database, ClickHouseCatalog.TABLE)} " +
                "TO <account>`."
    }
}
