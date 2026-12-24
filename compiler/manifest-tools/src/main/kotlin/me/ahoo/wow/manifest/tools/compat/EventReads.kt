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
import me.ahoo.wow.manifest.tools.ManifestChange
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility.Comparison
import me.ahoo.wow.manifest.tools.schema.JsonReading
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.OBJECT
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.TYPE
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.additionalPropertiesOf
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.hasUnwrappedMember
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.isReadOnly
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.objectProperties
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.objectRequired
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ownOrObjectTypes

/**
 * What an event reads is fixed at its revision (#10338, #10399). Of an object its records hold, this passes at one
 * [revision], and anything else is refused, whether or not every record would still read:
 * - a stored name is read by the property that read it;
 * - its class gives it up by name (`@JsonIgnoreProperties`) from the property of that name, and never reads it again;
 * - one new property of the same type takes it over (`@JsonAlias`), in a class Jackson reads plainly;
 * - a field is added to such a class: one with no unwrapped member, no other names (an any-setter), and no
 *   [JsonReading.READER]. From any other a node of the release before leaves the field out without knowing.
 *
 * [recorded] are the names the baseline keeps of releases before it, by the path of their object ([EventTombstones]);
 * [plain] is false below a reader of its own. [untold] is a baseline of before [JsonReading.SINCE], which does not say how
 * a class is read: a former name of a property it had is taken as one it had, and told ([ASSUMED_FORMER]). [past] is no
 * baseline but a value as it was when its name was lost, beside the property that takes it over: only a name that is
 * lost since is asked for.
 */
internal data class EventRead(
    val revision: Int,
    val recorded: Map<String, Set<String>> = emptyMap(),
    val untold: Boolean = false,
    val plain: Boolean = true,
    val past: Boolean = false,
) {
    /** The refusal at [path] of what does not pass, for [reason]; [orElse] a way out beside a revision. */
    fun refusal(path: String, reason: String, orElse: String = ""): ManifestChange {
        val text = "$reason. Raise the event's @Revision, with its @Upgrade from revision $revision$orElse"
        return ManifestChange(ChangeKind.UNREADABLE, path, text, pinned = true)
    }
}

/**
 * The names [tombstone] records that the records of an event [current] at its [baseline]'s revision may hold, by the path
 * below [schemaPath] that the comparison reports their object at. None for what nothing ever read (a computed property and
 * what it holds, a type id), nor for what a value of any names holds, which reads it still, nor for the fields of a
 * subtype removed whole, whose loss the comparison refused itself.
 */
internal fun SchemaCompatibility.recordedNames(
    schemaPath: String,
    baseline: EventManifest,
    current: EventManifest,
    tombstone: EventTombstone?,
): Map<String, Set<String>> {
    if (tombstone == null || setOf(tombstone.revision, baseline.revision, current.revision).size > 1) return emptyMap()
    val (fields, defs) = tombstone.fields to tombstone.defs
    val readAs = OwnPathKeys.read(fields, defs, baseline.schema, baselineDefs, current.schema, currentDefs)
    val body = LiveBody(current.schema, currentDefs)
    val names = linkedMapOf<String, Set<String>>()
    val stored = fields.filterValues { !isReadOnly(it, defs) && !TombstoneAlternatives.isTypeId(it) }
    stored.keys.map { TombstoneAlternatives.placed(body.unfolded(readAs[it] ?: it)) }.forEach { field ->
        body.objects.forEach { holder ->
            val held = holder.names ?: return@forEach
            val name = field.within(holder.place, holder.lone) ?: return@forEach
            // A longer path than a name: a deeper object's field, one of an object that is gone, or a name with a dot.
            val first = name.substringBefore('.').substringBefore('[').substringBefore('{')
            val inside = EventTombstones.join(holder.place.stored, first)
            if (first == name || body.objects.none { it.place.stored.isUnder(inside) }) {
                val at = if (holder.at.isEmpty() || holder.at[0] in "[{") holder.at else ".${holder.at}"
                names.merge(schemaPath + at, setOf(if (first in held) name else first), Set<String>::plus)
            }
        }
    }
    return names
}

/** How an object reads a name: [by] which properties, whether its class computes it ([computed]) or gives it up ([givenUp]). */
private data class NameRead(val by: Set<String>, val computed: Boolean, val givenUp: Boolean) {
    fun isOnly(property: String?): Boolean = by == setOf(property) && !computed && !givenUp
}

/** How the class of the object [schema] reads each name of one ([JsonReading]), a [recorded] one it says nothing of as itself. */
private class ObjectReads(schema: Map<String, Any?>, private val defs: Map<String, Any?>, recorded: Set<String>) {
    val properties = objectProperties(schema, defs)
    val required = objectRequired(schema, defs)
    private val parts = SchemaShapes.parts(schema, defs)

