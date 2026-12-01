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

package me.ahoo.wow.manifest

import me.ahoo.wow.manifest.SensitiveSchemas.ADDITIONAL
import me.ahoo.wow.manifest.SensitiveSchemas.ALTERNATIVES
import me.ahoo.wow.manifest.SensitiveSchemas.ITEMS
import me.ahoo.wow.manifest.SensitiveSchemas.PREFIX_ITEMS
import me.ahoo.wow.manifest.SensitiveSchemas.PROPERTIES
import me.ahoo.wow.manifest.SensitiveSchemas.WRITE_ONLY
import me.ahoo.wow.manifest.SensitiveSchemas.holdsWriteOnly
import me.ahoo.wow.manifest.SensitiveSchemas.list
import me.ahoo.wow.manifest.SensitiveSchemas.refKey
import me.ahoo.wow.manifest.SensitiveSchemas.unread
import me.ahoo.wow.manifest.SensitiveSchemas.writeOnly
import me.ahoo.wow.manifest.SensitiveSchemas.writeOnlyIn

/** The walk of [removalBelowUnion]: the first union above a removal, by its path. */
internal class UnionWalk(private val defs: Map<String, Any?>) {
    fun first(node: Any?, path: String, resolving: Set<String>): String? {
        val schema = node as? Map<*, *> ?: return null
        val branches = ALTERNATIVES.flatMap { schema.list(it) }.filterNot(SensitiveSchemas::isNullAlternative)
        val positions = schema.list(PREFIX_ITEMS)
        val tuple = tupleOf(schema, positions)
        val union = branches.takeIf { it.size > 1 } ?: tuple.takeIf { it.size > 1 }
        union?.firstNotNullOfOrNull { removalIn(it, resolving) }?.let { found ->
            return SensitiveSchemas.belowUnion(path, found)
        }
        // A value of several kinds, by its `type` or, without one, by its keywords, is read as a union of them.
        if (kindsOf(schema) > 1) removalIn(schema, resolving)?.let { return SensitiveSchemas.belowUnion(path, it) }
        val properties = (schema[PROPERTIES] as? Map<*, *>).orEmpty()
        return refKey(schema)?.takeIf { it !in resolving }?.let { first(defs[it], path, resolving + it) }
            ?: schema.list("allOf").firstNotNullOfOrNull { first(it, path, resolving) }
            ?: branches.firstNotNullOfOrNull { first(it, path, resolving) }
            ?: properties.entries.firstNotNullOfOrNull { (name, child) ->
                if (writeOnly(child, defs)) null else first(child, if (path.isEmpty()) "$name" else "$path.$name", resolving)
            }
            ?: (listOf(schema[ITEMS]) + positions).firstNotNullOfOrNull { first(it, "$path[]", resolving) }
            ?: first(schema[ADDITIONAL], "$path{}", resolving)
    }

    /**
     * A tuple's positions, its [positions] (`prefixItems`) and what follows them: `items` a schema, none where it is
     * `false`, and any value where it is anything else (`true`, absent, JSON null), which the reader reads as the
     * prefix's (#7747); its nulls not counted. Empty for an array of no `prefixItems`.
     */
    private fun tupleOf(schema: Map<*, *>, positions: List<*>): List<Any?> {
        if (positions.isEmpty()) return emptyList()
        val rest = when (val items = schema[ITEMS]) {
            false -> null
            is Map<*, *> -> items
            else -> true
        }
        return (positions + listOfNotNull(rest)).filterNot(SensitiveSchemas::isNullAlternative)
    }

    /**
     * How many kinds [schema] is read as, as the reader reads them: an object, an array, and the scalars together, by
     * its `type`, `null` not counted; without `type`, the kinds its keywords say ([SensitiveSchemas.structures]).
     */
    private fun kindsOf(schema: Map<*, *>): Int = when (val type = schema["type"]) {
        is List<*> -> type.map { "$it" }.filter { it != "null" }.distinct().let { types ->
            val structured = types.count { it == SensitiveSchemas.OBJECT || it == SensitiveSchemas.ARRAY }
            structured + if (types.size > structured) 1 else 0
        }
        null -> SensitiveSchemas.structures(schema).size
        else -> 1
    }

    /** The first write-only property [node] holds, by its path within it (`card.number`); null for none. */
    private fun removalIn(node: Any?, resolving: Set<String>): String? {
        val schema = node as? Map<*, *> ?: return null
        if (schema[WRITE_ONLY] == true) return "value"
        (schema[PROPERTIES] as? Map<*, *>)?.forEach { (name, child) ->
            if (writeOnly(child, defs)) return "$name"
            removalIn(child, resolving)?.let { return "$name.$it" }
        }
        val below = schema.list("allOf") + ALTERNATIVES.flatMap { schema.list(it) } + schema.list(PREFIX_ITEMS) +
            listOf(schema[ITEMS], schema[ADDITIONAL])
        return refKey(schema)?.takeIf { it !in resolving }?.let { removalIn(defs[it], resolving + it) }
            ?: below.firstNotNullOfOrNull { removalIn(it, resolving) }
    }
}

/**
 * The walk of a payload's objects for what no rule here decides: a value reached as the payload, a property's
 * value, an alternative, an item or a map's value, its `$ref` and `allOf` parts merged into one object whose name
 * is write-only when a part marks it.
 */
