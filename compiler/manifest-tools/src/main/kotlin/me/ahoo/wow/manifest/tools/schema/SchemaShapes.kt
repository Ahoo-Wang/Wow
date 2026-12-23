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

import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.SchemaDialect.Role
import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility

/** A schema in [source] that is malformed (wrong JSON type for a keyword, or a cyclic `$ref`). */
internal class MalformedSchemaException(
    val source: String,
    override val message: String,
) : IllegalStateException(message)

/**
 * How [SchemaCompatibility] reads a JSON Schema of the Manifest: a `$ref` resolved into its side's `$defs` with the
 * keywords beside it, a nullable value as its type with `null`, and the keywords it looks at.
 */
internal object SchemaShapes {
    const val REF = "\$ref"
    const val TYPE = "type"
    const val ENUM = "enum"
    const val CONST = "const"
    const val PROPERTIES = "properties"
    const val REQUIRED = "required"
    const val ITEMS = "items"
    const val ADDITIONAL_PROPERTIES = "additionalProperties"
    const val PROPERTY_NAMES = "propertyNames"
    const val INTEGER = "integer"
    const val NUMBER = "number"
    const val OBJECT = "object"
    const val FORMAT = "format"
    const val ANY_OF = "anyOf"
    const val ALL_OF = "allOf"
    const val NULL = "null"
    const val READ_ONLY = "readOnly"
    val NULL_SCHEMA: Map<String, Any?> = mapOf(TYPE to NULL)

    const val ONE_OF = "oneOf"
    const val PREFIX_ITEMS = "prefixItems"

    /**
     * The keywords of the one schema a value holds others of, with the mark a place under it is named by
     * ([SensitiveSchemas.CONTAINED], the one statement the reader shares).
     */
    val CONTAINED: Map<String, String> = SensitiveSchemas.CONTAINED

    /**
     * The keywords of a list of schemas a value holds or matches ([SensitiveSchemas.BRANCHES]). A walk of what a payload
     * holds ([UnmaskableSensitives], [SensitiveLeaves]) takes these and [CONTAINED]; a sensitive value below any other
     * key is refused ([SensitiveSchemas.unread]).
     */
    val BRANCHES: List<String> = SensitiveSchemas.BRANCHES

    /**
     * [schema], what its `$ref` points to in [defs] (when not already in [seen]), and its `allOf` parts, theirs
     * included: where an unwrapped member's or a `$ref`'d `allOf` part's properties are (#7524, #9011).
     */
    fun parts(
        schema: Map<*, *>,
        defs: Map<String, Any?>,
        seen: Set<String> = emptySet(),
    ): List<Map<*, *>> = partsWithSeen(schema, defs, seen).map { it.first }

    /** [parts] paired with the `$ref` keys on the path to each part, so callers walking below a part avoid cycles. */
    fun partsWithSeen(
        schema: Map<*, *>,
        defs: Map<String, Any?>,
        seen: Set<String> = emptySet(),
    ): List<Pair<Map<*, *>, Set<String>>> {
        val key = refKey(schema)
        val nextSeen = if (key != null) seen + key else seen
        val referenced = key?.takeIf { it !in seen }?.let { defs[it] as? Map<*, *> }?.let {
            partsWithSeen(it, defs, nextSeen)
        }.orEmpty()
        val members = (schema[ALL_OF] as? List<*>).orEmpty()
            .filterIsInstance<Map<*, *>>()
            .flatMap { partsWithSeen(it, defs, nextSeen) }
        return listOf(schema to nextSeen) + referenced + members
    }

    /** The bounds a larger value of narrows: a raised one accepts fewer values. */
    val LOWER_BOUNDS = SchemaDialect.keywords(Role.LOWER_BOUND).toSet()

    /** The bounds a smaller value of narrows: a lowered one accepts fewer values. */
    val UPPER_BOUNDS = SchemaDialect.keywords(Role.UPPER_BOUND).toSet()

    /** The keywords that say what a value is, not which values are: no rule of a schema's values reads them. */
    val ANNOTATIONS = SchemaDialect.keywords(Role.ANNOTATION).toSet()

    /** The prefix of Wow's own keywords (`x-wow-alias`, `x-wow-sensitive`, …). */
    private const val WOW_KEYWORD_PREFIX = "x-wow-"

    /** Whether [keyword] says what a value is and holds no rule of which values are: an annotation or Wow's own. */
    fun annotates(keyword: String): Boolean = keyword in ANNOTATIONS || keyword.startsWith(WOW_KEYWORD_PREFIX)

