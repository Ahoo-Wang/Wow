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

import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.SchemaDialect.Role
import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ANY_OF
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.BRANCHES
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.CONTAINED
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.NULL_SCHEMA
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.PREFIX_ITEMS
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.PROPERTIES
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.REF
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.refKey

/**
 * The places of a schema that hold a `@Sensitive` value (`x-wow-sensitive`), each by its path in the value the schema
 * describes, followed through every `$ref` into [defs]: a property by its name (`card`, `payment.card`), an array's
 * items by `[]` (`lines[].card`), a map's values by `{}` (`meta{}.card`), an alternative of `anyOf` or `oneOf` by the
 * definition it refers to, else by its position (`payment.oneOf[shop.CardPayment].card`), a tuple's position
 * (`prefixItems`, a `WRAPPER_ARRAY` subtype's `[type id, value]`) by its index (`shape[1].code`), and a member of
 * `allOf` in place. It takes every keyword [UnmaskableSensitives] walks, one list for both ([SchemaShapes.CONTAINED],
 * [SchemaShapes.BRANCHES]). A nullable value (`anyOf` of `null` and one schema) is its value. A marked schema is one
 * place, whatever it holds; a definition already on the path is not entered again, so a recursive type ends.
 *
 * Two schemas' places compare as what a reader of each would mask: a place the current schema holds and the baseline's
 * does not is a sensitive value an older reader does not know of, whether the property is new and marked, new and
 * holds a marked one, under an array or a map, in a new alternative or in a definition that gained it. For a tuple the
 * gate is the stricter of the two: it names each position (`shape[1].code`), where the reader masks every position as
 * one, so a value moved from one position to another is reported though an older reader still masks it.
 */
internal class SensitiveLeaves(private val defs: Map<String, Any?>) {
    /** The places of the schema [ref] refers to. */
    fun of(ref: String): Set<String> = buildSet { walk(mapOf(REF to ref), "", emptySet()) }

    /**
     * The places of the properties of the schema [ref] refers to, each with whether it is write-only
     * ([SensitiveSchemas.writeOnly]), named as [of] names a sensitive one (#7711): what a reader of each side removes.
     * Below a write-only property nothing is a place: its value is never given.
     */
    fun writeOnly(ref: String): Map<String, Boolean> = buildMap { properties(mapOf(REF to ref), "", emptySet()) }

    private fun MutableMap<String, Boolean>.properties(node: Any?, path: String, entered: Set<String>) {
        val schema = node as? Map<*, *> ?: return
        refKey(schema)?.let { key -> if (key !in entered) properties(defs[key], path, entered + key) }
        (schema[PROPERTIES] as? Map<*, *>)?.forEach { (name, property) ->
            val place = join(path, "$name")
            val writeOnly = SensitiveSchemas.writeOnly(property, defs)
            put(place, getOrDefault(place, false) || writeOnly)
            if (!writeOnly) properties(property, place, entered)
        }
        CONTAINED.forEach { (keyword, mark) -> properties(schema[keyword], "$path$mark", entered) }
        BRANCHES.forEach { keyword ->
            val members = schema[keyword] as? List<*> ?: return@forEach
            members.forEachIndexed { index, member ->
                val at = when (keyword) {
                    PREFIX_ITEMS -> "$path[$index]"
                    in ALTERNATIVES -> alternativePlace(schema, keyword, path, member, index)
                    else -> path
                }
                properties(member, at, entered)
            }
        }
    }

    /** An alternative's place, as [alternatives] names it: a nullable value's one schema in place. */
    private fun alternativePlace(schema: Map<*, *>, keyword: String, path: String, member: Any?, index: Int): String {
        val alternatives = schema[keyword] as? List<*> ?: return path
        val values = alternatives.filterNot { it == NULL_SCHEMA }
        if (keyword == ANY_OF && values.size == 1 && alternatives.size == 2) return path
        return join(path, "$keyword[${refKey(member) ?: index}]")
    }

    private fun MutableSet<String>.walk(node: Any?, path: String, entered: Set<String>) {
        val schema = node as? Map<*, *> ?: return
        if (schema.containsKey(QueryKeywords.SENSITIVE_KEYWORD)) {
            add(path)
            return
        }
        // Below a key no walk reads (#7691), marked so that no property's name, a query path segment, can spell it.
        SensitiveSchemas.unread(schema, defs).forEach { key -> add("$path<$key>") }
        refKey(schema)?.let { key -> if (key !in entered) walk(defs[key], path, entered + key) }
        (schema[PROPERTIES] as? Map<*, *>)?.forEach { (name, property) -> walk(property, join(path, "$name"), entered) }
        CONTAINED.forEach { (keyword, mark) -> walk(schema[keyword], "$path$mark", entered) }
        BRANCHES.forEach { keyword -> branches(schema, keyword, path, entered) }
    }

    /**
     * The places of the schemas [schema] lists under [keyword] ([BRANCHES]): an alternative's by its own name, a
     * tuple's position by its index, and any other list's in place, as `allOf`'s members are.
     */
    private fun MutableSet<String>.branches(schema: Map<*, *>, keyword: String, path: String, entered: Set<String>) {
        val members = schema[keyword] as? List<*> ?: return
        if (keyword in ALTERNATIVES) {
            alternatives(schema, keyword, path, entered)
        } else {
            members.forEachIndexed { index, member ->
                walk(member, if (keyword == PREFIX_ITEMS) "$path[$index]" else path, entered)
            }
        }
    }

    private fun MutableSet<String>.alternatives(
        schema: Map<*, *>,
        keyword: String,
        path: String,
        entered: Set<String>,
    ) {
        val alternatives = schema[keyword] as? List<*> ?: return
        val values = alternatives.filterNot { it == NULL_SCHEMA }
        if (keyword == ANY_OF && values.size == 1 && alternatives.size == 2) {
            walk(values.single(), path, entered)
            return
        }
        alternatives.forEachIndexed { index, alternative ->
            walk(alternative, join(path, "$keyword[${refKey(alternative) ?: index}]"), entered)
        }
    }

    private fun join(path: String, name: String) = if (path.isEmpty()) name else "$path.$name"

    internal companion object {
        val ALTERNATIVES = SchemaDialect.keywords(Role.ALTERNATIVE).toSet()
    }
}
