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

import me.ahoo.wow.manifest.tools.schema.JsonReading
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ADDITIONAL_PROPERTIES
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ITEMS
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.PREFIX_ITEMS
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.REF
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.objectProperties
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.refers
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.requireList
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.resolve

/**
 * What a stored body of [schema] holds, for the fields it lost ([EventTombstones], [recordedNames]): each place by its
 * path relative to the body, which names an alternative by its type id ([TombstoneAlternatives]), beside the path the
 * comparison of two bodies reports it at, which names one by its index.
 */
internal class LiveBody(schema: String, private val defs: Map<String, Any?>) {
    /** A property's [schema], and where it is reported ([at]). */
    class Property(val schema: Any?, val at: String)

    /**
     * An object of properties of the [names], reported [at]; of an [open] class, which reads any other name too, those
     * it computes and its former names. No [names] for a place that nothing is asked of below: a computed property,
     * which nothing reads; a value of any names, which reads them all; and a union whose type id cannot be told. [lone]
     * is what names the one subtype of a type on its path, by the place of the type. [computed] are those of the names
     * that its class computes.
     */
    class Place(
        key: String,
        val at: String,
        val names: Set<String>?,
        val open: Boolean,
        val computed: Set<String>,
        val lone: Map<Int, List<String>>,
    ) {
        val place = TombstoneAlternatives.placed(key)

        /** Whether this one is of the subtypes that [holder] is of, and not of another with a property of that name. */
        fun isIn(holder: Place): Boolean =
            holder.place.alternatives.all { (at, id) -> place.alternatives[at] == id }
    }

    /** Each property that is read: not one that is computed (`readOnly`), nor what it holds. */
    val properties = linkedMapOf<String, Property>()

    /** The computed properties, each left out of [properties] with what it holds. */
    val computed = mutableSetOf<String>()

    /** Each property, and what it holds, under each other name it is read from (`@JsonAlias`). */
    val former = linkedMapOf<String, Property>()

    /** The objects, those in a property under each name it is read from. */
    val objects = mutableListOf<Place>()

    /** What names the one subtype of each type that has one in a key kept while it had several, by the type's key. */
    private val lone = linkedMapOf<String, List<String>>()

    private val seen = mutableMapOf<Any?, String>()

    /** Where a type stands within itself, where the walk ends, and where it stands around it. */
    private val within = linkedMapOf<String, String>()

    init {
        walk(mapOf(REF to schema), "", "", properties)
    }

    /** The path [key] with each type it names within itself left out: its fields are those of the first. */
    fun unfolded(key: String): String {
        val (inner, outer) = within.entries.firstOrNull { key.startsWith("${it.key}.") } ?: return key
        return unfolded(join(outer, key.removePrefix("$inner.")))
    }

    /** [beside]: [root] is the one alternative beside `null`, whose one subtype is compared in its place. */
    private fun walk(
        root: Any?,
        key: String,
        at: String,
        into: MutableMap<String, Property>,
        beside: Boolean = false,
    ) {
        if (refers(root)) {
            val outer = seen.putIfAbsent(root, key)
            if (outer != null) {
                if (outer != key) within[key] = outer
                return
            }
        }
        val resolved = resolve(root, defs)
        // A type that has one subtype: its one subtype, at the type's own key (#8960).
        val sole = soleMember(resolved)
        when {
            resolved === SchemaShapes.FALSE -> Unit
            sole != null -> {
                TombstoneAlternatives.idsOf(sole, defs).takeIf { it.isNotEmpty() }?.let { lone[key] = it }
                // An object's members are compared as the type's own, an array (a `WRAPPER_ARRAY`'s) as a member.
                val merged = SchemaShapes.residualMembers(resolved, defs).isEmpty()
                walk(sole, key, if (merged || beside) at else join(at, "${SchemaShapes.ALL_OF}[0]"), into)
            }
            else -> {
                val alternatives = TombstoneAlternatives.of(resolved, defs)
                walkObject(resolved, key, at, into, told = alternatives.isNotEmpty())
                walkItems(resolved, key, at, into)
                alternatives.forEach {
                    walk(it.schema, join(key, it.key), join(at, it.at), into, beside = it.key.isEmpty())
                }
            }
        }
        if (refers(root)) seen.remove(root)
    }

    private fun walkObject(
        resolved: Map<String, Any?>,
        key: String,
        at: String,
        into: MutableMap<String, Property>,
        told: Boolean,
    ) {
        val held = objectProperties(resolved, defs)
        val reads = JsonReading.reads(resolved, defs)
        val computes = held.keys - reads.map { it.second }.toSet()
        val aliased = reads.filter { (name, property) -> name != property }.mapTo(LinkedHashSet()) { it.first }
        when {
            !told && holdsAnyObject(resolved, defs) -> place(key, at, null)
            isObject(resolved, defs) -> {
                val open = JsonReading.readsAnyName(resolved, defs)
                place(key, at, if (open) computes + aliased else held.keys + aliased, open, computes)
            }
        }
        computes.forEach { name ->
            computed += join(key, name)
            place(join(key, name), join(at, name), null)
        }
        reads.forEach { (name, property) ->
            walkProperty(held[property], join(key, name), join(at, property), if (name == property) into else former)
        }
    }

    private fun place(
        key: String,
        at: String,
        names: Set<String>?,
        open: Boolean = false,
        computed: Set<String> = emptySet(),
    ) {
        val on = lone.filterKeys { it.isEmpty() || key.isUnder(it) }
            .mapKeys { (type) -> TombstoneAlternatives.placed(type).stored.length }
        objects += Place(key, at, names, open, computed, on)
    }

    private fun walkProperty(schema: Any?, key: String, at: String, into: MutableMap<String, Property>) {
        into[key] = Property(schema, at)
        walk(schema, key, at, into)
    }

    private fun walkItems(resolved: Map<String, Any?>, key: String, at: String, into: MutableMap<String, Property>) {
        // A list that does not say what its items are holds any.
        if (ITEMS in resolved || SchemaShapes.types(resolved)?.contains(ARRAY) == true && PREFIX_ITEMS !in resolved) {
            walk(resolved[ITEMS], "$key[]", "$at[]", into)
        }
        val additional = resolved[ADDITIONAL_PROPERTIES]
        if (additional is Map<*, *>) walk(additional, "$key{}", "$at{}", into)
        requireList(resolved, PREFIX_ITEMS)?.forEachIndexed { index, item ->
            walk(item, "$key[$index]", "$at[$index]", into)
        }
    }

    private fun join(prefix: String, segment: String): String = EventTombstones.join(prefix, segment)

    private companion object {
        const val ARRAY = "array"
    }
}
