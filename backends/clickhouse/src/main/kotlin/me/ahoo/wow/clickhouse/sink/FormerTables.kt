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

/**
 * The tables and views of an aggregate that a release candidate's Sink left under the names it gave them
 * ([ClickHouseSinkSchema.formerNamesOf], `<ctx>_<agg>_<suffix>`), which no Sink writes any more: the Sink names its
 * tables `<ctx>__<agg>__<suffix>` (#8640), and warns of the old ones once, before its first check of its tables.
 *
 * Nothing is refused and nothing is changed: the old tables keep answering their names, frozen at the upgrade, and the
 * new ones are filled by the Sink's generation, 2 by default ([ClickHouseSinkProvider.DEFAULT_GENERATION]), from the
 * beginning of the log. The warning names the two ways out, neither of which loses a row: drop the old tables once the
 * new ones are filled again; or, for the tables a Sink created on one node, rename them with every node stopped and
 * resume the generation that wrote them.
 */
internal object FormerTables {
    /**
     * The warning of [schema]'s tables and views left under their former names in its database, or null when there is
     * none: a table or view counts only when its comment says the Sink's format ([ClickHouseSinkSchema.hasFormat]).
     */
    suspend fun warningOf(schema: ClickHouseSinkSchema, statements: ClickHouseStatements): String? {
        val left = ClickHouseSinkSchema.formerNamesOf(schema.type).filterKeys { former ->
            ClickHouseSinkSchema.hasFormat(statements.comment(schema.database, former))
        }
        if (left.isEmpty()) {
            return null
        }
        val database = schema.database
        val views = setOf(schema.stateView, schema.eventsView, schema.stateFlat)
        val (leftViews, leftTables) = left.entries.partition { it.value in views }
        val names = "The ClickHouse tables of ${schema.type} in $database are left under the names a release " +
            "candidate's Sink gave them: ${left.keys.joinToString(", ")}. This Sink writes " +
            "${left.values.joinToString(", ")} instead, and no longer writes the old ones"
        if (leftTables.isEmpty()) {
            return "$names: drop them."
        }
        val drops = leftViews.joinToString(", ") { schema.qualified(it.key) }
        val renames = leftTables.joinToString(", ") { (former, name) ->
            "${schema.qualified(former)} TO ${schema.qualified(name)}"
        }
        return "$names. Datasets and analytics sources naming them read their rows, frozen, until they are pointed " +
            "at the new names. Under ddl validate or none, the Sink creates nothing: create the new tables and views " +
            "first. Either leave the old ones until the new tables are filled again from the beginning of the log, " +
            "which a Sink generation above the one that wrote them does ($GENERATION_KEYS, " +
            "${ClickHouseSinkProvider.DEFAULT_GENERATION} by default: if it is set to theirs, raise it by one), then " +
            "drop them; or, for tables a Sink created on one node, not a cluster's, stop every node, " +
            (if (drops.isEmpty()) "" else "drop the views $drops, ") +
            "drop the new views and then the new tables if a node created them, RENAME TABLE $renames, set the " +
            "generation to the one that wrote them (1 unless it was raised) and start: the Sink creates the views " +
            "again and resumes into the renamed tables. A later rebuild then raises the generation above every one " +
            "that ran, ${ClickHouseSinkProvider.DEFAULT_GENERATION + 1} if this version ran with its default."
    }

    private const val GENERATION_KEYS = "wow.clickhouse.sink.generation, or its store's sink.generation"
}
