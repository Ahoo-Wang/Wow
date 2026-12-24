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

package me.ahoo.wow.manifest.tools.compat

import me.ahoo.wow.manifest.tools.schema.PolymorphicTypes
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ALL_OF
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ANY_OF
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.CONST
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.OBJECT
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ONE_OF
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.PREFIX_ITEMS
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.PROPERTIES
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.REF
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.REQUIRED
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.TYPE
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.objectProperties
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.requireList
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.required
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.resolve
import tools.jackson.module.kotlin.jacksonObjectMapper

/**
 * The alternatives of a polymorphic value (`anyOf` or `oneOf`, as the generator writes a `@JsonTypeInfo` type) that the
 * walk of a stored body's removed fields enters ([EventTombstones], #8942), each named by its type id, which a stored
 * value carries, and not by its index, which a subtype added before it shifts.
 *
 * The Manifest's schema does not say which property holds the type id, so it is read from where the generator writes
 * it, the same place in every alternative with a value of its own in each:
 * - `include = PROPERTY` or `EXISTING_PROPERTY`: a property with a `const`, read across the alternative's `allOf`
 *   (`kind="card"`, the property's name, then the value as JSON); where several properties hold a distinct `const` in
 *   each alternative (such as a one-value enum on each subtype), the generator's own type-id `allOf` part
 *   ([PolymorphicTypes]) tells which property is the type id (#8981); a hand-written union without such a part keeps
 *   the single-place reading;
 * - `WRAPPER_ARRAY`: the `const` of the first of its `prefixItems` (`[0]="card"`);
 * - `WRAPPER_OBJECT`: the name of its one property, which it requires (`"card"`).
 *
 * The value is written as JSON, so a type id is read back whole whatever it holds (`.`, `[`, `]`, `=` or `"`), and two
 * alternatives of one union, which hold their type id at the same place, never share a key. A `null` alternative (a
 * nullable value) holds no type id and no field, and a union of one alternative beside it names none: a polymorphic
 * type that has one subtype, which the generator writes as an `allOf` of it, nullable or not, keeps its fields at their
 * path in the body (#8960). An alternative with no type id at that place is not entered, and neither is a union whose
 * place cannot be told: none, or several, held by every alternative that holds one with a value of its own in each
 * (each subtype holding a one-value enum of its own, which the generator writes as a `const` too). What such an
 * alternative lost is not kept.
 */
internal object TombstoneAlternatives {
    private const val ARRAY = "array"
    private const val WRAPPER_ARRAY_PLACE = "[0]"
    private const val WRAPPER_OBJECT_PLACE = ""
    private val TYPE_ID_PART_KEYS = setOf(TYPE, PROPERTIES, REQUIRED)
    private val mapper = jacksonObjectMapper()

    /**
     * An alternative entered: [key], the segment that names it in a removed field's path (`anyOf[kind="card"]`, none
     * for a union's one alternative beside `null`, [LONE]); [at], the one the comparison reports it at (`anyOf[0]`);
     * its [schema]; [discriminator], the alternative with only its type id, against which its fields are recorded when
     * it is removed whole; and [place], where its union holds its type id (none for a lone one, which is never removed
     * alone: [paired] pairs it).
     */
    class Alternative(
        val key: String,
        val at: String,
        val schema: Any?,
        val discriminator: Map<String, Any?>,
        val place: String? = null,
    )

    /** Where an alternative holds its type id ([place]), the type id as its [key] reads it, and [discriminator]. */
    private class Tag(val place: String, val key: String, val discriminator: Map<String, Any?>)

    /** The key of a union's one alternative beside `null`, which names none: the union's own. */
    private const val LONE = ""

    /**
     * The alternatives of [resolved] the walk enters, in order; empty for a schema that is not such a union. A union of
     * one alternative beside `null` (a nullable polymorphic type that has one subtype) gives it alone, at the union's
     * own key ([LONE]), so that its fields are kept at their path in the body as without `null` (#8960); given a
     * [place], it is named by its type id there instead.
     */
    fun of(resolved: Map<String, Any?>, defs: Map<String, Any?>, place: String? = null): List<Alternative> {
        val keyword = listOf(ANY_OF, ONE_OF).firstOrNull { it in resolved } ?: return emptyList()
        val alternatives = requireList(resolved, keyword).orEmpty()
        val lone = alternatives.indices.filterNot { isNull(alternatives[it], defs) }.singleOrNull()
        if (lone != null && place == null) {
            return listOf(Alternative(LONE, "$keyword[$lone]", alternatives[lone], emptyMap()))
        }
        val tags = alternatives.map { tagsOf(it, defs) }
        val at = place ?: placeOf(tags, alternatives.map { typeIdPartTags(it, defs) }) ?: return emptyList()
        return alternatives.indices.mapNotNull { index ->
            tags[index].firstOrNull { it.place == at }?.let {
                Alternative("$keyword[${it.key}]", "$keyword[$index]", alternatives[index], it.discriminator, at)
            }
        }
    }