    /** The schema that accepts nothing, `false`. */
    val FALSE: Map<String, Any?> = mapOf("not" to emptyMap<String, Any?>())

    /** The key in `$defs` of the definition [schema] refers to by its `$ref`; null when it refers to none. */
    fun refKey(schema: Any?): String? =
        ((schema as? Map<*, *>)?.get(REF) as? String)?.takeIf { Manifest.isSchemaRef(it) }?.let(Manifest::schemaKey)

    /** Whether [schema] refers to a definition: by its `$ref`, or as the value of a nullable one ([nullableValue]). */
    fun refers(schema: Any?): Boolean = refKey(schema) != null || (schema as? Map<*, *>)?.let { map ->
        val alternatives = map[ANY_OF] as? List<*> ?: return@let false
        val value = alternatives.singleOrNull { it != NULL_SCHEMA }?.takeIf { alternatives.size == 2 }
        refKey(value) != null
    } == true

    /** The JSON type name of [value], for refusal messages. */
    fun jsonTypeName(value: Any?): String = when (value) {
        null -> "null"
        is Map<*, *> -> "object"
        is List<*> -> "array"
        is String -> "string"
        is Boolean -> "boolean"
        is Number -> "number"
        else -> value.javaClass.simpleName
    }

    /** Formats a refusal location naming [source] (when non-empty) and [path] / [keyword]. */
    private fun locationOf(source: String, path: String, keyword: String? = null): String {
        val at = when {
            keyword == null -> path
            path.isEmpty() -> keyword
            else -> "$path.$keyword"
        }
        return when {
            source.isNotEmpty() && at.isNotEmpty() -> "$source at $at"
            source.isNotEmpty() -> source
            at.isNotEmpty() -> "at $at"
            else -> "schema"
        }
    }

