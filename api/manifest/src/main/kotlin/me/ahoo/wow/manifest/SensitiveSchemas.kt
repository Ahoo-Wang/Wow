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
 * Whether a read can mask the `@Sensitive` values of a Manifest schema (`$defs`): decided here once, for the build
 * (`manifest-tools` refuses at generation what no read can mask, naming the payload and the path) and for the reader
 * (`wow-query`'s `ManifestSchemaReader`, which refuses the same schema with the same reason), so the two cannot drift.
 *
 * A read masks a sensitive value as a string. It admits an `x-wow-sensitive` node whose values, its `$ref`s resolved
 * and its `allOf` merged, are:
 * - strings: `type` `string` (with `null` or not), or a `const` or an `enum` of strings;
 * - an array whose items are such, at any depth;
 * - a map (`additionalProperties`, no `properties`) whose values it admits;
 * - alternatives (`anyOf`, `oneOf`) whose non-null branches it each admits.
 *
 * And the alternatives of one value mask each path below them by one rule, since a value takes one: a path runs
 * through properties, an array's items (`[]`) and a map's values (`{}`), a rule landing where the reader puts it
 * (on the strings, on each value of a map, on each alternative).
 *
 * It states once which keys of a schema a walk of what a value holds reads ([WALKED], each in the shape [reads] takes),
 * for the build's walks, the compatibility gate's (`manifest-tools`) and the reader's (#7691). Every other key of a
 * schema, but those that hold values and no schema ([holdsValues]), is asked for a sensitive mark: one below it no read
 * masks, so each refuses it ([unread]). And a walk follows a `$ref` of `#/$defs/<key>` alone: any other reference is
 * refused wherever it sits ([unfollowed]).
 */
@InternalWowApi
object SensitiveSchemas {
    const val SENSITIVE: String = "x-wow-sensitive"
    const val MASK: String = "x-wow-mask"
    private const val WOW_PREFIX = "x-wow-"
    private const val REF = "\$ref"
    private const val PROPERTIES = "properties"
    private const val ITEMS = "items"
    private const val PREFIX_ITEMS = "prefixItems"
    private const val ADDITIONAL = "additionalProperties"
    private val ALTERNATIVES = listOf("anyOf", "oneOf")
    private val SCALARS = setOf("string", "integer", "number", "boolean")

    /**
     * The keywords of the one schema a value holds others of, an array's items and a map's values, each with the mark
     * a place under it is named by (`lines[]`, `meta{}`).
     */
    val CONTAINED: Map<String, String> = mapOf(ITEMS to "[]", ADDITIONAL to "{}")

    /**
     * The keywords of a list of schemas a value holds or matches: the members of `allOf`, the alternatives, a tuple's
     * positions.
     */
    val BRANCHES: List<String> = listOf("allOf") + ALTERNATIVES + PREFIX_ITEMS

    /** The keys a walk of what a value holds reads: `$ref`, `properties`, [CONTAINED] and [BRANCHES]. */
    val WALKED: Set<String> = setOf(REF, PROPERTIES) + CONTAINED.keys + BRANCHES

    /** The keys that hold values and no schema, whatever they hold: an example, a default, a constant, Wow's own. */
    private val VALUES = setOf("const", "enum", "default", "examples")

    /** The references no walk follows; a `$ref` that is not `#/$defs/<key>` is one too. */
    private val UNFOLLOWED = setOf("\$dynamicRef", "\$recursiveRef")

    /** The keys whose object maps names, not keywords, to schemas. */
    private val NAMED = setOf(
        PROPERTIES,
        "patternProperties",
        "dependentSchemas",
        "dependencies",
        "\$defs",
        "definitions",
    )

    /**
     * Whether a walk reads the key [key] holding [value]: one of [WALKED] in the shape it reads it (`properties`,
     * `items` and an object `additionalProperties` as schemas, a `true` or `false` map's values, the [BRANCHES] as lists,
     * a `$ref` of `#/$defs/<key>`). An `allOf` written as an object, or `items` as a list, is read by none.
     */
    fun reads(key: String, value: Any?): Boolean = when (key) {
        REF -> value is String && Manifest.isSchemaRef(value)
        PROPERTIES, ITEMS -> value is Map<*, *>
        ADDITIONAL -> value is Map<*, *> || value is Boolean
        in BRANCHES -> value is List<*>
        else -> false
    }

    /** Whether the key [key] holds values and no schema: `const`, `enum`, `default`, `examples` and Wow's `x-wow-*`. */
    fun holdsValues(key: String): Boolean = key in VALUES || key.startsWith(WOW_PREFIX)

    /**
     * The keys of [schema] no walk reads in the shape they hold ([reads]) below which a sensitive value sits, through
     * the references a walk follows into [defs]; a key that holds values ([holdsValues]) is passed. No read masks such a
     * value: the build refuses it at generation, the reader refuses the schema, failing closed, and the compatibility
     * gate marks its place by the key.
     */
    fun unread(schema: Map<*, *>, defs: Map<String, Any?>): List<String> = schema.entries.mapNotNull { (key, value) ->
        key.toString().takeIf { !reads(it, value) && !holdsValues(it) && holdsSensitive(value, defs, emptySet()) }
    }

    /**
     * The references [schema] holds that no walk follows, wherever they sit (below any key but those that hold values),
     * each by its keyword and its place below [place]: a `$dynamicRef`, a `$recursiveRef`, a `$ref` that is not
     * `#/$defs/<key>`. The build refuses each in the schemas it completes, and the reader in what it reads.
     */
    fun unfollowed(schema: Any?, place: String = ""): List<String> = when (schema) {
        is Map<*, *> -> schema.entries.flatMap { (key, value) ->
            val name = key.toString()
            val at = if (place.isEmpty()) name else "$place.$name"
            when {
                holdsValues(name) -> emptyList()
                name in UNFOLLOWED || name == REF && !reads(name, value) ->
                    listOf("$name $value at ${place.ifEmpty { "the root" }}")
                name in NAMED && value is Map<*, *> ->
                    value.entries.flatMap { (child, of) -> unfollowed(of, "$at.$child") }
                else -> unfollowed(value, at)
            }
        }
        is List<*> -> schema.flatMapIndexed { index, item -> unfollowed(item, "$place[$index]") }
        else -> emptyList()
    }

    /**
     * The references no walk follows ([unfollowed]) in [schema] and in each definition of [defs] it reaches through the
     * references a walk follows, the definition's named.
     */
    fun unfollowedFrom(schema: Map<*, *>, defs: Map<String, Any?>): List<String> {
        val reached = LinkedHashMap<String, Any?>()
        fun reach(node: Any?) {
            when (node) {
                is Map<*, *> -> node.forEach { (key, value) ->
                    if (holdsValues(key.toString())) return@forEach
                    val referred = (value as? String)?.takeIf { key == REF && Manifest.isSchemaRef(it) }
                        ?.let(Manifest::schemaKey)
                    if (referred != null && referred !in reached) {
                        reached[referred] = defs[referred]
                        reach(defs[referred])
                    }
                    reach(value)
                }
                is List<*> -> node.forEach(::reach)
            }
        }
        reach(schema)
        return unfollowed(schema) + reached.flatMap { (key, definition) -> unfollowed(definition).map { "$it in $key" } }
    }

    /** Whether [node], or a schema it holds or refers to through [defs], declares `x-wow-sensitive`; a value is none. */
    private fun holdsSensitive(node: Any?, defs: Map<String, Any?>, seen: Set<String>): Boolean = when (node) {
        is Map<*, *> ->
            SENSITIVE in node ||
                refKey(node)?.let { key -> key !in seen && holdsSensitive(defs[key], defs, seen + key) } == true ||
                node.entries.any { (key, value) -> !holdsValues(key.toString()) && holdsSensitive(value, defs, seen) }
        is List<*> -> node.any { holdsSensitive(it, defs, seen) }
        else -> false
    }

    /**
     * Why no read can mask the values of the sensitive [schema], whose `$ref`s point into [defs], said after its place
     * (`is sensitive but holds integer values, …`); null when a read masks them.
     */
    fun unmaskable(schema: Map<*, *>, defs: Map<String, Any?>): String? {
        val shape = Shapes(defs).of(schema, emptySet())
        if (shape.admitted()) return null
        return "is sensitive but holds ${shape.describe()}, which no read masks as a string"
    }

    /**
     * Where the [alternatives] of one value, whose `$ref`s point into [defs], mask one path by two rules, said after
     * the value's place (`mask code by two rules, …`); null when each path takes one.
     */
    fun conflict(alternatives: List<Map<*, *>>, defs: Map<String, Any?>): String? {
        val rules = Rules(defs)
        return alternatives.firstNotNullOfOrNull { rules.collect(it, "", emptySet()) }
    }

    /** The rules met along the paths of one value's alternatives, by the path each lands on. */
    private class Rules(private val defs: Map<String, Any?>) {
        private val shapes = Shapes(defs)
        private val rules = mutableMapOf<String, List<Any?>>()

        /** The first conflict at [node], reached at [path] within the definitions [resolving], or below it. */
        fun collect(node: Any?, path: String, resolving: Set<String>): String? {
            val schema = node as? Map<*, *> ?: return null
            return own(schema, path, resolving)
                ?: below(schema, path, resolving).firstNotNullOfOrNull { (child, at, within) -> collect(child, at, within) }
        }

        /** The conflict the rule [schema] declares makes with one met before where it lands; null for none. */
        private fun own(schema: Map<*, *>, path: String, resolving: Set<String>): String? {
            val sensitive = schema[SENSITIVE] ?: return null
            val rule = listOf(sensitive, schema[MASK])
            return shapes.of(schema, resolving).landings(path).firstNotNullOfOrNull { landing ->
                rules.putIfAbsent(landing, rule)?.takeIf { it != rule }?.let { other ->
                    "mask ${landing.ifEmpty { "the value" }} by two rules, ${other.declared()} and ${rule.declared()}, " +
                        "while a value takes one"
                }
            }
        }

        /** The schemas below [schema], each with its path and the definitions it is within. */
        private fun below(schema: Map<*, *>, path: String, resolving: Set<String>) =
            sequence<Triple<Any?, String, Set<String>>> {
                refKey(schema)?.takeIf { it !in resolving }?.let { yield(Triple(defs[it], path, resolving + it)) }
                (schema[PROPERTIES] as? Map<*, *>)?.forEach { (name, child) ->
                    yield(Triple(child, if (path.isEmpty()) "$name" else "$path.$name", resolving))
                }
                (listOf(schema[ITEMS]) + schema.list(PREFIX_ITEMS)).forEach { yield(Triple(it, "$path[]", resolving)) }
                yield(Triple(schema[ADDITIONAL], "$path{}", resolving))
                (listOf("allOf") + ALTERNATIVES).forEach { branches ->
                    schema.list(branches).forEach { yield(Triple(it, path, resolving)) }
                }
            }
    }

    private fun List<Any?>.declared(): String = filterNotNull().joinToString(" ")

    private fun Map<*, *>.list(key: String): List<*> = this[key] as? List<*> ?: emptyList<Any?>()

    private fun refKey(schema: Map<*, *>): String? =
        (schema[REF] as? String)?.takeIf { Manifest.isSchemaRef(it) }?.let(Manifest::schemaKey)

    /** What a schema's values are, as far as masking tells them apart. */
    private sealed interface Shape {
        /** Strings, or arrays of them at any depth, or alternatives of those: what a mask rule sits on. */
        fun isStrings(): Boolean = false

        /** Whether a read masks these values. */
        fun admitted(): Boolean = isStrings()

        /** Where a rule on these values lands from [path]: on strings there, a map's values, each alternative. */
        fun landings(path: String): List<String> = listOf(path)

        fun describe(): String
    }

    private data object Unknown : Shape {
        override fun describe() = "values of no known type"
    }

    private data object Null : Shape {
        override fun describe() = "nulls"
    }

    private data class ScalarShape(val types: Set<String>) : Shape {
        override fun isStrings() = types == setOf("string")

        /** This and [other], parts of one schema: what `type` names narrowed by what a `const` or `enum` does. */
        fun merge(other: ScalarShape) = ScalarShape(types intersect other.types)

        override fun describe() = "${types.joinToString(" or ")} values"
    }

    private data class ArrayShape(val items: Shape) : Shape {
        override fun isStrings() = items.isStrings()

        override fun describe() = "an array of ${items.describe()}"
    }

    private data class ObjectShape(val named: Boolean, val values: Shape?) : Shape {
        private val map: Shape? get() = values?.takeIf { !named }

        override fun admitted() = map?.admitted() == true

        override fun landings(path: String): List<String> = map?.landings("$path{}") ?: listOf(path)

        override fun describe() = map?.let { "a map of ${it.describe()}" } ?: "objects"
    }

    private data class UnionShape(val alternatives: List<Shape>) : Shape {
        override fun isStrings() = alternatives.all { it.isStrings() }

        override fun admitted() = alternatives.all { it.admitted() }

        override fun landings(path: String): List<String> = alternatives.flatMap { it.landings(path) }.distinct()

        override fun describe() = "alternatives of ${alternatives.joinToString(" and ") { it.describe() }}"
    }

    /** The [Shape] of a schema of [defs], as the reader combines its `type`, `$ref`, `allOf`, `anyOf` and `oneOf`. */
    private class Shapes(private val defs: Map<String, Any?>) {
        fun of(node: Any?, resolving: Set<String>): Shape {
            val schema = node as? Map<*, *> ?: return Unknown
            val parts = buildList<Shape> {
                structure(schema, resolving)?.let(::add)
                refKey(schema)?.let { key ->
                    add(if (key in resolving) Unknown else of(defs[key], resolving + key))
                }
                schema.list("allOf").forEach { add(of(it, resolving)) }
                ALTERNATIVES.forEach { alternatives ->
                    schema.list(alternatives).takeIf { it.isNotEmpty() }
                        ?.let { branches -> add(anyOf(branches.map { of(it, resolving) })) }
                }
            }
            return parts.reduceOrNull(::merge) ?: Unknown
        }

        private fun structure(schema: Map<*, *>, resolving: Set<String>): Shape? {
            val types = when (val type = schema["type"]) {
                is String -> listOf(type)
                is List<*> -> type.map { "$it" }
                else -> return untyped(schema, resolving)
            }
            val shapes = buildList<Shape> {
                types.filter { it in SCALARS }.toSet().takeIf { it.isNotEmpty() }?.let { add(ScalarShape(it)) }
                if ("object" in types) add(obj(schema, resolving))
                if ("array" in types) add(array(schema, resolving))
                if ("null" in types) add(Null)
            }
            return anyOf(shapes)
        }

        private fun untyped(schema: Map<*, *>, resolving: Set<String>): Shape? {
            val listed = schema["const"]?.let(::listOf) ?: schema["enum"] as? List<*>
            return when {
                ITEMS in schema || PREFIX_ITEMS in schema -> array(schema, resolving)
                PROPERTIES in schema || ADDITIONAL in schema -> obj(schema, resolving)
                listed != null -> ScalarShape(listed.map(::scalarType).toSet())
                else -> null
            }
        }

        private fun scalarType(value: Any?): String = when (value) {
            is String -> "string"
            is Boolean -> "boolean"
            is Int, is Long -> "integer"
            is Number -> "number"
            else -> "null"
        }

        private fun array(schema: Map<*, *>, resolving: Set<String>): Shape {
            val positions = (schema.list(PREFIX_ITEMS) + listOfNotNull(schema[ITEMS])).map { of(it, resolving) }
            return ArrayShape(if (positions.isEmpty()) Unknown else anyOf(positions))
        }

        private fun obj(schema: Map<*, *>, resolving: Set<String>): Shape = ObjectShape(
            named = (schema[PROPERTIES] as? Map<*, *>).orEmpty().isNotEmpty(),
            values = when (val values = schema[ADDITIONAL]) {
                is Map<*, *> -> of(values, resolving)
                true -> Unknown
                else -> null
            },
        )

        private fun anyOf(branches: List<Shape>): Shape {
            val values = branches.filter { it != Null }
            return when (values.size) {
                0 -> Null
                1 -> values.single()
                else -> UnionShape(values)
            }
        }

        /** Two parts of one schema (`allOf`, a `$ref` beside its keywords) as one; of two kinds, as no known one. */
        private fun merge(left: Shape, right: Shape): Shape = when {
            left == Unknown || left == Null -> right
            right == Unknown || right == Null || left == right -> left
            left is ScalarShape && right is ScalarShape -> left.merge(right)
            left is ArrayShape && right is ArrayShape -> ArrayShape(merge(left.items, right.items))
            left is ObjectShape && right is ObjectShape -> ObjectShape(
                left.named || right.named,
                listOfNotNull(left.values, right.values).reduceOrNull(::merge),
            )
            else -> Unknown
        }
    }
}