    /**
     * The alternatives of [old] and of [new] the walk of removed fields pairs by key: [of] each, but where one side is a
     * union of one alternative (a polymorphic type that has one subtype, read against a union as the comparison reads
     * it: [asUnionAgainst]) and the other one of several, the one alternative is named by its type id at the place the
     * several tell it at, so that a field removed in the release a type gains or loses subtypes is kept in the union's
     * form (#8960).
     */
    fun paired(
        old: Map<String, Any?>,
        oldDefs: Map<String, Any?>,
        new: Map<String, Any?>,
        newDefs: Map<String, Any?>,
    ): Pair<List<Alternative>, List<Alternative>> {
        val before = of(old, oldDefs)
        val after = of(new, newDefs)
        return when {
            isLone(before) && after.isNotEmpty() -> of(old, oldDefs, after.first().place) to after
            isLone(after) && before.isNotEmpty() -> before to of(new, newDefs, before.first().place)
            else -> before to after
        }
    }

    /**
     * What stands at [resolved]'s own key against [other], a schema that is no union, as the walk of removed fields
     * reads a type that has one subtype, nullable or not (#8960): the one member of an `allOf` of one ([soleMember]),
     * or the one alternative of a union of one beside `null`; null for any other, or against a union.
     */
    fun atOwnKey(resolved: Map<String, Any?>, defs: Map<String, Any?>, other: Map<String, Any?>): Any? {
        if (listOf(ANY_OF, ONE_OF).any { it in other }) return null
        return soleMember(resolved) ?: of(resolved, defs).singleOrNull()?.takeIf { it.key == LONE }?.schema
    }

    private fun isLone(alternatives: List<Alternative>): Boolean = alternatives.singleOrNull()?.key == LONE

    /** Whether [resolved] is a union of one alternative, beside `null` or not: a type that has one subtype. */
    fun lone(resolved: Map<String, Any?>, defs: Map<String, Any?>): Boolean = isLone(of(resolved, defs))

    /**
     * The alternatives of [resolved], a union of two or more whose type id is told ([of]) and held by every one but
     * `null`; null for any other schema, whose values the walk cannot tell apart all (#8980).
     */
    fun told(resolved: Map<String, Any?>, defs: Map<String, Any?>): List<Alternative>? {
        val alternatives = of(resolved, defs)
        val keyword = listOf(ANY_OF, ONE_OF).firstOrNull { it in resolved } ?: return null
        val values = requireList(resolved, keyword).orEmpty().filterNot { isNull(it, defs) }
        return alternatives.takeIf { it.size >= 2 && it.size == values.size && it.first().place != null }
    }

    /**
     * Whether a value of [alternative] holds its type id at [place] whenever it reads, as the generator writes it:
     * always in a wrapper form, the wrapper being the type id (a value read unwrapped as a `defaultImpl` is of another
     * shape, which the comparison refuses); at a property, when the alternative requires it, as the generator writes
     * every subtype but its type's `defaultImpl`, which a value with no type id is read as.
     */
    fun requires(alternative: Any?, defs: Map<String, Any?>, place: String): Boolean =
        place == WRAPPER_OBJECT_PLACE || place == WRAPPER_ARRAY_PLACE || place in requiredAcross(alternative, defs)

    /** The properties [schema] requires, read across its `allOf` members as the generator writes a subtype. */
    fun requiredAcross(schema: Any?, defs: Map<String, Any?>, seen: Set<String> = emptySet()): Set<String> {
        val ref = (schema as? Map<*, *>)?.get(REF) as? String
        if (ref != null && ref in seen) return emptySet()
        val resolved = resolve(schema, defs)
        return required(resolved) + requireList(resolved, ALL_OF).orEmpty().flatMap {
            requiredAcross(it, defs, seen + listOfNotNull(ref))
        }
    }

    /** The alternative of [alternatives] whose type id at [place], a property, is [value]; null when none. */
    fun named(alternatives: List<Alternative>, place: String, value: Any?): Alternative? {
        val id = "$place=${json(value)}"
        return alternatives.firstOrNull { it.key.substringAfter('[').removeSuffix("]") == id }
    }

    private fun isNull(alternative: Any?, defs: Map<String, Any?>): Boolean =
        SchemaShapes.types(resolve(alternative, defs)) == setOf(SchemaShapes.NULL)

