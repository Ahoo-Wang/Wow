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

package me.ahoo.wow.manifest.tools.schema

import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.manifest.Additional
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Schema
import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.SchemaDialect.Role
import me.ahoo.wow.manifest.Schemas
import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.manifest.tools.codegen.ManifestPayload

/**
 * The build's check of the `@Sensitive` values a masked read cannot reach, in the payloads Wow masks: each
 * aggregate's state and events, and every command (any command may be the body of a schedule's event). Wow masks a
 * value by its query path (`wow-query`'s `ManifestSchemaReader`), so a sensitive value under a property name no query
 * path can name, such as a `WRAPPER_OBJECT` type id of a nested class (`Shape$Pin`) or of `use = CLASS` (dots), would
 * pass the build and fail every masked read of its payload, and the published stream's mask. The build refuses it
 * here instead, naming the payload and the path ([problems]).
 *
 * Nor does a path reach a value below a recursive reference: the reader leaves what is below one opaque, since its paths
 * have no end, so a recursive type that holds a sensitive value would answer and publish it raw at every depth but the
 * first (#7400). The build refuses one, a cycle of definitions through properties, items, tuple positions, map values,
 * nullable references, `allOf`, `anyOf` and `oneOf` (a sealed type's alternatives) whose values hold a sensitive one,
 * naming the payload, the cycle and the value ([recursions]); the reader fails rather than answer one it meets.
 *
 * Nor can a read mask a sensitive value whose values are not strings, or alternatives of one type that mask one path by
 * two rules ([SensitiveSchemas], which the reader asks too): the build refuses each, naming the payload and the path
 * ([unmasked]).
 *
 * A path segment is a letter or `_`, then letters, digits, `_` and `-`, or digits alone, with a leading `@` allowed
 * ([QueryField.PATTERN]). A `writeOnly` property is not looked into: no node answers or publishes it, removing it by its
 * name wherever [writeOnly] finds nothing undecided (#7711), so no mask needs to reach it. A property of a name no
 * query path takes that holds nothing sensitive is left out of the queries and answered as stored.
 */
internal object UnmaskableSensitives {
    private const val REF = "\$ref"
    private const val PROPERTIES = "properties"
    internal val ALTERNATIVES = SchemaDialect.keywords(Role.ALTERNATIVE)
    private const val STATE = "state"
    private const val BODY = "body"

    /** The way out of a recursive type that holds a write-only value, which no read reaches below its recursion. */
    private const val FLAT_TREE = "hold the tree flat (its nodes in a list or a map keyed by id, each naming its " +
        "parent), or keep the write-only value out of the recursive type"

    /** Where the payloads of [contexts] hold a sensitive value no query path names, each by its payload and path. */
    fun problems(contexts: List<ContextManifest>, defs: Map<String, Any?>): List<String> = buildList {
        val schemas = Schemas(defs)
        ManifestPayload.of(contexts).forEach { payload ->
            Walk(schemas) { add("${payload.label}: $it") }.walk(schemas.of(mapOf(REF to payload.ref)), payload.root)
        }
    }.distinct()

    /** The failure of [problems]: each place, and how to name it. */
    fun problem(problems: List<String>): String =
        "Sensitive values no query path can name, which every masked read would refuse: ${problems.joinToString("; ")}. " +
            "A query path names a property by a letter or `_` followed by letters, digits, `_` and `-`: give the " +
            "property such a name (@JsonProperty), or, for a type id of include = WRAPPER_OBJECT, give each subtype " +
            "one (@JsonTypeName) or write the type id as a property (include = PROPERTY)."

    /**
     * Where the payloads of [contexts] hold a recursive type that holds a sensitive value: each by its payload, the
     * cycle of definitions, the path that closes it and a sensitive value its values hold.
     */
    fun recursions(contexts: List<ContextManifest>, defs: Map<String, Any?>): List<String> = buildList {
        val schemas = Schemas(defs)
        ManifestPayload.of(contexts).forEach { payload ->
            Cycles(schemas, "the @Sensitive value", { sensitiveIn(schemas, it) }) { add("${payload.label}: $it") }
                .walk(schemas.of(mapOf(REF to payload.ref)), payload.root)
        }
    }.distinct()

    /**
     * Where the payloads of [contexts] hold a write-only property no node could leave out by its name, each by its
     * payload and path (#7711): where [SensitiveSchemas.removals] says so, and a recursive type that holds one, which no
     * read reaches below the recursion.
     */
    fun writeOnly(contexts: List<ContextManifest>, defs: Map<String, Any?>): List<String> = buildList {
        val schemas = Schemas(defs)
        ManifestPayload.of(contexts).forEach { payload ->
            val root = mapOf(REF to payload.ref)
            // A command's schema is not refused for a removal below a union: its scheduled body is answered null.
            val unions = payload.kind != ManifestPayload.Kind.COMMAND
            SensitiveSchemas.removals(root, defs, payload.root, unions) { QueryField.isSegment(it) }
                .forEach { add("${payload.label}: $it") }
            Cycles(schemas, "the write-only", { writeOnlyIn(schemas, it) }) { add("${payload.label}: $it: $FLAT_TREE") }
                .walk(schemas.of(root), payload.root)
        }
    }.distinct()

