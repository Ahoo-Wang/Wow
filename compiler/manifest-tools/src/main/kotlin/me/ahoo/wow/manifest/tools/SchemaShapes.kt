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

package me.ahoo.wow.manifest.tools

import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.SchemaDialect.Role
import me.ahoo.wow.manifest.SensitiveSchemas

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
    const val INTEGER = "integer"
    const val NUMBER = "number"
    const val OBJECT = "object"
    const val FORMAT = "format"
    const val ANY_OF = "anyOf"
    const val ALL_OF = "allOf"
    const val NULL = "null"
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

    /** [schema] and its `allOf` parts, theirs included: where an unwrapped member's properties are. */
    fun parts(schema: Map<*, *>): List<Map<*, *>> =
        listOf(schema) + (schema[ALL_OF] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>().flatMap(::parts)

    /** The bounds a larger value of narrows: a raised one accepts fewer values. */
    val LOWER_BOUNDS = SchemaDialect.keywords(Role.LOWER_BOUND).toSet()

    /** The bounds a smaller value of narrows: a lowered one accepts fewer values. */
    val UPPER_BOUNDS = SchemaDialect.keywords(Role.UPPER_BOUND).toSet()

    /** The keywords that say what a value is, not which values are: no rule of a schema's values reads them. */
    val ANNOTATIONS = SchemaDialect.keywords(Role.ANNOTATION).toSet()

    /** The prefix of Wow's own keywords (`x-wow-alias`, `x-wow-sensitive`, …). */
    private const val WOW_KEYWORD_PREFIX = "x-wow-"

    /** The schema that accepts nothing, `false`. */
    val FALSE: Map<String, Any?> = mapOf("not" to emptyMap<String, Any?>())

    /** The key in `$defs` of the definition [schema] refers to by its `$ref`; null when it refers to none. */
    fun refKey(schema: Any?): String? =
        ((schema as? Map<*, *>)?.get(REF) as? String)?.takeIf { Manifest.isSchemaRef(it) }?.let(Manifest::schemaKey)

    /** Whether [schema] refers to a definition: by its `$ref`, or as the value of a nullable one ([nullableValue]). */
    fun refers(schema: Any?): Boolean =
        refKey(schema) != null || (schema as? Map<*, *>)?.let { refKey(nullableValue(it)) } != null

    /** The value a nullable [schema] accepts beside `null`, `S` of `anyOf: [{"type": "null"}, S]`; null for another. */
    private fun nullableValue(schema: Map<*, *>): Any? {
        val alternatives = schema[ANY_OF] as? List<*> ?: return null
        return alternatives.singleOrNull { it != NULL_SCHEMA }?.takeIf { alternatives.size == 2 }
    }

    /**
     * The schema as a map: `$ref` replaced by its definition with the reference's siblings ([withSiblings]), `true` by
     * `{}`, and a nullable value written as a `null` alternative beside a typed one (`anyOf: [{"type": "null"}, S]`, as a
     * nullable class is) read as S with `null` among its types, the type union a nullable scalar is written as: the two
     * forms accept the same values.
     */
    fun resolve(schema: Any?, defs: Map<String, Any?>): Map<String, Any?> {
        if (schema == false) return FALSE
        @Suppress("UNCHECKED_CAST")
        val map = schema as? Map<String, Any?> ?: return emptyMap()
        val key = refKey(map) ?: return nullable(map, defs)
        val definition = resolve(defs[key] ?: true, defs)
        return if (definition === FALSE) FALSE else withSiblings(definition, map - REF)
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
    private fun withSiblings(definition: Map<String, Any?>, siblings: Map<String, Any?>): Map<String, Any?> {
        val held = siblings.filter { (keyword, value) ->
            keyword in definition && definition[keyword] != value && keyword != PROPERTIES && keyword != REQUIRED &&
                keyword !in ANNOTATIONS && !keyword.startsWith(WOW_KEYWORD_PREFIX)
        }
        val bounds = held.mapNotNull { (keyword, value) ->
            tighter(keyword, definition[keyword], value)?.let { keyword to it }
        }
        val apart = held.filterKeys { it != ALL_OF && bounds.none { (bound) -> bound == it } }
        val own = properties(definition)
        val beside = properties(siblings)
        return definition + (siblings - held.keys) + bounds + buildMap {
            if (PROPERTIES in definition || PROPERTIES in siblings) {
                val both = own.keys.intersect(beside.keys).associateWith { mapOf(ALL_OF to listOf(own[it], beside[it])) }
                put(PROPERTIES, own + beside + both)
            }
            if (REQUIRED in definition || REQUIRED in siblings) {
                put(REQUIRED, (required(definition) + required(siblings)).toList())
            }
            if (ALL_OF in held || apart.isNotEmpty()) {
                val members = (definition[ALL_OF] as List<*>?).orEmpty() + (held[ALL_OF] as List<*>?).orEmpty()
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

    private fun nullable(schema: Map<String, Any?>, defs: Map<String, Any?>): Map<String, Any?> {
        val value = nullableValue(schema) ?: return schema
        val resolved = resolve(value, defs)
        val types = types(resolved) ?: return nullableAlternatives(schema, resolved)
        return resolved + (schema - ANY_OF) + (TYPE to (types + NULL).sorted())
    }

    /**
     * A nullable value [resolved] that has no type but alternatives, a polymorphic definition (`anyOf` or `oneOf` of its
     * subtypes): its alternatives and `null`, which accept the same values as `anyOf: [{"type": "null"}, S]` and compare
     * with S's alternatives one by one (#6843). Any other is left as written.
     */
    private fun nullableAlternatives(schema: Map<String, Any?>, resolved: Map<String, Any?>): Map<String, Any?> {
        val keyword = listOf(ANY_OF, ONE_OF).firstOrNull { resolved[it] is List<*> } ?: return schema
        return resolved + (schema - ANY_OF) + (keyword to listOf(NULL_SCHEMA) + resolved[keyword] as List<*>)
    }

    fun types(schema: Map<String, Any?>): Set<String>? = when (val type = schema[TYPE]) {
        is String -> setOf(type)
        is List<*> -> type.map { it.toString() }.toSet()
        else -> null
    }

    /** Whether a value of [type] is still accepted by [types]: an `integer` is a `number`. */
    fun covers(types: Set<String>, type: String): Boolean =
        type in types || (type == INTEGER && NUMBER in types)

    @Suppress("UNCHECKED_CAST")
    fun properties(schema: Map<String, Any?>): Map<String, Any?> =
        schema[PROPERTIES] as Map<String, Any?>? ?: emptyMap()

    fun required(schema: Map<String, Any?>): Set<String> =
        (schema[REQUIRED] as List<*>?).orEmpty().map { it.toString() }.toSet()

    /** The `x-wow-alias` paths of a property schema, as written on the property (beside a `$ref` too). */
    fun aliases(schema: Any?): List<String> =
        ((schema as? Map<*, *>)?.get(QueryKeywords.ALIAS_KEYWORD) as List<*>?).orEmpty().map { it.toString() }

    /**
     * The values each property [schema] requires is held to, by its `const` or its `enum`, read across [schema] and
     * every resolved `allOf` member (including `$ref`s and merged `$ref` sibling property `allOf`s): a discriminator.
     */
    fun discriminators(schema: Any?, defs: Map<String, Any?>): Map<String, Set<Any?>> {
        val parts = resolvedParts(schema, defs)
        val required = parts.flatMapTo(linkedSetOf()) { required(it) }
        return required.mapNotNull { name ->
            val sets = parts.mapNotNull { properties(it)[name] }.flatMap { allowedValues(it, defs) }
            sets.reduceOrNull { acc, next -> acc.intersect(next) }?.let { name to it }
        }.toMap()
    }

    /**
     * The JSON types [schema] allows across itself and every resolved `allOf` member: `null` when no part constrains
     * `type`, `emptySet()` when a part is `false` or the parts' types are disjoint, and intersecting `number` with
     * `integer` yields `integer`.
     */
    fun effectiveTypes(schema: Any?, defs: Map<String, Any?>): Set<String>? {
        val parts = resolvedParts(schema, defs)
        if (parts.any { it === FALSE }) return emptySet()
        return parts.mapNotNull(::types).reduceOrNull(::intersectTypes)
    }

    /** The `const` and `enum` value sets declared on [schema] or any of its resolved `allOf` members. */
    private fun allowedValues(schema: Any?, defs: Map<String, Any?>): List<Set<Any?>> =
        resolvedParts(schema, defs).flatMap { part ->
            buildList {
                if (CONST in part) add(setOf(part[CONST]))
                (part[ENUM] as? List<*>)?.let { add(it.toSet()) }
            }
        }

    /** [schema] resolved into [defs], followed by every resolved `allOf` member (tracking visited `$ref` keys). */
    private fun resolvedParts(
        schema: Any?,
        defs: Map<String, Any?>,
        seen: Set<String> = emptySet(),
    ): List<Map<String, Any?>> {
        val key = refKey(schema)
        if (key != null && key in seen) return emptyList()
        val nextSeen = if (key != null) seen + key else seen
        val resolved = resolve(schema, defs)
        if (resolved === FALSE) return listOf(FALSE)
        val members = (resolved[ALL_OF] as? List<*>).orEmpty().flatMap { resolvedParts(it, defs, nextSeen) }
        return listOf(resolved) + members
    }

    /** Whether [schema] admits an object: its `type` is absent or names `object`. */
    fun admitsObject(schema: Map<String, Any?>): Boolean = types(schema)?.let { OBJECT in it } != false

    /**
     * The effective `additionalProperties` of [schema]: its written value when present, else `false` when [schema]
     * admits an object and closes its properties by Wow's rule ([SensitiveSchemas.closes]), else `true`.
     */
    fun additionalPropertiesOf(schema: Map<String, Any?>): Any =
        schema[ADDITIONAL_PROPERTIES] ?: !(admitsObject(schema) && SensitiveSchemas.closes(schema))

    /**
     * The effective `additionalProperties` pair of [old] and [new] to compare, or `null` when neither writes the
     * keyword and either admits no object (so a non-object with `x-wow-class` is skipped) or both resolve to the same
     * boolean (`true` or `false`).
     */
    fun additionalPairOf(old: Map<String, Any?>, new: Map<String, Any?>): Pair<Any, Any>? {
        val explicit = ADDITIONAL_PROPERTIES in old || ADDITIONAL_PROPERTIES in new
        if (!explicit && (!admitsObject(old) || !admitsObject(new))) return null
        val oldAdditional = additionalPropertiesOf(old)
        val newAdditional = additionalPropertiesOf(new)
        return if (oldAdditional is Boolean && oldAdditional == newAdditional) null else oldAdditional to newAdditional
    }

    /** The JSON types accepted by both [left] and [right], respecting that `integer` is a `number`. */
    private fun intersectTypes(left: Set<String>, right: Set<String>): Set<String> =
        left.filterTo(linkedSetOf()) { covers(right, it) } + right.filter { covers(left, it) }
}