    /**
     * The one place every alternative that holds a type id holds one at, with a value of its own in each; when several
     * places qualify (e.g. each subtype also holds a one-value enum under the same name), narrows to the place written
     * by the generator's type-id `allOf` part ([preferred], #8981); null when none or still several.
     */
    private fun placeOf(tags: List<List<Tag>>, preferred: List<List<Tag>>): String? {
        val tagged = tags.filter { it.isNotEmpty() }
        val candidates = tagged.map { tag -> tag.map { it.place }.toSet() }
            .reduceOrNull { left, right -> left.intersect(right) }
            .orEmpty()
            .filter { place ->
                val keys = tagged.map { tag -> tag.first { it.place == place }.key }
                keys.size == keys.toSet().size
            }
        if (candidates.size <= 1) return candidates.singleOrNull()
        val generated = preferred.filter { it.isNotEmpty() }
            .map { tag -> tag.map { it.place }.toSet() }
            .reduceOrNull { left, right -> left.intersect(right) }
            .orEmpty()
        return candidates.filter { it in generated }.singleOrNull()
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
         * none where the other names one, because its type was not polymorphic then or is not now, or had one subtype,
         * leaves the place open.
         */
        fun agrees(other: Placed): Boolean = stored == other.stored &&
            alternatives.all { (at, id) -> other.alternatives[at]?.let { it == id } ?: true }

        /**
         * What is left of this path below the object at [other]; null when the object is not on it, or another subtype's.
         * Where [other] names no alternative, it is the one subtype [lone] names, or a class with no type id, which reads
         * the values of any.
         */
        fun within(other: Placed, lone: Map<Int, List<String>>): String? {
            val prefix = if (other.stored.isEmpty()) "" else "${other.stored}."
            val named = alternatives.filterKeys { it <= other.stored.length }
                .all { (at, id) -> (other.alternatives[at]?.let(::listOf) ?: lone[at])?.contains(id) ?: true }
            return stored.removePrefix(prefix).takeIf { named && stored.startsWith(prefix) }
        }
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

    /**
     * Tags written by the generator's dedicated type-id `allOf` part (`{"type":"object","properties":{name:{"const":id}},"required":[name]}`
     * or without `required` for `defaultImpl`, [PolymorphicTypes]) anywhere across [alternative]'s `allOf` (#8981).
     */
    private fun typeIdPartTags(
        alternative: Any?,
        defs: Map<String, Any?>,
        seen: Set<String> = emptySet(),
    ): List<Tag> {
        val ref = (alternative as? Map<*, *>)?.get(REF) as? String
        if (ref != null && ref in seen) return emptyList()
        val resolved = resolve(alternative, defs)
        val parts = requireList(resolved, ALL_OF) ?: return emptyList()
        val nextSeen = seen + listOfNotNull(ref)
        return parts.flatMap { part ->
            typeIdPartTag(part)?.let(::listOf) ?: typeIdPartTags(part, defs, nextSeen)
        }
    }

    /**
     * Whether [schema] is a type id's: a `const` alone, or the `allOf` of one and the property of the class that holds it
     * too (`EXISTING_PROPERTY`), whatever it held: another id the type reads (a `defaultImpl`'s, a second name of its one
     * subtype) counts as this one, whose removal is told as breaking its readers alone. A property of one value (an
     * enum's) says its type beside the `const`.
     */
    fun isTypeId(schema: Any?): Boolean = (schema as? Map<*, *>)
        ?.let { it.keys == setOf(CONST) || (it[ALL_OF] as? List<*>).orEmpty().any(::isTypeId) } == true

    /** What may name [alternative] in a key, its type id as [Tag.key] writes it among them. */
    fun idsOf(alternative: Any?, defs: Map<String, Any?>): List<String> = tagsOf(alternative, defs).map { it.key }

    /** Recognizes the inline `allOf` member the generator writes for a `PROPERTY` / `EXISTING_PROPERTY` type id alone. */
    @Suppress("UNCHECKED_CAST")
    private fun typeIdPartTag(part: Any?): Tag? {
        val map = part as? Map<String, Any?> ?: return null
        if (map[TYPE] != OBJECT || !map.keys.all { it in TYPE_ID_PART_KEYS }) return null
        val entry = (map[PROPERTIES] as? Map<*, *>)?.entries?.singleOrNull() ?: return null
        val name = entry.key as? String ?: return null
        val required = required(map)
        if (required.isNotEmpty() && required != setOf(name)) return null
        val propSchema = entry.value as? Map<*, *> ?: return null
        if (propSchema.keys != setOf(CONST)) return null
        val value = propSchema[CONST]
        return Tag(name, "$name=${json(value)}", mapOf(TYPE to OBJECT, PROPERTIES to mapOf(name to propSchema)))
    }

    private fun tagsOf(alternative: Any?, defs: Map<String, Any?>): List<Tag> {
        val resolved = resolve(alternative, defs)
        val properties = objectProperties(resolved, defs)
        val byProperty = properties.mapNotNull { (name, property) ->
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
            Tag(
                WRAPPER_OBJECT_PLACE,
                json(name),
                mapOf(TYPE to OBJECT, PROPERTIES to mapOf(name to emptyMap<String, Any?>())),
            )
        }
        return byProperty + listOfNotNull(byPosition, wrapped)
    }

    /**
     * The `const` of [schema], or of the first of its `allOf` members that has one; null when none. Not
     * [SchemaShapes.discriminators], which reads only a property the alternative requires: a subtype that is its type's
     * `defaultImpl` does not require its type id, and is named by it all the same.
     */
    fun constOf(schema: Any?, defs: Map<String, Any?>, seen: Set<String> = emptySet()): Any? {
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
