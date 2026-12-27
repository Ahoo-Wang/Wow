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

import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.tools.schema.JsonReading
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ADDITIONAL_PROPERTIES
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
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.objectRequired
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.requireList
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.required
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.resolve

/**
 * Matches polymorphic union alternatives (`anyOf` / `oneOf`) by their type id without a path grammar (#10491):
 * - `PROPERTY` / `EXISTING_PROPERTY`: a property carrying a distinct `const` across alternatives (preferring the
 *   generator's dedicated type-id `allOf` part when each subtype also holds a one-value enum, #8981);
 * - `WRAPPER_ARRAY`: the `const` of `prefixItems[0]`;
 * - `WRAPPER_OBJECT`: the name of the single required property wrapping the subtype body.
 */
internal object SubtypeIds {
    private const val WRAPPER_ARRAY_PLACE = "[0]"
    private const val WRAPPER_OBJECT_PLACE = ""
    private val TYPE_ID_PART_KEYS = setOf(TYPE, PROPERTIES, REQUIRED)

    /**
     * One alternative of a union: its index [at], its type [id] (null for a lone alternative beside `null` when no
     * [place] was requested), the schema holding its own fields ([body]) and path suffix from the alternative to it
     * ([bodyPath]), its type-id property name when included as a property ([typeIdProperty]), and where the union
     * holds its type id ([place]).
     */
    class Subtype(
        val at: Int,
        val id: String?,
        val body: Any?,
        val bodyPath: String,
        val typeIdProperty: String? = null,
        val place: String? = null,
    )

    private class Tag(
        val place: String,
        val id: String,
        val body: Any?,
        val bodyPath: String,
        val typeIdProperty: String?,
        val isTypeIdShape: Boolean = false,
    )

    /** The identified alternatives of [resolved], in order; empty when not a union or when the type id cannot be told. */
    fun of(resolved: Map<String, Any?>, defs: Map<String, Any?>, place: String? = null): List<Subtype> {
        val keyword = listOf(ANY_OF, ONE_OF).firstOrNull { it in resolved } ?: return emptyList()
        val alternatives = requireList(resolved, keyword).orEmpty()
        val lone = alternatives.indices.filterNot { isNull(alternatives[it], defs) }.singleOrNull()
        if (lone != null && place == null) {
            return listOf(Subtype(lone, id = null, body = alternatives[lone], bodyPath = ""))
        }
        val tags = alternatives.map { tagsOf(it, defs) }
        val at = place ?: placeOf(tags, alternatives.map { typeIdPartTags(it, defs) }) ?: return emptyList()
        return alternatives.indices.mapNotNull { index ->
            tags[index].firstOrNull { it.place == at }?.let {
                Subtype(index, it.id, it.body, it.bodyPath, it.typeIdProperty, at)
            }
        }
    }

    /**
     * Pairs [old]'s and [new]'s alternatives by type id; when one side is a union of a single non-null alternative
     * (from a one-subtype polymorphic type via [asUnionAgainst]) and the other has several, reads the single one at
     * the several's type-id place.
     */
    fun paired(
        old: Map<String, Any?>,
        oldDefs: Map<String, Any?>,
        new: Map<String, Any?>,
        newDefs: Map<String, Any?>,
    ): Pair<List<Subtype>, List<Subtype>> {
        val before = of(old, oldDefs)
        val after = of(new, newDefs)
        return when {
            isLone(before) && after.isNotEmpty() -> of(old, oldDefs, after.first().place) to after
            isLone(after) && before.isNotEmpty() -> before to of(new, newDefs, before.first().place)
            else -> before to after
        }
    }

    /**
     * Whether [schema] is a type id's: a `const` alone, or an `allOf` containing one (`EXISTING_PROPERTY`). A
     * one-value enum carries `type` beside `const`, so it is not a type id.
     */
    fun isTypeId(schema: Any?): Boolean = (schema as? Map<*, *>)
        ?.let { it.keys == setOf(CONST) || (it[ALL_OF] as? List<*>).orEmpty().any(::isTypeId) } == true

    /**
     * The single type-id property (`name` to its `const` value as a string) of a flat object [schema] (such as a
     * folded one-subtype polymorphic shape); null when [schema] has zero or multiple type-id properties.
     */
    fun typeIdPropertyOf(schema: Map<String, Any?>, defs: Map<String, Any?>): Pair<String, String>? {
        val matches = objectProperties(schema, defs).mapNotNull { (name, propSchema) ->
            if (!isTypeId(propSchema)) return@mapNotNull null
            constOf(propSchema, defs)?.toString()?.let { name to it }
        }
        return matches.singleOrNull()
    }

