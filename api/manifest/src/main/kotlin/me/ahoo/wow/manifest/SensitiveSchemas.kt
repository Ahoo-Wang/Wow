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
 * It states once, too, the refusal of what no walk reads (#7691), which the build's walks, the compatibility gate's
 * (`manifest-tools`) and the reader's each call: a sensitive value below a key of a schema no walk reads in the shape
 * it holds there ([unread], by [reads]), and a reference no walk follows, wherever it sits ([unfollowed],
 * [unfollowedFrom]). A key that holds values and no schema is passed ([holdsValues]), and whether a key of an object is
 * a keyword or a name is told in one place, for every walk here. The walks read by their own keywords, and a test holds
 * the reader's reading to [WALKED], both ways. What kind a schema is, an object, an array or both ([structures]), is
 * said here as well, for [reads] and for the reader's reading of a schema without `type`.
 *
 * It carries a second kind of rule: a property a schema marks `writeOnly` is never answered nor published (#7711), its
 * value removed, of any type, where a sensitive one is masked as a string. A removal lands on the property, by its
 * name in its object: a mark resolved over the property's schema ([writeOnly]: its own, its `$ref`'s, its `allOf`
 * members', its alternatives' when they agree). [removals] states, for the build and the reader, where no node could
 * remove one by its name, on the same paths a mask rule lands on. The two kinds differ in what an unmarked place says.
 * For a mask, nothing: alternatives that mark a path and leave it unmarked mask it in both, and a mask over-applied
 * hides more than the schema says. For a removal, an unmarked property declared at a path keeps its value there, and
 * one marked at the same path in another alternative or part is refused: a removal over-applied would lose a readable
 * value, for good where a writer publishes it.
 */
@InternalWowApi
object SensitiveSchemas {
    const val SENSITIVE: String = "x-wow-sensitive"
    const val MASK: String = "x-wow-mask"

    /** The mark of a property a client sends and no node answers nor publishes (#7711). */
    const val WRITE_ONLY: String = "writeOnly"
    private const val WOW_PREFIX = "x-wow-"
    private const val REF = "\$ref"
    private const val PROPERTIES = "properties"
    private const val ITEMS = "items"
    private const val PREFIX_ITEMS = "prefixItems"
    private const val ADDITIONAL = "additionalProperties"
    private val ALTERNATIVES = listOf("anyOf", "oneOf")
    private val SCALARS = setOf("string", "integer", "number", "boolean")

    /** The keywords that say what a value is: a schema of none of them is a value of any type. */
    private val SHAPES = setOf("type", REF, "enum", "const", PROPERTIES, ITEMS, PREFIX_ITEMS, ADDITIONAL, "allOf") +
        ALTERNATIVES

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

    /** An object, a kind of structure a schema is read as ([structures]). */
    const val OBJECT: String = "object"

    /** An array, a kind of structure a schema is read as ([structures]). */
    const val ARRAY: String = "array"

    /**
     * The keys that hold values and no schema, whatever they hold: an example, a default, a constant, and the names a
     * `dependentRequired` lists.
     */
    private val VALUES = setOf("const", "enum", "default", "examples", "dependentRequired")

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
     * The kinds of structure [schema] is read as, [OBJECT] and [ARRAY], in that order: those its `type` names, or,
     * without one, those its keywords say, `properties` or `additionalProperties` an object's and `items` or
     * `prefixItems` an array's, both when it holds both, as JSON Schema applies each to a value of its kind. Empty
     * for a scalar or a schema of neither. Said once here, for [reads] and the reader's reading of a schema without
     * `type`.
     */
    fun structures(schema: Map<*, *>): Set<String> {
        val types = when (val type = schema["type"]) {
            is String -> setOf(type)
            is List<*> -> type.mapTo(HashSet()) { "$it" }
            else -> null
        }
        return buildSet {
            if (types?.contains(OBJECT) ?: (PROPERTIES in schema || ADDITIONAL in schema)) add(OBJECT)
            if (types?.contains(ARRAY) ?: (ITEMS in schema || PREFIX_ITEMS in schema)) add(ARRAY)
        }
    }

    /**
     * Whether a walk reads the key [key] of [schema] in the shape it holds there: one of [WALKED], `properties` (a
     * schema) and `additionalProperties` (a schema, `true` or `false`) of an object, `items` (a schema) and
     * `prefixItems` (a list) of an array, each for a kind [structures] says [schema] is, `allOf`, `anyOf` and `oneOf`
     * as lists, and a `$ref` of `#/$defs/<key>`. An `allOf` written as an object, `items` as a list, or `properties`
     * of an array is read by none.
     */
    fun reads(schema: Map<*, *>, key: String): Boolean {
        val value = schema[key]
        return when (key) {
            REF -> value is String && Manifest.isSchemaRef(value)
            PROPERTIES -> value is Map<*, *> && OBJECT in structures(schema)
            ADDITIONAL -> (value is Map<*, *> || value is Boolean) && OBJECT in structures(schema)
            ITEMS -> value is Map<*, *> && ARRAY in structures(schema)
            PREFIX_ITEMS -> value is List<*> && ARRAY in structures(schema)
            in BRANCHES -> value is List<*>
            else -> false
        }
    }

    /**
     * Whether the key [key] holds values and no schema: `const`, `enum`, `default`, `examples`, `dependentRequired`
     * (names) and Wow's `x-wow-*`.
     * Wow's keywords hold values, so a Wow keyword that held a schema would be passed by its prefix: one must be read
     * by a walk, added to [WALKED] and to the reader's reading, or a sensitive value below it is masked by none.
     */
    fun holdsValues(key: String): Boolean = key in VALUES || key.startsWith(WOW_PREFIX)

    /**
     * The schemas a schema holds below its key [key] in [value], each by its place below the key: the one place a walk
     * here tells a keyword from a name. The object of a key that maps names to schemas (`properties`,
     * `patternProperties`, `dependentSchemas`, `$defs`, …) holds one at each name (`.name`), whatever it is, so a
     * property called `default` is a name, not a keyword; a key that holds values ([holdsValues]) holds none; any
     * other key holds what it holds (`""`), an object a schema and a list schemas.
     */
    private fun held(key: String, value: Any?): List<Pair<String, Any?>> = when {
        holdsValues(key) -> emptyList()
        key in NAMED && value is Map<*, *> -> value.entries.map { (name, schema) -> ".$name" to schema }
        else -> listOf("" to value)
    }

    /**
     * The keys of [schema] no walk reads in the shape they hold ([reads]) below which a sensitive value sits, through
     * the references a walk follows into [defs]; a key that holds values ([holdsValues]) is passed. No read masks such a
     * value: the build refuses it at generation, the reader refuses the schema, failing closed, and the compatibility
     * gate marks its place by the key.
     */
    fun unread(schema: Map<*, *>, defs: Map<String, Any?>): List<String> =
        unread(schema) { holdsSensitive(it, defs, emptySet()) }

    /** The keys of [schema] no walk reads in the shape they hold ([reads]) below which [holds] finds a value. */
    private fun unread(schema: Map<*, *>, holds: (Any?) -> Boolean): List<String> =
        schema.entries.mapNotNull { (key, value) ->
            key.toString().takeIf { name -> !reads(schema, name) && held(name, value).any { (_, below) -> holds(below) } }
        }

    /**
     * The references [schema] holds that no walk follows, wherever they sit (below any key but those that hold values),
     * each by its keyword and its place below [place]: a `$dynamicRef`, a `$recursiveRef`, a `$ref` that is not
     * `#/$defs/<key>`. The build refuses each in the schemas it completes, and the reader in what it reads.
     */
    fun unfollowed(schema: Any?, place: String = ""): List<String> = unfollowed(schema, place) { true }

    /**
     * The references no walk follows ([unfollowed]) in [schema] and in each definition of [defs] it reaches through the
     * references a walk follows, the definition's named; a `$ref` of `#/$defs/<key>` whose key [defs] do not hold is
     * one too, as no walk finds what it refers to.
     */
    fun unfollowedFrom(schema: Map<*, *>, defs: Map<String, Any?>): List<String> {
        val reached = LinkedHashMap<String, Any?>()
        fun reach(node: Any?) {
            when (node) {
                is Map<*, *> -> {
                    refKey(node)?.takeIf { it !in reached && defs[it] is Map<*, *> }?.let { key ->
                        reached[key] = defs[key]
                        reach(defs[key])
                    }
                    node.forEach { (key, value) -> held(key.toString(), value).forEach { (_, below) -> reach(below) } }
                }
                is List<*> -> node.forEach(::reach)
            }
        }
        reach(schema)
        val defined = { key: String -> defs[key] is Map<*, *> }
        return unfollowed(schema, "", defined) +
            reached.flatMap { (key, definition) -> unfollowed(definition, "", defined).map { "$it in $key" } }
    }

    /** [unfollowed], a `$ref` of `#/$defs/<key>` counted as followed only when the key is [defined]. */
    private fun unfollowed(node: Any?, place: String, defined: (String) -> Boolean): List<String> = when (node) {
        is Map<*, *> -> node.entries.flatMap { (key, value) ->
            val name = key.toString()
            val at = place.ifEmpty { "the root" }
            when {
                name in UNFOLLOWED || name == REF && !reads(node, name) -> listOf("$name $value at $at")
                name == REF && !defined(Manifest.schemaKey(value as String)) ->
                    listOf("$name $value at $at, which names no definition")
                else -> held(name, value).flatMap { (suffix, below) ->
                    unfollowed(below, if (place.isEmpty()) "$name$suffix" else "$place.$name$suffix", defined)
                }
            }
        }
        is List<*> -> node.flatMapIndexed { index, item -> unfollowed(item, "$place[$index]", defined) }
        else -> emptyList()
    }

    /**
     * Whether [node], or a schema it holds or refers to through [defs], declares `x-wow-sensitive`, the definitions
     * [seen] not entered again: by the schemas below each key ([held]), so a name is a name and a value holds none, and
     * through lists at any depth. The reader asks it where it reads no further, below a name no query path takes and
     * below a recursive reference, so a sensitive value there fails rather than be answered as stored.
     */
    fun holdsSensitive(node: Any?, defs: Map<String, Any?>, seen: Set<String> = emptySet()): Boolean = when (node) {
        is Map<*, *> ->
            SENSITIVE in node ||
                refKey(node)?.let { key -> key !in seen && holdsSensitive(defs[key], defs, seen + key) } == true ||
                node.entries.any { (key, value) ->
                    held(key.toString(), value).any { (_, below) -> holdsSensitive(below, defs, seen) }
                }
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
     * Whether [node], or a schema it holds or refers to through [defs], marks a property `writeOnly`, the definitions
     * [seen] not entered again, as [holdsSensitive] finds a sensitive one. The reader asks it where it reads no further.
     */
    fun holdsWriteOnly(node: Any?, defs: Map<String, Any?>, seen: Set<String> = emptySet()): Boolean =
        writeOnlyIn(node, defs, seen) != null

    /**
     * The first property [node] marks `writeOnly`, or a schema it holds or refers to through [defs] does, the
     * definitions [seen] not entered again: by its name, or `null` when it holds none. A failure names it.
     */
    fun writeOnlyIn(node: Any?, defs: Map<String, Any?>, seen: Set<String> = emptySet()): String? = when (node) {
        is Map<*, *> ->
            (node[PROPERTIES] as? Map<*, *>)?.entries?.firstOrNull { (_, property) -> writeOnly(property, defs) }
                ?.key?.toString()
                ?: (if (node[WRITE_ONLY] == true) "value" else null)
                ?: refKey(node)?.takeIf { it !in seen }?.let { key -> writeOnlyIn(defs[key], defs, seen + key) }
                ?: node.entries.firstNotNullOfOrNull { (key, value) ->
                    held(key.toString(), value).firstNotNullOfOrNull { (_, below) -> writeOnlyIn(below, defs, seen) }
                }
        is List<*> -> node.firstNotNullOfOrNull { writeOnlyIn(it, defs, seen) }
        else -> null
    }

    /**
     * Whether the property whose schema is [schema] is write-only: marked `writeOnly` on itself, on what its `$ref`
     * refers to in [defs], on a member of its `allOf`, or on each of its alternatives but `null`. Alternatives that
     * disagree are no answer: [removals] refuses them.
     */
    fun writeOnly(schema: Any?, defs: Map<String, Any?>): Boolean = markOf(schema, defs, emptySet()) == Mark.MARKED

    /** A property's write-only mark, resolved: [MIXED] when its alternatives disagree. */
    private enum class Mark { MARKED, UNMARKED, MIXED }

    private fun markOf(node: Any?, defs: Map<String, Any?>, seen: Set<String>): Mark {
        val schema = node as? Map<*, *> ?: return Mark.UNMARKED
        if (schema[WRITE_ONLY] == true) return Mark.MARKED
        val parts = listOfNotNull(
            refKey(schema)?.takeIf { it !in seen }?.let { key -> markOf(defs[key], defs, seen + key) },
        ) + schema.list("allOf").map { markOf(it, defs, seen) }
        if (Mark.MARKED in parts) return Mark.MARKED
        if (Mark.MIXED in parts) return Mark.MIXED
        val branches = ALTERNATIVES.flatMap { schema.list(it) }.filterNot { (it as? Map<*, *>)?.get("type") == "null" }
        return branches.map { markOf(it, defs, seen) }.toSet().singleOrNull()
            ?: if (branches.isEmpty()) Mark.UNMARKED else Mark.MIXED
    }

    /**
     * Where no node could remove a write-only property of the payload whose schema is [schema], by its name, each
     * said with its path below [root] (`state.card.number`), as the build refuses it and the reader does, failing
     * closed:
     * - one path write-only in an alternative or a part and readable in another, at any depth, an alternative's own
     *   alternatives that disagree on whether a property is write-only among them;
     * - a mark on no property: the payload itself, an array's items, a tuple's position, a map's values;
     * - an alternative that holds other names (a map, a free object, a value of no type) beside one that removes a
     *   name it does not declare, whose entry of that name a removal would take;
     * - a write-only property below a key no walk reads ([reads]), or below a name no query path takes ([isSegment]
     *   says which a query path takes: the reader reads nothing below another).
     *
     * A declared write-only property in an object that holds other names too (`additionalProperties`) is removed by its
     * name, which is never an entry's. Below a write-only property nothing is asked: its value is never given.
     */
    fun removals(
        schema: Map<*, *>,
        defs: Map<String, Any?>,
        root: String,
        isSegment: (String) -> Boolean,
    ): List<String> = Removals(defs, isSegment).walk(schema, root)

    /**
     * Whether [schema], as an object, holds no name but those it declares, as the reader reads it: a class
     * (`x-wow-class`) or a schema that lists `properties`, which allows no others (`additionalProperties` absent or
     * `false`). A `data object` of a sealed type, a class of no property, is closed. The one predicate of the walk here
     * and of the reader.
     */
    fun closes(schema: Map<*, *>): Boolean =
        (schema[CLASS_KEYWORD] is String || PROPERTIES in schema) && schema[ADDITIONAL].let { it == null || it == false }

    /**
     * The removal rules met along a payload's paths, keep or remove, by object: a value reached as the payload, a
     * property's value, an alternative, an item or a map's value, its `$ref` and `allOf` parts merged into one object
     * whose name is write-only when a part marks it. Two objects at one path that disagree on a name are refused, as is
     * an open object at a path where another removes a name it does not declare.
     */
    private class Removals(private val defs: Map<String, Any?>, private val isSegment: (String) -> Boolean) {
        private val rules = mutableMapOf<String, Boolean>()
        private val problems = mutableListOf<String>()

        fun walk(schema: Map<*, *>, root: String): List<String> {
            collect(schema, root, emptySet(), atProperty = false)
            return problems.distinct()
        }

        /** The object [node] is at [path] within the definitions [resolving]; [atProperty] when it is a property's. */
        private fun collect(node: Any?, path: String, resolving: Set<String>, atProperty: Boolean) {
            val schema = node as? Map<*, *> ?: return
            val merged = objectOf(schema, resolving)
            merged.declared.forEach { name ->
                val writeOnly = name in merged.writeOnly
                val at = if (path.isEmpty()) name else "$path.$name"
                if (rules.putIfAbsent(at, writeOnly)?.let { it != writeOnly } == true) {
                    problems += "$at: write-only in one alternative or part and readable in another, while a value takes " +
                        "one"
                }
            }
            part(schema, path, resolving, atProperty, merged)
        }

        /** One part of the object [merged]: [schema], its `$ref`'s and its `allOf` members', each at [path]. */
        private fun part(schema: Map<*, *>, path: String, resolving: Set<String>, atProperty: Boolean, merged: Branch) {
            if (!atProperty && schema[WRITE_ONLY] == true) {
                problems += "${place(path)}: a write-only mark on no property, which no node removes by a name"
            }
            unread(schema) { holdsWriteOnly(it, defs) }.forEach { key ->
                problems += "${place(path)}: a write-only property below $key, which no walk reads"
            }
            refKey(schema)?.takeIf { it !in resolving }?.let { key ->
                (defs[key] as? Map<*, *>)?.let { part(it, path, resolving + key, atProperty, merged) }
            }
            schema.list("allOf").forEach { member ->
                (member as? Map<*, *>)?.let { part(it, path, resolving, atProperty, merged) }
            }
            val branches = ALTERNATIVES.flatMap { schema.list(it) }
            unionBeside(branches, path, resolving)
            branches.forEach { collect(it, path, resolving, atProperty) }
            (schema[PROPERTIES] as? Map<*, *>)?.forEach { (name, child) ->
                property("$name", child, path, resolving, merged)
            }
            (listOf(schema[ITEMS]) + schema.list(PREFIX_ITEMS)).forEach { collect(it, "$path[]", resolving, false) }
            collect(schema[ADDITIONAL], "$path{}", resolving, false)
        }

        /** The property [name] of [child]'s schema at [path]: below it unless the object [merged] removes it. */
        private fun property(name: String, child: Any?, path: String, resolving: Set<String>, merged: Branch) {
            val at = if (path.isEmpty()) name else "$path.$name"
            if (markOf(child, defs, resolving) == Mark.MIXED) {
                problems += "$at: its alternatives disagree on whether it is write-only, while a value takes one"
                return
            }
            when {
                name in merged.writeOnly -> Unit
                // A reader reads nothing below a name no query path takes, so it would answer what is there as stored.
                !isSegment(name) -> writeOnlyIn(child, defs, resolving)?.let { found ->
                    problems += "$at: the write-only $found below a name no query path takes, which no read reaches"
                }
                else -> collect(child, at, resolving, atProperty = true)
            }
        }

        /**
         * A union of two or more alternatives not null that holds a removal anywhere below it, one of which holds an
         * open object anywhere below it (a map, a free object, a value of no type): an open object's entry and a
         * declared write-only property of one name would be read alike, so one is lost or one is answered.
         */
        private fun unionBeside(branches: List<*>, path: String, resolving: Set<String>) {
            val values = branches.filterNot { (it as? Map<*, *>)?.get("type") == "null" }
            if (values.size < 2) return
            val removed = values.firstNotNullOfOrNull { writeOnlyIn(it, defs, resolving) } ?: return
            if (values.none { holdsOpen(it, resolving) }) return
            problems += "${place(path)}: the write-only $removed beside an object that holds other names (a map, a " +
                "free object or a value of no type), whose entry of that name a removal would take"
        }

        /** Whether [node], or what it holds below a property not write-only, is an open object. */
        private fun holdsOpen(node: Any?, resolving: Set<String>): Boolean {
            val schema = node as? Map<*, *> ?: return false
            if (objectOf(schema, resolving).open) return true
            val within = resolving + listOfNotNull(refKey(schema))
            val held = (schema[PROPERTIES] as? Map<*, *>).orEmpty().values.filterNot { writeOnly(it, defs) } +
                listOf(schema[ITEMS], schema[ADDITIONAL]) + schema.list(PREFIX_ITEMS) + schema.list("allOf") +
                ALTERNATIVES.flatMap { schema.list(it) } +
                listOfNotNull(refKey(schema)?.takeIf { it !in resolving }?.let { defs[it] })
            return held.any { holdsOpen(it, within) }
        }

        /** The object [schema] is, its `$ref` and `allOf` parts merged: its names, those write-only, whether open. */
        private fun objectOf(schema: Map<*, *>, resolving: Set<String>): Branch {
            val parts = ArrayList<Map<*, *>>()
            fun gather(node: Map<*, *>, within: Set<String>) {
                parts += node
                refKey(node)?.takeIf { it !in within }?.let { key ->
                    (defs[key] as? Map<*, *>)?.let { gather(it, within + key) }
                }
                node.list("allOf").forEach { member -> (member as? Map<*, *>)?.let { gather(it, within) } }
            }
            gather(schema, resolving)
            val properties = parts.flatMap { (it[PROPERTIES] as? Map<*, *>).orEmpty().entries }
            // Read as the reader reads it: an object by its type or its keywords, closed by its class or its
            // properties; a schema of no type, a class alone among them, is a value of any kind, open.
            val anObject = parts.any { OBJECT in structures(it) }
            val noType = parts.all { part -> SHAPES.none { it in part } }
            val closed = anObject && parts.any { it[CLASS_KEYWORD] is String || PROPERTIES in it } &&
                parts.none { it[ADDITIONAL].let { value -> value != null && value != false } }
            return Branch(
                declared = properties.mapTo(HashSet()) { "${it.key}" },
                writeOnly = properties.filter { writeOnly(it.value, defs) }.mapTo(HashSet()) { "${it.key}" },
                open = noType || anObject && !closed,
            )
        }

        private fun place(path: String) = path.ifEmpty { "the value" }
    }

    /** An object as one value: [declared] names, those [writeOnly], and whether it holds others ([open]). */
    private data class Branch(val declared: Set<String>, val writeOnly: Set<String>, val open: Boolean)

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
                if (OBJECT in types) add(obj(schema, resolving))
                if (ARRAY in types) add(array(schema, resolving))
                if ("null" in types) add(Null)
            }
            return anyOf(shapes)
        }

        /** A schema without `type`: of the kinds its keywords say ([structures]), else a scalar its values narrow. */
        private fun untyped(schema: Map<*, *>, resolving: Set<String>): Shape? {
            val kinds = structures(schema)
            val listed = schema["const"]?.let(::listOf) ?: schema["enum"] as? List<*>
            return when {
                kinds.isNotEmpty() ->
                    anyOf(kinds.map { if (it == OBJECT) obj(schema, resolving) else array(schema, resolving) })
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