    /** The class's own part: an unwrapped member's class gives up names for itself alone. */
    private val own = parts.firstOrNull { TYPE in it } ?: schema

    private val aliases = JsonReading.aliases(schema, defs)

    val type = own[CLASS_KEYWORD] ?: "the object"
    val givenUp = JsonReading.namesOf(own[JsonReading.GIVEN_UP].takeUnless { JsonReading.wraps(schema, defs) })
    val aliased = aliases.map { it.first }.toSet()
    val gone = recorded - properties.keys - aliased - givenUp
    val names = properties.keys + aliased + givenUp + gone
    val closed = additionalPropertiesOf(schema, defs) == false
    val readsAnyName = JsonReading.readsAnyName(schema, defs)
    val plain = closed && parts.none { JsonReading.READER in it } && !hasUnwrappedMember(schema, defs)

    fun of(name: String): NameRead {
        val computed = name in properties && isReadOnly(properties[name], defs)
        val own = setOf(name).filter { it in gone || it in properties && !computed }
        return NameRead(own.toSet() + aliases.filter { it.first == name }.map { it.second }, computed, name in givenUp)
    }

    /** The one other name [property] is read from; null for none or several. */
    fun aliasOf(property: String?): String? = aliases.singleOrNull { it.second == property }?.first

    fun isTypeId(name: String): Boolean = TombstoneAlternatives.isTypeId(properties[name])
}

/** An object as it was read, [was], and as it is [now], by [event]'s rule. */
private class ObjectPair(private val event: EventRead, private val was: ObjectReads, private val now: ObjectReads) {
    private val plain = event.plain && was.plain && now.plain

    /** The names to ask of: one no record holds is a field added, which a plain class may. */
    val names = when {
        event.past -> was.names
        plain -> was.names + now.aliased
        else -> was.names + now.names
    }

    /** The stored names taken as read as they were, which the baseline does not say ([isUntold]). */
    val assumed = names.filter { it in was.names && isUntold(it) }

    /** The new property of a class read plainly that takes [name] over, and nothing else; null for none. */
    fun heirOf(name: String): String? = now.of(name).by.singleOrNull()?.takeIf { heir ->
        plain && was.of(name).isOnly(name) && heir !in was.names && now.of(name).isOnly(heir) && now.of(heir).isOnly(heir) &&
            now.aliasOf(heir) == name && (heir !in now.required || name in was.required)
    }

    /** Whether nothing reads [name] any more and nothing may: it is given up, or nothing ever read it. */
    fun isOver(name: String): Boolean {
        val before = was.of(name)
        val unread = before.by.isEmpty() && !before.givenUp || was.isTypeId(name)
        return now.of(name).by.isEmpty() && (unread || now.of(name).givenUp && before.by.all { it == name })
    }

    /** Whether [name] is read as it was, or is a former name that nothing is stored under. */
    fun isKept(name: String): Boolean = isUntold(name) ||
        was.of(name) == now.of(name) && (plain || name !in was.gone) ||
        name !in was.names && was.closed && now.of(name).by.let { name !in it && now.of(name).isOnly(it.singleOrNull()) }

    /**
     * Whether the baseline does not say that [name] is a former name of properties it had, all that is told of it, the
     * property of that name, being as it was. What an older record holds there is read as before this build.
     */
    private fun isUntold(name: String): Boolean {
        val (before, after) = was.properties.keys to now.properties.keys
        val former = now.of(name).by - name
        return event.untold && former.isNotEmpty() && former.none { it in after - before } &&
            (name in before) == (name in after) && was.of(name).computed == now.of(name).computed
    }

    /** Tells that [name] is taken as read as it was, at [path]. */
    fun assumption(path: String, name: String): ManifestChange {
        val former = (now.of(name).by - name).joinToString("' and '")
        val text = "$ASSUMED_FORMER '$former' of ${now.type} was read from already (@JsonAlias), which this baseline does " +
            "not say. If this build adds the alias, a record that holds both is read otherwise from now on: raise the " +
            "event's @Revision, with its @Upgrade from revision ${event.revision}"
        return ManifestChange(ChangeKind.ADDITIVE, path, text)
    }

    /** Why [name] may not be read as it is now, at [path]. */
    fun refusal(path: String, name: String): ManifestChange {
        val after = now.of(name)
        return when {
            after.by.isEmpty() && !after.givenUp && was.of(name).by.all { it == name } ->
                event.refusal(
                    path,
                    "records hold '$name', which ${now.type} ${if (now.readsAnyName) AMONG_OTHERS else LOST}",
                    ", or name \"$name\" $GIVE_UP",
                )
            !plain && after.isOnly(name) -> event.refusal(path, "field added to ${now.type}, which $NOT_PLAIN")
            else -> event.refusal(path, "'$name' of ${now.type} $RULE")
        }
    }
}