    /**
     * The single polymorphic alternative of a non-union [schema] (unwrapping any single-member `allOf` such as a
     * one-subtype sealed base), in all three type-id forms:
     * - `PROPERTY` / `EXISTING_PROPERTY`: a flat object holding a single `const` type-id property;
     * - `WRAPPER_ARRAY`: a `[typeId, body]` tuple (`prefixItems` with a `const` first item);
     * - `WRAPPER_OBJECT`: a class-level wrapper ([JsonReading.wraps]) or an anonymous property-level wrapper with no
     *   `x-wow-class` and no `additionalProperties`, whose single required property holds a class schema.
     */
    fun loneSubtypeOf(schema: Map<String, Any?>, defs: Map<String, Any?>): Subtype? {
        val target = unwrapSoleMember(schema, defs)
        if (isObject(target, defs)) {
            typeIdPropertyOf(target, defs)?.let { (prop, id) ->
                return Subtype(0, id, target, "", prop, prop)
            }
        }
        wrapperArraySubtypeOf(target, defs)?.let { return it }
        return wrapperObjectSubtypeOf(target, defs)
    }

    private fun unwrapSoleMember(schema: Map<String, Any?>, defs: Map<String, Any?>): Map<String, Any?> {
        var current = schema
        val seen = mutableSetOf<Any?>()
        while (true) {
            val member = soleMember(current) ?: return current
            if (!seen.add(member)) return current
            current = resolve(member, defs)
        }
    }

    private fun wrapperArraySubtypeOf(target: Map<String, Any?>, defs: Map<String, Any?>): Subtype? {
        val prefix = SchemaShapes.parts(target, defs).firstNotNullOfOrNull { requireList(it, PREFIX_ITEMS) }
            ?: return null
        if (prefix.size < 2) return null
        val id = constOf(prefix[0], defs)?.toString() ?: return null
        return Subtype(0, id, prefix[1], "[1]", null, WRAPPER_ARRAY_PLACE)
    }

    /** The wrapping property name when [schema] is a single `WRAPPER_OBJECT` subtype; null otherwise. */
    fun wrapperObjectTypeIdOf(schema: Map<String, Any?>, defs: Map<String, Any?>): String? =
        wrapperObjectSubtypeOf(unwrapSoleMember(schema, defs), defs)?.id

    private fun wrapperObjectSubtypeOf(target: Map<String, Any?>, defs: Map<String, Any?>): Subtype? {
        if (!isObject(target, defs)) return null
        val props = objectProperties(target, defs)
        val (name, rawBody) = props.entries.singleOrNull() ?: return null
        if (objectRequired(target, defs) != setOf(name)) return null
        if (JsonReading.wraps(target, defs)) {
            return Subtype(0, name, rawBody, ".$name", null, WRAPPER_OBJECT_PLACE)
        }
        val isAnonWrapper = target.keys.all { it in TYPE_ID_PART_KEYS || SchemaShapes.annotates(it) } &&
            SchemaShapes.parts(target, defs).none { CLASS_KEYWORD in it || ADDITIONAL_PROPERTIES in it }
        if (!isAnonWrapper) return null
        val body = resolve(rawBody, defs)
        if (SchemaShapes.parts(body, defs).none { CLASS_KEYWORD in it }) return null
        return Subtype(0, name, rawBody, ".$name", null, WRAPPER_OBJECT_PLACE)
    }

    /** The `const` value of [schema], or of the first of its `allOf` members that has one; null when none. */
    fun constOf(schema: Any?, defs: Map<String, Any?>, seen: Set<String> = emptySet()): Any? {
        val ref = (schema as? Map<*, *>)?.get(REF) as? String
        if (ref != null && ref in seen) return null
        val resolved = resolve(schema, defs)
        return resolved[CONST] ?: requireList(resolved, ALL_OF)?.firstNotNullOfOrNull {
            constOf(it, defs, seen + listOfNotNull(ref))
        }
    }

    /**
     * The stored field names of [subtype] (excluding its type-id property): its properties, `@JsonAlias` former names,
     * `x-wow-given-up` names, and any previously lost names recorded for its class.
     */
    fun storedFieldNames(
        subtype: Subtype,
        defs: Map<String, Any?>,
        lostByClass: Map<String, Set<String>>,
    ): Set<String> {
        val body = resolve(subtype.body, defs)
        val properties = objectProperties(body, defs)
        val ownNames = properties.filter { (name, schema) -> name != subtype.typeIdProperty && !isTypeId(schema) }.keys
        val aliases = JsonReading.reads(body, defs).map { it.first }
        val parts = SchemaShapes.parts(body, defs)
        val own = parts.firstOrNull { TYPE in it } ?: body
        val givenUp = JsonReading.namesOf(own[JsonReading.GIVEN_UP].takeUnless { JsonReading.wraps(body, defs) })
        val priorLost = (own[CLASS_KEYWORD] as? String)?.let { lostByClass[it] }.orEmpty()
        return (ownNames + aliases + givenUp + priorLost) - listOfNotNull(subtype.typeIdProperty).toSet()
    }