internal class Removals(private val defs: Map<String, Any?>, private val isSegment: (String) -> Boolean) {
    private val problems = mutableListOf<String>()

    /** The payload's own place, where a mark is on the payload itself. */
    private var root = ""

    fun walk(schema: Map<*, *>, root: String): List<String> {
        this.root = root
        collect(schema, root, emptySet(), atProperty = false)
        return problems
    }

    /** The object [node] is at [path] within the definitions [resolving]; [atProperty] when it is a property's. */
    private fun collect(node: Any?, path: String, resolving: Set<String>, atProperty: Boolean) {
        val schema = node as? Map<*, *> ?: return
        part(schema, path, resolving, atProperty, removedOf(schema, resolving))
    }

    /** One part of an object removing [removed]: [schema], its `$ref`'s and its `allOf` members', each at [path]. */
    private fun part(
        schema: Map<*, *>,
        path: String,
        resolving: Set<String>,
        atProperty: Boolean,
        removed: Set<String>,
    ) {
        marks(schema, path, atProperty)
        refKey(schema)?.takeIf { it !in resolving }?.let { key ->
            (defs[key] as? Map<*, *>)?.let { part(it, path, resolving + key, atProperty, removed) }
        }
        schema.list("allOf").forEach { member ->
            (member as? Map<*, *>)?.let { part(it, path, resolving, atProperty, removed) }
        }
        // An alternative's own mark is the property's only when every alternative agrees, and the property is then removed
        // by its name and not walked: here, a mark on one alternative marks no property.
        ALTERNATIVES.flatMap { schema.list(it) }.forEach { collect(it, path, resolving, atProperty = false) }
        (schema[PROPERTIES] as? Map<*, *>)?.forEach { (name, child) ->
            val at = if (path.isEmpty()) "$name" else "$path.$name"
            when {
                "$name" in removed -> Unit
                // A reader reads nothing below a name no query path takes, so it would answer what is there.
                !isSegment("$name") -> writeOnlyIn(child, defs, resolving)?.let { found ->
                    problems += "$at: the write-only $found below a name no query path takes, which no read " +
                        "reaches: give the property a name a query path takes (@JsonProperty, or @JsonTypeName for " +
                        "a type id of include = WRAPPER_OBJECT). A type id names a subtype of a polymorphic value, " +
                        "and a write-only value below one is below a union: a state's or an event's is refused for " +
                        "that next, and a command's schedules answer the command null"
                }
                else -> collect(child, at, resolving, atProperty = true)
            }
        }
        (listOf(schema[ITEMS]) + schema.list(PREFIX_ITEMS)).forEach { collect(it, "$path[]", resolving, false) }
        collect(schema[ADDITIONAL], "$path{}", resolving, false)
    }

    /** What [schema] itself marks at [path] that no node removes by a name; [atProperty] when it is a property's. */
    private fun marks(schema: Map<*, *>, path: String, atProperty: Boolean) {
        if (!atProperty && schema[WRITE_ONLY] == true) {
            problems += "${place(path)}: a write-only mark on no property, which no node removes by a name: " +
                if (path == root) {
                    "a payload is never removed whole; mark write-only the properties of it that hold the value"
                } else {
                    "mark the property that holds the value write-only, on itself or on every one of its alternatives"
                }
        }
        unread(schema) { holdsWriteOnly(it, defs) }.forEach { key ->
            problems += "${place(path)}: a write-only property below $key, which no walk reads: ${unreadWayOut(key)}"
        }
    }

    /** What to change where the key [key] holds a write-only property no walk reads ([SensitiveSchemas.reads]). */
    private fun unreadWayOut(key: String): String = when (key) {
        PROPERTIES, ADDITIONAL ->
            "a schema reads $key as an object's (properties a map of names to schemas, additionalProperties a schema " +
                "or a boolean), and its type names no object, or the key holds another shape: name object in it, or " +
                "write the key so"
        ITEMS, PREFIX_ITEMS ->
            "a schema reads $key as an array's (items a schema, prefixItems a list), and its type names no array, " +
                "or the key holds another shape: name array in it, or write the key so"
        in SensitiveSchemas.BRANCHES -> "write $key as a list of schemas"
        else -> "declare it under properties, items, prefixItems, additionalProperties, allOf, anyOf or oneOf"
    }

    /** The names the object [schema] is removes, its `$ref` and `allOf` parts merged: write-only when one marks it. */
    private fun removedOf(schema: Map<*, *>, resolving: Set<String>): Set<String> {
        val removed = HashSet<String>()
        fun gather(node: Map<*, *>, within: Set<String>) {
            (node[PROPERTIES] as? Map<*, *>)?.forEach { (name, child) ->
                if (writeOnly(child, defs)) removed += "$name"
            }
            refKey(node)?.takeIf { it !in within }?.let { key ->
                (defs[key] as? Map<*, *>)?.let { gather(it, within + key) }
            }
            node.list("allOf").forEach { member -> (member as? Map<*, *>)?.let { gather(it, within) } }
        }
        gather(schema, resolving)
        return removed
    }

    private fun place(path: String) = path.ifEmpty { "the value" }
}
