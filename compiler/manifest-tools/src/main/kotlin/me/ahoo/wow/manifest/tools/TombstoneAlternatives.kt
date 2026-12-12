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

import me.ahoo.wow.manifest.tools.SchemaShapes.ALL_OF
import me.ahoo.wow.manifest.tools.SchemaShapes.ANY_OF
import me.ahoo.wow.manifest.tools.SchemaShapes.CONST
import me.ahoo.wow.manifest.tools.SchemaShapes.OBJECT
import me.ahoo.wow.manifest.tools.SchemaShapes.ONE_OF
import me.ahoo.wow.manifest.tools.SchemaShapes.PREFIX_ITEMS
import me.ahoo.wow.manifest.tools.SchemaShapes.PROPERTIES
import me.ahoo.wow.manifest.tools.SchemaShapes.REF
import me.ahoo.wow.manifest.tools.SchemaShapes.TYPE
import me.ahoo.wow.manifest.tools.SchemaShapes.objectProperties
import me.ahoo.wow.manifest.tools.SchemaShapes.requireList
import me.ahoo.wow.manifest.tools.SchemaShapes.required
import me.ahoo.wow.manifest.tools.SchemaShapes.resolve
import tools.jackson.module.kotlin.jacksonObjectMapper

/**
 * The alternatives of a polymorphic value (`anyOf` or `oneOf`, as the generator writes a `@JsonTypeInfo` type) that the
 * walk of a stored body's removed fields enters ([EventTombstones], #8942), each named by its type id, which a stored
 * value carries, and not by its index, which a subtype added before it shifts.
 *
 * The Manifest's schema does not say which property holds the type id, so it is read from where the generator writes
 * it, the same place in every alternative with a value of its own in each:
 * - `include = PROPERTY` or `EXISTING_PROPERTY`: a property with a `const`, read across the alternative's `allOf`
 *   (`kind="card"`, the property's name, then the value as JSON);
 * - `WRAPPER_ARRAY`: the `const` of the first of its `prefixItems` (`[0]="card"`);
 * - `WRAPPER_OBJECT`: the name of its one property, which it requires (`"card"`).
 *
 * The value is written as JSON, so a type id is read back whole whatever it holds (`.`, `[`, `]`, `=` or `"`), and two
 * alternatives of one union, which hold their type id at the same place, never share a key. A `null` alternative (a
 * nullable value) holds no type id and no field. An alternative with no type id at that place is not entered, and
 * neither is a union whose place cannot be told: none, or several, held by every alternative that holds one with a value
 * of its own in each (each subtype holding a one-value enum of its own, which the generator writes as a `const` too).
 * What such an alternative lost is not kept.
 */
internal object TombstoneAlternatives {
    private const val ARRAY = "array"
    private const val WRAPPER_ARRAY_PLACE = "[0]"
    private val mapper = jacksonObjectMapper()

    /**
     * An alternative entered: [key], the segment that names it in a removed field's path (`anyOf[kind="card"]`); [at],
     * the one the comparison reports it at (`anyOf[0]`, none for a type's [sole] subtype); its [schema]; and
     * [discriminator], the alternative with only its type id, against which its fields are recorded when it is removed
     * whole.
     */
    class Alternative(val key: String, val at: String, val schema: Any?, val discriminator: Map<String, Any?>)

    /** Where an alternative holds its type id ([place]), the type id as its [key] reads it, and [discriminator]. */
    private class Tag(val place: String, val key: String, val discriminator: Map<String, Any?>)

    /**
     * The alternatives of [resolved] the walk enters, in order; empty for a schema that is not such a union. A
     * polymorphic type that has one subtype ([sole]) is the union of that one, and so is an alternative that is one.
     */
    fun of(resolved: Map<String, Any?>, defs: Map<String, Any?>): List<Alternative> {
        val keyword = listOf(ANY_OF, ONE_OF).firstOrNull { it in resolved } ?: return sole(resolved, defs)
        val alternatives = requireList(resolved, keyword).orEmpty().map { soleMember(resolve(it, defs)) ?: it }
        val tags = alternatives.map { tagsOf(it, defs) }
        val tagged = tags.filter { it.isNotEmpty() }
        val place = tagged.map { tag -> tag.map { it.place }.toSet() }
            .reduceOrNull { left, right -> left.intersect(right) }
            .orEmpty()
            .filter { place ->
                val keys = tagged.map { tag -> tag.first { it.place == place }.key }
                keys.size == keys.toSet().size
            }
            .singleOrNull() ?: return emptyList()
        return alternatives.indices.mapNotNull { index ->
            tags[index].firstOrNull { it.place == place }?.let {
                Alternative("$keyword[${it.key}]", "$keyword[$index]", alternatives[index], it.discriminator)
            }
        }
    }

    /**
     * A polymorphic type that has one subtype, which the generator writes as an `allOf` of that one ([soleMember]),
     * read as the union of that one subtype, so that a field it lost keeps one key whether the type has one subtype or
     * several (#8960): `anyOf` and its type id. Its fields are reported at the type's own path, where the comparison of
     * two such types reports them. Empty for any other schema, or when the subtype holds no type id or several.
     */
    fun sole(resolved: Map<String, Any?>, defs: Map<String, Any?>): List<Alternative> {
        val member = soleMember(resolved) ?: return emptyList()
        val tag = tagsOf(member, defs).singleOrNull() ?: return emptyList()
        return listOf(Alternative("$ANY_OF[${tag.key}]", "", member, tag.discriminator))
    }

