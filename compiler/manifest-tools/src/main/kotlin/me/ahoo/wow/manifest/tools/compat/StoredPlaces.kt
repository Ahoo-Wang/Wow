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

import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ADDITIONAL_PROPERTIES
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ITEMS
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.OBJECT
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.PREFIX_ITEMS
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.REF
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.additionalPropertiesOf
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.isReadOnly
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.objectProperties
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ownOrObjectTypes
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.refers
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.requireList
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.resolve
import me.ahoo.wow.manifest.tools.schema.StoredNames

/** A property a body reads: its [schema], and the path [at] which the comparison reports it. */
internal class LiveProperty(val schema: Any?, val at: String)

/**
 * A value a stored body holds, as the body's schema reads it: its [key], the path the baseline keeps a removed field
 * under, which names an alternative by its type id ([TombstoneAlternatives]); [at], the path the comparison reports,
 * which names one by its index; its schema [resolved]; and the value [within] which it stands.
 */
internal class StoredPlace(
    val key: String,
    val at: String,
    val resolved: Map<String, Any?>,
    private val defs: Map<String, Any?>,
    private val within: StoredPlace?,
) {
    val properties: Map<String, Any?> = objectProperties(resolved, defs)
    val isObject: Boolean get() = StoredPlaces.isObject(resolved, defs)

    /** The property that reads each name the object takes over ([StoredNames.takenOver]). */
    val takenOver: Map<String, String> by lazy {
        StoredNames.takenOver(SchemaShapes.parts(resolved, defs), properties, defs)
    }

    /** Whether the object computes the property [name], which nothing reads back. */
    fun computes(name: String): Boolean = isReadOnly(properties[name], defs)

    /** The path in the stored JSON. */
    val stored: String by lazy { TombstoneAlternatives.placed(key).stored }
    private val ids by lazy { TombstoneAlternatives.idsOf(resolved, defs) }

    /**
     * Whether a value here is of another subtype than [alternatives], the type ids a key names by where they stand:
     * this value, or one it stands within, holds another one there, as the one subtype a type has does, which its key
     * does not name.
     */
    fun isOther(alternatives: Map<Int, String>): Boolean = generateSequence(this) { it.within }.any { value ->
        alternatives[value.stored.length]?.let { TombstoneAlternatives.differs(value.ids, it) } == true
    }

    /** Whether a value here may be one of [other], as another schema of the body has it: at one path, of one subtype. */
    fun mayBe(other: StoredPlace): Boolean = stored == other.stored &&
        generateSequence(other) { it.within }.none { value ->
            value.ids.values.any { isOther(mapOf(value.stored.length to it)) }
        }
}

/** The walk of what a stored body holds, through every reference, item, map value, position and alternative. */
internal object StoredPlaces {
    /** The places of a body of [schema], a key of [defs], a computed property's own aside, which nothing reads. */
    fun of(schema: String, defs: Map<String, Any?>): List<StoredPlace> = of(mapOf(REF to schema), defs, "")

    /** The places of a value of [schema] at [key]. */
    fun of(schema: Any?, defs: Map<String, Any?>, key: String): List<StoredPlace> =
        mutableListOf<StoredPlace>().also { walk(schema, defs, key, key, null, mutableSetOf(), it) }

    /** Every live (non-`readOnly`) property of a body of [schema], by its key. */
    fun live(schema: String, defs: Map<String, Any?>): Map<String, LiveProperty> = buildMap {
        of(schema, defs).forEach { place ->
            place.properties.filterValues { !isReadOnly(it, defs) }.forEach { (name, property) ->
                put(EventTombstones.join(place.key, name), LiveProperty(property, EventTombstones.join(place.at, name)))
            }
        }
    }

    /** Whether [resolved] describes an object, `null` beside it or not, a subtype's across its `allOf` included. */
    fun isObject(resolved: Map<String, Any?>, defs: Map<String, Any?>): Boolean =
        ownOrObjectTypes(resolved, defs)?.contains(OBJECT) ?: objectProperties(resolved, defs).isNotEmpty()

    /** Whether an object of [resolved] holds names beside its properties: a map, a free object, a class of more. */
    fun holdsOthers(resolved: Map<String, Any?>, defs: Map<String, Any?>): Boolean =
        isObject(resolved, defs) && additionalPropertiesOf(resolved, defs) != false

    private fun walk(
        root: Any?,
        defs: Map<String, Any?>,
        key: String,
        at: String,
        within: StoredPlace?,
        seen: MutableSet<Any?>,
        out: MutableList<StoredPlace>,
    ) {
        if (refers(root) && !seen.add(root)) return
        val resolved = resolve(root, defs)
        // A type that has one subtype: its one subtype, at the type's own key (#8960).
        val sole = soleMember(resolved)
        if (sole != null) {
            walk(sole, defs, key, at, within, seen, out)
        } else if (resolved !== SchemaShapes.FALSE) {
            val place = StoredPlace(key, at, resolved, defs, within).also(out::add)
            place.properties.filterValues { !isReadOnly(it, defs) }.forEach { (name, property) ->
                walk(property, defs, EventTombstones.join(key, name), EventTombstones.join(at, name), place, seen, out)
            }
            if (ITEMS in resolved) walk(resolved[ITEMS], defs, "$key[]", "$at[]", place, seen, out)
            val additional = resolved[ADDITIONAL_PROPERTIES]
            if (additional is Map<*, *>) walk(additional, defs, "$key{}", "$at{}", place, seen, out)
            requireList(resolved, PREFIX_ITEMS)?.forEachIndexed { index, item ->
                walk(item, defs, "$key[$index]", "$at[$index]", place, seen, out)
            }
            TombstoneAlternatives.of(resolved, defs).forEach { alternative ->
                val named = EventTombstones.join(key, alternative.key)
                walk(alternative.schema, defs, named, EventTombstones.join(at, alternative.at), place, seen, out)
            }
        }
        if (refers(root)) seen.remove(root)
    }
}
