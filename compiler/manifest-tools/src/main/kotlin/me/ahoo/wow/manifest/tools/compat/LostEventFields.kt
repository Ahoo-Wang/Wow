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
import me.ahoo.wow.manifest.SchemaWalk
import me.ahoo.wow.manifest.tools.ChangeKind
import me.ahoo.wow.manifest.tools.Changes
import me.ahoo.wow.manifest.tools.ManifestChange
import me.ahoo.wow.manifest.tools.SchemaDirection
import me.ahoo.wow.manifest.tools.compat.EventTombstones.join
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.NULL
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.REF
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.additionalPropertiesOf
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.isReadOnly
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.resolve
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.types
import me.ahoo.wow.manifest.tools.schema.StoredNames

/**
 * The fields the stored records of an event may hold that its class no longer reads, at the same revision (#10338):
 * removed or renamed in place, now computed, a former name (`@JsonAlias`) no property lists any more, or among the other
 * names of an object that closed. Wow's JSON leaves out a name a class does not have, so every state replayed from the
 * log would lose the value without a word. Each is [ChangeKind.UNREADABLE], the ones the baseline already records
 * included ([tombstone]), unless the class that reads the object says what becomes of it ([StoredNames]): another
 * property takes the value over, and reads what was stored, or the class gives it up. Said once on a value type, it
 * holds in every event that holds the type.
 *
 * A property takes one value over: where the records hold two under its names, one is lost ([EventReading.beside]). The
 * baseline's class tells it, so of a field recorded before, nothing does.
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
    val closed = linkedMapOf<String, Untold>()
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
    val reading = EventReading(current.schema, SchemaCompatibility(defs, schemas.currentDefs))
    val beside = reading.beside(StoredPlaces.of(baseline.schema, schemas.baselineDefs))
    val lost = beside + reading.lost(fields.mapKeys { (key) -> readAs[key] ?: key }, closed)
        .filter { field -> beside.none { it.at == field.at } }
    val refused = list.filter { it.kind == ChangeKind.UNREADABLE }.map { it.path }.toSet()
    list += lost.map { it to if (it.at.startsWith("{")) "$path.schema${it.at}" else "$path.schema.${it.at}" }
        // An alternative no current one reads at all is the comparison's, a subtype removed whole.
        .filterNot { (field, at) -> field.fate == Untold.ALTERNATIVE.text && at in refused }
        .map { (field, at) ->
            ManifestChange(ChangeKind.UNREADABLE, at, field.text(baseline.revision, lost), lostField = true)
        }
}

/**
 * What an [event][SchemaCompatibility.Comparison.event]'s records hold under a former name of a property of [old] (`@JsonAlias`), where the property of [new]
 * that reads the values of that one lists it no more: a [required] one is not in every record then, and a property that
 * has the name now reads what was written for the other. That the value is lost is [lostEventFields]' to say.
 */
internal fun SchemaCompatibility.Comparison.compareFormerNames(
    path: String,
    old: Map<String, Any?>,
    new: Map<String, Any?>,
    oldProperties: Map<String, Any?>,
    newProperties: Map<String, Any?>,
    required: Set<String>,
) {
    if (!event) return
    val now = StoredNames.takenOver(SchemaShapes.parts(new, schemas.currentDefs), newProperties)
    StoredNames.takenOver(SchemaShapes.parts(old, schemas.baselineDefs), oldProperties).forEach { (name, reader) ->
        val heir = now[reader] ?: reader
        if (now[name] == heir) return@forEach
        if (heir in required) refused("$path.$heir", "required field no longer read from '$name' (@JsonAlias)")
        if (name in newProperties && !isReadOnly(newProperties[name], schemas.currentDefs)) {
            compare("$path.$name", oldProperties[reader], newProperties[name], null)
        }
    }
}

/**
 * Whether nothing is lost with a stored field of [schema]: a computed property, which nothing ever read back, or a type
 * id or another constant, whose value the type told.
 */
internal fun isTold(schema: Any?, defs: Map<String, Any?>): Boolean = isReadOnly(schema, defs) ||
    TombstoneAlternatives.constOf(schema, defs) != null && types(resolve(schema, defs))?.contains(NULL) != true

/** What an event lost that no key of a removed field tells, so that no class can name it, and why ([text]). */
internal enum class Untold(val text: String) {
    /** An object that no longer takes other names (`counts{}`). */
    OTHERS(
        "no value accepted any more: the object held names beside its class's properties, which no schema tells, " +
            LEFT_OUT,
    ),

    /** An alternative no type id tells that no current one reads whole (`payment.anyOf[0]`). */
    ALTERNATIVE("no type id tells this alternative, each one there now lacks a field it held, $LEFT_OUT"),

    /** A field whose name holds one of [PATH_MARKS]: `a.b` may as well be the field `b` of `a`. */
    NAME("no path tells a field whose name holds '.', '[' or '{' from one inside another, $LEFT_OUT"),
}

/** What a removed field's key sets a name within an object, an item and a value of a map apart by. */
internal const val PATH_MARKS = ".[{"

private const val LEFT_OUT = "and Wow's JSON leaves out a name the class does not have, so every state replayed from " +
    "the log loses the value without a word"

/**
 * What the event's class drops, or misreads, at the path [at] its schema is reported at, and why ([fate]); with the
 * [place] whose class may name it, when one may, the field's [name] there, and whether a property takes it over already
 * ([aliased]), beside another value.
 */
