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

import me.ahoo.wow.api.aggregate.AggregateType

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
 *
 * When a former name is shared by several aggregates of the Manifest (prefix pairs such as `a-b.c` and `a.b-c`, or
 * suffix pairs such as `order` and `order_state`), ownership is checked against `wow_catalog` first
 * ([ClickHouseStatements.catalogOwner]): tables recorded for another aggregate or role are ignored, and shared names
 * without catalog confirmation are never offered for `RENAME TABLE` (#8990).
 */
internal object FormerTables {
    /**
     * Former table and view names (`<ctx>_<agg>_<suffix>`, [ClickHouseSinkSchema.formerNamesOf]) shared by several of
     * [types], each with the aggregates that share it.
     */
    fun ambiguousOf(types: Collection<AggregateType>): Map<String, List<AggregateType>> =
        types.distinct()
            .flatMap { type -> ClickHouseSinkSchema.formerNamesOf(type).keys.map { it to type } }
            .groupBy({ it.first }, { it.second })
            .filterValues { it.size > 1 }

    /**
     * The warning of [schema]'s tables and views left under their former names in its database, or null when there is
     * none: a table or view counts only when its comment says the Sink's format ([ClickHouseSinkSchema.hasFormat]),
     * `wow_catalog` does not record it as another aggregate's or role's, and it is either unambiguous within the
     * Manifest or confirmed as [schema]'s by `wow_catalog`.
     */
    suspend fun warningOf(
        schema: ClickHouseSinkSchema,
        statements: ClickHouseStatements,
        ambiguous: Map<String, List<AggregateType>> = emptyMap(),
    ): String? {
        val present = ClickHouseSinkSchema.formerNamesOf(schema.type).filterKeys { former ->
            ClickHouseSinkSchema.hasFormat(statements.comment(schema.database, former))
        }
        if (present.isEmpty()) {
            return null
        }
        val ownership = classify(schema, statements, present, ambiguous)
        val owned = present.filterKeys { ownership[it] == Ownership.OWN }
        if (owned.isEmpty()) {
            return null
        }
        val unconfirmed = present.filterKeys { ownership[it] == Ownership.AMBIGUOUS }
        val database = schema.database
        val views = setOf(schema.stateView, schema.eventsView, schema.stateFlat)
        val (leftViews, leftTables) = owned.entries.partition { it.value in views }
        val names = "The ClickHouse tables of ${schema.type} in $database are left under the names a release " +
            "candidate's Sink gave them: ${owned.keys.joinToString(", ")}. This Sink writes " +
            "${owned.values.joinToString(", ")} instead, and no longer writes the old ones"
        if (leftTables.isEmpty()) {
            return "$names: drop them."
        }
        val preamble = "$names. Datasets and analytics sources naming them read their rows, frozen, until they are " +
            "pointed at the new names. Under ddl validate or none, the Sink creates nothing: create the new tables " +
            "and views first."
        val replay = "until the new tables are filled again from the beginning of the log, which a Sink generation " +
            "above the one that wrote them does ($GENERATION_KEYS, ${ClickHouseSinkProvider.DEFAULT_GENERATION} by " +
            "default: if it is set to theirs, raise it by one), then drop them"
        if (unconfirmed.isNotEmpty()) {
            val shared = unconfirmed.keys.joinToString(", ")
            val others = unconfirmed.keys.flatMap { ambiguous[it].orEmpty() }
                .distinct()
                .filter { it != schema.type }
                .joinToString(", ")
            return "$preamble Because $shared is also a former name of $others and wow_catalog does not confirm its " +
                "owner, do not rename the old tables by hand: leave them $replay."
        }
        val drops = leftViews.joinToString(", ") { schema.qualified(it.key) }
        val renames = leftTables.joinToString(", ") { (former, name) ->
            "${schema.qualified(former)} TO ${schema.qualified(name)}"
        }
        return "$preamble Either leave the old ones $replay; or, for tables a Sink created on one node, not a " +
            "cluster's, stop every node, " +
            (if (drops.isEmpty()) "" else "drop the views $drops, ") +
            "drop the new views and then the new tables if a node created them, RENAME TABLE $renames, set the " +
            "generation to the one that wrote them (1 unless it was raised) and start: the Sink creates the views " +
            "again and resumes into the renamed tables. A later rebuild then raises the generation above every one " +
            "that ran, ${ClickHouseSinkProvider.DEFAULT_GENERATION + 1} if this version ran with its default."
    }

    private enum class Ownership { OWN, FOREIGN, AMBIGUOUS }

    private suspend fun classify(
        schema: ClickHouseSinkSchema,
        statements: ClickHouseStatements,
        present: Map<String, String>,
        ambiguous: Map<String, List<AggregateType>>,
    ): Map<String, Ownership> {
        val roles = mapOf(
            schema.stateEvents to CatalogEntries.STATE_EVENTS,
            schema.state to CatalogEntries.STATE,
            schema.events to CatalogEntries.EVENTS,
            schema.stateFlat to CatalogEntries.STATE_FLAT,
        )
        val result = HashMap<String, Ownership>(present.size)
        for ((former, current) in present) {
            val role = roles[current] ?: continue
            val owner = statements.catalogOwner(schema.database, former)
            result[former] = when {
                owner != null ->
                    if (owner.type == schema.type && owner.role == role) Ownership.OWN else Ownership.FOREIGN
                former in ambiguous -> Ownership.AMBIGUOUS
                else -> Ownership.OWN
            }
        }
        val byCurrent = present.entries.associate { (former, current) -> current to former }
        classifyView(
            byCurrent[schema.stateView],
            listOf(byCurrent[schema.stateEvents], byCurrent[schema.state]),
            ambiguous,
            result,
        )
        classifyView(
            byCurrent[schema.eventsView],
            listOf(byCurrent[schema.stateEvents], byCurrent[schema.events]),
            ambiguous,
            result,
        )
        return result
    }

    private fun classifyView(
        view: String?,
        tables: List<String?>,
        ambiguous: Map<String, List<AggregateType>>,
        result: MutableMap<String, Ownership>,
    ) {
        if (view == null) {
            return
        }
        val deps = tables.mapNotNull { result[it] }
        result[view] = when {
            Ownership.FOREIGN in deps -> Ownership.FOREIGN
            view !in ambiguous -> Ownership.OWN
            deps.isNotEmpty() && deps.all { it == Ownership.OWN } -> Ownership.OWN
            else -> Ownership.AMBIGUOUS
        }
    }

    private const val GENERATION_KEYS = "wow.clickhouse.sink.generation, or its store's sink.generation"
}
