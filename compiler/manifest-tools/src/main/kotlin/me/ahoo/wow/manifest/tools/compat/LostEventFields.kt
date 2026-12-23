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
 * What no class has to name: a removed computed property, which nothing ever read back; a type id or another constant,
 * whose value the type told; and the fields of a subtype removed whole, which the comparison refuses itself. An object
 * that holds names of any kind, a map, reads a field as one of its entries.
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
    val reading = EventReading(current.schema, SchemaCompatibility(defs, schemas.currentDefs))
    val dropped = reading.judge(fields, closed)
    dropped.forEach { list += ManifestChange(ChangeKind.UNREADABLE, "$path.schema${it.at}", it.text(baseline, dropped), true) }
}

/** A stored value the event's class drops, or misreads, at the path [at] its schema is reported at. */
private sealed class Lost(field: String) {
    val at: String = if (field.startsWith("{")) field else ".$field"

    abstract fun text(event: EventManifest, all: List<Lost>): String

    protected fun revised(event: EventManifest) =
        "Raise the event's @Revision, with its @Upgrade from revision ${event.revision}"

    /** The field [name] that [place]'s class does not read, or computes now ([computed]). */
    class Field(val place: ReadPlace, val name: String, field: String) : Lost(field) {
        val computed = name in place.place.properties

        override fun text(event: EventManifest, all: List<Lost>): String {
            val fate = if (computed) {
                "computes field '$name' now and reads nothing into it"
            } else {
                "has no field '$name' any more, and Wow's JSON leaves out a name the class does not have"
            }
            val takenOver = if (computed) "" else "@JsonAlias(\"$name\") on the property that takes the value over, or "
            return "${place.type} $fate, so records stored at revision ${event.revision} lose its value without a word. " +
                "${revised(event)}, or say on ${place.type} what becomes of it: $takenOver${givingUp(all)} on the " +
                "class to give it up"
        }

        /** The annotation that gives up every field [all] say the class lost, beside those it gives up already. */
        private fun givingUp(all: List<Lost>): String {
            val siblings = all.filterIsInstance<Field>().filter { it.place.type == place.type }
            val (computed, gone) = (place.givenUp + siblings.map { it.name }).distinct().sorted()
                .partition { it in place.place.properties }
            // Without allowGetters a computed property the class gives up is not written either.
            val names = (computed + gone).joinToString { "\"$it\"" }
            return if (computed.isEmpty()) {
                "@JsonIgnoreProperties($names)"
            } else {
                "@JsonIgnoreProperties(value = [$names], allowGetters = true)"
            }
        }
    }

    /** The field [name] read as [reader], which does not take what was stored under it: [change] says why. */
    class Misread(val name: String, val reader: String, val change: ManifestChange, field: String) : Lost(field) {
        override fun text(event: EventManifest, all: List<Lost>): String =
            "${change.description}: $reader reads field '$name' of the records stored at revision ${event.revision}, " +
                "and does not take every value stored under it. ${revised(event)}"
    }

    /** An object that held other names than its properties, and holds none now. */
    class Closed(field: String) : Lost(field) {
        override fun text(event: EventManifest, all: List<Lost>): String =
            "no value accepted any more: the object held other names than its class's properties, and Wow's JSON leaves " +
                "out each one records stored at revision ${event.revision} hold. No schema tells those names, so only " +
                "a new revision keeps them. ${revised(event)}"
    }
}

/** An object of the event as its class reads it: the names it gives up, and its class as a message names it. */
private class ReadPlace(val place: StoredPlace, defs: Map<String, Any?>) {
    val parts = SchemaShapes.parts(place.resolved, defs)
    val givenUp = StoredNames.givenUp(parts)
    val type = parts.firstNotNullOfOrNull { it[CLASS_KEYWORD] as? String } ?: "the object"
    val stored = TombstoneAlternatives.placed(place.key)

    /** The name [lost] has in this object, when it stands in it: in the object itself or deeper, below its path. */
    fun nameOf(lost: TombstoneAlternatives.Placed): String? {
        val agrees = stored.alternatives.all { (at, id) -> lost.alternatives[at]?.let { it == id } ?: true }
        val prefix = if (stored.stored.isEmpty()) "" else "${stored.stored}."
        return lost.stored.removePrefix(prefix).takeIf { agrees && lost.stored.startsWith(prefix) }
    }
}

