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
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.tools.ChangeKind
import me.ahoo.wow.manifest.tools.Changes
import me.ahoo.wow.manifest.tools.ManifestChange
import me.ahoo.wow.manifest.tools.SchemaDirection
import me.ahoo.wow.manifest.tools.compat.EventTombstones.join
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.NULL
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.additionalPropertiesOf
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.isReadOnly
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.resolve
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.types
import me.ahoo.wow.manifest.tools.schema.StoredNames

/**
 * The fields the stored records of an event may hold that its class no longer reads, at the same revision (#10338):
 * removed or renamed in place, now computed, or among the other names of an object that closed. Wow's JSON leaves out a
 * name a class does not have, so every state replayed from the log would lose the value without a word. Each is
 * [ChangeKind.UNREADABLE], the ones the baseline already records included ([tombstone]), unless the class that reads
 * the object says what becomes of it ([StoredNames]): another property takes the value over, and reads what was
 * stored, or the class gives it up. Said once on a value type, it holds in every event that holds the type.
 *
 * What no class has to name: a value nothing is lost with ([isTold]); a field an object that holds names of any kind,
 * a map, reads as an entry; and the fields of a subtype removed whole, which the comparison refuses itself.
 */
internal fun Changes.lostEventFields(
    path: String,
    baseline: EventManifest,
    current: EventManifest,
    tombstone: EventTombstone?,
) {
    if (current.revision != baseline.revision) return
    val prior = tombstone?.takeIf { it.revision == baseline.revision }
    val closed = linkedSetOf<String>()
    val (fields, defs) = EventTombstones.nextRemoved(
        baseline.schema,
        current.schema,
        schemas.baselineDefs,
        schemas.currentDefs,
        prior?.fields.orEmpty(),
        prior?.defs.orEmpty(),
        closed,
    )
    val readAs =
        OwnPathKeys.read(fields, defs, baseline.schema, schemas.baselineDefs, current.schema, schemas.currentDefs)
    val lost = EventReading(current.schema, SchemaCompatibility(defs, schemas.currentDefs))
        .lost(fields.mapKeys { (key) -> readAs[key] ?: key }, closed)
    // An alternative no current one reads at all is the comparison's, a subtype removed whole.
    val refused = list.filter { it.kind == ChangeKind.UNREADABLE }.map { it.path }.toSet()
    list += lost.map {
        val at = if (it.at.startsWith("{")) "$path.schema${it.at}" else "$path.schema.${it.at}"
        ManifestChange(ChangeKind.UNREADABLE, at, it.text(baseline.revision, lost), lostField = true)
    }.filter { it.path !in refused }
}

/**
 * Whether nothing is lost with a stored field of [schema]: a computed property, which nothing ever read back, or a type
 * id or another constant, whose value the type told.
 */
internal fun isTold(schema: Any?, defs: Map<String, Any?>): Boolean = isReadOnly(schema, defs) ||
    TombstoneAlternatives.constOf(schema, defs) != null && types(resolve(schema, defs))?.contains(NULL) != true

/**
 * What the event's class drops, or misreads, at the path [at] its schema is reported at, and why ([fate]); with the
 * [place] whose class may name it, when one may, the field's [name] there.
 */
private class Lost(val at: String, private val fate: String, val place: ReadPlace? = null, val name: String = "") {
    /** The refusal of records stored at [revision], with the line to copy for every name of [all] its class lost. */
    fun text(revision: Int, all: List<Lost>): String {
        val revised = "$fate. Raise the event's @Revision, with its @Upgrade from revision $revision"
        if (place == null) return revised
        val takenOver = "@JsonAlias(\"$name\") on the property that takes the value over, or "
        val givenUp = place.givingUp(all.filter { it.place?.type == place.type }.map { it.name })
        return "$revised, or say on ${place.type} what becomes of it: " +
            "${if (name in place.value.properties) "" else takenOver}$givenUp on the class to give it up"
    }
}

/** An object of the event, the [value] its class reads. */
private class ReadPlace(val value: StoredPlace, defs: Map<String, Any?>) {
    private val parts = SchemaShapes.parts(value.resolved, defs)
    private val stored = TombstoneAlternatives.placed(value.key)
    val givenUp = StoredNames.givenUp(parts)

    /** The class, as a message names it. */
    val type = parts.firstNotNullOfOrNull { it[CLASS_KEYWORD] as? String } ?: "the object"
    val depth get() = stored.stored.length

    fun readAs(name: String): String? = StoredNames.readAs(parts, name)?.takeIf { it in value.properties }

    /** The name [lost] has in this object, when it stands in it: in the object itself or deeper, below its path. */
    fun nameOf(lost: TombstoneAlternatives.Placed): String? {
        val agrees = stored.alternatives.all { (at, id) -> lost.alternatives[at]?.let { it == id } ?: true }
        val prefix = if (stored.stored.isEmpty()) "" else "${stored.stored}."
        return lost.stored.removePrefix(prefix).takeIf { agrees && lost.stored.startsWith(prefix) }
    }

