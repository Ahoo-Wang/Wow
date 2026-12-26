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
 * members', its alternatives' when they agree). It is decided only where no union lies above it
 * ([removalBelowUnion]): the build refuses a state's or an event's schema with one there early, and the read side
 * decides it again where it joins a union's alternatives, in the reader's own reading, refusing the schema where it
 * compiles its model, before any value of it is answered, or answering a scheduled command of one null; both say it
 * with [belowUnion]. [removals] states, for the build
 * and the reader, where no node could remove one by its name.
 */
@InternalWowApi
object SensitiveSchemas {
    const val SENSITIVE: String = SchemaDialect.SENSITIVE
    const val MASK: String = SchemaDialect.MASK

    /** The mark of a property a client sends and no node answers nor publishes (#7711). */
    const val WRITE_ONLY: String = "writeOnly"
    private const val WOW_PREFIX = SchemaDialect.WOW_PREFIX
    private const val REF = "\$ref"
    internal const val PROPERTIES = "properties"
    internal const val ITEMS = "items"
    internal const val PREFIX_ITEMS = "prefixItems"
    internal const val ADDITIONAL = "additionalProperties"
    val ALTERNATIVES: List<String> = listOf("anyOf", "oneOf")
    val SCALARS: Set<String> = setOf("string", "integer", "number", "boolean")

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
    private val VALUES = setOf("const", "enum", "default", "examples", "example", "dependentRequired")

    /** The references no walk follows; a `$ref` that is not `#/$defs/<key>` is one too. */
    private val UNFOLLOWED = setOf("\$dynamicRef", "\$recursiveRef")

    /** The keywords that hold a reference: `$ref`, and those no walk follows (a Manifest's check counts each). */
    val REFERENCES: Set<String> = setOf(REF) + UNFOLLOWED

