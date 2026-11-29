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

import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest

/**
 * The build's check of the `@Sensitive` values a masked read cannot reach, in the payloads Wow masks: each
 * aggregate's state and events, and every command (any command may be the body of a schedule's event). Wow masks a
 * value by its query path (`wow-query`'s `ManifestSchemaReader`), so a sensitive value under a property name no query
 * path can name, such as a `WRAPPER_OBJECT` type id of a nested class (`Shape$Pin`) or of `use = CLASS` (dots), would
 * pass the build and fail every masked read of its payload, and the published stream's mask. The build refuses it
 * here instead, naming the payload and the path ([problems]).
 *
 * A path segment is a letter or `_`, then letters, digits, `_` and `-`, or digits alone, with a leading `@` allowed
 * ([QueryField.PATTERN]). A `writeOnly` property is never answered, so it is not looked into, as the reader does not; a
 * property of such a name that holds nothing sensitive is left out of the queries and answered as stored.
 */
internal object UnmaskableSensitives {
    private const val REF = "\$ref"
    private const val PROPERTIES = "properties"
    private const val WRITE_ONLY = "writeOnly"
    private val NESTED = listOf("items", "additionalProperties")
    private val BRANCHES = listOf("allOf", "anyOf", "oneOf", "prefixItems")
    private const val STATE = "state"
    private const val BODY = "body"

    /** Where the payloads of [contexts] hold a sensitive value no query path names, each by its payload and path. */
    fun problems(contexts: List<ContextManifest>, defs: Map<String, Any?>): List<String> = buildList {
        payloads(contexts).forEach { payload ->
            Walk(defs) { add("${payload.label}: $it") }.walk(mapOf(REF to payload.ref), payload.root)
        }
    }.distinct()

    /** The failure of [problems]: each place, and how to name it. */
    fun problem(problems: List<String>): String =
        "Sensitive values no query path can name, which every masked read would refuse: ${problems.joinToString("; ")}. " +
            "A query path names a property by a letter or `_` followed by letters, digits, `_` and `-`: give the " +
            "property such a name (@JsonProperty), or, for a type id of include = WRAPPER_OBJECT, give each subtype " +
            "one (@JsonTypeName) or write the type id as a property (include = PROPERTY)."

    /** A payload Wow masks: its [label] (`<context>.<aggregate> state`), the [root] of its paths, its schema's [ref]. */
    private data class Payload(val label: String, val root: String, val ref: String)

    private fun payloads(contexts: List<ContextManifest>): List<Payload> = contexts.flatMap { context ->
        context.commands.map { Payload("${context.name} command ${it.name}", BODY, it.schema) } +
            context.aggregates.flatMap { aggregate ->
                val owner = "${context.name}.${aggregate.name}"
                listOf(Payload("$owner state", STATE, aggregate.state.schema)) +
                    aggregate.events.map { Payload("$owner event ${it.name}", BODY, it.schema) } +
                    aggregate.commands.map { Payload("$owner command ${it.name}", BODY, it.schema) }
            }
    }.filter { Manifest.isSchemaRef(it.ref) }

    /**
     * A walk of one payload's schema through [defs], each place [found] by the first path that reaches it: a
     * definition is entered once, its properties' names being the same wherever it is held.
     */
    private class Walk(private val defs: Map<String, Any?>, private val found: (String) -> Unit) {
        private val entered = mutableSetOf<String>()

        fun walk(node: Any?, path: String) {
            val schema = node as? Map<*, *> ?: return
            refKey(schema)?.let { key -> if (entered.add(key)) walk(defs[key], path) }
            (schema[PROPERTIES] as? Map<*, *>)?.forEach { (name, property) ->
                if ((property as? Map<*, *>)?.get(WRITE_ONLY) == true) return@forEach
                if (!QueryField.isPath("x.$name")) {
                    if (holdsSensitive(property, emptySet())) found("$path[\"$name\"]")
                } else {
                    walk(property, "$path.$name")
                }
            }
            NESTED.forEach { walk(schema[it], path) }
            BRANCHES.forEach { branch -> (schema[branch] as? List<*>)?.forEach { walk(it, path) } }
        }

        /** Whether [node], or any schema it holds or refers to, declares `x-wow-sensitive`. */
        private fun holdsSensitive(node: Any?, seen: Set<String>): Boolean = when (node) {
            is Map<*, *> ->
                QueryKeywords.SENSITIVE_KEYWORD in node ||
                    refKey(node)?.let { key -> key !in seen && holdsSensitive(defs[key], seen + key) } == true ||
                    node.values.any { holdsSensitive(it, seen) }
            is List<*> -> node.any { holdsSensitive(it, seen) }
            else -> false
        }

        private fun refKey(schema: Map<*, *>): String? =
            (schema[REF] as? String)?.takeIf { Manifest.isSchemaRef(it) }?.let(Manifest::schemaKey)
    }
}
