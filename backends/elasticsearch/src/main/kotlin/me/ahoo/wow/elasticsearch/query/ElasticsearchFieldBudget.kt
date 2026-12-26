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

package me.ahoo.wow.elasticsearch.query

import me.ahoo.wow.elasticsearch.ElasticsearchAccessPresence
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.query.schema.LogicalQuerySchema
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/**
 * The fields an index would hold once a plan is mapped, against its `index.mapping.total_fields.limit` (#10757):
 * Elasticsearch refuses a whole mapping request that passes it, every field of the request with it.
 */
internal data class FieldBudget(
    /** The index's `index.mapping.total_fields.limit`. */
    val limit: Int,
    /** The fields the index holds, as Elasticsearch counts them ([ElasticsearchIndexMapping.fieldCount]). */
    val stored: Int,
    /** The fields the plan's request adds: objects, nested lists and `text` sub-fields among them. */
    val planned: Int,
    /** The access markers (`access_present.<name>`) the index's documents add, one per attribute not marked yet. */
    val reserved: Int,
    /** Whether the name resolves to several physical indices whose existing fields may differ. */
    val multiIndex: Boolean = false,
) {
    val total: Int get() = stored + planned + reserved

    /**
     * Whether the plan does not fit; one that adds nothing always does, whatever the index holds already, and an alias
     * over several physical indices relies on Elasticsearch's refusal rather than double-counting fields one index
     * already holds.
     */
    val exceeded: Boolean get() = !multiIndex && planned > 0 && total > limit
}

/**
 * Counts a plan's [FieldBudget] and says how to raise the limit it does not fit. The access markers are kept free
 * though no request maps them: a document that marks an attribute maps its marker dynamically, and Elasticsearch would
 * refuse the document, parking its aggregate, on an index the plan filled to its limit. Dynamic `schedules` keys on a
 * snapshot index (3 to 5 fields per key) are not known ahead of time and therefore not counted here, so operators of
 * scheduled aggregates should leave headroom above this budget.
 */
internal object ElasticsearchFieldBudget {
    const val SETTING = "index.mapping.total_fields.limit"

    /** Where a field's mapping holds fields of its own: an object's properties, a value's multi-fields. */
    private val CHILDREN = listOf("properties", "fields")

    /** The limits a refusal suggests are whole thousands. */
    private const val STEP = 1_000

    /** The budget of [mapping], the request that maps what [stored] lacks of [schema]'s [payloads]; null adds none. */
    fun of(
        schema: LogicalQuerySchema,
        stored: ElasticsearchIndexMapping,
        payloads: List<ElasticsearchPayload>,
        mapping: ObjectNode?,
    ): FieldBudget = FieldBudget(
        limit = stored.fieldLimit,
        stored = stored.fieldCount,
        planned = mapping?.let { paths("", it) }.orEmpty().count { it !in stored.fields },
        reserved = markers(schema, payloads).count { it !in stored.fields },
        multiIndex = stored.multiIndex,
    )

    /** Every field [node], a mapping, names below [prefix], whether it holds a value or only fields. */
    private fun paths(prefix: String, node: JsonNode): List<String> =
        CHILDREN.flatMap { node.path(it).properties() }.flatMap { (name, child) ->
            val path = "$prefix$name"
            listOf(path) + paths("$path.", child)
        }

    /** The marker of each access attribute [schema] declares, when [payloads] map them. */
    private fun markers(schema: LogicalQuerySchema, payloads: List<ElasticsearchPayload>): List<String> =
        payloads.filterIsInstance<ElasticsearchPayload.Access>().flatMap { access ->
            access.value(schema)?.properties?.keys.orEmpty()
                .mapNotNull { ElasticsearchAccessPresence.markerOf("${access.path}.$it") }
        }

    /** Why the fields of [budget] are not mapped on [index], and how its operator makes room for them. */
    fun refusal(index: String, budget: FieldBudget): String {
        val reserved = if (budget.reserved == 0) {
            ""
        } else {
            ", and ${budget.reserved} more are kept free for the access markers " +
                "(${ElasticsearchAccessPresence.FIELD}.<name>) its documents add"
        }
        val concrete = ElasticsearchIndices.concreteOf(index)
        return "The Elasticsearch index [$index] cannot map every field its schema declares: it holds " +
            "${budget.stored} fields and would gain ${budget.planned}$reserved, ${budget.total} in all, where its " +
            "$SETTING is ${budget.limit}. An object, a nested list and the text sub-field of a string marked as " +
            "prose count as a field each; a map (flattened) counts as one, whatever its keys. Dynamic schedules keys " +
            "on a snapshot index (3 to 5 fields per key) are not counted, so leave headroom when aggregates schedule " +
            "work. Nothing was mapped. Raise the limit on the index, " +
            "PUT /$index/_settings {\"$SETTING\": ${suggested(budget)}}, then start the node again (one that runs " +
            "loads the schema again by itself), and set it in an index template that matches the concrete index " +
            "[$concrete] (for example, index_patterns [\"$index*\"]), so that an index created later has it too."
    }

    /** The next whole thousand above what [budget] needs and what it has. */
    private fun suggested(budget: FieldBudget): Long = (maxOf(budget.total, budget.limit).toLong() / STEP + 1) * STEP
}
