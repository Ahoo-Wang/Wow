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

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * Where a property a schema of the Manifest (`$defs`) marks `writeOnly` sits, and whether a node can remove it by its
 * name: decided here once, for the build (`manifest-tools`, which refuses at generation) and for the reader
 * (`wow-query`, which refuses the same schema), as [SensitiveSchemas] decides masking (#7711).
 *
 * A write-only property is never answered and never published, sensitive or not: a node removes it by its name, from
 * a closed object by the names a read keeps, and from what a writer publishes by the paths [removal] gives. That holds
 * when the name is write-only wherever its object can be, so [problems] names each shape where it would not be
 * decided:
 * - the alternatives (`anyOf`, `oneOf`) or the parts (`allOf`, a `$ref` and its siblings) of one value disagree on a
 *   name: one marks it write-only, another declares it readable;
 * - a write-only property in an object that stays open (`additionalProperties`), or beside an open alternative (a
 *   map, a free object, a value of no type), whose entry of that name a removal would take;
 * - a recursive type that holds one: nothing below the recursion is walked.
 *
 * A value is the objects it may be ([objects]): its own schema, its parts and its alternatives, through each `$ref`
 * into the definitions; a value's properties are those of all of them, its items, a tuple's positions and a map's
 * values theirs too.
 */
@InternalWowApi
object WriteOnlySchemas {
    const val WRITE_ONLY: String = "writeOnly"
    private const val REF = "\$ref"
    private const val PROPERTIES = "properties"
    private const val ADDITIONAL = "additionalProperties"
    private const val ITEMS = "items"
    private const val PREFIX_ITEMS = "prefixItems"
    private val PARTS = listOf("allOf")
    private val ALTERNATIVES = listOf("anyOf", "oneOf")

    /** The names a node removes of one object, and what it removes below its readable properties, items and values. */
    data class Removal(
        val names: Set<String>,
        val properties: Map<String, Removal>,
        val items: Removal?,
        val values: Removal?,
    )

    /**
     * Each place of [schema], through [defs], where a node could not decide a write-only property's removal by its
     * name ([WriteOnlySchemas]), by its path below [root] (`state.card`, `body.lines[]`, `meta{}`) and what it is,
     * with the way out; empty when there is none.
     */
    fun problems(schema: Map<*, *>, defs: Map<String, Any?>, root: String = ""): List<String> =
        Problems(defs).also { it.check(schema, root, emptySet()) }.found.distinct()

    /** The paths of the properties [schema] holds, through [defs], each with whether it is write-only: the gate's. */
    fun places(schema: Map<*, *>, defs: Map<String, Any?>): Map<String, Boolean> = buildMap {
        fun walk(node: Any?, path: String, entered: Set<String>) {
            val value = Value.of(node, defs, entered)
            value.properties.forEach { (name, marks) ->
                val at = if (path.isEmpty()) name else "$path.$name"
                put(at, (get(at) ?: false) || true in marks.keys)
                marks.values.flatten().forEach { walk(it, at, value.entered) }
            }
            value.items.forEach { walk(it, "$path[]", value.entered) }
            value.values.forEach { walk(it, "$path{}", value.entered) }
        }
        walk(schema, "", emptySet())
    }

    /**
     * What a node removes of a value of [schema], through [defs]: the write-only names of each object it may be, and
     * below them; null when it holds no write-only property. Taken of a schema [problems] finds nothing in, where each
     * name is write-only wherever its object can be.
     */
    fun removal(schema: Map<*, *>, defs: Map<String, Any?>): Removal? = removalOf(schema, defs, emptySet())

    private fun removalOf(node: Any?, defs: Map<String, Any?>, entered: Set<String>): Removal? {
        val value = Value.of(node, defs, entered)
        val names = value.properties.filterValues { true in it.keys }.keys
        val properties = value.properties.filterValues { false in it.keys }.mapNotNull { (name, marks) ->
            marks.getValue(false).mapNotNull { removalOf(it, defs, value.entered) }.reduceOrNull(::merge)?.let { name to it }
        }.toMap()
        val items = value.items.mapNotNull { removalOf(it, defs, value.entered) }.reduceOrNull(::merge)
        val values = value.values.mapNotNull { removalOf(it, defs, value.entered) }.reduceOrNull(::merge)
        return Removal(names, properties, items, values).takeIf {
            names.isNotEmpty() || properties.isNotEmpty() || items != null || values != null
        }
    }

    private fun merge(left: Removal, right: Removal): Removal = Removal(
        names = left.names + right.names,
        properties = (left.properties.keys + right.properties.keys).associateWith { name ->
            listOfNotNull(left.properties[name], right.properties[name]).reduce(::merge)
        },
        items = listOfNotNull(left.items, right.items).reduceOrNull(::merge),
        values = listOfNotNull(left.values, right.values).reduceOrNull(::merge),
    )

    /**
     * One value of a schema: the objects it may be, its own schema's, its parts' and its alternatives', through each
     * `$ref`. [properties] holds each name's schemas by whether an object marks it write-only; [items] and [values]
     * the schemas of its items (a tuple's positions too) and of a map's values; [open] whether an object it may be
     * holds names its properties do not ([ADDITIONAL], or an alternative of no properties: a map, a free object, a
     * value of no type); [recursions] the definitions a `$ref` re-entered, already on [entered].
     */
    private class Value(
        val properties: Map<String, Map<Boolean, List<Any?>>>,
        val items: List<Any?>,
        val values: List<Any?>,
        val open: Boolean,
        val recursions: Set<String>,
        val entered: Set<String>,
    ) {
        companion object {
            fun of(node: Any?, defs: Map<String, Any?>, entered: Set<String>): Value {
                val properties = linkedMapOf<String, MutableMap<Boolean, MutableList<Any?>>>()
                val items = mutableListOf<Any?>()
                val values = mutableListOf<Any?>()
                var open = false
                val recursions = linkedSetOf<String>()
                val reached = entered.toMutableSet()
                fun expand(schema: Any?, alternative: Boolean, resolving: Set<String>) {
                    val map = schema as? Map<*, *> ?: return
                    refKey(map)?.let { key ->
                        if (key in resolving) recursions += key else {
                            reached += key
                            expand(defs[key], alternative, resolving + key)
                        }
                    }
                    (map[PROPERTIES] as? Map<*, *>)?.forEach { (name, property) ->
                        val writeOnly = (property as? Map<*, *>)?.get(WRITE_ONLY) == true
                        properties.getOrPut("$name") { linkedMapOf() }.getOrPut(writeOnly) { mutableListOf() } += property
                    }
                    when (val additional = map[ADDITIONAL]) {
                        is Map<*, *> -> {
                            values += additional
                            open = true
                        }
                        true -> open = true
                    }
                    (map[ITEMS] as? Map<*, *>)?.let(items::add)
                    (map[PREFIX_ITEMS] as? List<*>)?.let(items::addAll)
                    // An alternative that names no property is open: a map, a free object, a value of no type.
                    if (alternative && PROPERTIES !in map && refKey(map) == null && isObjectOrAny(map)) open = true
                    PARTS.forEach { keyword -> (map[keyword] as? List<*>)?.forEach { expand(it, alternative, resolving) } }
                    ALTERNATIVES.forEach { keyword -> (map[keyword] as? List<*>)?.forEach { expand(it, true, resolving) } }
                }
                expand(node, false, entered)
                return Value(properties, items, values, open, recursions, reached)
            }

            /** Whether a schema of no properties admits an object: of the type `object`, of no type and no structure. */
            private fun isObjectOrAny(map: Map<*, *>): Boolean = when (val type = map["type"]) {
                null -> ITEMS !in map && PREFIX_ITEMS !in map && "enum" !in map && "const" !in map &&
                    PARTS.none { it in map } && ALTERNATIVES.none { it in map }
                is String -> type == "object"
                is List<*> -> "object" in type
                else -> false
            }
        }
    }

    /** The walk of [problems]: each value checked once per definition, its problems by the first path to it. */
    private class Problems(private val defs: Map<String, Any?>) {
        val found = mutableListOf<String>()
        private val checked = mutableSetOf<String>()

        fun check(node: Any?, path: String, entered: Set<String>) {
            val place = path.ifEmpty { "the root" }
            val map = node as? Map<*, *>
            val key = map?.let(::refKey)
            // A reference back into a definition on the path: the recursion, which no node walks below.
            if (key != null && key in entered) {
                recursion(key, place)
                return
            }
            if (key != null && map?.size == 1 && !checked.add(key)) return
            val value = Value.of(node, defs, entered)
            value.properties.forEach { (name, marks) ->
                if (true in marks.keys && false in marks.keys) {
                    found += "$place: its alternatives or parts disagree on whether $name is write-only, so no node " +
                        "can tell whether to remove it; mark it write-only in each, or in none"
                }
            }
            val writeOnly = value.properties.filterValues { true in it.keys }.keys
            if (writeOnly.isNotEmpty() && value.open) {
                found += "$place: the write-only ${writeOnly.joinToString()} is in an object that holds other names " +
                    "(additionalProperties, a map or a free object beside it), whose entry of that name a removal " +
                    "would take; hold it in a class of its declared properties alone"
            }
            value.recursions.forEach { recursion(it, place) }
            value.properties.forEach { (name, marks) ->
                val at = if (path.isEmpty()) name else "$path.$name"
                marks[false].orEmpty().forEach { check(it, at, value.entered) }
            }
            value.items.forEach { check(it, "$path[]", value.entered) }
            value.values.forEach { check(it, "$path{}", value.entered) }
        }

        /** The recursive type [key], re-entered at [place]: refused when it holds a write-only property. */
        private fun recursion(key: String, place: String) {
            heldWriteOnly(defs[key], setOf(key))?.let { name ->
                found += "$place: the recursive type $key holds the write-only $name, which no node removes below " +
                    "the recursion; keep it out of the recursive type, or hold the tree flat"
            }
        }

        /** The first write-only property [node] holds, through `$ref`s not in [seen], at any depth; null for none. */
        private fun heldWriteOnly(node: Any?, seen: Set<String>): String? = when (node) {
            is Map<*, *> -> (node[PROPERTIES] as? Map<*, *>)?.entries
                ?.firstOrNull { (it.value as? Map<*, *>)?.get(WRITE_ONLY) == true }?.key?.toString()
                ?: refKey(node)?.takeIf { it !in seen }?.let { heldWriteOnly(defs[it], seen + it) }
                ?: node.values.firstNotNullOfOrNull { heldWriteOnly(it, seen) }
            is List<*> -> node.firstNotNullOfOrNull { heldWriteOnly(it, seen) }
            else -> null
        }
    }

    private fun refKey(schema: Map<*, *>): String? =
        (schema[REF] as? String)?.takeIf { Manifest.isSchemaRef(it) }?.let(Manifest::schemaKey)
}
