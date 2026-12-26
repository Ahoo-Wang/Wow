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

import co.elastic.clients.elasticsearch._types.mapping.Property
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotIndex
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

/** A field an index maps as [mapped] where its schema declares [declared], both Elasticsearch's names of a kind. */
internal data class InvalidField(val path: String, val mapped: String, val declared: String)

/**
 * What one index's mapping, as read, holds of a schema's payloads and what it lacks: the one answer the load of a
 * schema, its management and its inspection all act on ([ElasticsearchStateMappings]).
 */
internal class IndexStatePlan(
    val schema: LogicalQuerySchema,
    /** The mapping judged, as read. */
    val stored: ElasticsearchIndexMapping,
    /** The fields the index does not map. */
    val missing: List<String>,
    /** The fields the index maps with another kind than declared, which Elasticsearch cannot change in place. */
    val invalid: List<InvalidField>,
    /** The one request that maps every [missing] field, whichever payload it is of; null when none is. */
    val mapping: ObjectNode?,
    /** Those of [missing] whose earlier documents are indexed again once mapped ([ElasticsearchPayload.rewrites]). */
    val rewriting: List<String>,
    /** The fields that owe a rewrite once [mapping] is put: those the index records as owed, and [rewriting]. */
    val owed: List<String>,
    val budget: FieldBudget,
) {
    /** Whether the index exists and holds the whole schema as declared: nothing is left to map, or to report. */
    val ready: Boolean get() = !stored.provisional && missing.isEmpty() && invalid.isEmpty()

    val invalidPaths: List<String> get() = invalid.map { it.path }
}

/** Compares the payloads of a schema with an index's mapping: a pure function, which reads and writes nothing. */
internal object ElasticsearchIndexStatePlanner {
    /** The plan of the [payloads] of [schema], each at a top-level field of its own, on [stored]. */
    fun plan(
        schema: LogicalQuerySchema,
        stored: ElasticsearchIndexMapping,
        payloads: List<ElasticsearchPayload>,
    ): IndexStatePlan {
        val walks = payloads.mapNotNull { payload -> payload.value(schema)?.let { PayloadWalk(stored, payload, it) } }
        val rewriting = walks.filter { it.payload.rewrites }.flatMap { it.missing }
        val persisted = if (payloads.any { it.rewrites }) stored.owedRewrites else emptyList()
        val mapping = merged(walks.filter { it.missing.isNotEmpty() })
        return IndexStatePlan(
            schema = schema,
            stored = stored,
            missing = walks.flatMap { it.missing },
            invalid = walks.flatMap { it.invalid },
            mapping = mapping,
            rewriting = rewriting,
            owed = (persisted + rewriting).distinct(),
            budget = ElasticsearchFieldBudget.of(schema, stored, payloads, mapping),
        )
    }

    /** One mapping request of what every one of [walks] lacks; null when there is none. */
    private fun merged(walks: List<PayloadWalk>): ObjectNode? {
        if (walks.isEmpty()) return null
        return JsonNodeFactory.instance.objectNode().also { root ->
            val properties = root.putObject(PROPERTIES)
            walks.forEach { walk ->
                walk.payload.mapping(walk.properties).path(PROPERTIES).properties()
                    .forEach { (name, field) -> properties.set(name, field) }
            }
        }
    }
}

private const val PROPERTIES = "properties"

