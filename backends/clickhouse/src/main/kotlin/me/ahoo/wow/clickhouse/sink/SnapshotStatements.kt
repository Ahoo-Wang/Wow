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

import me.ahoo.wow.api.aggregate.AggregateRef
import tools.jackson.databind.node.ObjectNode
import java.io.OutputStream

/**
 * Per-`prepare()` metadata cache over [delegate] for [database] and [names].
 *
 * When [delegate] supports [ClickHouseStatements.snapshot] (as [ClientStatements] does), a single pair of batched
 * `system.tables` + `system.columns` queries satisfies every `comment`, `columns`, `uuid`, `engine`, `definition`,
 * and `view` lookup during `prepare()`. When [delegate] does not implement `snapshot` (returning null, as test doubles
 * do), individual lookups are still cached for the duration of `prepare()`.
 *
 * Any DDL statement run through [execute] invalidates the cache so subsequent validation sees post-DDL server state.
 */
internal class SnapshotStatements(
    private val delegate: ClickHouseStatements,
    private val database: String,
    private val names: Set<String>,
    private val includeColumns: Boolean = true,
) : ClickHouseStatements {
    private var snapshotLoaded = false
    private var metadata: DatabaseMetadata? = null

    private val comments = HashMap<Pair<String, String>, String?>()
    private val columnsByTable = HashMap<Pair<String, String>, List<ClickHouseColumn>>()
    private val uuids = HashMap<Pair<String, String>, String?>()
    private val engines = HashMap<Pair<String, String>, ClickHouseEngine?>()
    private val definitions = HashMap<Pair<String, String>, String?>()
    private val views = HashMap<Pair<String, String>, ClickHouseMaterializedView?>()

    override val writerAccount: String? get() = delegate.writerAccount

    private suspend fun snapshot(): DatabaseMetadata? {
        if (!snapshotLoaded) {
            metadata = delegate.snapshot(database, names, includeColumns)
            snapshotLoaded = true
        }
        return metadata
    }

    private fun invalidate() {
        snapshotLoaded = false
        metadata = null
        comments.clear()
        columnsByTable.clear()
        uuids.clear()
        engines.clear()
        definitions.clear()
        views.clear()
    }

    override suspend fun execute(sql: String) {
        delegate.execute(sql)
        invalidate()
    }

    override suspend fun insert(table: String, token: String, write: (OutputStream) -> Unit) =
        delegate.insert(table, token, write)

    override suspend fun insert(table: String, body: ByteArray, token: String) =
        delegate.insert(table, body, token)

    override suspend fun catalogAlreadyDescribed(
        database: String,
        expected: Map<String, Pair<String, String>>,
    ): Boolean = delegate.catalogAlreadyDescribed(database, expected)

    override suspend fun columns(database: String, name: String): List<ClickHouseColumn> {
        if (includeColumns && database == this.database && name in names) {
            snapshot()?.let { return it.columns[name].orEmpty() }
        }
        val key = database to name
        return if (key in columnsByTable) {
            columnsByTable.getValue(key)
        } else {
            delegate.columns(database, name).also { columnsByTable[key] = it }
        }
    }

    override suspend fun uuid(database: String, name: String): String? {
        if (database == this.database && name in names) {
            snapshot()?.let { return it.tables[name]?.uuid }
        }
        val key = database to name
        return if (key in uuids) {
            uuids[key]
        } else {
            delegate.uuid(database, name).also { uuids[key] = it }
        }
    }

    override suspend fun comment(database: String, name: String): String? {
        if (database == this.database && name in names) {
            snapshot()?.let { return it.tables[name]?.comment }
        }
        val key = database to name
        return if (key in comments) {
            comments[key]
        } else {
            delegate.comment(database, name).also { comments[key] = it }
        }
    }

    override suspend fun engine(database: String, name: String): ClickHouseEngine? {
        if (database == this.database && name in names) {
            snapshot()?.let { return it.engineOf(name) }
        }
        val key = database to name
        return if (key in engines) {
            engines[key]
        } else {
            delegate.engine(database, name).also { engines[key] = it }
        }
    }

    override suspend fun definition(database: String, name: String): String? {
        if (database == this.database && name in names) {
            snapshot()?.let { return it.definitionOf(name) }
        }
        val key = database to name
        return if (key in definitions) {
            definitions[key]
        } else {
            delegate.definition(database, name).also { definitions[key] = it }
        }
    }

    override suspend fun view(database: String, name: String): ClickHouseMaterializedView? {
        if (database == this.database && name in names) {
            snapshot()?.let { snap ->
                return snap.tables[name]?.let {
                    ClickHouseMaterializedView.of(
                        database = database,
                        engine = it.engine,
                        asSelect = it.asSelect,
                        createTableQuery = it.createTableQuery,
                    )
                }
            }
        }
        val key = database to name
        return if (key in views) {
            views[key]
        } else {
            delegate.view(database, name).also { views[key] = it }
        }
    }

    override suspend fun catalogOwner(database: String, name: String): CatalogOwner? =
        delegate.catalogOwner(database, name)

    override suspend fun serverVersion(): String? = delegate.serverVersion()

    override suspend fun stateRows(database: String, name: String, refs: Collection<AggregateRef>): List<ObjectNode> =
        delegate.stateRows(database, name, refs)
}