private class Lost(
    val at: String,
    val fate: String,
    val place: ReadPlace? = null,
    val name: String = "",
    private val aliased: Boolean = false,
) {
    /** The refusal of records stored at [revision], with the line to copy for every name of [all] its class lost. */
    fun text(revision: Int, all: List<Lost>): String {
        val revised = "$fate. Raise the event's @Revision, with its @Upgrade from revision $revision"
        if (place == null) return revised
        val takenOver = "@JsonAlias(\"$name\") on the property that takes the value over, or "
            .takeUnless { aliased || name in place.value.properties }.orEmpty()
        val givenUp = place.givingUp(all.filter { it.place?.type == place.type }.map { it.name })
        return "$revised, or say on ${place.type} what becomes of it: $takenOver$givenUp on the class" +
            "${if (aliased) ", in place of the @JsonAlias," else ""} to give it up"
    }
}

/** An object of the event, the [value] its class reads. */
private class ReadPlace(val value: StoredPlace, defs: Map<String, Any?>) {
    private val parts = SchemaShapes.parts(value.resolved, defs)
    private val named = TombstoneAlternatives.placed(value.key).alternatives
    val givenUp = StoredNames.givenUp(parts)

    /** The class, as a message names it. */
    val type = parts.firstNotNullOfOrNull { it[CLASS_KEYWORD] as? String } ?: "the object"
    val depth get() = value.stored.length

    /** The name [lost] has in this object, when it stands in it: in the object itself or deeper, below its path. */
    fun nameOf(lost: TombstoneAlternatives.Placed): String? {
        val agrees = named.all { (at, id) -> lost.alternatives[at]?.let { it == id } ?: true } &&
            !value.isOther(lost.alternatives)
        val prefix = if (value.stored.isEmpty()) "" else "${value.stored}."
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
private class EventReading(private val schema: String, private val comparator: SchemaCompatibility) {
    private val defs = comparator.currentDefs
    private val values by lazy { StoredPlaces.of(schema, defs) }
    private val places by lazy { values.filter { it.isObject }.map { ReadPlace(it, defs) } }
    private val placesTakingOver by lazy {
        // Most events take nothing over, and are not walked for it.
        val any = SchemaWalk.anySchema(mapOf(REF to schema), defs) { StoredNames.JSON_ALIAS in it }
        if (any) places.filter { it.value.takenOver.isNotEmpty() } else emptyList()
    }

    /** What is lost of [fields], each the schema it last had by its key, and at the places [closed]. */
    fun lost(fields: Map<String, Any?>, closed: Map<String, Untold>): List<Lost> = fields
        .filterKeys { key -> key !in closed && fields.keys.none { isUnder(key, it) } }
        .filterValues { !isTold(it, comparator.baselineDefs) }
        .flatMap { (key, schema) -> lost(key, schema, fields) } +
        closed.map { (key, untold) -> Lost(reported(key), untold.text) }

    /**
     * The names an object of [stored], the places of the body that was, held beside another one whose value the same
     * property reads now: its own properties', a computed one's too, and the former names of each, which stand for one
     * value with it.
     */
    fun beside(stored: List<StoredPlace>): List<Lost> = placesTakingOver.flatMap { place ->
        val now = place.value
        now.takenOver.entries.groupBy({ it.value }, { it.key }).flatMap { (property, others) ->
            stored.filter { it.mayBe(now) }.flatMap { was ->
                val held = (listOf(property) + others).filter { it in was.properties || it in was.takenOver }
                    .distinctBy { was.takenOver[it] ?: it }
                held.drop(1).map { name ->
                    val fate = "records hold '$name' beside '${held.first()}', and $property (@JsonAlias) keeps one of " +
                        "the two values, the other lost without a word"
                    Lost(join(now.at, name), fate, place, name, aliased = true)
                }
            }
        }.distinctBy { it.at }
    }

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
        val reader = place.value.takenOver[name]
        val at = join(place.value.at, name)
        return when {
            // Below a value that is no object any more, which the comparison refused.
            (properties.keys + "").any { isUnder(name, it) } -> emptyList()
            reader != null -> takenOver(place, reader, at, key, schema, fields)
            name in place.givenUp -> emptyList()
            place.value.computes(name) ->
                listOf(Lost(at, "${place.type} computes field '$name' now and reads nothing into it", place, name))
            // Read there again: the check of the names removed before compares it ([EventTombstones.check]).
            name in properties -> emptyList()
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
        val closed = linkedMapOf<String, Untold>()
        EventTombstones.recordRemoved(own, schema, live, comparator.baselineDefs, defs, inside, mutableMapOf(), closed)
        return misread(at, "$property (@JsonAlias)", schema, live) +
            beside(StoredPlaces.of(schema, comparator.baselineDefs, own)) + lost(inside, closed)
    }

    /** What [reader], of the schema [live], refuses of the values of [schema] stored at [at]. */
    private fun misread(at: String, reader: String, schema: Any?, live: Any?): List<Lost> =
        comparator.Comparison(SchemaDirection.STORED, commandBody = false, event = true)
            .also { it.compare(at, schema, live, null) }.reported
            .filter { it.kind == ChangeKind.UNREADABLE }
            .map { Lost(it.path, "${it.description}: $reader reads the field now, and not every value stored there") }

    /** The path the comparison reports the place of [key] at. */
    private fun reported(key: String): String =
        values.filter { key.startsWith(it.key) }.maxBy { it.key.length }.let { it.at + key.removePrefix(it.key) }

    /** Whether [key] stands below [above]: in it, in an item or in a value of it. */
    private fun isUnder(key: String, above: String): Boolean =
        key.length > above.length && key.startsWith(above) && key[above.length] in PATH_MARKS
}
