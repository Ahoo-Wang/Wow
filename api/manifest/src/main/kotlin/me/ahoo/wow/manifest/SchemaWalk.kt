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
 * Schema-aware traversal of JSON Schema 2020-12 trees in Manifest `$defs` and inline schemas (#7798).
 *
 * Every walk agrees on one rule:
 * - Only reference keywords ([SensitiveSchemas.REFERENCES]: `$ref`, `$dynamicRef`, `$recursiveRef`) hold schema
 *   references; bare `#/$defs/...` strings under any other keyword are literal values.
 * - Value-holding keywords ([SensitiveSchemas.holdsValues]: `const`, `enum`, `default`, `examples`, `example`,
 *   `dependentRequired`, `x-wow-*`) hold JSON values and are never descended into as subschemas.
 * - Named schema maps ([SensitiveSchemas.NAMED]: `properties`, `patternProperties`, `dependentSchemas`, `dependencies`,
 *   `$defs`, `definitions`) map arbitrary names — including names spelled like `default`, `enum`, `const`, or `$ref` —
 *   to subschemas, so their values are always visited as subschemas.
 */
@InternalWowApi
object SchemaWalk {
    private const val REF = "\$ref"

    /**
     * Subschema children directly below keyword [key] of a schema object, each paired with its path suffix (`".name"`
     * for named schema maps like `properties`, `""` otherwise); empty for value-holding keywords.
     */
    fun namedChildren(key: String, value: Any?): List<Pair<String, Any?>> = when {
        SensitiveSchemas.holdsValues(key) -> emptyList()
        key in SensitiveSchemas.NAMED && value is Map<*, *> -> value.entries.map { (name, schema) -> ".$name" to schema }
        else -> listOf("" to value)
    }

    /**
     * Subschema children directly below keyword [key] of a schema object: empty for value-holding keywords, the map's
     * values for named schema maps, and [value] itself otherwise.
     */
    fun children(key: String, value: Any?): List<Any?> = namedChildren(key, value).map { it.second }

    /**
     * Every `#/$defs/...` reference string held by a reference keyword anywhere in [node]'s subschemas, skipping
     * value-holding keywords while still descending into named subschemas.
     */
    fun schemaRefs(node: Any?): List<String> = buildList {
        fun visit(current: Any?) {
            when (current) {
                is Map<*, *> -> current.forEach { (key, value) ->
                    val name = key.toString()
                    if (name in SensitiveSchemas.REFERENCES) {
                        if (value is String && Manifest.isSchemaRef(value)) add(value)
                    } else {
                        children(name, value).forEach(::visit)
                    }
                }
                is List<*> -> current.forEach(::visit)
            }
        }
        visit(node)
    }

    /**
     * The schema [node] with every `$ref` to a definition [keys] renames naming the key it gives; a value the schema
     * holds, and a reference to any other definition, are left as they are.
     */
    fun renamed(node: Any?, keys: Map<String, String>): Any? = when (node) {
        is Map<*, *> -> node.entries.associate { (rawKey, value) ->
            val keyword = rawKey.toString()
            keyword to when {
                keyword == REF && value is String -> renamedRef(value, keys)
                SensitiveSchemas.holdsValues(keyword) -> value
                keyword in SensitiveSchemas.NAMED && value is Map<*, *> ->
                    value.entries.associate { (member, schema) -> member.toString() to renamed(schema, keys) }
                else -> renamed(value, keys)
            }
        }
        is List<*> -> node.map { renamed(it, keys) }
        else -> node
    }

    /** The schema reference [ref] naming the key [keys] gives its definition; itself when it gives none. */
    fun renamedRef(ref: String, keys: Map<String, String>): String =
        if (Manifest.isSchemaRef(ref)) keys[Manifest.schemaKey(ref)]?.let(Manifest::schemaRef) ?: ref else ref

    /** The keys of `$defs` referenced directly by [node]'s subschemas ([schemaRefs]). */
    fun refKeys(node: Any?): Set<String> = schemaRefs(node).mapTo(LinkedHashSet(), Manifest::schemaKey)

    /**
     * Every definition of [defs] reachable from [rootKeys] by following reference keywords in subschemas transitively,
     * sorted by key.
     */
    fun reachable(rootKeys: Collection<String>, defs: Map<String, Any?>): Map<String, Any?> {
        val reached = sortedMapOf<String, Any?>()
        val pending = ArrayDeque<String>()
        rootKeys.forEach { key ->
            if (key in defs && key !in reached) {
                reached[key] = defs[key]
                pending += key
            }
        }
        while (pending.isNotEmpty()) {
            val key = pending.removeFirst()
            schemaRefs(defs[key]).forEach { ref ->
                val target = Manifest.schemaKey(ref)
                if (target in defs && target !in reached) {
                    reached[target] = defs[target]
                    pending += target
                }
            }
        }
        return reached
    }

    /**
     * Returns true if [predicate] matches any schema object in [node], or in definitions of [defs] reachable from it
     * via reference keywords (visiting each definition at most once), skipping value-holding keywords while preserving
     * named subschemas.
     */
    fun anySchema(
        node: Any?,
        defs: Map<String, Any?> = emptyMap(),
        predicate: (Map<*, *>) -> Boolean,
    ): Boolean {
        val visitedDefs = mutableSetOf<String>()
        fun visit(current: Any?): Boolean = when (current) {
            is Map<*, *> -> {
                if (predicate(current)) {
                    true
                } else {
                    current.entries.any { (key, value) ->
                        val name = key.toString()
                        if (name in SensitiveSchemas.REFERENCES) {
                            value is String && Manifest.isSchemaRef(value) &&
                                Manifest.schemaKey(value).let { target ->
                                    target in defs && visitedDefs.add(target) && visit(defs[target])
                                }
                        } else {
                            children(name, value).any(::visit)
                        }
                    }
                }
            }
            is List<*> -> current.any(::visit)
            else -> false
        }
        return visit(node)
    }
}

/** This service route with every reference of its parameters, its request and its response [SchemaWalk.renamed]. */
@InternalWowApi
fun ServiceRouteManifest.renamed(keys: Map<String, String>): ServiceRouteManifest {
    @Suppress("UNCHECKED_CAST")
    fun renamed(schema: Map<String, Any?>) = SchemaWalk.renamed(schema, keys) as Map<String, Any?>
    return copyWith(
        parameters = parameters.map { it.copyWith(schema = renamed(it.schema)) },
        request = request?.let(::renamed),
        response = response?.let(::renamed),
    )
}
