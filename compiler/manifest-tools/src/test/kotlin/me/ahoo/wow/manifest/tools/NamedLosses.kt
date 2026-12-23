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

import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.compat.EventTombstones.join
import me.ahoo.wow.manifest.tools.compat.StoredPlace
import me.ahoo.wow.manifest.tools.compat.StoredPlaces
import me.ahoo.wow.manifest.tools.compat.TombstoneAlternatives
import java.io.File

/**
 * A release's build whose classes name each field a stored event may hold and they no longer read, as the gate asks
 * (#10338): what the tests of a removed field's name go on from. A name the gate asks of a class that never had it
 * fails the test, instead of being given up as told. [LostEventFieldsTest] and [HistoryRows] hold what happens to a
 * class that names none.
 */
internal object NamedLosses {
    /** A field the gate asks of the object at [place], by its [name] there. */
    private class Loss(val place: StoredPlace, val name: String)

    /** Writes [manifest] as the build's Manifest [current], its objects giving up what the baseline beside it had. */
    fun write(manifest: Manifest, current: File) {
        val baseline = File(current.parentFile.parentFile, "manifest/baseline.json")
        ManifestJson.write(if (baseline.isFile) named(manifest, Baseline.read(baseline)) else manifest, current)
    }

    private fun named(manifest: Manifest, recorded: Baseline): Manifest {
        val lost = ManifestCompatibility
            .compare(recorded.manifest, manifest, emptyList(), "baseline", "current", recorded.eventTombstones)
            .unreadable.filter { it.lostField }.map { lossOf(it.path, manifest, recorded) }
        if (lost.isEmpty()) return manifest
        return manifest.copyWith(defs = manifest.defs.mapValues { (_, schema) -> givingUp(schema, lost) })
    }

    /** The field lost at [path], which the class there had: read by the schemas alone, not as the gate reads them. */
    private fun lossOf(path: String, manifest: Manifest, recorded: Baseline): Loss {
        val at = path.substringAfter(".schema.")
        val event = eventsOf(manifest).single { path.contains(".events[${it.name}].schema.") }
        val place = StoredPlaces.of(event.schema, manifest.defs)
            .filter { at.startsWith(join(it.at, "")) }.maxBy { it.at.length }
        val name = at.removePrefix(place.at).removePrefix(".")
        val before = eventsOf(recorded.manifest).first { it.name == event.name || it.name in event.aliases }
        // What the baseline's class had, and what the baseline records of classes before it, a removed object's in it.
        val had = StoredPlaces.of(before.schema, recorded.manifest.defs).map { it to recorded.manifest.defs } +
            recorded.eventTombstones.values.flatMap { entry ->
                entry.fields.flatMap { (key, schema) -> StoredPlaces.of(schema, entry.defs, key).map { it to entry.defs } }
            }
        val own = constants(place, manifest.defs)
        check(had.any { (was, defs) -> holds(was, place, name) && ofOneSubtype(was, defs, place, own) }) {
            "The gate asks for a field the class at $path never had"
        }
        return Loss(place, name)
    }

    private fun holds(was: StoredPlace, place: StoredPlace, name: String): Boolean =
        was.stored == join(place.stored, name) || was.stored == place.stored &&
            (name in was.properties || name in (was.resolved["x-wow-given-up"] as? List<*>).orEmpty())

    private fun ofOneSubtype(was: StoredPlace, defs: Map<String, Any?>, place: StoredPlace, own: Map<String, Any?>): Boolean {
        val named = TombstoneAlternatives.placed(was.key).alternatives[place.stored.length]
        return constants(was, defs).none { (property, id) -> own[property] != null && own[property] != id } &&
            (named == null || own.isEmpty() || own.any { (property, id) -> named == "$property=\"$id\"" })
    }

    private fun eventsOf(manifest: Manifest) = manifest.contexts.flatMap { it.aggregates }.flatMap { it.events }

    /** The one value of each property every value at [place] holds one value of, a type id among them. */
    private fun constants(place: StoredPlace, defs: Map<String, Any?>): Map<String, Any?> {
        val required = TombstoneAlternatives.requiredAcross(place.resolved, defs)
        return place.properties.filterKeys { it in required }
            .mapValues { (_, schema) -> TombstoneAlternatives.constOf(schema, defs) }.filterValues { it != null }
    }

    private fun givingUp(schema: Any?, lost: List<Loss>, part: Boolean = false): Any? = when {
        schema is List<*> -> schema.map { givingUp(it, lost, part) }
        // A part that holds a subtype's type id alone is the writer's, no class's.
        schema !is Map<*, *> || part && isTypeId(schema) -> schema
        else -> {
            val inner = schema.mapValues { (keyword, value) -> givingUp(value, lost, keyword == "allOf") }
            val properties = (schema["properties"] as? Map<*, *>)?.keys
            val names = lost.filter { properties != null && it.place.properties.keys.containsAll(properties) }
                .map { it.name }.distinct()
            if (names.isEmpty()) inner else inner + ("x-wow-given-up" to names)
        }
    }

    private fun isTypeId(part: Map<*, *>): Boolean =
        ((part["properties"] as? Map<*, *>)?.values?.singleOrNull() as? Map<*, *>)?.keys == setOf("const")
}
