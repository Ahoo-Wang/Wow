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

import me.ahoo.wow.manifest.tools.compat.TombstoneAlternatives.Alternative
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
 * The key a removed field kept at a polymorphic type's own path, naming no alternative there (`payment.number`), is read
 * as once the type is a union of several whose type id is told (#8980). Such a key was kept while the type had one
 * subtype (#8960) or none, or by a Wow before #8960 across the release that grew it, which kept every property of the
 * one subtype there, the type id's among them (`payment.kind` `{const: "card"}`). Wow's JSON reads a stored value as the
 * alternative whose type id it carries, or, carrying none, as the union's `defaultImpl` (the alternative that does not
 * require its type id, [TombstoneAlternatives.requires]). So the key needs checking only against the alternative X the
 * values it guards are read as, where the baseline tells X:
 * - the type had one subtype, whose type id names X: every value written then carries it;
 * - it was a class with no type id whose property at the union's place holds X's (a one-value enum);
 * - the baseline keeps the key at the union's place itself, its `const` X's type id: every value that held it holds X's.
 *
 * A value that carries no type id is read as X only when X is the union's `defaultImpl` or it has none, or, in the
 * first two, the baseline required the type id, so that no value it read lacks one: else the key is read as it is,
 * against every alternative. The key at the union's place itself needs no such guard: a value that held it holds X's.
 * Any other key there (no `const`, or one naming no alternative) is read as it is.
 *
 * A key is read so at the check ([read]); the baseline keeps it so from the release whose schema makes the type a union
 * ([persisted]), and never moves a key at a release that leaves the type's form as it was: an unchanged build records
 * the baseline it was built against.
 */
internal object OwnPathKeys {
    /** Each key of [fields] (whose schemas refer to [fieldDefs]) read as another, by the key it is read as. */
    fun read(
        fields: Map<String, Any?>,
        fieldDefs: Map<String, Any?>,
        oldSchema: String,
        oldDefs: Map<String, Any?>,
        newSchema: String,
        newDefs: Map<String, Any?>,
    ): Map<String, String> = Walk(fields, fieldDefs, oldDefs, newDefs, persisted = false).run(oldSchema, newSchema)

    /** As [read], at the places alone where [oldSchema] is a type with one subtype, or none, and [newSchema] a union. */
    fun persisted(
        fields: Map<String, Any?>,
        fieldDefs: Map<String, Any?>,
        oldSchema: String,
        oldDefs: Map<String, Any?>,
        newSchema: String,
        newDefs: Map<String, Any?>,
    ): Map<String, String> = Walk(fields, fieldDefs, oldDefs, newDefs, persisted = true).run(oldSchema, newSchema)

    /** The walk of both bodies in parallel, the way [EventTombstones] records what one lost. */
    private class Walk(
        private val fields: Map<String, Any?>,
        private val fieldDefs: Map<String, Any?>,
        private val oldDefs: Map<String, Any?>,
        private val newDefs: Map<String, Any?>,
        private val persisted: Boolean,
    ) {
        /** Each key of [fields] by the key it is read as so far, outer places first. */
        private val keys = fields.keys.associateWithTo(linkedMapOf()) { it }
        private val seen = mutableSetOf<Pair<Any?, Any?>>()

        fun run(oldSchema: String, newSchema: String): Map<String, String> {
            walk("", mapOf(REF to oldSchema), mapOf(REF to newSchema))
            return keys.filter { (key, readAs) -> key != readAs }
        }

        private fun walk(prefix: String, oldRaw: Any?, newRaw: Any?) {
            val pair = if (refers(oldRaw) && refers(newRaw)) oldRaw to newRaw else null
            if (pair != null && !seen.add(pair)) return
            val resolvedOld = resolve(oldRaw, oldDefs)
            val resolvedNew = resolve(newRaw, newDefs)
            val soleOld = TombstoneAlternatives.atOwnKey(resolvedOld, oldDefs, resolvedNew)
            val soleNew = TombstoneAlternatives.atOwnKey(resolvedNew, newDefs, resolvedOld)
            if (soleOld != null || soleNew != null) {
                walk(prefix, soleOld ?: oldRaw, soleNew ?: newRaw)
            } else {
                val old = asUnionAgainst(resolvedOld, resolvedNew)
                val new = asUnionAgainst(resolvedNew, resolvedOld)
                if (old !== SchemaShapes.FALSE && new !== SchemaShapes.FALSE) {
                    val (before, after) = TombstoneAlternatives.paired(old, oldDefs, new, newDefs)
                    TombstoneAlternatives.told(new, newDefs)?.let { union -> readAt(prefix, old, before, union) }
                    descend(prefix, old, new, before, after)
                }
            }
            if (pair != null) seen.remove(pair)
        }

        /**
         * Reads the keys at [prefix] that name no alternative there as the alternative of [union] [old] tells, if it
         * tells one; [before] is [old]'s alternatives as the walk pairs them with [union]'s.
         */
        private fun readAt(
            prefix: String,
            old: Map<String, Any?>,
            before: List<Alternative>,
            union: List<Alternative>,
        ) {
            val place = requireNotNull(union.first().place)
            val defaults = union.filterNot { TombstoneAlternatives.requires(it.schema, newDefs, place) }
            // A value that carries no type id is read as [alternative] too, or not at all.
            val defaultsTo = { alternative: Alternative -> defaults.all { it.key == alternative.key } }
            val polymorphic = SchemaCompatibility.ALTERNATIVES.any { it in old }
            val property = objectProperties(old, oldDefs)[place].takeUnless { polymorphic }
            when {
                TombstoneAlternatives.lone(old, oldDefs) -> readLone(prefix, before, union, place, defaultsTo)
                polymorphic && persisted -> Unit
                property != null -> readHolder(prefix, old, property, union, place, defaultsTo)
                else -> readKept(prefix, union, place, defaultsTo)
            }
        }

        /** A type that had one subtype, [before]'s one: every value written then carries its type id. */
        private fun readLone(
            prefix: String,
            before: List<Alternative>,
            union: List<Alternative>,
            place: String,
            defaultsTo: (Alternative) -> Boolean,
        ) {
            val one = before.singleOrNull()?.takeIf { it.place == place } ?: return
            val alternative = union.firstOrNull { it.key == one.key } ?: return
            if (TombstoneAlternatives.requires(one.schema, oldDefs, place) || defaultsTo(alternative)) {
                readUnder(prefix, alternative)
            }
        }

        /** A class with no type id whose [property] at the union's [place] holds one alternative's type id. */
        private fun readHolder(
            prefix: String,
            old: Map<String, Any?>,
            property: Any?,
            union: List<Alternative>,
            place: String,
            defaultsTo: (Alternative) -> Boolean,
        ) {
            val alternative = TombstoneAlternatives.constOf(property, oldDefs)
                ?.let { TombstoneAlternatives.named(union, place, it) }
                ?: return
            if (place in TombstoneAlternatives.requiredAcross(old, oldDefs) || defaultsTo(alternative)) {
                readUnder(prefix, alternative)
            }
        }

        /** The key kept at the union's [place] itself, its `const` one alternative's type id. */
        private fun readKept(
            prefix: String,
            union: List<Alternative>,
            place: String,
            defaultsTo: (Alternative) -> Boolean,
        ) {
            // A wrapper object's type id is its one property's name, which no key keeps.
            if (place.isEmpty()) return
            val ownKey = at(prefix, place)
            val kept = keys.entries.firstOrNull { it.value == ownKey }?.key ?: return
            val alternative = TombstoneAlternatives.constOf(fields[kept], fieldDefs)
                ?.let { TombstoneAlternatives.named(union, place, it) }
                ?: return
            keys[kept] = at(EventTombstones.join(prefix, alternative.key), place)
            if (defaultsTo(alternative)) readUnder(prefix, alternative)
        }

        /** The key of the type id's [place] under [prefix]: a property's after a dot, a wrapper array's position not. */
        private fun at(prefix: String, place: String): String =
            if (place.startsWith("[")) "$prefix$place" else EventTombstones.join(prefix, place)

        /** Reads each key under [prefix] that names no alternative there as [alternative]'s. */
        private fun readUnder(prefix: String, alternative: Alternative) {
            val named = EventTombstones.join(prefix, alternative.key)
            keys.entries.forEach { entry -> under(prefix, entry.value)?.let { entry.setValue(named + it) } }
        }

        /**
         * What follows [prefix] in [key] when the key is under it and names no alternative there: a property's segment
         * with its dot, or a position (`[1]`, a wrapper array's value); null otherwise.
         */
        private fun under(prefix: String, key: String): String? {
            val rest = when {
                prefix.isEmpty() -> if (key.startsWith("[")) key else ".$key"
                key.startsWith(prefix) -> key.substring(prefix.length)
                else -> return null
            }
            val position = rest.startsWith("[") && rest.getOrNull(1)?.isDigit() == true
            if (!rest.startsWith(".") && !position) return null
            return rest.takeUnless { SchemaCompatibility.ALTERNATIVES.any { rest.startsWith(".$it[") } }
        }

        private fun descend(
            prefix: String,
            old: Map<String, Any?>,
            new: Map<String, Any?>,
            before: List<Alternative>,
            after: List<Alternative>,
        ) {
            val newProps = objectProperties(new, newDefs)
            objectProperties(old, oldDefs).forEach { (name, property) ->
                newProps[name]?.let { walk(EventTombstones.join(prefix, name), property, it) }
            }
            if (ITEMS in old && ITEMS in new) walk("$prefix[]", old[ITEMS], new[ITEMS])
            val oldAdditional = old[ADDITIONAL_PROPERTIES]
            val newAdditional = new[ADDITIONAL_PROPERTIES]
            if (oldAdditional is Map<*, *> && newAdditional is Map<*, *>) {
                walk("$prefix{}", oldAdditional, newAdditional)
            }
            val oldPrefix = requireList(old, PREFIX_ITEMS)
            val newPrefix = requireList(new, PREFIX_ITEMS)
            if (oldPrefix != null && newPrefix != null) {
                for (index in 0 until minOf(oldPrefix.size, newPrefix.size)) {
                    walk("$prefix[$index]", oldPrefix[index], newPrefix[index])
                }
            }
            val current = after.associateBy { it.key }
            before.forEach { alternative ->
                current[alternative.key]?.let {
                    walk(EventTombstones.join(prefix, alternative.key), alternative.schema, it.schema)
                }
            }
        }
    }
}