    /** The annotation that gives up [names] beside those the class gives up already. */
    fun givingUp(names: List<String>): String {
        val all = (givenUp + names).sorted()
        val quoted = all.joinToString { "\"$it\"" }
        // Without allowGetters a computed property the class gives up is not written either.
        val computed = all.any { it in value.properties }
        return "@JsonIgnoreProperties(${if (computed) "value = [$quoted], allowGetters = true" else quoted})"
    }
}

/** How the event of [schema] reads what its records hold; [comparator]'s baseline is the lost fields'. */
private class EventReading(schema: String, private val comparator: SchemaCompatibility) {
    private val defs = comparator.currentDefs
    private val values by lazy { StoredPlaces.of(schema, defs) }
    private val places by lazy { values.filter { it.isObject }.map { ReadPlace(it, defs) } }

    /** What is lost of [fields], each the schema it last had by its key, and at the places [closed]. */
    fun lost(fields: Map<String, Any?>, closed: Set<String>): List<Lost> = fields
        .filterKeys { key -> fields.keys.none { isUnder(key, it) } }
        .filterValues { !isTold(it, comparator.baselineDefs) }
        .flatMap { (key, schema) -> lost(key, schema, fields) } +
        closed.map { Lost(reported(it), if (it.endsWith("{}")) CLOSED else UNTOLD) }

    private fun lost(key: String, schema: Any?, fields: Map<String, Any?>): List<Lost> {
        val placed = TombstoneAlternatives.placed(key)
        val holding = places.mapNotNull { place -> place.nameOf(placed)?.let { place to it } }
        val deepest = holding.maxOfOrNull { (place) -> place.depth }
        // Where the key does not tell the alternative, each that may read the field answers for it.
        return holding.filter { (place) -> place.depth == deepest }
            .flatMap { (place, name) -> lost(place, name, key, schema, fields) }
    }

    private fun lost(place: ReadPlace, name: String, key: String, schema: Any?, fields: Map<String, Any?>): List<Lost> {
        val properties = place.value.properties
        val others = additionalPropertiesOf(place.value.resolved, defs)
        val reader = place.readAs(name)
        val at = join(place.value.at, name)
        return when {
            // Below a value that is no object any more, which the comparison refused.
            (properties.keys + "").any { isUnder(name, it) } || name in place.givenUp -> emptyList()
            name in properties && isReadOnly(properties[name], defs) ->
                listOf(Lost(at, "${place.type} computes field '$name' now and reads nothing into it", place, name))
            // Read there again: the check of the names removed before compares it ([EventTombstones.check]).
            name in properties -> emptyList()
            reader != null -> takenOver(place, reader, at, key, schema, fields)
            others != false -> misread(at, "the map", schema, others)
            else -> listOf(Lost(at, "${place.type} has no field '$name' any more, $LEFT_OUT", place, name))
        }
    }

    /** What [property] loses of the field of [key] it takes over: a value it does not read, or a field inside it. */
    private fun takenOver(
        place: ReadPlace,
        property: String,
        at: String,
        key: String,
        schema: Any?,
        fields: Map<String, Any?>,
    ): List<Lost> {
        val live = place.value.properties[property]
        val own = join(place.value.key, property)
        val inside = fields.filterKeys { isUnder(it, key) }.mapKeys { own + it.key.removePrefix(key) }.toMutableMap()
        val closed = linkedSetOf<String>()
        EventTombstones.recordRemoved(own, schema, live, comparator.baselineDefs, defs, inside, mutableMapOf(), closed)
        return misread(at, "$property (@JsonAlias)", schema, live) + lost(inside, closed)
    }

    /** What [reader], of the schema [live], refuses of the values of [schema] stored at [at]. */
    private fun misread(at: String, reader: String, schema: Any?, live: Any?): List<Lost> =
        comparator.Comparison(SchemaDirection.STORED, commandBody = false)
            .also { it.compare(at, schema, live, null) }.reported
            .filter { it.kind == ChangeKind.UNREADABLE }
            .map { Lost(it.path, "${it.description}: $reader reads the field now, and not every value stored there") }

    /** The path the comparison reports the place of [key] at. */
    private fun reported(key: String): String =
        values.filter { key.startsWith(it.key) }.maxBy { it.key.length }.let { it.at + key.removePrefix(it.key) }

    /** Whether [key] stands below [above]: in it, in an item or in a value of it. */
    private fun isUnder(key: String, above: String): Boolean =
        key.length > above.length && key.startsWith(above) && key[above.length] in ".[{"

    private companion object {
        const val LEFT_OUT = "and Wow's JSON leaves out a name the class does not have, so every state replayed from " +
            "the log loses the value without a word"
        const val CLOSED = "no value accepted any more: the object held names beside its class's properties, which no " +
            "schema tells, $LEFT_OUT"
        const val UNTOLD = "no type id tells this alternative, each one there now lacks a field it held, $LEFT_OUT"
    }
}
