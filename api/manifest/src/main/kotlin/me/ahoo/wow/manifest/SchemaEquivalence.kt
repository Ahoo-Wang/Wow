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

/**
 * Semantic equivalence and deterministic merging of JSON Schema 2020-12 definitions across Manifest fragments (#8433).
 *
 * Because schema completion runs per fragment, a shared value type referenced once in one module is inlined there while
 * referenced twice in another module becomes a `$ref` into `$defs` (and for a nullable property, `type: [..., "null"]`
 * inlined versus `anyOf: [{"type": "null"}, {"$ref": ...}]` referenced). Comparing raw schema maps reports a false
 * conflict even though both fragments describe the same JSON shape.
 *
 * [equivalent] compares two schemas by expanding `#/$defs/<key>` references against each side's own `$defs` (merging
 * sibling keywords the way inlining does and normalizing nullable object wrappers), respecting [SensitiveSchemas]
 * value-holding and named-map keywords and handling recursive `$ref` cycles coinductively. A `description` only one of
 * them has is no difference: a command's and an event's definition carries what its aggregate's entry says of it, which
 * another module that describes the class does not see; two that differ are. [mergeDefs] merges every
 * fragment's `$defs`, refusing semantically different definitions and deterministically choosing the most factored
 * (most defined `$ref`s, then lexicographically smallest source) representation so the merged Manifest is
 * order-independent and introduces no dangling `$ref`.
 */
internal object SchemaEquivalence {
    private const val REF = "\$ref"
    private const val TYPE = "type"
    private const val ANY_OF = "anyOf"
    private const val ONE_OF = "oneOf"
    private const val ALL_OF = "allOf"
    private const val ENUM = "enum"
    private const val CONST = "const"
    private const val TITLE = "title"
    private const val DESCRIPTION = "description"
    private const val NULL = "null"
    private val NULL_SCHEMA: Map<String, Any?> = mapOf(TYPE to NULL)

    private val SINGLE_SUBSCHEMA: Set<String> = setOf(
        "items",
        "additionalProperties",
        "not",
        "if",
        "then",
        "else",
        "contains",
        "propertyNames",
        "unevaluatedItems",
        "unevaluatedProperties",
        "contentSchema",
    )

    private val LIST_SUBSCHEMAS: Set<String> = setOf(
        ALL_OF,
        ANY_OF,
        ONE_OF,
        "prefixItems",
    )

    private class DefEntry(
        val fragment: ManifestFragment,
        val schema: Any?,
        val refCount: Int,
    )

    private class Expanded(
        val schema: Map<*, *>,
        val dereferenced: Boolean,
    )

    /**
     * Merges the `$defs` of [fragments] sorted by key, reporting each semantic conflict to [onConflict] with the key,
     * the fragment that defined it first and the one that conflicts. When two fragments declare semantically equivalent
     * definitions for one key, keeps the one with more defined `$ref`s (breaking ties by source name), with the
     * description of the other when it has none, so the result is independent of fragment order and preserves every
     * referenced definition.
     */
    fun mergeDefs(
        fragments: List<ManifestFragment>,
        onConflict: (key: String, previous: ManifestFragment, current: ManifestFragment) -> Unit,
    ): Map<String, Any?> {
        val entries = LinkedHashMap<String, DefEntry>()
        fragments.forEach { fragment ->
            val fragmentDefs = fragment.manifest.defs
            fragmentDefs.forEach { (key, schema) ->
                val existing = entries[key]
                if (existing == null) {
                    entries[key] = DefEntry(fragment, schema, definedRefCount(schema, fragmentDefs))
                } else if (!equivalent(existing.schema, existing.fragment.manifest.defs, schema, fragmentDefs)) {
                    onConflict(key, existing.fragment, fragment)
                } else {
                    val refs = definedRefCount(schema, fragmentDefs)
                    val first = existing.fragment.source
                    entries[key] =
                        if (refs > existing.refCount || (refs == existing.refCount && fragment.source < first)) {
                            DefEntry(fragment, described(schema, existing.schema), refs)
                        } else {
                            DefEntry(existing.fragment, described(existing.schema, schema), existing.refCount)
                        }
                }
            }
        }
        return entries.mapValuesTo(sortedMapOf()) { it.value.schema }
    }

    /** [schema] with the description of [other], which describes the same, when it has none of its own. */
    private fun described(schema: Any?, other: Any?): Any? {
        val description = (other as? Map<*, *>)?.get(DESCRIPTION)
        return if (schema !is Map<*, *> || description == null || DESCRIPTION in schema) {
            schema
        } else {
            schema + (DESCRIPTION to description)
        }
    }

    /**
     * What two modules' fragments [previous] and [current] do not agree on under one [key]: which class it is, when they
     * name two, which neither module's build sees alone; else how the one class is described.
     */
    fun conflictOf(key: String, previous: ManifestFragment, current: ManifestFragment): String {
        val classes = listOf(previous, current).mapNotNull { fragment ->
            classNameOf(key, fragment.manifest.defs)?.let { it to fragment.source }
        }
        if (classes.distinctBy { it.first }.size < 2) {
            return "schema $key differs between ${previous.source} and ${current.source}"
        }
        return "schema $key is ${classes.joinToString(" and ") { (type, source) -> "$type in $source" }}, two classes " +
            "of one name in a context: $SAME_NAME_ADVICE"
    }

