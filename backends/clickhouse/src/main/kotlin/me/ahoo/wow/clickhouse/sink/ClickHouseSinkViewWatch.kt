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

import me.ahoo.wow.clickhouse.ObjectLookup
import me.ahoo.wow.spi.sink.SinkCheckpoints
import me.ahoo.wow.spi.sink.SinkRefusedException

/**
 * What a [ClickHouseSink] knows of the materialized views that fill `_state` and `_events` from each insert into the
 * base table ([ClickHouseSinkSchema.target]). Such an insert succeeds without them, and then its records never reach
 * those tables, so a write takes the views [watched] before its inserts and asks [missedSince] once they are in.
 *
 * Under `ddl=none` nothing is known until the base table was seen, or is hidden by a missing grant: an operator may
 * create it at any later time, without its views, and no insert would fail over that.
 */
internal class ClickHouseSinkViewWatch(
    private val schema: ClickHouseSinkSchema,
    private val statements: ClickHouseStatements,
    private val validator: ClickHouseSinkValidator,
) {
    /**
     * The views the last preparation saw on this node, with their uuids; null while none has seen the base table. Empty
     * without the history, on a coordinator of a cluster, and for views the account may not see.
     */
    @Volatile
    var watched: Map<String, String?>? = null
        private set

    /** With `ddl=none`, whether the last check found no base table, whose creation makes the next one due. */
    @Volatile
    var awaitsBaseTable: Boolean = false
        private set

    /** With `ddl=none`, whether the tables were never checked, their base table's absence not even known. */
    val unchecked: Boolean get() = watched == null && !awaitsBaseTable

    /** Watches the views of [snapshot], which found the base table. */
    fun watch(snapshot: TableMetadataSnapshot) {
        watched = validator.visibleViews(snapshot)
        awaitsBaseTable = false
    }

    /** With `ddl=none`, whether to check the tables now: never checked, or the base table they lacked is there. */
    suspend fun isCheckDue(): Boolean = unchecked || (awaitsBaseTable && isBaseTableListed())

    /**
     * What `ddl=none` still checks of the tables an operator made: their formats, and that the views are there beside
     * the base table. Without that table nothing is refused, and the check stays open ([awaitsBaseTable]).
     */
    suspend fun checkUnchecked(processor: String, sinkCheckpoints: SinkCheckpoints?): TableMetadataSnapshot {
        val snapshot = validator.checkFormats()
        val missing = validator.missingViews(snapshot)
        if (missing.isNotEmpty()) {
            validator.checkNotRemoved(processor, sinkCheckpoints, snapshot = snapshot)
            throw SinkRefusedException(validator.missingViewsMessage(missing))
        }
        val baseTableKnown = snapshot.comment(schema.target) != null ||
            statements.tableExists(schema.database, schema.target) == ObjectLookup.Hidden
        if (baseTableKnown) {
            watch(snapshot)
        } else {
            watched = null
            awaitsBaseTable = true
        }
        return snapshot
    }

    /**
     * The views that inserts since they were [before] may have missed: those gone or made again since. When no base
     * table was known before them, and it is there now, it was created meanwhile, and its views maybe after the records.
     */
    suspend fun missedSince(before: Map<String, String?>?): List<String> = when {
        before != null -> validator.lostOf(before)
        schema.views.isNotEmpty() && isBaseTableListed() -> schema.views
        else -> emptyList()
    }

    private suspend fun isBaseTableListed(): Boolean =
        schema.target in statements.visibleUuids(schema.database, listOf(schema.target))
}
