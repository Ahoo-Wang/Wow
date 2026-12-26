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

import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotIndex
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryPathSegment
import me.ahoo.wow.query.schema.QueryPathTemplate
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.alternativesOrSelf
import me.ahoo.wow.query.schema.isFreeObject
import me.ahoo.wow.spi.json.query.EventFields
import me.ahoo.wow.spi.json.query.EventStreamFields
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

/**
 * Where a payload whose fields [ElasticsearchStateMappings] maps lies in a document: its dotted [path], its logical
 * [value] in a model's schema, and the mapping request that adds [properties][mapping] to it.
 */
internal interface ElasticsearchPayload {
    val path: String

    /** Whether the variants of a union payload (the events' bodies) map together, each field once. */
    val mergesVariants: Boolean

    /** The `ignore_above` of the payload's strings, null for none: a longer string is kept unindexed. */
    val keywordLimit: Int? get() = ElasticsearchSnapshotIndex.KEYWORD_LIMIT

    /**
     * Whether the documents written before a field was mapped may hold values of it, and are indexed again once it is
     * ([ElasticsearchStateMappings.rewrite]): those of a payload the index does not map dynamically do.
     */
    val rewrites: Boolean get() = true

    fun value(schema: LogicalQuerySchema): QueryValueSchema?

    fun mapping(properties: ObjectNode): ObjectNode

    /** A payload at the root of each document: a snapshot's `state`. */
    open class Root(override val path: String) : ElasticsearchPayload {
        override val mergesVariants: Boolean get() = false

        override fun value(schema: LogicalQuerySchema): QueryValueSchema? = schema.root.properties[path]

        override fun mapping(properties: ObjectNode): ObjectNode = JsonNodeFactory.instance.objectNode().also { root ->
            root.putObject("properties").set(path, properties)
        }
    }

    /**
     * The access attributes at the root of each document, `access`, as its model declares them, an event stream's
     * built-in owner and space among them (#7475). The index maps `access` dynamically, so it maps an attribute only
     * once a document holds a value of it: until then a comparison of the attribute binds no field, and a policy's
     * filter that compares it refuses the whole query. Mapped up front by their declared kinds, as the dynamic
     * templates map their values: a string a `keyword` none dropped as over-long (so an attribute's presence is exact),
     * an integer a `long`, a boolean a `boolean`, a multiple attribute as its items. No document is indexed again: one
     * that held a value of an attribute would have mapped it.
     */
    class Access(path: String) : Root(path) {
        override val keywordLimit: Int? get() = null

        override val rewrites: Boolean get() = false
    }

    /**
     * The bodies of a stream's events, `body` in each element of the nested `events`: one union of every event's body,
     * each field mapped once for all the events that declare it alike; a field two events declare
     * with different types is not mapped.
     */
    object EventBodies : ElasticsearchPayload {
        private val TEMPLATE = QueryPathTemplate(
            listOf(
                QueryPathSegment.Property(EventStreamFields.EVENTS),
                QueryPathSegment.Item,
                QueryPathSegment.Property(EventFields.BODY),
            ),
        )

        override val path: String = "${EventStreamFields.EVENTS}.${EventFields.BODY}"

        override val mergesVariants: Boolean get() = true

        override fun value(schema: LogicalQuerySchema): QueryValueSchema? = schema.values[TEMPLATE]

        override fun mapping(properties: ObjectNode): ObjectNode = JsonNodeFactory.instance.objectNode().also { root ->
            root.putObject("properties").putObject(EventStreamFields.EVENTS)
                .put("type", "nested")
                .putObject("properties").set(EventFields.BODY, properties)
        }
    }
}

/**
 * The value one field maps: the one non-null alternative of this value; with [merge], the alternatives of the variants
 * of a union taken together when they map alike (objects as one object of all their properties, scalars of one type as
 * that scalar, arrays as an array of their items); null when they do not, or there is none. A free object
 * (`{"type": "object"}`, open with no declared properties) may hold values of any JSON type under any name, so it is
 * never merged with typed objects (#10196), unless it is a direct alternative at the payload root when
 * [ignoreFreeRoot] holds (an undescribed or system event's body).
 */
internal fun QueryValueSchema.mappable(merge: Boolean, ignoreFreeRoot: Boolean = false): QueryValueSchema? {
    val raw = if (ignoreFreeRoot && kind == QueryValueKind.UNION) {
        alternatives.filterNot { it.isFreeObject }
    } else {
        listOf(this)
    }
    val branches = raw.flatMap { it.alternativesOrSelf() }.filter { it.kind != QueryValueKind.NULL }
    branches.singleOrNull()?.let { return it }
    if (!merge || branches.isEmpty()) return null
    val first = branches.first()
    return when {
        branches.all { it.isMergeableObject } ->
            QueryValueSchema(
                QueryValueKind.OBJECT,
                properties = branches.flatMap { it.properties.keys }.distinct().associateWith { name ->
                    unionOf(branches.mapNotNull { it.properties[name] })
                },
            )
        // One field for every variant: prose only when every variant says so.
        branches.all {
            it.kind == QueryValueKind.SCALAR && it.valueTypes == first.valueTypes &&
                it.semanticType == first.semanticType
        } -> branches.firstOrNull { !it.text } ?: first
        branches.all { it.kind == QueryValueKind.ARRAY } ->
            QueryValueSchema(QueryValueKind.ARRAY, items = unionOf(branches.map { checkNotNull(it.items) }))
        else -> null
    }
}

private val QueryValueSchema.isMergeableObject: Boolean
    get() = kind == QueryValueKind.OBJECT && additionalProperties == null && !isFreeObject

private fun unionOf(values: List<QueryValueSchema>): QueryValueSchema =
    values.distinct().singleOrNull() ?: QueryValueSchema(QueryValueKind.UNION, alternatives = values.distinct())
