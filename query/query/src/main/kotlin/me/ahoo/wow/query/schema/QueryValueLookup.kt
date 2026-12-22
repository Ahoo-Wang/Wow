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

package me.ahoo.wow.query.schema

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.spi.json.query.EventFields

/** An original value node and the path evidence used to reach it. */
internal data class QueryValueMatch(
    val value: QueryValueSchema,
    val keys: List<QueryPathSegment>,
    val elementAncestors: List<QueryPathTemplate>,
    val complete: Boolean,
    val path: QueryPathTemplate,
)

/** Shared witness emitted when a path descends into a free object whose properties have no declared type. */
private val UNKNOWN_VALUE = QueryValueSchema(QueryValueKind.UNKNOWN)

/**
 * Whether this value is a free JSON object (`{"type": "object"}`, an `ObjectNode`): an open object with no declared
 * properties and no `additionalProperties`, which may hold any JSON type under any name.
 */
@InternalWowApi
val QueryValueSchema.isFreeObject: Boolean
    get() = kind == QueryValueKind.OBJECT &&
        properties.isEmpty() &&
        unqueried.isEmpty() &&
        additionalProperties == null &&
        declaredNames == null

/**
 * Looks up a logical path. Symbolic keys select only the map default; named overrides
 * are separate concrete paths. Logical key slots follow path order, unlike physical templates.
 * An incomplete match witnesses an unknown suffix, never a binding for that suffix.
 *
 * A free object ([isFreeObject]) may hold any JSON value at any name below it, so descending into one witnesses an
 * incomplete [QueryValueKind.UNKNOWN] match just as an opaque value does (#10196): a path another branch types beside
 * it then takes no comparison, sort, aggregation or presence, while a path no branch types stays unknown. An event
 * variant's body root (`variant != null`, property `body`, or [ignoreFreeRoot] when looking up directly on a body) is
 * exempt when the whole body is a free object (an undescribed or system event, which the events guard excludes).
 *
 * A name the schema marks write-only is no field and no map's key (#7711). Where a union's alternatives are read
 * one beside the other (the events model's bodies, one per event), a name that any alternative removes at its
 * position is no field of any of them, as [QuerySchemaMerger]'s patch refuses it: a stored value does not say which
 * alternative reads it, so a condition on the name would compare the value the removing alternative never answers.
 */
internal fun QueryValueSchema.lookup(
    path: QueryPathTemplate,
    ignoreFreeRoot: Boolean = false,
): List<QueryValueMatch> {
    require(path.hasOrderedKeys) { "Logical path key slots must follow path order." }
    return QueryValueLookupWalk(path).run(this, ignoreFreeRoot)
}

private class QueryValueLookupWalk(private val path: QueryPathTemplate) {
    private val logicalPath = ArrayList<QueryPathSegment>()
    private val keys = ArrayList<QueryPathSegment>()
    private val ancestors = ArrayList<QueryPathTemplate>()
    private val matches = ArrayList<QueryValueMatch>()
    private var removed = false

    fun run(root: QueryValueSchema, ignoreFreeRoot: Boolean): List<QueryValueMatch> {
        visit(root, 0, ignoreFree = ignoreFreeRoot)
        return if (removed) emptyList() else matches
    }

    private fun record(value: QueryValueSchema, complete: Boolean) {
        matches.add(
            QueryValueMatch(
                value = value,
                keys = java.util.List.copyOf(keys),
                elementAncestors = java.util.List.copyOf(ancestors),
                complete = complete,
                path = if (ancestors.isEmpty()) path else QueryPathTemplate(logicalPath),
            ),
        )
    }

    private fun visit(value: QueryValueSchema, offset: Int, ignoreFree: Boolean) {
        if (offset == path.segments.size || value.kind == QueryValueKind.UNKNOWN) {
            record(value, offset == path.segments.size)
            return
        }
        val segment = path.segments[offset]
        when (value.kind) {
            QueryValueKind.UNION -> value.alternatives.forEach { visit(it, offset, ignoreFree = false) }
            QueryValueKind.ARRAY -> visitArray(value, segment, offset)
            QueryValueKind.OBJECT -> visitObject(value, segment, offset, ignoreFree)
            else -> Unit
        }
    }

    private fun visitArray(value: QueryValueSchema, segment: QueryPathSegment, offset: Int) {
        ancestors.add(QueryPathTemplate(logicalPath))
        logicalPath.add(QueryPathSegment.Item)
        visit(
            checkNotNull(value.items),
            if (segment == QueryPathSegment.Item) offset + 1 else offset,
            ignoreFree = false,
        )
        logicalPath.removeAt(logicalPath.lastIndex)
        ancestors.removeAt(ancestors.lastIndex)
    }

    private fun visitObject(
        value: QueryValueSchema,
        segment: QueryPathSegment,
        offset: Int,
        ignoreFree: Boolean,
    ) {
        if (segment == QueryPathSegment.Item) return
        val property = (segment as? QueryPathSegment.Property)?.name
        if (property in value.removedNames) {
            removed = true
            return
        }
        val named = property?.let { value.properties[it] }
        val child = named ?: value.additionalProperties
        if (child == null) {
            if (value.isFreeObject && !ignoreFree) record(UNKNOWN_VALUE, complete = false)
            return
        }
        logicalPath.add(segment)
        if (named == null) keys.add(segment)
        visit(child, offset + 1, ignoreFree = value.variant != null && property == EventFields.BODY)
        if (named == null) keys.removeAt(keys.lastIndex)
        logicalPath.removeAt(logicalPath.lastIndex)
    }
}

/**
 * Whether a response may hold a value at [path], property names below this value read through its arrays: one this
 * schema describes, or one below a value of no known structure or an open object, which a read answers as it stands
 * ([DeclaredOnly][me.ahoo.wow.query.mask.DeclaredOnly]) though no query can name it.
 */
internal fun QueryValueSchema.mayHold(path: List<String>): Boolean {
    val name = path.firstOrNull() ?: return true
    return when (kind) {
        QueryValueKind.UNKNOWN -> true
        QueryValueKind.UNION -> alternatives.any { it.mayHold(path) }
        QueryValueKind.ARRAY -> checkNotNull(items).mayHold(path)
        QueryValueKind.OBJECT -> {
            val child = properties[name] ?: additionalProperties
            name !in removedNames &&
                (child?.mayHold(path.drop(1)) ?: declaredNames?.contains(name) ?: true)
        }
        else -> false
    }
}

/** Visits each real node once per tree position, retaining union branches at the same path. */
internal fun QueryValueSchema.valuePaths(): List<Pair<QueryPathTemplate, QueryValueSchema>> = buildList {
    fun visit(value: QueryValueSchema, segments: List<QueryPathSegment>, keyCount: Int) {
        add(QueryPathTemplate(segments) to value)
        value.properties.forEach { (name, child) ->
            visit(child, segments + QueryPathSegment.Property(name), keyCount)
        }
        value.items?.let { visit(it, segments + QueryPathSegment.Item, keyCount) }
        value.additionalProperties?.let { visit(it, segments + QueryPathSegment.Key(keyCount), keyCount + 1) }
        value.alternatives.forEach { visit(it, segments, keyCount) }
    }
    visit(this@valuePaths, emptyList(), 0)
}
