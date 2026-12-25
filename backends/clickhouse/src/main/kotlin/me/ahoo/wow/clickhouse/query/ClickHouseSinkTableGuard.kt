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

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.clickhouse.ObjectLookup
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkProvider
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.spi.sink.SinkCheckpoints

/**
 * Guards ClickHouse dataset metadata reads against deleted or unreadable Sink tables and backing objects (#10433):
 * runs before cold-start provisional / rebuilding fallbacks so a removed or grant-denied table answers HTTP 409 rather
 * than empty or rebuilding `0`.
 */
internal class ClickHouseSinkTableGuard(
    private val executor: ClickHouseExecutor,
    private val sinkCheckpoints: SinkCheckpoints?,
) {
    internal suspend fun isSinkRemoved(type: AggregateType): Boolean {
        val checkpoints = sinkCheckpoints ?: return false
        val processor = checkpoints.processorOf(type, ClickHouseSinkProvider.TYPE) ?: return true
        return checkpoints.hasAdvanced(type, processor)
    }

    /**
     * Whether [type]'s ClickHouse sink keeps history (`_state_events`, `_state_mv`): honours explicit
     * `history.enabled` when set; when unset, returns `true` on a node running the ClickHouse sink (its default), or
     * `null` on a query-only node where the sink's setting is unknown.
     */
    private fun keepsHistory(type: AggregateType): Boolean? {
        val checkpoints = sinkCheckpoints ?: return false
        checkpoints.settingOf(type, ClickHouseSinkProvider.TYPE, ClickHouseSinkProvider.HISTORY_ENABLED.key)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { raw ->
                val where = "wow.aggregates.[${type.context}.${type.name}].sinks." +
                    "${ClickHouseSinkProvider.TYPE}.${ClickHouseSinkProvider.HISTORY_ENABLED.key}"
                return ClickHouseSinkProvider.HISTORY_ENABLED.parse(raw, where)
            }
        return if (checkpoints.processorOf(type, ClickHouseSinkProvider.TYPE) != null) true else null
    }

    suspend fun checkMissingSinkTable(
        dataset: AggregateType,
        database: String,
        table: String,
        type: AggregateType,
        deferAccessDenied: Boolean = false,
    ) {
        if (sinkCheckpoints == null) return
        // system.tables omits objects when the account lacks grants; EXISTS TABLE tells absent (0) from denied (497).
        val existence = executor.existsLookup(database, table)
        val failure: Exception? = when {
            existence == ObjectLookup.Hidden && deferAccessDenied ->
                ClickHouseTableAccessDeniedException(database, table)
            existence != ObjectLookup.Absent ->
                QueryDatasetUnavailableException.sinkTableUnreadable(dataset, database, table)
            isSinkRemoved(type) ->
                QueryDatasetUnavailableException.sinkTableRemoved(dataset, database, listOf(table))
            else -> null
        }
        if (failure != null) throw failure
    }

    suspend fun checkBackingTables(
        dataset: AggregateType,
        database: String,
        type: AggregateType,
        always: List<String>,
        history: List<String>,
    ) {
        if (sinkCheckpoints == null || (always.isEmpty() && history.isEmpty())) return
        val missingAlways = always.filterNot { executor.tableExists(database, it) }
        val keeps = keepsHistory(type)
        val missingHistory = when {
            history.isEmpty() || keeps == false -> emptyList()
            else -> {
                val gone = history.filterNot { executor.tableExists(database, it) }
                // When history.enabled is unknown on a query-only node, both history objects absent together is a
                // valid history.enabled=false layout; only one missing means a half-dropped history pipeline -> 409.
                if (keeps == null && gone.size == history.size) emptyList() else gone
            }
        }
        val missing = missingAlways + missingHistory
        if (missing.isNotEmpty() && isSinkRemoved(type)) {
            throw QueryDatasetUnavailableException.sinkTableRemoved(dataset, database, missing)
        }
    }
}
