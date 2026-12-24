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

package me.ahoo.wow.clickhouse.sink

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import me.ahoo.wow.clickhouse.ClickHouseFailures

/**
 * Unsettled `wow_catalog` description state for a sink: the [database] and [tables] that currently lack an up-to-date
 * row, and why — [missingColumns] of `wow_catalog`, the failure's exception class [error], or a symbolic [reason]
 * (never a raw failure message).
 */
internal data class CatalogIssue(
    val database: String,
    val tables: List<String>,
    val missingColumns: List<String> = emptyList(),
    val error: String? = null,
    val reason: String? = null,
) {
    fun detail(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "database" to database,
        "tables" to tables,
    ).apply {
        if (missingColumns.isNotEmpty()) put("missingColumns", missingColumns)
        if (error != null) put("error", error)
        if (reason != null) put("reason", reason)
    }
}

/**
 * Appends one [ClickHouseSink]'s `wow_catalog` rows and tracks any tables whose rows could not be written so node
 * health and background retries observe unsettled catalog metadata without failing the Sink's data writes.
 *
 * A database without any `wow_catalog` table (`UNKNOWN_TABLE`, code 60) clears the issue and reports settled, since
 * deployments that do not run the analytics catalog may omit `wow_catalog`.
 */
internal class ClickHouseCatalogWriter(
    private val schema: ClickHouseSinkSchema,
    private val statements: ClickHouseStatements,
    catalogProvider: () -> List<CatalogEntry>,
    private val instanceId: String,
) {
    private val catalog by lazy(catalogProvider)

    /** The `wow_catalog` rows appended last; null before the first successful write. */
    @Volatile
    private var described: String? = null

    /** Current unsettled catalog write issue, or null when settled. */
    @Volatile
    var issue: CatalogIssue? = null
        private set

    /** Key of the last warning logged while unsettled, cleared on recovery so retries do not flood logs. */
    @Volatile
    private var lastWarningKey: Any? = null

    /** Keys of `ALTER TABLE` warnings already logged during `addMissingColumns()`, cleared on success. */
    private val loggedAlters = HashSet<Triple<String, String, Int?>>()

    /**
     * Appends the [catalog] entries of the tables, with their uuids, when they differ from the ones appended last (a
     * view replaced has another uuid). A failure is logged and recorded in [issue] without failing the Sink's writes.
     *
     * Returns `true` when every table is described (or `wow_catalog` does not exist in the database), `false` when at
     * least one table's row could not be written and background retries should continue.
     */
    suspend fun describe(): Boolean {
        if (catalog.isEmpty()) {
            issue = null
            lastWarningKey = null
            loggedAlters.clear()
            return true
        }
        val rows = ArrayList<String>(catalog.size)
        val missingUuids = ArrayList<String>()
        try {
            for (entry in catalog) {
                val uuid = statements.uuid(schema.database, entry.table)
                if (uuid == null) {
                    missingUuids += entry.table
                } else {
                    rows += ClickHouseCatalog.rowOf(schema.database, entry, uuid)
                }
            }
            val text = rows.joinToString(separator = "\n", postfix = "\n")
            if (rows.isNotEmpty() && text != described) {
                statements.insert(
                    schema.qualified(ClickHouseCatalog.TABLE),
                    text.toByteArray(Charsets.UTF_8),
                    // Of this instance: a replicated table drops a repeated token's rows whichever account sends them.
                    "catalog:$instanceId:" + ClickHouseCatalog.sha256(text),
                )
                described = text
            }
            if (missingUuids.isNotEmpty()) {
                recordMissingUuids(missingUuids)
                return false
            }
            issue = null
            lastWarningKey = null
            loggedAlters.clear()
            return true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // The catalog never fails the Sink's writes.
            failure: Exception,
        ) {
            if (ClickHouseFailures.codeOf(failure) == ClickHouseFailures.UNKNOWN_TABLE_CODE) {
                warnOnce(UNKNOWN_TABLE_WARNING) {
                    logger.warn(failure) {
                        "The wow_catalog rows of ${schema.type} in ${schema.database} were not written: " +
                            "${schema.database}.${ClickHouseCatalog.TABLE} does not exist."
                    }
                }
                issue = null
                return true
            }
            recordFailure(failure)
            return false
        }
    }

    /** Health details for [issue], or empty when settled. */
    fun issues(): Map<String, Any?> = issue?.let { mapOf(CATALOG to it.detail()) } ?: emptyMap()

    /**
     * Adds the columns Wow added within the format ([ClickHouseCatalog.ADDITIVE_COLUMNS]) that an existing
     * `wow_catalog` lacks, leaving existing and operator-defined columns untouched. A failure is logged once per
     * `(sql, exception class, ClickHouse code)` and never fails the Sink's writes.
     */
    suspend fun addMissingColumns(lackingOverride: List<ClickHouseColumn>? = null) {
        val actual = statements.columns(schema.database, ClickHouseCatalog.TABLE)
        if (actual.none { it.name == "format" } || actual.none { it.name == "fingerprint" }) {
            return
        }
        val lacking = lackingOverride ?: ClickHouseCatalog.lacking(actual)
        if (lacking.isEmpty()) {
            loggedAlters.clear()
            return
        }
        val engine = statements.engine(schema.database, ClickHouseCatalog.TABLE)
        ClickHouseCatalog.addColumns(schema.database, lacking, engine).forEach { sql ->
            try {
                statements.execute(sql)
                loggedAlters.removeIf { it.first == sql }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (
                @Suppress("TooGenericExceptionCaught") // Migrating wow_catalog never fails the Sink's writes.
                failure: Exception,
            ) {
                val key = Triple(sql, failure.javaClass.name, ClickHouseFailures.codeOf(failure))
                if (loggedAlters.add(key)) {
                    logger.warn(failure) { "Failed to migrate ${schema.database}.${ClickHouseCatalog.TABLE}: $sql" }
                }
            }
        }
    }

    private fun recordMissingUuids(missingUuids: List<String>) {
        warnOnce(UUID_UNREADABLE to missingUuids) {
            logger.warn {
                "No uuid of ${missingUuids.joinToString { "${schema.database}.$it" }} is readable: " +
                    "wow_catalog gets no row of it."
            }
        }
        issue = CatalogIssue(schema.database, missingUuids, reason = UUID_UNREADABLE)
    }

    private suspend fun recordFailure(failure: Exception) {
        val tables = catalog.map { it.table }
        val missing = missingColumnsOrEmpty()
        if (missing.isNotEmpty()) {
            val missingNames = missing.map { it.name }
            warnOnce(MISSING_COLUMNS_WARNING to missingNames) {
                val engine = catalogEngineOrNull()
                val alters = ClickHouseCatalog.addColumns(schema.database, missing, engine)
                logger.warn(failure) {
                    "The wow_catalog rows of ${schema.type} in ${schema.database} were not written because " +
                        "${schema.database}.${ClickHouseCatalog.TABLE} lacks ${missingNames.joinToString()}. " +
                        "Run: ${alters.joinToString("; ")}"
                }
            }
            issue = CatalogIssue(schema.database, tables, missingColumns = missingNames)
        } else {
            warnOnce(ERROR_WARNING to (failure.javaClass.name to ClickHouseFailures.codeOf(failure))) {
                logger.warn(failure) {
                    "The wow_catalog rows of ${schema.type} in ${schema.database} were not written."
                }
            }
            issue = CatalogIssue(schema.database, tables, error = failure.javaClass.name)
        }
    }

    private inline fun warnOnce(key: Any, log: () -> Unit) {
        if (lastWarningKey != key) {
            lastWarningKey = key
            log()
        }
    }

    private suspend fun missingColumnsOrEmpty(): List<ClickHouseColumn> = try {
        val actual = statements.columns(schema.database, ClickHouseCatalog.TABLE)
        if (actual.isEmpty()) emptyList() else ClickHouseCatalog.missingColumns(actual)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") // Column inspection is best-effort diagnostics on catalog write failure.
        _: Exception,
    ) {
        emptyList()
    }

    private suspend fun catalogEngineOrNull(): ClickHouseEngine? = try {
        statements.engine(schema.database, ClickHouseCatalog.TABLE)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") // Engine inspection is best-effort diagnostics on catalog write failure.
        _: Exception,
    ) {
        null
    }

    internal companion object {
        const val CATALOG: String = "catalog"
        const val UUID_UNREADABLE: String = "uuid-unreadable"
        private const val UNKNOWN_TABLE_WARNING: String = "unknown-table"
        private const val MISSING_COLUMNS_WARNING: String = "missing-columns"
        private const val ERROR_WARNING: String = "error"
        private val logger = KotlinLogging.logger {}
    }
}