/** How the event of [schema] reads what its records hold, compared by [comparator], whose baseline the lost fields' is. */
private class EventReading(schema: String, private val comparator: SchemaCompatibility) {
    private val defs = comparator.currentDefs
    private val places = StoredPlaces.of(schema, defs).filter { StoredPlaces.isObject(it.resolved) }
        .map { ReadPlace(it, defs) }

    /** What is lost of [fields], each the schema it last had by its key, and of the objects [closed]. */
    fun judge(fields: Map<String, Any?>, closed: Set<String>): List<Lost> =
        fields.filterKeys { key -> fields.keys.none { isUnder(key, it) } }
            .filterValues { !told(it) }
            .flatMap { (key, schema) -> judge(key, schema, fields) } + closed.map { Lost.Closed(reported(it)) }

    /** Whether nothing is lost with a field of [schema]: a computed one, which nothing read, or a constant. */
    private fun told(schema: Any?): Boolean = isReadOnly(schema, comparator.baselineDefs) ||
        TombstoneAlternatives.constOf(schema, comparator.baselineDefs) != null &&
        types(resolve(schema, comparator.baselineDefs))?.contains(NULL) != true

    private fun judge(key: String, schema: Any?, fields: Map<String, Any?>): List<Lost> {
        val lost = TombstoneAlternatives.placed(key)
        val holding = places.mapNotNull { place -> place.nameOf(lost)?.let { place to it } }
        val deepest = holding.maxOfOrNull { (place) -> place.stored.stored.length } ?: return emptyList()
        val verdicts = holding.filter { (place) -> place.stored.stored.length == deepest }.map { (place, name) ->
            // Below a property that is no object any more, or an alternative that is gone: the comparison's to refuse.
            if (place.place.properties.keys.any { isUnder(name, it) }) return emptyList()
            judge(place, name, key, schema, fields)
        }
        // Where the place cannot be told among alternatives, one of them that answers for the field is enough.
        return if (verdicts.any { it.isEmpty() }) emptyList() else verdicts.flatten()
    }

    private fun judge(place: ReadPlace, name: String, key: String, schema: Any?, fields: Map<String, Any?>): List<Lost> {
        val property = StoredNames.readAs(place.parts, name)?.takeIf { it in place.place.properties }
        val others = additionalPropertiesOf(place.place.resolved, defs)
        return when {
            name in place.givenUp -> emptyList()
            property != null -> takenOver(place, property, name, key, schema, fields)
            others != false -> misread(place, name, "the map", schema, others)
            else -> listOf(Lost.Field(place, name, EventTombstones.join(place.place.at, name)))
        }
    }

    /** What [property] loses of the field [name] it takes over: a value it does not read, or a field inside it. */
    private fun takenOver(
        place: ReadPlace,
        property: String,
        name: String,
        key: String,
        schema: Any?,
        fields: Map<String, Any?>,
    ): List<Lost> {
        val live = place.place.properties[property]
        val at = EventTombstones.join(place.place.key, property)
        val inside = fields.filterKeys { isUnder(it, key) }.mapKeys { (below) -> at + below.removePrefix(key) }.toMutableMap()
        val closed = linkedSetOf<String>()
        EventTombstones.recordRemoved(at, schema, live, comparator.baselineDefs, defs, inside, mutableMapOf(), closed)
        return misread(place, name, "$property (@JsonAlias)", schema, live) + judge(inside, closed)
    }

    /** What [reader], of the schema [live], refuses of the values of [schema] stored as the field [name]. */
    private fun misread(place: ReadPlace, name: String, reader: String, schema: Any?, live: Any?): List<Lost> {
        val field = EventTombstones.join(place.place.at, name)
        return comparator.Comparison(SchemaDirection.STORED, commandBody = false)
            .also { it.compare(field, schema, live, null) }.reported
            .filter { it.kind == ChangeKind.UNREADABLE }
            .map { Lost.Misread(name, reader, it, it.path) }
    }

    /** The path the comparison reports the closed object of [key] at. */
    private fun reported(key: String): String =
        places.firstOrNull { "${it.place.key}{}" == key }?.let { "${it.place.at}{}" } ?: key

    /** Whether [key] stands below [above]: in it, in an item or in a value of it. */
    private fun isUnder(key: String, above: String): Boolean =
        key.length > above.length && key.startsWith(above) && key[above.length] in ".[{"
}