    /** Whether [left] (in [leftDefs]) and [right] (in [rightDefs]) describe the same schema after resolving `$ref`s. */
    fun equivalent(
        left: Any?,
        leftDefs: Map<String, Any?>,
        right: Any?,
        rightDefs: Map<String, Any?>,
    ): Boolean = left == right || Comparator(leftDefs, rightDefs).equalNode(left, right)

    private fun definedRefCount(schema: Any?, defs: Map<String, Any?>): Int =
        SchemaWalk.schemaRefs(schema).count { Manifest.schemaKey(it) in defs }

    private class Comparator(
        private val leftDefs: Map<String, Any?>,
        private val rightDefs: Map<String, Any?>,
    ) {
        private val visited = HashSet<Pair<Map<*, *>, Map<*, *>>>()

        fun equalNode(left: Any?, right: Any?): Boolean {
            if (left !is Map<*, *> || right !is Map<*, *>) return left == right
            val leftExpanded = expand(left, leftDefs, emptySet())
            val rightExpanded = expand(right, rightDefs, emptySet())
            val leftSchema = leftExpanded.schema
            val rightSchema = rightExpanded.schema
            if ((leftExpanded.dereferenced || rightExpanded.dereferenced) && !visited.add(leftSchema to rightSchema)) {
                return true
            }
            return (leftSchema.keys + rightSchema.keys).all { rawKey ->
                if (rawKey in leftSchema && rawKey in rightSchema) {
                    equalKeyword(rawKey.toString(), leftSchema[rawKey], rightSchema[rawKey])
                } else {
                    rawKey == DESCRIPTION
                }
            }
        }

        private fun equalKeyword(keyword: String, left: Any?, right: Any?): Boolean = when {
            SensitiveSchemas.holdsValues(keyword) -> left == right
            keyword == TYPE -> equalType(left, right)
            keyword in SensitiveSchemas.NAMED -> equalNamedSchemas(left, right)
            keyword in LIST_SUBSCHEMAS -> equalSchemaList(left, right)
            keyword in SINGLE_SUBSCHEMA -> equalNode(left, right)
            else -> left == right
        }

        private fun equalType(left: Any?, right: Any?): Boolean {
            val leftTypes = typeSet(left)
            val rightTypes = typeSet(right)
            return if (leftTypes != null && rightTypes != null) leftTypes == rightTypes else left == right
        }

        private fun equalNamedSchemas(left: Any?, right: Any?): Boolean {
            if (left !is Map<*, *> || right !is Map<*, *>) return left == right
            if (left.size != right.size) return false
            return left.entries.all { (key, value) -> key in right && equalNode(value, right[key]) }
        }

        private fun equalSchemaList(left: Any?, right: Any?): Boolean {
            if (left !is List<*> || right !is List<*>) return left == right
            if (left.size != right.size) return false
            return left.indices.all { index -> equalNode(left[index], right[index]) }
        }

        private fun expand(schema: Map<*, *>, defs: Map<String, Any?>, seen: Set<String>): Expanded {
            val refKey = SensitiveSchemas.refKey(schema)
            if (refKey != null && refKey !in seen) {
                val target = defs[refKey] as? Map<*, *>
                if (target != null) {
                    val resolvedTarget = expand(target, defs, seen + refKey)
                    val siblings = schema - REF
                    val combined = if (siblings.isEmpty()) {
                        resolvedTarget.schema
                    } else {
                        mergeSiblings(resolvedTarget.schema, siblings)
                    }
                    return Expanded(combined, dereferenced = true)
                }
            }
            return unwrapNullable(schema, defs, seen) ?: Expanded(schema, dereferenced = false)
        }

        private fun unwrapNullable(schema: Map<*, *>, defs: Map<String, Any?>, seen: Set<String>): Expanded? {
            val alternatives = schema[ANY_OF] as? List<*> ?: return null
            if (alternatives.size != 2) return null
            val other = when {
                alternatives[0] == NULL_SCHEMA -> alternatives[1]
                alternatives[1] == NULL_SCHEMA -> alternatives[0]
                else -> return null
            } as? Map<*, *> ?: return null
            val resolved = expand(other, defs, seen)
            val inner = resolved.schema
            if (typeSet(inner[TYPE]) == null || hasNullableSensitiveKeyword(inner)) {
                return null
            }
            val siblings = schema - ANY_OF
            val merged = if (siblings.isEmpty()) inner else mergeSiblings(inner, siblings)
            val mergedTypes = typeSet(merged[TYPE]) ?: return null
            return Expanded(merged + (TYPE to (mergedTypes + NULL).sorted()), dereferenced = resolved.dereferenced)
        }

        private fun hasNullableSensitiveKeyword(schema: Map<*, *>): Boolean =
            ENUM in schema || CONST in schema || ANY_OF in schema || ONE_OF in schema

        private fun mergeSiblings(target: Map<*, *>, siblings: Map<*, *>): Map<*, *> {
            val foldable = siblings.all { (keyword, value) ->
                keyword !in target || keyword == TITLE || keyword == DESCRIPTION || target[keyword] == value
            }
            return if (foldable) target + siblings else mapOf(ALL_OF to listOf(target, siblings))
        }

        private fun typeSet(value: Any?): Set<String>? = when (value) {
            is String -> setOf(value)
            is List<*> -> value.takeIf { it.isNotEmpty() && it.all { item -> item is String } }
                ?.mapTo(HashSet()) { it as String }
            else -> null
        }
    }
}
