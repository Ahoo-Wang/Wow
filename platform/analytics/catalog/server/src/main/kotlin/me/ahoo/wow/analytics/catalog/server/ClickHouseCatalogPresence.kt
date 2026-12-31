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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.clickhouse.ClickHouseMetadata
import me.ahoo.wow.clickhouse.ClickHouseSql
import me.ahoo.wow.clickhouse.ObjectLookup
import me.ahoo.wow.clickhouse.sink.ClickHouseCatalog
import me.ahoo.wow.clickhouse.sink.ClickHouseCatalogProtocol
import tools.jackson.databind.JsonNode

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
 * Asks the server, each time, whether a database has a `wow_catalog` and whether its rows may be trusted, and tells a
 * table that a missing grant hides ([ClickHouseCatalogHiddenException], [ObjectLookup.Hidden]) from an absent one. It
 * remembers no answer: a `wow_catalog` created, dropped or replaced since the last call is seen by the next.
 */
@OptIn(InternalWowApi::class)
internal class ClickHouseCatalogPresence(
    private val queryRows: suspend (sql: String, parameters: Map<String, Any>) -> List<JsonNode>,
) {
    /**
     * Ensures [database] has a trustworthy `wow_catalog`, returning `true` when verified, `false` when confirmed
     * absent, or throwing [ClickHouseCatalogHiddenException] when hidden and [IllegalStateException] when untrusted.
     */
    suspend fun requireTrustworthy(database: String): Boolean {
        val lookup = ClickHouseMetadata.lookup(
            read = {
                queryRows(ClickHouseCatalogProtocol.ENGINE_PROBE_SQL, mapOf("database" to database))
                    .firstOrNull()?.text("engine")
            },
            exists = { existsCatalog(database) },
        )
        return when (lookup) {
            ObjectLookup.Absent -> false
            ObjectLookup.Hidden -> throw hidden(database)
            is ObjectLookup.Present -> {
                verifyWriter(database, lookup.value)
                true
            }
        }
    }

    /**
     * Whether [database] has a `wow_catalog`, given whether a batched `system.tables` read [listed] it. One that was
     * not listed is asked about with `EXISTS TABLE`, throwing [ClickHouseCatalogHiddenException] if it is hidden.
     */
    suspend fun observe(database: String, listed: Boolean): Boolean {
        if (listed) return true
        return when (ClickHouseMetadata.existence { existsCatalog(database) }) {
            ObjectLookup.Absent -> false
            ObjectLookup.Hidden -> throw hidden(database)
            is ObjectLookup.Present -> {
                // Created since the batched read, or hidden from it.
                val found = queryRows(ClickHouseCatalogProtocol.EXISTS_PROBE_SQL, mapOf("database" to database))
                    .isNotEmpty()
                if (!found) throw hidden(database)
                true
            }
        }
    }

    /**
     * Looks up a backing table's metadata with three-valued visibility ([ObjectLookup]). When [prescanned] is
     * provided, no query is made; when [queryOnMiss] is `false`, a miss in [prescanned] proceeds directly to
     * `EXISTS TABLE` without a redundant `system.tables` read.
     */
    suspend fun <T : Any> lookupTable(
        database: String,
        table: String,
        prescanned: T?,
        queryOnMiss: Boolean,
        read: suspend (String, String) -> T?,
    ): ObjectLookup<T> {
        val listed = prescanned ?: if (queryOnMiss) read(database, table) else null
        if (listed != null) return ObjectLookup.Present(listed)
        return when (ClickHouseMetadata.existence { existsTable(database, table) }) {
            ObjectLookup.Absent -> ObjectLookup.Absent
            ObjectLookup.Hidden -> ObjectLookup.Hidden
            is ObjectLookup.Present -> read(database, table)?.let { ObjectLookup.Present(it) } ?: ObjectLookup.Hidden
        }
    }

    private suspend fun existsTable(database: String, table: String): Boolean = ClickHouseMetadata.decodeExists(
        queryRows(ClickHouseMetadata.existsTableSql(database, table), emptyMap()),
    )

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