    /**
     * When a plain class [old] transitions to a polymorphic [union], returns the single subtype whose type id [old]'s
     * matching `const` property names (when required on [old] or no other subtype is a `defaultImpl`); null otherwise.
     */
    fun matchingSubtype(
        old: Map<String, Any?>,
        oldDefs: Map<String, Any?>,
        union: List<Subtype>,
        newDefs: Map<String, Any?>,
    ): Subtype? {
        val place = union.firstOrNull()?.place?.takeIf { it.isNotEmpty() && it != WRAPPER_ARRAY_PLACE } ?: return null
        val property = objectProperties(old, oldDefs)[place] ?: return null
        val value = constOf(property, oldDefs)?.toString() ?: return null
        val target = union.firstOrNull { it.id == value } ?: return null
        val defaults = union.filterNot { place in requiredAcross(it.body, newDefs) }
        val defaultsToTarget = defaults.all { it.id == target.id }
        return target.takeIf { place in requiredAcross(old, oldDefs) || defaultsToTarget }
    }

    private fun requiredAcross(schema: Any?, defs: Map<String, Any?>, seen: Set<String> = emptySet()): Set<String> {
        val ref = (schema as? Map<*, *>)?.get(REF) as? String
        if (ref != null && ref in seen) return emptySet()
        val resolved = resolve(schema, defs)
        return required(resolved) + requireList(resolved, ALL_OF).orEmpty().flatMap {
            requiredAcross(it, defs, seen + listOfNotNull(ref))
        }
    }

    private fun isLone(subtypes: List<Subtype>): Boolean = subtypes.size == 1 && subtypes[0].id == null

    private fun isNull(alternative: Any?, defs: Map<String, Any?>): Boolean =
        SchemaShapes.types(resolve(alternative, defs)) == setOf(SchemaShapes.NULL)

    private fun placeOf(tags: List<List<Tag>>, preferred: List<List<Tag>>): String? {
        val tagged = tags.filter { it.isNotEmpty() }
        val candidates = tagged.map { list -> list.map { it.place }.toSet() }
            .reduceOrNull { left, right -> left.intersect(right) }
            .orEmpty()
            .filter { place ->
                val ids = tagged.map { list -> list.first { it.place == place }.id }
                ids.size == ids.toSet().size
            }
        if (candidates.size <= 1) return candidates.singleOrNull()
        val generated = preferred.filter { it.isNotEmpty() }
            .map { list -> list.map { it.place }.toSet() }
            .reduceOrNull { left, right -> left.intersect(right) }
            .orEmpty()
        candidates.filter { it in generated }.singleOrNull()?.let { return it }
        return candidates.filter { place ->
            tagged.all { list -> list.first { it.place == place }.isTypeIdShape }
        }.singleOrNull()
    }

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
            typeIdPartTag(part, alternative)?.let(::listOf) ?: typeIdPartTags(part, defs, nextSeen)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun typeIdPartTag(part: Any?, alternative: Any?): Tag? {
        val map = part as? Map<String, Any?> ?: return null
        if (map[TYPE] != OBJECT || !map.keys.all { it in TYPE_ID_PART_KEYS }) return null
        val entry = (map[PROPERTIES] as? Map<*, *>)?.entries?.singleOrNull() ?: return null
        val name = entry.key as? String ?: return null
        val required = required(map)
        if (required.isNotEmpty() && required != setOf(name)) return null
        val propSchema = entry.value as? Map<*, *> ?: return null
        if (propSchema.keys != setOf(CONST)) return null
        val value = propSchema[CONST] ?: return null
        return Tag(name, value.toString(), alternative, "", name)
    }

    private fun tagsOf(alternative: Any?, defs: Map<String, Any?>): List<Tag> {
        val resolved = resolve(alternative, defs)
        val properties = objectProperties(resolved, defs)
        val byProperty = properties.mapNotNull { (name, property) ->
            constOf(property, defs)?.let { value ->
                Tag(name, value.toString(), alternative, "", name, isTypeIdShape = isTypeId(property))
            }
        }
        val prefix = requireList(resolved, PREFIX_ITEMS)
        val byPosition = prefix?.firstOrNull()?.let { constOf(it, defs) }?.let { value ->
            Tag(WRAPPER_ARRAY_PLACE, value.toString(), prefix.getOrNull(1), "[1]", null)
        }
        val wrapped = properties.keys.singleOrNull()?.takeIf { it in required(resolved) }?.let { name ->
            Tag(WRAPPER_OBJECT_PLACE, name, properties[name], ".$name", null)
        }
        return byProperty + listOfNotNull(byPosition, wrapped)
    }
}