    /** Returns `schema[keyword]` as a [List], or null when absent; refuses any other JSON type. */
    fun requireList(schema: Map<*, *>, keyword: String, source: String = "", path: String = ""): List<*>? {
        if (keyword !in schema) return null
        val value = schema[keyword]
        if (value is List<*>) return value
        throw MalformedSchemaException(
            source,
            "Invalid JSON Schema in ${locationOf(
                source,
                path,
                keyword
            )}: expected a JSON array, got ${jsonTypeName(value)}.",
        )
    }

    /** Returns `schema[keyword]` as a [Map], or null when absent; refuses any other JSON type. */
    @Suppress("UNCHECKED_CAST")
    fun requireObject(schema: Map<*, *>, keyword: String, source: String = "", path: String = ""): Map<String, Any?>? {
        if (keyword !in schema) return null
        val value = schema[keyword]
        if (value is Map<*, *>) return value as Map<String, Any?>
        throw MalformedSchemaException(
            source,
            "Invalid JSON Schema in ${locationOf(
                source,
                path,
                keyword
            )}: expected a JSON object, got ${jsonTypeName(value)}.",
        )
    }

    /** The value a nullable [schema] accepts beside `null`, `S` of `anyOf: [{"type": "null"}, S]`; null for another. */
    private fun nullableValue(schema: Map<*, *>, source: String = "", path: String = ""): Any? {
        val alternatives = requireList(schema, ANY_OF, source, path) ?: return null
        return alternatives.singleOrNull { it != NULL_SCHEMA }?.takeIf { alternatives.size == 2 }
    }

    /**
     * The schema as a map: `$ref` replaced by its definition with the reference's siblings ([withSiblings]), `true` by
     * `{}`, and a nullable value written as a `null` alternative beside a typed one (`anyOf: [{"type": "null"}, S]`, as a
     * nullable class is) read as S with `null` among its types, the type union a nullable scalar is written as: the two
     * forms accept the same values. Detects direct or indirect `$ref` cycles via [seen].
     */
    fun resolve(
        schema: Any?,
        defs: Map<String, Any?>,
        seen: Set<String> = emptySet(),
        source: String = "",
        path: String = "",
    ): Map<String, Any?> {
        if (schema == false) return FALSE
        @Suppress("UNCHECKED_CAST")
        val map = schema as? Map<String, Any?> ?: return emptyMap()
        val key = refKey(map) ?: return nullable(map, defs, seen, source, path)
        if (key in seen) {
            val cycle = (seen.toList() + key).joinToString(" -> ") { Manifest.schemaRef(it) }
            throw MalformedSchemaException(
                source,
                "Cyclic \$ref in ${locationOf(source, path)}: $cycle; expected a non-cyclic schema definition.",
            )
        }
        val definition = resolve(defs[key] ?: true, defs, seen + key, source, path)
        return if (definition === FALSE) FALSE else withSiblings(definition, map - REF, source, path)
    }

    /**
     * A reference's [definition] with the keywords written beside the reference, its [siblings], which hold as well (a
     * recursive subtype is written as a reference to its class's schema beside its discriminator's property): the
     * properties of either, a property both declare as the `allOf` of the two, and the names either requires.
     *
     * A validation keyword both give, with other values, holds twice (#6286), never the siblings' in the definition's
     * place: a bound is the [tighter] of the two, `allOf` has the members of both, and any other keeps the
     * definition's value, the siblings' one going into an `allOf` member of its own, after the definition's members.
     * An annotation or a Wow keyword (`x-wow-*`) beside the reference says how this use of it reads, so it takes the
     * definition's place.
     */
    private fun withSiblings(
        definition: Map<String, Any?>,
        siblings: Map<String, Any?>,
        source: String,
        path: String,
    ): Map<String, Any?> {
        val held = siblings.filter { (keyword, value) ->
            keyword in definition && definition[keyword] != value && keyword != PROPERTIES && keyword != REQUIRED &&
                !annotates(keyword)
        }
        val bounds = held.mapNotNull { (keyword, value) ->
            tighter(keyword, definition[keyword], value)?.let { keyword to it }
        }
        val apart = held.filterKeys { it != ALL_OF && bounds.none { (bound) -> bound == it } }
        val own = properties(definition, source, path)
        val beside = properties(siblings, source, path)
        return definition + (siblings - held.keys) + bounds + buildMap {
            if (PROPERTIES in definition || PROPERTIES in siblings) {
                val both = own.keys.intersect(beside.keys).associateWith { mapOf(ALL_OF to listOf(own[it], beside[it])) }
                put(PROPERTIES, own + beside + both)
            }
            if (REQUIRED in definition || REQUIRED in siblings) {
                put(REQUIRED, (required(definition, source, path) + required(siblings, source, path)).toList())
            }
            if (ALL_OF in held || apart.isNotEmpty()) {
                val members = requireList(definition, ALL_OF, source, path).orEmpty() +
                    requireList(held, ALL_OF, source, path).orEmpty()
                put(ALL_OF, members + listOfNotNull(apart.takeIf { it.isNotEmpty() }))
            }
        }
    }

    /** Of two values of the bound [keyword], the one that accepts fewer values; null for another keyword. */
    private fun tighter(keyword: String, left: Any?, right: Any?): Any? {
        val lower = keyword in LOWER_BOUNDS
        if (!lower && keyword !in UPPER_BOUNDS) return null
        val leftValue = (left as? Number)?.toString()?.toBigDecimalOrNull() ?: return null
        val rightValue = (right as? Number)?.toString()?.toBigDecimalOrNull() ?: return null
        return if ((leftValue >= rightValue) == lower) left else right
    }

    private fun nullable(
        schema: Map<String, Any?>,
        defs: Map<String, Any?>,
        seen: Set<String>,
        source: String,
        path: String,
    ): Map<String, Any?> {
        val value = nullableValue(schema, source, path) ?: return schema
        val resolved = resolve(value, defs, seen, source, path)
        val types = types(resolved) ?: return nullableAlternatives(schema, resolved, source, path)
        return resolved + (schema - ANY_OF) + (TYPE to (types + NULL).sorted())
    }

    /**
     * A nullable value [resolved] that has no type but alternatives, a polymorphic definition (`anyOf` or `oneOf` of its
     * subtypes): its alternatives and `null`, which accept the same values as `anyOf: [{"type": "null"}, S]` and compare
     * with S's alternatives one by one (#6843). Any other is left as written.
     */
    private fun nullableAlternatives(
        schema: Map<String, Any?>,
        resolved: Map<String, Any?>,
        source: String,
        path: String,
    ): Map<String, Any?> {
        val keyword = listOf(ANY_OF, ONE_OF).firstOrNull { keyword ->
            requireList(resolved, keyword, source, path) != null
        } ?: return schema
        val alternatives = requireList(resolved, keyword, source, path).orEmpty()
        return resolved + (schema - ANY_OF) + (keyword to listOf(NULL_SCHEMA) + alternatives)
    }

    fun types(schema: Map<String, Any?>): Set<String>? = when (val type = schema[TYPE]) {
        is String -> setOf(type)
        is List<*> -> type.map { it.toString() }.toSet()
        else -> null
    }

    /** Whether a value of [type] is still accepted by [types]: an `integer` is a `number`. */
    fun covers(types: Set<String>, type: String): Boolean =
        type in types || (type == INTEGER && NUMBER in types)

    fun properties(schema: Map<String, Any?>, source: String = "", path: String = ""): Map<String, Any?> =
        requireObject(schema, PROPERTIES, source, path) ?: emptyMap()

    fun required(schema: Map<String, Any?>, source: String = "", path: String = ""): Set<String> =
        requireList(schema, REQUIRED, source, path).orEmpty().map { it.toString() }.toSet()

    /** The `x-wow-alias` paths of a property schema, as written on the property (beside a `$ref` too). */
    fun aliases(schema: Any?, source: String = "", path: String = ""): List<String> =
        (schema as? Map<*, *>)?.let { requireList(it, QueryKeywords.ALIAS_KEYWORD, source, path) }
            .orEmpty().map { it.toString() }

    /**
     * The values each property [schema] requires is held to, by its `const` or its `enum`, read across [schema] and
     * every resolved `allOf` member (including `$ref`s and merged `$ref` sibling property `allOf`s): a discriminator.
     */
    fun discriminators(
        schema: Any?,
        defs: Map<String, Any?>,
        source: String = "",
        path: String = "",
    ): Map<String, Set<Any?>> {
        val parts = resolvedParts(schema, defs, source = source, path = path)
        val required = parts.flatMapTo(linkedSetOf()) { required(it, source, path) }
        return required.mapNotNull { name ->
            val sets = parts.mapNotNull { properties(it, source, path)[name] }
                .flatMap { allowedValues(it, defs, source, if (path.isEmpty()) name else "$path.$name") }
            sets.reduceOrNull { acc, next -> acc.intersect(next) }?.let { name to it }
        }.toMap()
    }

    /**
     * The JSON types [schema] allows across itself and every resolved `allOf` member: `null` when no part constrains
     * `type`, `emptySet()` when a part is `false` or the parts' types are disjoint, and intersecting `number` with
     * `integer` yields `integer`.
     */
    fun effectiveTypes(
        schema: Any?,
        defs: Map<String, Any?>,
        source: String = "",
        path: String = "",
    ): Set<String>? {
        val parts = resolvedParts(schema, defs, source = source, path = path)
        if (parts.any { it === FALSE }) return emptySet()
        return parts.mapNotNull(::types).reduceOrNull(::intersectTypes)
    }

    /** The `const` and `enum` value sets declared on [schema] or any of its resolved `allOf` members. */
    private fun allowedValues(
        schema: Any?,
        defs: Map<String, Any?>,
        source: String,
        path: String,
    ): List<Set<Any?>> =
        resolvedParts(schema, defs, source = source, path = path).flatMap { part ->
            buildList {
                if (CONST in part) add(setOf(part[CONST]))
                requireList(part, ENUM, source, path)?.let { add(it.toSet()) }
            }
        }

    /** [schema] resolved into [defs], followed by every resolved `allOf` member (tracking visited `$ref` keys). */
    private fun resolvedParts(
        schema: Any?,
        defs: Map<String, Any?>,
        seen: Set<String> = emptySet(),
        source: String = "",
        path: String = "",
    ): List<Map<String, Any?>> {
        val key = refKey(schema)
        if (key != null && key in seen) return emptyList()
        val nextSeen = if (key != null) seen + key else seen
        val resolved = resolve(schema, defs, source = source, path = path)
        if (resolved === FALSE) return listOf(FALSE)
        val members = requireList(resolved, ALL_OF, source, path).orEmpty()
            .flatMap { resolvedParts(it, defs, nextSeen, source, path) }
        return listOf(resolved) + members
    }

    /** Keywords that carry no wire contract (annotations, document markers, index/text/class/set/stored-name hints). */
    val IGNORED: Set<String> = ANNOTATIONS + SchemaDialect.keywords(Role.DOCUMENT, Role.WOW_STORED) + setOf(
        QueryKeywords.INDEX_KEYWORD, QueryKeywords.TEXT_KEYWORD, WireTypes.CLASS_KEYWORD, WireTypes.UNIQUE_ITEMS,
    )

    /** Keywords absorbed when flattening an object's `allOf` parts into its own properties and required names. */
    private val MERGED_OBJECT_KEYS: Set<String> = setOf(REF, TYPE, PROPERTIES, REQUIRED, ALL_OF) + IGNORED

    /**
     * The effective JSON types of [schema]: its own `type` when declared, else `setOf("object")` when any merged
     * `allOf` object part declares `type: "object"` (without folding non-object types from residual `allOf` members).
     */
    fun ownOrObjectTypes(
        schema: Map<String, Any?>,
        defs: Map<String, Any?>,
        source: String = "",
        path: String = "",
    ): Set<String>? {
        types(schema)?.let { return it }
        val objectPart = resolvedParts(schema, defs, source = source, path = path).drop(1)
            .any { types(it) == setOf(OBJECT) }
        return if (objectPart) setOf(OBJECT) else null
    }

    /** Whether [schema] admits an object: its effective `type` across `allOf` is absent or names `object`. */
    fun admitsObject(
        schema: Map<String, Any?>,
        defs: Map<String, Any?>,
        source: String = "",
        path: String = "",
    ): Boolean = effectiveTypes(schema, defs, source, path)?.let { OBJECT in it } != false

    /**
     * The effective `additionalProperties` of [schema]: its written value when present, else a single unwrapped
     * `allOf` object part's value when present, else `false` when [schema] admits an object and any merged part closes
     * its properties by Wow's rule ([SensitiveSchemas.closes]), else `true`.
     */
    fun additionalPropertiesOf(
        schema: Map<String, Any?>,
        defs: Map<String, Any?>,
        source: String = "",
        path: String = "",
    ): Any = schema[ADDITIONAL_PROPERTIES]
        ?: unwrappedAdditionalOf(schema, defs, source, path)
        ?: !(
            admitsObject(schema, defs, source, path) &&
                resolvedParts(schema, defs, source = source, path = path).any(SensitiveSchemas::closes)
            )

    private fun unwrappedAdditionals(
        schema: Map<String, Any?>,
        defs: Map<String, Any?>,
        source: String,
        path: String,
    ): List<Any> = resolvedParts(schema, defs, source = source, path = path).drop(1).mapNotNull { part ->
        if (isObjectPart(part)) part[ADDITIONAL_PROPERTIES] else null
    }

    private fun unwrappedAdditionalOf(
        schema: Map<String, Any?>,
        defs: Map<String, Any?>,
        source: String,
        path: String,
    ): Any? = unwrappedAdditionals(schema, defs, source, path).singleOrNull()

    private fun isObjectPart(part: Map<String, Any?>): Boolean =
        PROPERTIES in part || part[WireTypes.CLASS_KEYWORD] is String || types(part) == setOf(OBJECT)

    /**
     * The effective `additionalProperties` pair of [old] and [new] to compare, or `null` when neither writes the
     * keyword (nor inherits one from an unwrapped `allOf` part) and either admits no object, or both resolve to the
     * same boolean (`true` or `false`).
     */
    fun additionalPairOf(
        old: Map<String, Any?>,
        new: Map<String, Any?>,
        oldDefs: Map<String, Any?>,
        newDefs: Map<String, Any?>,
        oldSource: String = "",
        newSource: String = "",
        path: String = "",
    ): Pair<Any, Any>? {
        val explicit = ADDITIONAL_PROPERTIES in old || ADDITIONAL_PROPERTIES in new ||
            unwrappedAdditionalOf(old, oldDefs, oldSource, path) != null ||
            unwrappedAdditionalOf(new, newDefs, newSource, path) != null
        if (!explicit && (!admitsObject(old, oldDefs, oldSource, path) || !admitsObject(new, newDefs, newSource, path))) {
            return null
        }
        val oldAdditional = additionalPropertiesOf(old, oldDefs, oldSource, path)
        val newAdditional = additionalPropertiesOf(new, newDefs, newSource, path)
        return if (oldAdditional is Boolean && oldAdditional == newAdditional) null else oldAdditional to newAdditional
    }

    /**
     * The effective properties of [schema] across itself and its resolved `allOf` parts: when two parts declare the
     * same property name, both schemas hold as `allOf`.
     */
    fun objectProperties(
        schema: Map<String, Any?>,
        defs: Map<String, Any?>,
        source: String = "",
        path: String = "",
    ): Map<String, Any?> {
        val merged = linkedMapOf<String, Any?>()
        resolvedParts(schema, defs, source = source, path = path).forEach { part ->
            properties(part, source, path).forEach { (name, prop) ->
                merged[name] = if (name in merged) mapOf(ALL_OF to listOf(merged[name], prop)) else prop
            }
        }
        return merged
    }

    /** The property names required by [schema] across itself and its resolved `allOf` parts. */
    fun objectRequired(
        schema: Map<String, Any?>,
        defs: Map<String, Any?>,
        source: String = "",
        path: String = "",
    ): Set<String> = resolvedParts(schema, defs, source = source, path = path)
        .flatMapTo(linkedSetOf()) { required(it, source, path) }

    /** Whether [schema] (directly, through `$ref`, or in any `allOf` part) marks a property `readOnly`. */
    fun isReadOnly(
        schema: Any?,
        defs: Map<String, Any?>,
        seen: Set<String> = emptySet(),
        source: String = "",
        path: String = "",
    ): Boolean {
        val map = schema as? Map<*, *> ?: return false
        if (map[READ_ONLY] == true) return true
        val key = refKey(map)
        if (key != null && key !in seen && isReadOnly(defs[key], defs, seen + key, source, path)) return true
        return requireList(map, ALL_OF, source, path).orEmpty().any { isReadOnly(it, defs, seen, source, path) }
    }

    /**
     * Whether [schema] describes an object with an unwrapped member (`@JsonUnwrapped`): either [schema] declares
     * object structure alongside an `allOf` member with object structure, or it is a polymorphic subtype wrapper
     * (`allOf` without top-level `type`/`properties`) whose subtype part unwraps a member.
     */
    fun hasUnwrappedMember(
        schema: Map<String, Any?>,
        defs: Map<String, Any?>,
        seen: Set<String> = emptySet(),
        source: String = "",
        path: String = "",
    ): Boolean {
        val members = requireList(schema, ALL_OF, source, path) ?: return false
        val ownObject = types(schema)?.contains(OBJECT) == true || PROPERTIES in schema
        return members.any { member ->
            val key = refKey(member)
            if (key != null && key in seen) return@any false
            val nextSeen = if (key != null) seen + key else seen
            val resolved = resolve(member, defs, source = source, path = path)
            if (ownObject) {
                resolved !== FALSE && resolvedParts(resolved, defs, nextSeen, source, path).any(::isObjectPart)
            } else {
                hasUnwrappedMember(resolved, defs, nextSeen, source, path)
            }
        }
    }

    /**
     * The `allOf` members of [schema] that still carry constraints beyond the object `properties`/`required` (and a
     * single unwrapped `additionalProperties`) merged at the object level.
     */
    fun residualMembers(
        schema: Map<String, Any?>,
        defs: Map<String, Any?>,
        source: String = "",
        path: String = "",
    ): List<Any?> {
        val members = requireList(schema, ALL_OF, source, path) ?: return emptyList()
        val dropAdditional = ADDITIONAL_PROPERTIES !in schema && unwrappedAdditionals(schema, defs, source, path).size == 1
        return members.mapNotNull { residualMember(it, defs, dropAdditional, emptySet(), source, path) }
    }

    private fun residualMember(
        member: Any?,
        defs: Map<String, Any?>,
        dropAdditional: Boolean,
        seen: Set<String>,
        source: String,
        path: String,
    ): Any? {
        val key = refKey(member)
        if (key != null && key in seen) return null
        val nextSeen = if (key != null) seen + key else seen
        val resolved = resolve(member, defs, source = source, path = path)
        if (resolved === FALSE) return false
        val memberTypes = types(resolved)
        if (memberTypes != null && memberTypes != setOf(OBJECT)) return resolved
        val nested = requireList(resolved, ALL_OF, source, path).orEmpty()
            .mapNotNull { residualMember(it, defs, dropAdditional, nextSeen, source, path) }
        val stripAdditional = dropAdditional && isObjectPart(resolved)
        val extra = resolved.filterKeys {
            it !in MERGED_OBJECT_KEYS && !(stripAdditional && it == ADDITIONAL_PROPERTIES)
        }
        return combineResidual(extra, nested)
    }

    private fun combineResidual(extra: Map<String, Any?>, nested: List<Any?>): Any? = when {
        extra.isEmpty() && nested.isEmpty() -> null
        extra.isEmpty() && nested.size == 1 -> nested.single()
        nested.isEmpty() -> extra
        else -> extra + (ALL_OF to nested)
    }

    /** The JSON types accepted by both [left] and [right], respecting that `integer` is a `number`. */
    private fun intersectTypes(left: Set<String>, right: Set<String>): Set<String> =
        left.filterTo(linkedSetOf()) { covers(right, it) } + right.filter { covers(left, it) }
}