    /** Fails, with [writeOnlyProblem], where [writeOnly] finds a write-only property no node could remove. */
    fun requireRemovable(contexts: List<ContextManifest>, defs: Map<String, Any?>) {
        val problems = writeOnly(contexts, defs)
        check(problems.isEmpty()) { writeOnlyProblem(problems) }
    }

    /** The failure of [writeOnly]: each place, and what a write-only property is. */
    fun writeOnlyProblem(problems: List<String>): String =
        "Write-only properties no node could leave out of what it answers and publishes: ${problems.joinToString("; ")}. " +
            "A write-only property (one Wow's JSON reads and writes none of, as @JsonProperty(access = WRITE_ONLY) " +
            "makes it, or writeOnly in a declared schema) is never answered nor published: a node removes it by its name, which must be write-only wherever its object " +
            "can be. Each place says what to change."

    /** The failure of [recursions]: each place, and the two ways out. */
    fun recursionProblem(problems: List<String>): String =
        "Recursive types that hold a @Sensitive value, which no mask reaches below the recursion: " +
            "${problems.joinToString("; ")}. Wow masks a value by its path, and no path reaches one below a recursive " +
            "reference: hold the tree flat (its nodes in a list or a map keyed by id, each naming its parent), or keep " +
            "the sensitive value out of the recursive type."

    /**
     * Where the payloads of [contexts] hold a sensitive value no read can mask ([SensitiveSchemas]): one whose values are
     * not strings (alone, in arrays, as a map's values or as alternatives), or alternatives that mask one path by two
     * rules; each by its payload and path.
     */
    fun unmasked(contexts: List<ContextManifest>, defs: Map<String, Any?>): List<String> = buildList {
        val schemas = Schemas(defs)
        ManifestPayload.of(contexts).forEach { payload ->
            Masks(schemas) { add("${payload.label}: $it") }.walk(schemas.of(mapOf(REF to payload.ref)), payload.root)
        }
    }.distinct()

    /** The failure of [unmasked]: each place, and what a read masks. */
    fun unmaskedProblem(problems: List<String>): String =
        "Sensitive values no read can mask, which every masked read would refuse: ${problems.joinToString("; ")}. " +
            "Wow masks a sensitive value as a string: hold it as a String, or a value type written as one, alone, in a " +
            "list, as a map's values or in an Optional or another reference of its one type argument, not as a number or in a list of maps; let the alternatives " +
            "of one type mask each path by one rule; and in a declared schema, hold it where a read walks: under " +
            "properties or additionalProperties of an object, items or prefixItems of an array, allOf, anyOf, oneOf " +
            "or a \$ref of #/\$defs/<key>."

    /** The root of a payload's paths in a message: `state` for a state, `body` for an event's or a command's. */
    private val ManifestPayload.root: String
        get() = if (kind == ManifestPayload.Kind.STATE) STATE else BODY

    /**
     * A walk of one payload's schema through [schemas], each place [found] by the first path that reaches it: a
     * definition is entered once, its properties' names being the same wherever it is held.
     */
    private class Walk(private val schemas: Schemas, private val found: (String) -> Unit) {
        private val entered = mutableSetOf<String>()

        fun walk(schema: Schema?, path: String) {
            if (schema == null) return
            schema.refKey?.let { key -> if (entered.add(key)) walk(schemas[key], path) }
            schema.properties.forEach { (name, property) ->
                if (SensitiveSchemas.writeOnly(property.tree, schemas.defs)) return@forEach
                if (!QueryField.isSegment(name)) {
                    if (holdsSensitive(schemas, property.tree, emptySet())) found("$path[\"$name\"]")
                } else {
                    walk(property, "$path.$name")
                }
            }
            childrenOf(schema).forEach { walk(it, path) }
        }
    }

    /**
     * A walk of one payload's schema through [schemas] that keeps the definitions it is in: a reference to one of them
     * closes a cycle, [found] with the first sensitive value the cycle's values hold, when they hold one. A definition
     * walked to its end is not walked again.
     */
    private class Cycles(
        private val schemas: Schemas,
        private val what: String,
        private val valueIn: (String) -> String?,
        private val found: (String) -> Unit,
    ) {
        private val walking = ArrayList<String>()
        private val walked = HashSet<String>()

        fun walk(schema: Schema?, path: String) {
            if (schema == null) return
            schema.refKey?.let { key ->
                val start = walking.indexOf(key)
                if (start >= 0) {
                    valueIn(key)?.let { value ->
                        val cycle = (walking.subList(start, walking.size) + key).joinToString(" -> ")
                        found("$cycle, closed at $path, holding $what $value")
                    }
                } else if (key !in walked) {
                    walking += key
                    walk(schemas[key], path)
                    walking.removeAt(walking.lastIndex)
                    walked += key
                }
            }
            schema.properties.forEach { (name, property) ->
                if (!SensitiveSchemas.writeOnly(property.tree, schemas.defs)) walk(property, "$path.$name")
            }
            childrenOf(schema).forEach { walk(it, path) }
        }
    }