    /** The keys whose object maps names, not keywords, to schemas. */
    val NAMED: Set<String> = setOf(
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
    internal fun unread(schema: Map<*, *>, holds: (Any?) -> Boolean): List<String> =
        schema.entries.mapNotNull { (key, value) ->
            key.toString().takeIf { name -> !reads(schema, name) && held(name, value).any { (_, below) -> holds(below) } }
        }

    /**
     * The references [schema] holds that no walk follows, wherever they sit (below any key but those that hold values),
     * each by its keyword and its place below [place]: a `$dynamicRef`, a `$recursiveRef`, a `$ref` that is not
     * `#/$defs/<key>`. The build refuses each in the schemas it completes, and the reader in what it reads.
     */
    fun unfollowed(schema: Any?, place: String = ""): List<String> = unfollowed(schema, place) { null }

    /**
     * The references no walk follows ([unfollowed]) in [schema] and in each definition of [defs] it reaches through the
     * references a walk follows, the definition's named; a `$ref` of `#/$defs/<key>` whose key [defs] do not hold, or
     * hold a value that is no object (a string, a number, a list, `null`, `true`), is one too, as no walk finds a schema
     * where it refers, and it says which ([undefined]).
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
        val undefined = { key: String -> undefined(key, defs) }
        return unfollowed(schema, "", undefined) +
            reached.flatMap { (key, definition) -> unfollowed(definition, "", undefined).map { "$it in $key" } }
    }

    /** Why a `$ref` of `#/$defs/[key]` finds no schema in [defs]: it names none, or one that is no object; else null. */
    private fun undefined(key: String, defs: Map<String, Any?>): String? = when (val definition = defs[key]) {
        is Map<*, *> -> null
        null -> if (key in defs) "whose definition is null, not a schema object" else "which names no definition"
        is String -> "whose definition is a string, not a schema object"
        is Number -> "whose definition is a number, not a schema object"
        is List<*> -> "whose definition is a list, not a schema object"
        else -> "whose definition is $definition, not a schema object"
    }

    /**
     * [unfollowed], a `$ref` of `#/$defs/<key>` counted as followed only where [undefined] finds the key's schema (it
     * says null), else said with its reason.
     */
    private fun unfollowed(node: Any?, place: String, undefined: (String) -> String?): List<String> = when (node) {
        is Map<*, *> -> node.entries.flatMap { (key, value) ->
            val name = key.toString()
            val at = place.ifEmpty { "the root" }
            when {
                name in UNFOLLOWED || name == REF && !reads(node, name) -> listOf("$name $value at $at")
                name == REF -> undefined(Manifest.schemaKey(value as String))
                    ?.let { listOf("$name $value at $at, $it") }.orEmpty()
                else -> held(name, value).flatMap { (suffix, below) ->
                    unfollowed(below, if (place.isEmpty()) "$name$suffix" else "$place.$name$suffix", undefined)
                }
            }
        }
        is List<*> -> node.flatMapIndexed { index, item -> unfollowed(item, "$place[$index]", undefined) }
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
     * Why no read can mask the values of the sensitive [schema], said after its place (`is sensitive but holds integer
     * values, …`); null when a read masks them.
     */
    fun unmaskable(schema: Schema): String? {
        val shape = SensitiveShape.of(schema, emptySet())
        if (shape.admitted()) return null
        return "is sensitive but holds ${shape.describe()}, which no read masks as a string"
    }

    /**
     * Why no read can mask the values of the sensitive [schema], whose `$ref`s point into [defs], said after its place
     * (`is sensitive but holds integer values, …`); null when a read masks them.
     */
    fun unmaskable(schema: Map<*, *>, defs: Map<String, Any?>): String? = unmaskable(Schemas(defs).of(schema))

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
     * refers to, on a member of its `allOf`, or on each of its alternatives but `null`. Alternatives that disagree are
     * no answer: [removals] refuses them.
     */
    fun writeOnly(schema: Schema): Boolean = markOf(schema, emptySet()) == Mark.MARKED

    /**
     * Whether the property whose schema is [schema] is write-only: marked `writeOnly` on itself, on what its `$ref`
     * refers to in [defs], on a member of its `allOf`, or on each of its alternatives but `null`. Alternatives that
     * disagree are no answer: [removals] refuses them.
     */
    fun writeOnly(schema: Any?, defs: Map<String, Any?>): Boolean =
        schema is Map<*, *> && writeOnly(Schemas(defs).of(schema))

    /**
     * Whether [node] is a null alternative by its `type`: `null`, or a list that names `null` alone. The one predicate
     * the mark's resolution and the build's walk of unions ask; a null reached by a `$ref` or an `allOf` is not told.
     */
    fun isNullAlternative(node: Any?): Boolean = when (val type = (node as? Map<*, *>)?.get("type")) {
        "null" -> true
        is List<*> -> type.isNotEmpty() && type.all { it == "null" }
        else -> false
    }

    /** A property's write-only mark, resolved: [MIXED] when its alternatives disagree. */
    private enum class Mark { MARKED, UNMARKED, MIXED }

    private fun markOf(schema: Schema, seen: Set<String>): Mark {
        if (schema.words.writeOnly) return Mark.MARKED
        val parts = listOfNotNull(
            schema.refKey?.takeIf { it !in seen }?.let { key -> schema.owner[key]?.let { markOf(it, seen + key) } },
        ) + schema.parts.map { markOf(it, seen) }
        if (Mark.MARKED in parts) return Mark.MARKED
        if (Mark.MIXED in parts) return Mark.MIXED
        val branches = schema.alternatives.filterNot { it.isNullAlternative }
        return branches.map { markOf(it, seen) }.toSet().singleOrNull()
            ?: if (branches.isEmpty()) Mark.UNMARKED else Mark.MIXED
    }

    /**
     * Where no node could remove a write-only property of the payload whose schema is [schema], by its name, each
     * said with its path below [root] (`state.card.number`), as the build refuses it and the reader does, failing
     * closed:
     * - with [unions] (a state's, an event's), a removal below a union ([removalBelowUnion]);
     * - a mark on no property: the payload itself, an array's items, a tuple's position, a map's values, one
     *   alternative of a property whose alternatives do not all mark it;
     * - a write-only property below a key no walk reads ([reads]), or below a name no query path takes ([isSegment]
     *   says which a query path takes: the reader reads nothing below another).
     *
     * A declared write-only property in an object that holds other names too (`additionalProperties`) is removed by its
     * name, which is never an entry's; parts of one object (`allOf`, a `$ref` and its siblings) are one object, a name
     * write-only when a part marks it. Below a write-only property nothing is asked: its value is never given.
     */
    fun removals(
        schema: Schema,
        root: String,
        unions: Boolean,
        isSegment: (String) -> Boolean,
    ): List<String> = buildList {
        if (unions) removalBelowUnion(schema, root)?.let(::add)
        addAll(Removals(isSegment).walk(schema, root))
    }.distinct()

    fun removals(
        schema: Map<*, *>,
        defs: Map<String, Any?>,
        root: String,
        unions: Boolean,
        isSegment: (String) -> Boolean,
    ): List<String> = removals(Schemas(defs).of(schema), root, unions, isSegment)

    /** See [removalBelowUnion] on raw trees. */
    fun removalBelowUnion(schema: Schema, root: String): String? =
        UnionWalk.first(schema, root, emptySet())

    fun removalBelowUnion(schema: Map<*, *>, defs: Map<String, Any?>, root: String): String? =
        removalBelowUnion(Schemas(defs).of(schema), root)

    /**
     * The one text of a removal below a union, at [path] (the payload's own when empty), [found] the write-only name
     * below it (`card.number`): the rule and the way out. The build and the read side both say it.
     */
    fun belowUnion(path: String, found: String): String =
        "${path.ifEmpty { "the value" }}: the write-only $found below a union of alternatives (a polymorphic value " +
            "or a tuple): a node cannot tell which alternative a stored value is, so it removes the name from none. " +
            "Hold the write-only value outside the polymorphic value, or raise it to a property of the payload; for a " +
            "tuple that holds no value after its prefixItems, say so with items: false"

    /**
     * Whether [schema], as an object, holds no name but those it declares, as the reader reads it: a class
     * (`x-wow-class`) or a schema that lists `properties`, which allows no others (`additionalProperties` absent or
     * `false`), and one that says it allows no other (`additionalProperties: false`) whatever else it says. A `data
     * object` of a sealed type, a class of no property, is closed.
     */
    fun closes(schema: Map<*, *>): Boolean = schema[ADDITIONAL] == false ||
        (schema[CLASS_KEYWORD] is String || PROPERTIES in schema) && schema[ADDITIONAL] == null

    /**
     * Where the [alternatives] of one value mask one path by two rules, said after the value's place (`mask code by
     * two rules, …`); null when each path takes one.
     */
    fun conflict(alternatives: List<Schema>): String? {
        val rules = Rules()
        return alternatives.firstNotNullOfOrNull { rules.collect(it, "", emptySet()) }
    }

    /**
     * Where the [alternatives] of one value, whose `$ref`s point into [defs], mask one path by two rules, said after
     * the value's place (`mask code by two rules, …`); null when each path takes one.
     */
    fun conflict(alternatives: List<Map<*, *>>, defs: Map<String, Any?>): String? {
        val schemas = Schemas(defs)
        return conflict(alternatives.map(schemas::of))
    }

    /** The rules met along the paths of one value's alternatives, by the path each lands on. */
    private class Rules {
        private val rules = mutableMapOf<String, List<Any?>>()

        /** The first conflict at [schema], reached at [path] within the definitions [resolving], or below it. */
        fun collect(schema: Schema, path: String, resolving: Set<String>): String? {
            if (SENSITIVE in schema.tree) return own(schema, path, resolving)
            return below(schema, path, resolving).firstNotNullOfOrNull { (child, at, within) ->
                collect(child, at, within)
            }
        }

        /** The conflict the rule [schema] declares makes with one met before where it lands; null for none. */
        private fun own(schema: Schema, path: String, resolving: Set<String>): String? {
            val sensitive = schema[SENSITIVE] ?: return null
            val rule = listOf(sensitive, schema[MASK])
            return SensitiveShape.of(schema, resolving).landings(path).firstNotNullOfOrNull { landing ->
                rules.putIfAbsent(landing, rule)?.takeIf { it != rule }?.let { other ->
                    "mask ${landing.ifEmpty { "the value" }} by two rules, ${other.declared()} and ${rule.declared()}, " +
                        "while a value takes one"
                }
            }
        }

        /** The schemas below [schema], each with its path and the definitions it is within. */
        private fun below(schema: Schema, path: String, resolving: Set<String>) =
            sequence<Triple<Schema, String, Set<String>>> {
                schema.refKey?.takeIf { it !in resolving }?.let { key ->
                    schema.owner[key]?.let { yield(Triple(it, path, resolving + key)) }
                }
                schema.properties.forEach { (name, child) ->
                    yield(Triple(child, if (path.isEmpty()) name else "$path.$name", resolving))
                }
                (listOfNotNull(schema.items) + schema.prefixItems).forEach { yield(Triple(it, "$path[]", resolving)) }
                (schema.additional as? Additional.Of)?.let { yield(Triple(it.schema, "$path{}", resolving)) }
                (schema.parts + schema.alternatives).forEach { yield(Triple(it, path, resolving)) }
            }
    }

    private fun List<Any?>.declared(): String = filterNotNull().joinToString(" ")

    fun refKey(schema: Map<*, *>): String? =
        (schema[REF] as? String)?.takeIf { Manifest.isSchemaRef(it) }?.let(Manifest::schemaKey)
}
