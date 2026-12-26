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
import me.ahoo.wow.manifest.tools.ChangeKind
import me.ahoo.wow.manifest.tools.Changes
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
 * Who holds the values a class reads, as a refusal says it: [who] and the verb ([hold]), when a name is read as it was
 * ([rule]), and what to do for any other shape ([wayOut]). Whether a field [added][judgesAdded] to a class Jackson does not
 * read plainly is refused is asked of an event alone: a field added to a scheduled command carries a rollout notice
 * instead ([TIMERS_LEAVE_OUT], #10339).
 */
internal data class HeldBy(
    val who: String,
    val hold: String,
    val rule: String,
    val wayOut: String,
    val judgesAdded: Boolean,
) {
    companion object {
        /** The records of an event at its [revision], from which a new one upgrades them. */
        fun records(revision: Int) = HeldBy(
            who = "records",
            hold = "hold",
            rule = "is not read as it was: at one revision $RULE",
            wayOut = "Raise the event's @Revision, with its @Upgrade from revision $revision",
            judgesAdded = true,
        )

        /** The [timers] that store a command's body (`pending timers holding shop.cart.AddItem`), which nothing upgrades. */
        fun timers(timers: String) = HeldBy(
            who = timers,
            hold = "store",
            rule = "is not read as it was, though $timers may store it: $RULE",
            wayOut = "Keep the command as it was and add a new command for the new shape",
            judgesAdded = false,
        )
    }
}

/**
 * What an event reads is fixed at its revision (#10338, #10399), and what a command that timers hold reads, for good. Of an
 * object that is stored ([held]), this passes, and anything else is refused, whether or not every value would still read:
 * - a stored name is read by the property that read it;
 * - its class gives it up by name (`@JsonIgnoreProperties`) from the property of that name, and never reads it again;
 * - one new property of the same type takes it over (`@JsonAlias`), in a class Jackson reads plainly;
 * - a field is added to such a class: one with no unwrapped member, no other names (an any-setter), and no
 *   [JsonReading.READER]. From any other a node of the release before may leave the field out without knowing. A field
 *   added to a command is not judged ([HeldBy.judgesAdded]).
 *
 * [recorded] are the names the baseline keeps of releases before it, by the path of their object ([EventTombstones]);
 * [plain] is false below a reader of its own. [untold] is a baseline of before [JsonReading.SINCE], which does not say how
 * a class is read: a former name of a property it had is taken as one it had, and told ([ASSUMED_FORMER]). [past] is no
 * baseline but a value as it was when its name was lost, beside the property that takes it over: only a name that is
 * lost since is asked for.
 */
internal data class EventRead(
    val held: HeldBy,
    val recorded: Map<String, Set<String>> = emptyMap(),
    val untold: Boolean = false,
    val plain: Boolean = true,
    val past: Boolean = false,
) {
    /** The refusal at [path] of what does not pass, for [reason]; [orElse] a way out beside [HeldBy.wayOut]. */
    fun refusal(path: String, reason: String, orElse: String = ""): ManifestChange =
        ManifestChange(ChangeKind.UNREADABLE, path, "$reason. ${held.wayOut}$orElse", pinned = true)
}

/**
 * The names of [lost], the fields a stored body lost before the [baseline]'s schema, that a value read by [current] may
 * hold, by the path below [schemaPath] that the comparison reports their object at. None for what nothing ever read (a
 * computed property and what it holds, a type id), nor for what a value of any names holds, which reads it still unless
 * its class computes it or reads it as a former name, nor for the fields of a subtype removed whole, whose loss the
 * comparison refused itself. A baseline [untold] does not say that a computed property was no field before, so one is
 * asked for by its own name for a field recorded below it.
 */
internal fun SchemaCompatibility.recordedNames(
    schemaPath: String,
    baseline: String,
    current: String,
    lost: LostFields,
    untold: Boolean,
): Map<String, Set<String>> {
    val readAs = OwnPathKeys.read(lost.fields, lost.defs, baseline, baselineDefs, current, currentDefs)
    val body = LiveBody(current, currentDefs)
    val names = linkedMapOf<String, Set<String>>()
    val stored = storedOf(lost, LiveBody(baseline, baselineDefs).computed.takeUnless { untold })
    stored.map { TombstoneAlternatives.placed(body.unfolded(readAs[it] ?: it)) }.forEach { field ->
        body.objects.forEach { holder ->
            body.asked(field, holder, untold)?.let { name ->
                val at = if (holder.at.isEmpty() || holder.at[0] in "[{") holder.at else ".${holder.at}"
                names.merge(schemaPath + at, setOf(name), Set<String>::plus)
            }
        }
    }
    return names
}

/** The rule for the body [old], now [new], whose values are [held], with those of the fields it [lost] before. */
internal fun Changes.reads(path: String, old: String, new: String, lost: LostFields?, held: HeldBy): EventRead =
    EventRead(held, lost?.let { schemas.recordedNames(path, old, new, it, untold) }.orEmpty(), untold)

/**
 * The name a recorded [field] is asked for by of the object at [holder]; null where it is not, or of an object within,
 * which one that is computed is not over a baseline [untold]: nothing is asked of below it.
 */
private fun LiveBody.asked(field: TombstoneAlternatives.Placed, holder: LiveBody.Place, untold: Boolean): String? {
    val held = holder.names ?: return null
    val name = field.within(holder.place, holder.lone) ?: return null
    if (untold) holder.computed.firstOrNull { name.isUnder(it) }?.let { return it }
    // A longer path than a name: a deeper object's field, one of an object that is gone, or a name with a dot.
    val first = name.substringBefore('.').substringBefore('[').substringBefore('{')
    if (holder.open && name !in held && first !in held) return null
    val inside = EventTombstones.join(holder.place.stored, first)
    val within = first != name && objects.any { it.place.stored.isUnder(inside) && it.isIn(holder) }
    return (if (name in held || first in held) name else first).takeUnless { within }
}

/**
 * The keys of [lost] whose values were read: no type id, nor computed, nor below a property that is, or is [computed],
 * which is null where the baseline does not say that it always was.
 */
private fun storedOf(lost: LostFields, computed: Set<String>?): List<String> {
    val (unread, read) = lost.fields.keys.partition { isReadOnly(lost.fields[it], lost.defs) }
    val never = computed?.plus(unread).orEmpty()
    return read.filterNot { key ->
        TombstoneAlternatives.isTypeId(lost.fields[key]) || never.any { key != it && key.isUnder(it) }
    }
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

    private val live: List<Pair<String, String>> = JsonReading.reads(schema, defs)

    val type = own[CLASS_KEYWORD] ?: "the object"
    val givenUp = JsonReading.namesOf(own[JsonReading.GIVEN_UP].takeUnless { JsonReading.wraps(schema, defs) })
    val aliased = live.filter { (name, property) -> name != property }.map { it.first }.toSet()
    val gone = recorded - live.map { it.first } - givenUp
    private val reads = live + gone.map { it to it }
    val names = properties.keys + aliased + givenUp + gone
    val closed = additionalPropertiesOf(schema, defs) == false
    val readsAnyName = JsonReading.readsAnyName(schema, defs)
    val plain = closed && parts.none { JsonReading.READER in it } && !hasUnwrappedMember(schema, defs)

    fun of(name: String): NameRead {
        val by = reads.filter { it.first == name }.map { it.second }.toSet()
        return NameRead(by, computed = name in properties && name to name !in live, givenUp = name in givenUp)
    }

    /** The one other name [property] is read from; null for none or several. */
    fun aliasOf(property: String?): String? = live.singleOrNull { it.second == property && it.first != property }?.first

    fun isTypeId(name: String): Boolean = TombstoneAlternatives.isTypeId(properties[name])
}

/** An object as it was read, [was], and as it is [now], by [event]'s rule. */
private class ObjectPair(private val event: EventRead, private val was: ObjectReads, private val now: ObjectReads) {
    private val plain = event.plain && was.plain && now.plain

    /** The names to ask of: one nothing stored holds is a field added, which a plain class may, and a command's any. */
    val names = when {
        event.past -> was.names
        plain -> was.names + now.aliased
        event.held.judgesAdded -> was.names + now.names
        else -> was.names + now.names.filterNot { now.of(it).isOnly(it) }
    }

    /** The stored names taken as read as they were, which the baseline does not say ([isUntold]). */
    val assumed = names.filter { it in was.names && isUntold(it) }

    /** The new property of a class read plainly that takes [name] over, and nothing else; null for none. */
    fun heirOf(name: String): String? = now.of(name).by.singleOrNull()?.takeIf { heir ->
        plain && was.of(name).isOnly(name) && heir !in was.names && now.of(name).isOnly(heir) && now.of(heir).isOnly(heir) &&
            now.aliasOf(heir) == name && (heir !in now.required || name in was.required)
    }

    /** Whether nothing reads [name] any more and nothing may: it is given up, or nothing ever read it, an any-setter neither. */
    fun isOver(name: String): Boolean {
        val before = was.of(name)
        val among = was.readsAnyName && now.readsAnyName && !before.computed
        val unread = before.by.isEmpty() && !before.givenUp && !among || was.isTypeId(name)
        return now.of(name).by.isEmpty() && (unread || now.of(name).givenUp && before.by.all { it == name })
    }

    /** Whether [name] is read as it was, or is a former name that nothing is stored under. */
    fun isKept(name: String): Boolean = isUntold(name) ||
        was.of(name) == now.of(name) && (plain || !event.held.judgesAdded || name !in was.gone) ||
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
            "not say. If this build adds the alias, what is stored under both is read otherwise from now on: " +
            event.held.wayOut.replaceFirstChar { it.lowercase() }
        return ManifestChange(ChangeKind.ADDITIVE, path, text)
    }

    /** Why [name] may not be read as it is now, at [path]. */
    fun refusal(path: String, name: String): ManifestChange {
        val after = now.of(name)
        val computed = was.of(name).computed
        val held = event.held
        return when {
            after.by.isEmpty() && !after.givenUp && was.of(name).by.all { it == name } ->
                event.refusal(
                    path,
                    "${held.who} ${if (was.of(name).by.isEmpty()) "may " else ""}${held.hold} '$name', which ${now.type} " +
                        (if (now.readsAnyName && !after.computed) AMONG_OTHERS else LOST) +
                        if (computed && event.untold) ", unless ${was.type} always computed it: $NEVER_READ" else "",
                    ", or name \"$name\" $GIVE_UP" + if (computed) "" else TAKE_OVER,
                )
            held.judgesAdded && !plain && after.isOnly(name) ->
                event.refusal(path, "field added to ${now.type}, which $NOT_PLAIN")
            else -> event.refusal(path, "'$name' of ${now.type} ${held.rule}")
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
        val holds = "${event.held.who} may ${event.held.hold}"
        val reason = "$holds names beside the properties of ${now.type}, whose values are lost without a word"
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
                !readsApart(taking, schemas.currentDefs)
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
    val (told, others) = taken.changes.partition { it.pinned || it.isWarned }
    changes += if (past) taken.changes else told
    return past || others.isEmpty() && told.none { it.pinned } &&
        readsApart(old, schemas.baselineDefs) == readsApart(new, schemas.currentDefs)
}

/** The rule for a value and all it holds: below a reader of its own, on either side. */
internal fun Comparison.eventWithin(old: Any?, new: Any?): EventRead? = event?.let {
    it.copy(plain = it.plain && !readsApart(old, schemas.baselineDefs) && !readsApart(new, schemas.currentDefs))
}

internal fun isObject(schema: Map<String, Any?>, defs: Map<String, Any?>): Boolean =
    ownOrObjectTypes(schema, defs)?.contains(OBJECT) == true

/** Whether [schema] may hold an object whose names it does not say: a tree, an untyped value, a map, or a union. */
internal fun holdsAnyObject(schema: Map<String, Any?>, defs: Map<String, Any?>): Boolean =
    SchemaCompatibility.ALTERNATIVES.any { it in schema } ||
        SchemaShapes.admitsObject(schema, defs) && SchemaShapes.ENUM !in schema && SchemaShapes.CONST !in schema &&
        additionalPropertiesOf(schema, defs) != false && SchemaShapes.parts(schema, defs).none { CLASS_KEYWORD in it }

/** Whether the value of [schema], and all it holds, is read in Jackson's place, or as the property holding it says. */
private fun readsApart(schema: Any?, defs: Map<String, Any?>): Boolean =
    schema is Map<*, *> && SchemaShapes.parts(schema, defs).any { it[JsonReading.READER] == JsonReading.OWN }

/** The mark of a stored name that a baseline does not say is a former one ([isWarned]). */
private const val ASSUMED_FORMER = "taken for a name that"

/** Whether [BaselineGate] warns of this change when it records it or fails a stale baseline, whatever kind it is. */
internal val ManifestChange.isWarned: Boolean
    get() = SNAPSHOTS_STAY in description || ASSUMED_FORMER in description ||
        DERIVED_NAME_CHANGED in description || TIMERS_LEAVE_OUT in description

private const val LOST = "neither reads nor names as given up, so its value is lost without a word"
private const val AMONG_OTHERS = "reads among any other names now (an any-setter), no longer as the property it was"
private const val NEVER_READ = "then nothing is lost, and giving the name up changes nothing"
private const val GIVE_UP = "in @JsonIgnoreProperties on that class to give the value up (with allowGetters = true where " +
    "the class computes it now)"
private const val TAKE_OVER = ", or list it as the @JsonAlias of the one new property of the same type"
private const val NOT_PLAIN = "Jackson does not read plainly (a @JsonUnwrapped member, @JsonIncludeProperties, " +
    "@JsonAppend, an any-setter, a reader or converter of its own, or names in @JsonIgnoreProperties on the property that " +
    "holds it), so an older node may leave its value out without a word"
private const val RULE = "a stored name is read as before, given up by name (@JsonIgnoreProperties), or taken over by " +
    "one new property of the same type (@JsonAlias)"