/** One walk of [payload]'s [value] against the mapping [existing]. */
private class PayloadWalk(
    private val existing: ElasticsearchIndexMapping,
    val payload: ElasticsearchPayload,
    value: QueryValueSchema,
) {
    private val mergesVariants = payload.mergesVariants
    val missing = mutableListOf<String>()
    val invalid = mutableListOf<InvalidField>()

    /** The payload's mapping, with only what the index lacks. */
    val properties: ObjectNode = properties(payload.path, value, ignoreFreeRoot = mergesVariants)

    /** The mapping of [value] at [path], with only what the index lacks. */
    private fun properties(path: String, value: QueryValueSchema, ignoreFreeRoot: Boolean = false): ObjectNode {
        val properties = nodes.objectNode()
        objectProperties(value, ignoreFreeRoot)
            ?.forEach { (name, child) -> field("$path.$name", child)?.let { properties.set(name, it) } }
        return nodes.objectNode().also { it.set(PROPERTIES, properties) }
    }

    /** The mapping of the field [path] of [value], or null when the index has it all or it maps nothing. */
    private fun field(path: String, value: QueryValueSchema): ObjectNode? {
        val single = value.mappable(mergesVariants) ?: return null
        return when {
            single.kind == QueryValueKind.OBJECT && single.additionalProperties != null ->
                leaf(path, Property.Kind.Flattened, flattened())
            single.kind == QueryValueKind.OBJECT -> container(path, Property.Kind.Object, single)
            single.kind == QueryValueKind.ARRAY -> {
                val items = checkNotNull(single.items).mappable(mergesVariants) ?: return null
                if (items.kind == QueryValueKind.OBJECT && items.additionalProperties == null) {
                    container(path, Property.Kind.Nested, items)
                } else {
                    field(path, items)
                }
            }
            single.kind == QueryValueKind.SCALAR -> scalar(path, single)
            else -> null
        }
    }

    private fun container(path: String, kind: Property.Kind, value: QueryValueSchema): ObjectNode? {
        val mapped = existing.fields[path]
        if (mapped != null && mapped.kind != kind) {
            otherwise(path, mapped, kind)
            // Elasticsearch maps no object over a value: it would refuse the request, every other field with it.
            if (mapped.kind !in CONTAINERS) return null
        }
        val children = properties(path, value)
        val hasChildren = !children.path(PROPERTIES).isEmpty
        return when {
            mapped != null && !hasChildren -> null
            mapped != null -> children.also { if (mapped.kind == Property.Kind.Nested) it.put("type", "nested") }
            else -> {
                if (kind == Property.Kind.Nested) missing += path
                children.also { if (kind == Property.Kind.Nested) it.put("type", "nested") }
                    .takeIf { hasChildren || kind == Property.Kind.Nested }
            }
        }
    }

    private fun scalar(path: String, value: QueryValueSchema): ObjectNode? {
        val types = value.valueTypes
        return when {
            value.semanticType == Temporal.Date && types == setOf(QueryValueType.STRING) ->
                leaf(path, Property.Kind.Date, date())
            types == setOf(QueryValueType.STRING) -> keywordLeaf(path, value.text)
            types == setOf(QueryValueType.INTEGER) -> leaf(path, Property.Kind.Long, typed("long"))
            types == setOf(QueryValueType.DECIMAL) || types == NUMBERS ->
                leaf(path, Property.Kind.Double, typed("double"))
            types == setOf(QueryValueType.BOOLEAN) -> leaf(path, Property.Kind.Boolean, typed("boolean"))
            else -> null
        }
    }

    private fun leaf(path: String, kind: Property.Kind, mapping: ObjectNode): ObjectNode? {
        val mapped = existing.fields[path]
        if (mapped == null) {
            missing += path
            return mapping
        }
        if (mapped.kind != kind) otherwise(path, mapped, kind)
        return null
    }

    /**
     * A string at [path]: a `keyword`, with its `text` field when [text]. An index that maps it as a `keyword`
     * without the `text` field gets the field added, its `ignore_above` restated as found; one that maps the `text`
     * field as anything but `text` reports it.
     */
    private fun keywordLeaf(path: String, text: Boolean): ObjectNode? {
        val mapped = existing.fields[path] ?: return keyword(text, payload.keywordLimit).also { missing += path }
        if (mapped.kind != Property.Kind.Keyword) {
            otherwise(path, mapped, Property.Kind.Keyword)
            return null
        }
        if (!text) return null
        val textPath = "$path.$TEXT_FIELD"
        val mappedText = existing.fields[textPath] ?: return keyword(true, mapped.ignoreAbove).also {
            missing += textPath
        }
        if (mappedText.kind != Property.Kind.Text) otherwise(textPath, mappedText, Property.Kind.Text)
        return null
    }

    private fun otherwise(path: String, mapped: ElasticsearchMappedField, declared: Property.Kind) {
        invalid += InvalidField(path, mapped.kind.label(), declared.label())
    }

    private fun objectProperties(value: QueryValueSchema, ignoreFreeRoot: Boolean): Map<String, QueryValueSchema>? =
        value.mappable(mergesVariants, ignoreFreeRoot)?.takeIf { it.kind == QueryValueKind.OBJECT }?.properties

    private companion object {
        val nodes: JsonNodeFactory = JsonNodeFactory.instance
        val NUMBERS = setOf(QueryValueType.INTEGER, QueryValueType.DECIMAL)
        val CONTAINERS = setOf(Property.Kind.Object, Property.Kind.Nested)

        /** The `text` field of a string marked as prose; full-text searches bind it by this name. */
        const val TEXT_FIELD = "text"

        /** Elasticsearch's name of a kind; a plugin's own kind has none. */
        fun Property.Kind.label(): String = jsonValue() ?: name

        fun typed(type: String): ObjectNode = nodes.objectNode().put("type", type)

        /** A `keyword` capped at [ignoreAbove] when it is set, with a `text` field when [text]. */
        fun keyword(text: Boolean, ignoreAbove: Int?): ObjectNode = typed("keyword").also { keyword ->
            ignoreAbove?.let { keyword.put("ignore_above", it) }
            if (text) keyword.putObject("fields").set(TEXT_FIELD, typed("text"))
        }

        /**
         * A `date`, which keeps milliseconds: a filter compares a date at its millisecond on every store, and a sort
         * takes two instants within one as equal. Not a `date_nanos`, which holds about 1970 to 2262 only: any other
         * date would lose its index without an error, as the indices ignore what a field cannot hold.
         */
        fun date(): ObjectNode = typed("date").put("format", "strict_date_optional_time||epoch_millis")

        fun flattened(): ObjectNode =
            typed("flattened").put("ignore_above", ElasticsearchSnapshotIndex.KEYWORD_LIMIT)
    }
}