    /**
     * A removed field's key read as its [stored] path, the path its field has in the stored JSON, which a type id beside
     * a value does not move (`payment.anyOf[kind="card"].number` is `payment.number`), and the type id of each
     * alternative it names, by the place in [stored] where its segment stood ([alternatives]: `7` to `kind="card"`).
     */
    class Placed(val stored: String, val alternatives: Map<Int, String>) {
        /**
         * Whether [other] may name the same stored field: the same [stored] path, and wherever both name an
         * alternative, the same one. A field of one alternative is never another's, at any depth; a key that names
         * none where the other names one, because its type was not polymorphic then or is not now, or was recorded at
         * a one-subtype type's own path, leaves the place open.
         */
        fun agrees(other: Placed): Boolean = stored == other.stored &&
            alternatives.all { (at, id) -> other.alternatives[at]?.let { it == id } ?: true }
    }

    /** [key] read as its [Placed] path; as it is, naming no alternative, when it holds a segment this grammar never writes. */
    fun placed(key: String): Placed {
        val out = StringBuilder()
        val alternatives = linkedMapOf<Int, String>()
        var index = 0
        while (index < key.length) {
            val keyword = listOf(ANY_OF, ONE_OF).firstOrNull {
                (index == 0 || key[index - 1] == '.') && key.startsWith("$it[", index)
            }
            if (keyword == null) {
                out.append(key[index++])
                continue
            }
            val from = index + keyword.length + 1
            index = endOfId(key, from).takeIf { it > 0 } ?: return Placed(key, emptyMap())
            val id = key.substring(from, index++)
            when {
                out.endsWith('.') -> out.setLength(out.length - 1)
                index < key.length && key[index] == '.' -> index++
            }
            alternatives[out.length] = id
        }
        return Placed(out.toString(), alternatives)
    }

    /** The index of the `]` that closes the type id begun at [from] ([Tag.key]); -1 when there is none. */
    private fun endOfId(key: String, from: Int): Int {
        val value = when {
            key.startsWith("$WRAPPER_ARRAY_PLACE=", from) -> from + WRAPPER_ARRAY_PLACE.length + 1
            key.getOrNull(from) == '"' -> from
            else -> key.indexOf('=', from).takeIf { it >= 0 }?.plus(1) ?: return -1
        }
        if (key.getOrNull(value) != '"') return key.indexOf(']', value)
        var index = value + 1
        while (index < key.length && key[index] != '"') index += if (key[index] == '\\') 2 else 1
        return if (key.getOrNull(index + 1) == ']') index + 1 else -1
    }

    private fun tagsOf(alternative: Any?, defs: Map<String, Any?>): List<Tag> {
        val resolved = resolve(alternative, defs)
        val properties = objectProperties(resolved, defs)
        val ids = typeIdParts(resolved, defs)
        val byProperty = properties.filterKeys { ids.isEmpty() || it in ids }.mapNotNull { (name, property) ->
            constOf(property, defs)?.let { value ->
                Tag(name, "$name=${json(value)}", mapOf(TYPE to OBJECT, PROPERTIES to mapOf(name to property)))
            }
        }
        val first = requireList(resolved, PREFIX_ITEMS)?.firstOrNull()
        val byPosition = constOf(first, defs)?.let { value ->
            Tag(
                WRAPPER_ARRAY_PLACE,
                "$WRAPPER_ARRAY_PLACE=${json(value)}",
                mapOf(TYPE to ARRAY, PREFIX_ITEMS to listOf(first, emptyMap<String, Any?>())),
            )
        }
        val wrapped = properties.keys.singleOrNull()?.takeIf { it in required(resolved) }?.let { name ->
            Tag("", json(name), mapOf(TYPE to OBJECT, PROPERTIES to mapOf(name to emptyMap<String, Any?>())))
        }
        return byProperty + listOfNotNull(byPosition, wrapped)
    }

    /**
     * The names of the properties [resolved] holds its type id in as the generator writes it with `include = PROPERTY`
     * or `EXISTING_PROPERTY`: an `allOf` part of its own, at any depth, that holds that one property, with a `const`,
     * beside the class's schema. A `const` the class's own schema holds, a one-value enum's, is not one. Empty when no part is
     * such, as in a hand-written alternative, whose every `const` property is then a candidate.
     */
    private fun typeIdParts(
        resolved: Map<String, Any?>,
        defs: Map<String, Any?>,
        seen: Set<String> = emptySet(),
    ): Set<String> = requireList(resolved, ALL_OF).orEmpty().flatMapTo(mutableSetOf()) { part ->
        val ref = (part as? Map<*, *>)?.get(REF) as? String
        if (ref != null && ref in seen) return@flatMapTo emptySet()
        val member = resolve(part, defs)
        val own = SchemaShapes.properties(member).entries.singleOrNull()
            ?.takeIf { (_, property) -> constOf(property, defs) != null }?.key
        listOfNotNull(own) + typeIdParts(member, defs, seen + listOfNotNull(ref))
    }

    /**
     * The `const` of [schema], or of the first of its `allOf` members that has one; null when none. Not
     * [SchemaShapes.discriminators], which reads only a property the alternative requires: a subtype that is its type's
     * `defaultImpl` does not require its type id, and is named by it all the same.
     */
    private fun constOf(schema: Any?, defs: Map<String, Any?>, seen: Set<String> = emptySet()): Any? {
        val ref = (schema as? Map<*, *>)?.get(REF) as? String
        if (ref != null && ref in seen) return null
        val resolved = resolve(schema, defs)
        return resolved[CONST] ?: requireList(resolved, ALL_OF)?.firstNotNullOfOrNull {
            constOf(it, defs, seen + listOfNotNull(ref))
        }
    }

    /** [value] as JSON on one line: a string quoted, its quotes and backslashes escaped. */
    private fun json(value: Any?): String = mapper.writeValueAsString(value)
}
