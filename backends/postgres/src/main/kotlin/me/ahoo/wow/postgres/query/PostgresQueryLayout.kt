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

package me.ahoo.wow.postgres.query

import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.postgres.query.PostgresSnapshotSqlCompiler.Companion.keepsState
import me.ahoo.wow.spi.json.query.SnapshotFields
import tools.jackson.databind.node.ObjectNode
import java.sql.ResultSet

/**
 * How one kind of query table is read: the snapshot table of an aggregate type ([SNAPSHOT]) or
 * its log table ([PostgresEventQueryLayout.EVENTS]). The SQL compilers and the backend share everything else.
 *
 * - [expressions]: the column and SQL expression of each field;
 * - [select]: the `SELECT` list a row of a [Projection] needs;
 * - [tieBreakers]: the physical fields, with their columns, that end a list's and an offset page's order so it is
 *   total (each not already sorted by), in the order of the model's unique key, as a cursor's: the tenant first;
 * - [edgeTieBreakers]: the columns that order the rows of an `ANY`, `FIRST` or `LAST` metric tied on its field;
 * - [tenant]: the physical field of the tenant among them, a constant of the order under a pinned tenant;
 * - [record]: the record of one row read by [select];
 * - [scope]: the condition a row is a record of the model at all, which every statement adds to its query's filter
 *   ([where]): a log table's rows of a stream, not its voids; none for the snapshot table.
 */
internal class PostgresQueryLayout(
    val expressions: PostgresQueryExpressions,
    val select: (Projection) -> String,
    val tieBreakers: List<Pair<String, String>>,
    val edgeTieBreakers: List<String> = tieBreakers.map { (_, column) -> column },
    val tenant: String,
    val record: (ResultSet, Projection) -> ObjectNode,
    val scope: String? = null,
) {
    /** [filter], the SQL of a query's filter, within the layout's [scope]. */
    fun where(filter: String): String = scope?.let { "$it AND ($filter)" } ?: filter

    companion object {
        /**
         * The snapshot table: by tenant, then aggregate id, its key, whose index gives that order (an edge metric's
         * ties by aggregate id, then tenant, as MongoDB's); the state only read when the projection keeps it.
         */
        val SNAPSHOT: PostgresQueryLayout = PostgresQueryLayout(
            expressions = PostgresSnapshotQueryExpressions,
            select = PostgresSnapshotSqlCompiler::select,
            tieBreakers = listOf(
                SnapshotFields.TENANT_ID to "tenant_id",
                SnapshotFields.AGGREGATE_ID to "aggregate_id",
            ),
            edgeTieBreakers = listOf("aggregate_id", "tenant_id"),
            tenant = SnapshotFields.TENANT_ID,
            record = { row, projection -> PostgresQueryBackend.record(row, projection.keepsState()) },
        )
    }
}