/**
 * Refuses what [EventRead] does not let pass of the names of an object. The properties of [new] to compare no further:
 * one that takes another over, and those read by nothing now or refused; none where no event is compared.
 */
internal fun Comparison.compareReads(path: String, old: Map<String, Any?>, new: Map<String, Any?>): Set<String> {
    val event = event?.takeIf { isObject(old, schemas.baselineDefs) && isObject(new, schemas.currentDefs) }
        ?: return emptySet()
    val was = ObjectReads(old, schemas.baselineDefs, event.recorded[path].orEmpty())
    val now = ObjectReads(new, schemas.currentDefs, emptySet())
    // An earlier baseline does not say whether an open class reads what it is open for.
    val lost = if (was.readsAnyName && !event.untold) !now.readsAnyName else now.closed && !was.closed
    if (lost) {
        val reason = "records may hold names beside the properties of ${now.type}, whose values are lost without a word"
        changes += event.refusal("$path{}", reason)
    }
    val pair = ObjectPair(event, was, now)
    pair.assumed.forEach { changes += pair.assumption("$path.$it", it) }
    val changed = pair.names.filterNot(pair::isKept)
    val heirs = changed.mapNotNull { name -> pair.heirOf(name)?.let { name to it } }.toMap()
        .filter { (name, heir) ->
            val taking = now.properties[heir]
            // What the baseline recorded is compared by the schema it had then ([EventTombstones.check]).
            if (name in was.gone) {
                !readApart(taking, schemas.currentDefs)
            } else {
                isTaken("$path.$heir", was.properties[name], taking)
            }
        }
    val refused = changed.filterNot { it in heirs || pair.isOver(it) }
    refused.forEach { changes += pair.refusal("$path.$it", it) }
    val settled = refused + was.names.filter(pair::isOver)
    return settled.toSet().intersect(now.properties.keys) + heirs.values
}

/**
 * Whether a value stored as [old] is one of [new], at [path], and nothing in it is read otherwise, which is told there;
 * for a [EventRead.past] one, whose type may have grown since, what no longer reads is told alone.
 */
private fun Comparison.isTaken(path: String, old: Any?, new: Any?): Boolean {
    val taken = schemas.Comparison(direction, commandBody, comparing.toMutableSet(), event = event)
    taken.compare(path, old, new, null)
    val past = event?.past == true
    val (told, others) = taken.changes.partition { it.pinned || ASSUMED_FORMER in it.description }
    changes += if (past) taken.changes else told
    return past || others.isEmpty() && told.none { it.pinned } &&
        readApart(old, schemas.baselineDefs) == readApart(new, schemas.currentDefs)
}

/** The rule for a value and all it holds: nothing may be added below a reader of its own, on either side. */
internal fun Comparison.eventWithin(old: Any?, new: Any?): EventRead? {
    val apart = readApart(old, schemas.baselineDefs) || readApart(new, schemas.currentDefs)
    return event?.let { it.copy(plain = it.plain && !apart) }
}

internal fun isObject(schema: Map<String, Any?>, defs: Map<String, Any?>): Boolean =
    ownOrObjectTypes(schema, defs)?.contains(OBJECT) == true

/** Whether [schema] may hold an object whose names it does not say: a tree, an untyped value, a map, or a union. */
internal fun holdsAnyObject(schema: Map<String, Any?>, defs: Map<String, Any?>): Boolean =
    SchemaCompatibility.ALTERNATIVES.any { it in schema } ||
        SchemaShapes.admitsObject(schema, defs) && SchemaShapes.ENUM !in schema && SchemaShapes.CONST !in schema &&
        additionalPropertiesOf(schema, defs) != false && SchemaShapes.parts(schema, defs).none { CLASS_KEYWORD in it }

private fun readApart(schema: Any?, defs: Map<String, Any?>): Boolean =
    schema is Map<*, *> && SchemaShapes.parts(schema, defs).any { it[JsonReading.READER] == JsonReading.OWN }

/** The mark of a stored name that a baseline does not say is a former one: [BaselineGate] warns of each it records. */
internal const val ASSUMED_FORMER = "taken for a name that"

private const val LOST = "neither reads nor names as given up, so its value is lost without a word"
private const val AMONG_OTHERS = "reads among any other names now (an any-setter), no longer as the property it was"
private const val GIVE_UP = "in @JsonIgnoreProperties on that class to give the value up (with allowGetters = true where " +
    "the class computes it now), or list it as the @JsonAlias of the one new property of the same type"
private const val NOT_PLAIN = "Jackson does not read plainly (a @JsonUnwrapped member, @JsonIncludeProperties, an " +
    "any-setter, or a reader or converter of its own), so an older node leaves its value out without a word"
private const val RULE = "is not read as it was: at one revision a stored name is read as before, given up by name, or " +
    "taken over by one new property of the same type (@JsonAlias)"
