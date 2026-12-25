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

package me.ahoo.wow.clickhouse.query

import com.clickhouse.client.api.Client
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.clickhouse.ClickHouseServerVersion
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkSchema
import me.ahoo.wow.query.backend.CachedQueryBindings
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.dataset.AggregateLogPresence
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetSources
import me.ahoo.wow.spi.sink.SinkCheckpoints
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tracks whether a cold-start Sink [table] is still missing while the [aggregate]'s event log already holds commits.
 *
 * Once the log reports at least one commit, that fact is remembered (logs are append-only) so the log is not queried
 * repeatedly while the Sink catches up; [markPresent] clears [rebuilding] as soon as ClickHouse reports the table.
 */
internal class ColdStartStatus(
    val table: ClickHouseTable,
    val aggregate: AggregateType,
    private val logs: AggregateLogPresence,
) {
    private val committed = AtomicBoolean(false)

    @Volatile
    var rebuilding: Boolean = false
        private set

    fun markPresent() {
        rebuilding = false
    }

    suspend fun checkMissing(): Boolean {
        val has = committed.get() || logs.hasCommits(aggregate).also { if (it) committed.set(true) }
        rebuilding = has
        return has
    }
}

/**
 * The ClickHouse dataset backend: binds each declared dataset to the table
 * or view its storage binding names ([ClickHouseDatasetStorage]), with the facts [ClickHouseQuerySchemaAdapter] reads
 * from `system.columns`. A host builds one over the client-v2 [client] the Sink writes with.
 */
class ClickHouseDatasetBindings @InternalWowApi constructor(
    private val client: Client,
    private val options: ClickHouseDatasetOptions,
    /** What the tables of its datasets hold: the Sink's tables of the node's Manifest; none known by default. */
    private val sources: QueryDatasetSources,
    /** Tells whether an aggregate's log already holds commits when a cold-start Sink table is missing. */
    private val logs: AggregateLogPresence = AggregateLogPresence.NONE,
    /** Host checkpoint lookup, used to refuse queries when a Sink table or backing object was removed. */
    private val sinkCheckpoints: SinkCheckpoints? = null,
) : CachedQueryBindings<QueryDataset>(QueryDataset::name), QueryDatasetSources by sources {
    @JvmOverloads
    constructor(
        client: Client,
        options: ClickHouseDatasetOptions = ClickHouseDatasetOptions(),
        sources: QueryDatasetSources = QueryDatasetSources.NONE,
    ) : this(client, options, sources, AggregateLogPresence.NONE, sinkCheckpoints = null)

    private val executor = ClickHouseExecutor(
        client,
        options.settings,
        killTimeoutMillis = ClickHouseExecutor.killTimeoutMillis(client),
    )
    private val guard = ClickHouseSinkTableGuard(executor, sinkCheckpoints)
    private val versionChecked = AtomicBoolean(false)

    private suspend fun checkServerVersionOnce() {
        ClickHouseServerVersion.checkOnce(versionChecked, executor::serverVersion)
    }

    override fun createBinding(key: QueryDataset): QueryBackendBinding<QueryBackend> {
        val storage = ClickHouseDatasetStorage.of(key, options.database)
        val chSources = sources as? ClickHouseDatasetSources
        val coldStart = chSources?.provisionalTable(storage)
            ?.let { ColdStartStatus(it.table, it.aggregate, logs) }
        val lineage = chSources?.lineage(storage)
        val metadata = tableMetadataOf(key, storage, lineage)
        val access = accessOf(key, storage)
        val backingState = backingStateOf(storage)
        val backingAggregate = lineage?.type ?: key.scope.access?.aggregate
        val isBackingStateRemoved: (suspend () -> Boolean)? = backingAggregate?.let { type ->
            suspend { guard.isSinkRemoved(type) }
        }
        return QueryBackendBinding(
            ClickHouseDatasetQueryBackend(
                key,
                storage,
                executor,
                metadata,
                access,
                options.maxOffsetWindow,
                coldStart,
                backingState,
                isBackingStateRemoved,
            ),
            ClickHouseQuerySchemaAdapter(
                key,
                storage,
                metadata,
                options.maxOffsetWindow,
                coldStart,
                backingState,
                isBackingStateDenied = { stateName -> executor.isAccessDenied(storage.database, stateName) },
            ),
        )
    }

    private fun tableMetadataOf(
        key: QueryDataset,
        storage: ClickHouseDatasetStorage,
        lineage: ClickHouseDatasetSources.SinkTableLineage?,
    ): ClickHouseTableMetadata = ClickHouseTableMetadata(options.metadataTtl) {
        checkServerVersionOnce()
        val table = try {
            executor.table(storage.database, storage.table)
        } catch (missing: ClickHouseTableMissingException) {
            if (lineage != null) {
                guard.checkMissingSinkTable(key.name, storage.database, storage.table, lineage.type)
            }
            throw missing
        }
        if (lineage != null) {
            guard.checkBackingTables(
                key.name,
                storage.database,
                lineage.type,
                lineage.alwaysBacking,
                lineage.historyBacking,
            )
        }
        table
    }

    private fun accessOf(key: QueryDataset, storage: ClickHouseDatasetStorage): ClickHouseDatasetAccess? =
        key.scope.access?.let { bound ->
            val state = ClickHouseSinkSchema.stateOf(bound.aggregate)
            val columns = ClickHouseTableMetadata(options.metadataTtl) {
                val table = try {
                    executor.table(options.database, state)
                } catch (missing: ClickHouseTableMissingException) {
                    guard.checkMissingSinkTable(
                        key.name,
                        options.database,
                        state,
                        bound.aggregate,
                        deferAccessDenied = true,
                    )
                    throw missing
                }
                val historyBacking = listOf(
                    ClickHouseSinkSchema.stateEventsOf(bound.aggregate),
                    ClickHouseSinkSchema.stateViewOf(bound.aggregate),
                )
                guard.checkBackingTables(key.name, options.database, bound.aggregate, emptyList(), historyBacking)
                table
            }
            ClickHouseDatasetAccess(key, options.database, columns, storage)
        }

    private fun backingStateOf(storage: ClickHouseDatasetStorage): ClickHouseTableMetadata? {
        if (!storage.table.endsWith(ClickHouseQuerySchemaAdapter.STATE_FLAT_SUFFIX)) return null
        val stateName = storage.table.removeSuffix(ClickHouseQuerySchemaAdapter.STATE_FLAT_SUFFIX) +
            ClickHouseQuerySchemaAdapter.STATE_SUFFIX
        return ClickHouseTableMetadata(options.metadataTtl) { executor.table(storage.database, stateName) }
    }
}
