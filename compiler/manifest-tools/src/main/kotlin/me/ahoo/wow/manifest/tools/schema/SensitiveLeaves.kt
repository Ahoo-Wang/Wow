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

import me.ahoo.wow.manifest.Additional
import me.ahoo.wow.manifest.Schema
import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.Schemas
import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.manifest.tools.compat.SubtypeIds
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ANY_OF
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ONE_OF
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.REF

/**
 * The places of a schema that hold a `@Sensitive` value (`x-wow-sensitive`), each by its path in the value the schema
 * describes, followed through every `$ref` into [defs]: a property by its name (`card`, `payment.card`), an array's
 * items by `[]` (`lines[].card`), a map's values by `{}` (`meta{}.card`), an alternative of `anyOf` or `oneOf` by its
 * type id (`payment.anyOf[card].number`, [SubtypeIds]), a tuple's position (`prefixItems`, a `WRAPPER_ARRAY` subtype's
 * `[type id, value]`) by its index (`shape[1].code`), and a member of `allOf` in place. It walks every keyword in
 * [SensitiveSchemas.WALKED], as [UnmaskableSensitives] does. A nullable value (`anyOf` of `null` and one schema) is its
 * value, and so is a type of one subtype. A marked schema is one place, whatever it holds; a definition already on the
 * path is not entered again, so a recursive type ends.
 *
 * The type id is what a stored value and a node of the older code tell a subtype by, so it names one whatever its
 * class is called and wherever a generator revision writes it: in place or as a definition, a type's only one as
 * `allOf` or as `anyOf` (#10484). An alternative of no type id is named by the definition it refers to, else by its
 * position.
 *
 * Two schemas' places compare as what a reader of each would mask: a place the current schema holds and the baseline's
 * does not is a sensitive value an older reader does not know of, whether the property is new and marked, new and
 * holds a marked one, under an array or a map, in a new alternative or in a definition that gained it. For a tuple the
 * gate is the stricter of the two: it names each position (`shape[1].code`), where the reader masks every position as
 * one, so a value moved from one position to another is reported though an older reader still masks it.
 */
internal class SensitiveLeaves(private val defs: Map<String, Any?>) {
    private val schemas = Schemas(defs)

    /** The places of the schema [ref] refers to. */
    fun of(ref: String): Set<String> {
        val places = linkedSetOf<String>()
        Walk(
            enter = { schema, path ->
                val marked = QueryKeywords.SENSITIVE_KEYWORD in schema.tree
                if (marked) {
                    places += path
                } else {
                    // Below a key no walk reads (#7691), marked so that no property's name, a query path segment, can
                    // spell it.
                    SensitiveSchemas.unread(schema.tree, defs).forEach { key -> places += "$path<$key>" }
                }
                !marked
            },
        ).walk(ref)
        return places
    }

    /**
     * The places of the properties of the schema [ref] refers to, each with whether it is write-only
     * ([SensitiveSchemas.writeOnly]), named as [of] names a sensitive one (#7711): what a reader of each side removes.
     * Below a write-only property nothing is a place: its value is never given.
     */
    fun writeOnly(ref: String): Map<String, Boolean> {
        val places = linkedMapOf<String, Boolean>()
        Walk(
            enterProperty = { property, place ->
                val writeOnly = SensitiveSchemas.writeOnly(property)
                places[place] = places[place] == true || writeOnly
                !writeOnly
            },
        ).walk(ref)
        return places
    }

    /**
     * A walk of every place of a schema: [enter] is asked at each schema, with its path, and [enterProperty] at each
     * property before its schema. The walk goes below only what both let it.
     */
    private inner class Walk(
        private val enter: (Schema, String) -> Boolean = { _, _ -> true },
        private val enterProperty: (Schema, String) -> Boolean = { _, _ -> true },
    ) {
        fun walk(ref: String) = walk(schemas.of(mapOf(REF to ref)), "", emptySet())

        private fun walk(schema: Schema?, path: String, entered: Set<String>) {
            if (schema == null || !enter(schema, path)) return
            schema.refKey?.let { key -> if (key !in entered) walk(schemas[key], path, entered + key) }
            schema.properties.forEach { (name, property) ->
                val place = join(path, name)
                if (enterProperty(property, place)) walk(property, place, entered)
            }
            walk(schema.items, "$path[]", entered)
            (schema.additional as? Additional.Of)?.let { walk(it.schema, "$path{}", entered) }
            val partPath = soleSubtypePath(schema, path) ?: path
            schema.parts.forEach { walk(it, partPath, entered) }
            alternativesOf(schema, path).forEach { (at, alternative) -> walk(alternative, at, entered) }
            schema.prefixItems.forEachIndexed { index, member -> walk(member, "$path[$index]", entered) }
        }
    }

    /** The type-id place of a single-member `allOf` holding one subtype (revision 2), matching the `anyOf` form. */
    private fun soleSubtypePath(schema: Schema, path: String): String? {
        if (schema.parts.size != 1) return null
        val id = SubtypeIds.loneSubtypeOf(schema.tree, defs)?.id ?: return null
        return join(path, "$ANY_OF[$id]")
    }

    /** The alternatives of [schema], a value at [path], each with its place. */
    private fun alternativesOf(schema: Schema, path: String): List<Pair<String, Schema>> =
        alternativesOf(schema, ANY_OF, schema.anyOf, path) + alternativesOf(schema, ONE_OF, schema.oneOf, path)

    private fun alternativesOf(
        schema: Schema,
        keyword: String,
        alternatives: List<Schema>,
        path: String,
    ): List<Pair<String, Schema>> {
        if (alternatives.isEmpty()) return emptyList()
        val value = alternatives.filterNot { it.isNullAlternative }.singleOrNull()
        val isNullable = keyword == ANY_OF && alternatives.size == 2 && SchemaDialect.TYPE_ID !in schema.tree
        if (value != null && isNullable) return listOf(path to value)
        val union = schema.tree.filterKeys { it == keyword || it == SchemaDialect.TYPE_ID }
        val typeIds = SubtypeIds.of(union, defs).associate { it.at to it.id }
        return alternatives.mapIndexed { index, alternative ->
            join(path, "$keyword[${typeIds[index] ?: alternative.refKey ?: index}]") to alternative
        }
    }

    private fun join(path: String, name: String) = if (path.isEmpty()) name else "$path.$name"
}