    /**
     * A walk of one payload's schema through [schemas] that asks [SensitiveSchemas] of each sensitive value and each set
     * of alternatives, each place [found] by the first path that reaches it: a definition is entered once.
     */
    private class Masks(private val schemas: Schemas, private val found: (String) -> Unit) {
        private val entered = mutableSetOf<String>()

        fun walk(schema: Schema?, path: String) {
            if (schema == null) return
            own(schema, path)
            listOf(schema.anyOf, schema.oneOf).filter { it.size > 1 }.forEach { branches ->
                SensitiveSchemas.conflict(branches.map { it.tree }, schemas.defs)
                    ?.let { found("$path: its alternatives $it") }
            }
            schema.refKey?.let { key -> if (entered.add(key)) walk(schemas[key], path) }
            schema.properties.forEach { (name, property) ->
                if (!SensitiveSchemas.writeOnly(property.tree, schemas.defs)) walk(property, "$path.$name")
            }
            childrenOf(schema).forEach { walk(it, path) }
        }

        /**
         * What [schema] at [path] holds itself that no read masks: its own sensitive values, and one below a key no walk
         * reads ([SensitiveSchemas.unread]).
         */
        private fun own(schema: Schema, path: String) {
            if (SensitiveSchemas.SENSITIVE in schema.tree) {
                SensitiveSchemas.unmaskable(schema.tree, schemas.defs)?.let { found("$path $it") }
            }
            SensitiveSchemas.unread(schema.tree, schemas.defs).forEach { key ->
                found("$path holds a @Sensitive value below $key, which no read walks")
            }
        }
    }

    /** Every non-property child schema of [schema]: `items`, `additionalProperties` schema, `allOf`, alternatives, and `prefixItems`. */
    private fun childrenOf(schema: Schema): List<Schema> = buildList {
        schema.items?.let(::add)
        (schema.additional as? Additional.Of)?.schema?.let(::add)
        addAll(schema.parts)
        addAll(schema.alternatives)
        addAll(schema.prefixItems)
    }

    /** Whether [node], or any schema it holds or refers to through [schemas], declares `x-wow-sensitive`. */
    private fun holdsSensitive(schemas: Schemas, node: Any?, seen: Set<String>): Boolean = when (node) {
        is Map<*, *> -> {
            val schema = schemas.of(node)
            QueryKeywords.SENSITIVE_KEYWORD in schema.tree ||
                schema.refKey?.let { key -> key !in seen && holdsSensitive(schemas, schemas[key]?.tree, seen + key) } == true ||
                node.values.any { holdsSensitive(schemas, it, seen) }
        }
        is List<*> -> node.any { holdsSensitive(schemas, it, seen) }
        else -> false
    }

    /**
     * The first place the definition [key] of [defs], or one it refers to, marks `x-wow-sensitive`, by the definition
     * and the property path in it (`a.Tree.secret`); null for none. [AnyGetterValues] asks it of an any-getter's values.
     */
    fun sensitiveIn(defs: Map<String, Any?>, key: String): String? = sensitiveIn(Schemas(defs), key)

    private fun sensitiveIn(schemas: Schemas, key: String): String? {
        val seen = HashSet<String>()
        fun find(node: Any?, place: String): String? = when (node) {
            is Map<*, *> -> {
                val schema = schemas.of(node)
                place.takeIf { QueryKeywords.SENSITIVE_KEYWORD in schema.tree }
                    ?: schema.refKey?.takeIf(seen::add)?.let { find(schemas[it]?.tree, it) }
                    ?: schema.properties.entries.firstNotNullOfOrNull { (name, child) -> find(child.tree, "$place.$name") }
                    ?: node.entries.filter { it.key != PROPERTIES }.firstNotNullOfOrNull { find(it.value, place) }
            }
            is List<*> -> node.firstNotNullOfOrNull { find(it, place) }
            else -> null
        }
        seen += key
        return find(schemas[key]?.tree, key)
    }

    /**
     * The first property the definition [key] of [schemas], or one it refers to, marks write-only
     * ([SensitiveSchemas.writeOnly]), by the definition and the property path in it (`a.Tree.key`); null for none.
     */
    private fun writeOnlyIn(schemas: Schemas, key: String): String? {
        val seen = HashSet<String>()
        fun find(node: Any?, place: String): String? = when (node) {
            is Map<*, *> -> {
                val schema = schemas.of(node)
                schema.properties.entries.firstNotNullOfOrNull { (name, child) ->
                    "$place.$name".takeIf { SensitiveSchemas.writeOnly(child.tree, schemas.defs) }
                        ?: find(child.tree, "$place.$name")
                }
                    ?: schema.refKey?.takeIf(seen::add)?.let { find(schemas[it]?.tree, it) }
                    ?: node.entries.filter { it.key != PROPERTIES }.firstNotNullOfOrNull { find(it.value, place) }
            }
            is List<*> -> node.firstNotNullOfOrNull { find(it, place) }
            else -> null
        }
        seen += key
        return find(schemas[key]?.tree, key)
    }
}
