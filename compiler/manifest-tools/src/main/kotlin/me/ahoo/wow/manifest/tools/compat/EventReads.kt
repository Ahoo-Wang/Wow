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
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.objectProperties
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.objectRequired
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ownOrObjectTypes
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.resolve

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
 * [lost] holds the stored names no class in `$defs` names in `x-wow-given-up` ([LostNames], #10491); [plain] is false
 * below a reader of its own; [untold] is a baseline of before [JsonReading.SINCE], which does not say how a class is
 * read: a former name of a property it had is taken as one it had, and told ([ASSUMED_FORMER]).
 */
internal data class EventRead(
    val held: HeldBy,
    val lost: LostNames = LostNames.EMPTY,
    val untold: Boolean = false,
    val plain: Boolean = true,
) {
    /** The refusal at [path] of what does not pass, for [reason]; [orElse] a way out beside [HeldBy.wayOut]. */
    fun refusal(path: String, reason: String, orElse: String = "", pinned: Boolean = true): ManifestChange =
        ManifestChange(ChangeKind.UNREADABLE, path, "$reason. ${held.wayOut}$orElse", pinned = pinned)
}

/** The rule for a stored body whose values are [held], carrying any [LostNames] from the baseline. */
internal fun Changes.reads(held: HeldBy): EventRead = EventRead(held, lostNames, untold)

/** How an object reads a name: [by] which properties, whether its class computes it ([computed]), gives it up ([givenUp]), or lost it ([lost]). */
internal data class NameRead(
    val by: Set<String>,
    val computed: Boolean,
    val givenUp: Boolean,
    val lost: Boolean = false,
) {
    fun isOnly(property: String?): Boolean = by == setOf(property) && !computed && !givenUp && !lost
}

/** How the class of the object [schema] reads each name of one ([JsonReading]), plus any [recordedLost] names from [LostNames]. */
internal class ObjectReads(
    schema: Map<String, Any?>,
    private val defs: Map<String, Any?>,
    recordedLost: Set<String> = emptySet(),
) {
    val properties = objectProperties(schema, defs)
    val required = objectRequired(schema, defs)
    private val parts = SchemaShapes.parts(schema, defs)

    /** The class's own part: an unwrapped member's class gives up names for itself alone. */
    private val own = parts.firstOrNull { TYPE in it } ?: schema
    private val wrapped = JsonReading.wraps(schema, defs)

    private val live: List<Pair<String, String>> = JsonReading.reads(schema, defs)

    val className: String? = (own[CLASS_KEYWORD] as? String).takeUnless { wrapped }
    val type: String = className ?: "the object"
    val givenUp: Set<String> = JsonReading.namesOf(own[JsonReading.GIVEN_UP].takeUnless { wrapped })
    val aliased: Set<String> = live.filter { (name, property) -> name != property }.map { it.first }.toSet()
    val lost: Set<String> = (if (wrapped) emptySet() else recordedLost) - properties.keys - aliased - givenUp
    val names: Set<String> = properties.keys + aliased + givenUp + lost
    val closed: Boolean = additionalPropertiesOf(schema, defs) == false
    val readsAnyName: Boolean = JsonReading.readsAnyName(schema, defs)
    val plain: Boolean = closed && parts.none { JsonReading.READER in it } && !hasUnwrappedMember(schema, defs)

    fun of(name: String): NameRead {
        val by = live.filter { it.first == name }.map { it.second }.toSet()
        return NameRead(
            by = by,
            computed = name in properties && name to name !in live,
            givenUp = name in givenUp,
            lost = name in lost,
        )
    }

    /** The one other name [property] is read from; null for none or several. */
    fun aliasOf(property: String?): String? = live.singleOrNull { it.second == property && it.first != property }?.first

    fun isTypeId(name: String): Boolean = SubtypeIds.isTypeId(properties[name])
}

/** An object as it was read, [was], and as it is [now], by [event]'s rule. */
private class ObjectPair(private val event: EventRead, private val was: ObjectReads, private val now: ObjectReads) {
    private val plain = event.plain && was.plain && now.plain

    /** The names to ask of: one nothing stored holds is a field added, which a plain class may, and a command's any. */
    val names = when {
        plain -> was.names + now.aliased
        event.held.judgesAdded -> was.names + now.names
        else -> was.names + now.names.filterNot { now.of(it).isOnly(it) }
    }

    /** The stored names taken as read as they were, which the baseline does not say ([isUntold]). */
    val assumed = names.filter { it in was.names && isUntold(it) }

    /** The new property of a class read plainly that takes [name] over, and nothing else; null for none. */
    fun heirOf(name: String): String? = now.of(name).by.singleOrNull()?.takeIf { heir ->
        plain && was.of(name).isOnly(name) && heir !in was.names && now.of(name).isOnly(heir) &&
            now.of(heir).isOnly(heir) && now.aliasOf(heir) == name && (heir !in now.required || name in was.required)
    }

    /** Whether nothing reads [name] any more and nothing may: it is given up, or nothing ever read it, an any-setter neither. */
    fun isOver(name: String): Boolean {
        val before = was.of(name)
        val among = was.readsAnyName && now.readsAnyName && !before.computed && !before.lost
        val unread = before.by.isEmpty() && !before.givenUp && !among || was.isTypeId(name)
        return now.of(name).by.isEmpty() && (unread || now.of(name).givenUp && before.by.all { it == name })
    }

    /** Whether [name] is read as it was, or is a former name that nothing is stored under. */
    fun isKept(name: String): Boolean = isUntold(name) ||
        was.of(name) == now.of(name) ||
        name !in was.names && was.closed && now.of(name).by.let { name !in it && now.of(name).isOnly(it.singleOrNull()) }

    /**
     * Whether the baseline does not say that [name] is a former name of properties it had, all that is told of it, the
     * property of that name, being as it was. What an older record holds there is read as before this build.
     */
    private fun isUntold(name: String): Boolean {
        if (was.of(name).lost) return false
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
        val before = was.of(name)
        val after = now.of(name)
        val held = event.held
        return when {
            before.lost ->
                event.refusal(path, "'$name' of ${now.type} ${held.rule}")
            after.by.isEmpty() && !after.givenUp && before.by.all { it == name } ->
                event.refusal(
                    path,
                    "${held.who} ${if (before.by.isEmpty()) "may " else ""}${held.hold} '$name', which ${now.type} " +
                        (if (now.readsAnyName && !after.computed) AMONG_OTHERS else LOST),
                    ", or name \"$name\" $GIVE_UP" + if (before.computed) "" else TAKE_OVER,
                )
            held.judgesAdded && !plain && after.isOnly(name) ->
                event.refusal(path, "field added to ${now.type}, which $NOT_PLAIN")
            else -> event.refusal(path, "'$name' of ${now.type} ${held.rule}")
        }
    }
}

/**
 * Refuses what [EventRead] does not let pass of the names of an object, and collects into [Comparison.lostNames] any
 * unnamed stored names that remain absent from [new] (removed computed `readOnly` properties, removed type ids, and
 * previously recorded [LostNames.classes] entries). The properties of [new] to compare no further: one that takes
 * another over, and those read by nothing now or refused; none where no event is compared.
 */
internal fun Comparison.compareReads(path: String, old: Map<String, Any?>, new: Map<String, Any?>): Set<String> {
    val event = event?.takeIf { isObject(old, schemas.baselineDefs) && isObject(new, schemas.currentDefs) }
        ?: return emptySet()
    val oldReads = ObjectReads(old, schemas.baselineDefs)
    val was = ObjectReads(old, schemas.baselineDefs, oldReads.className?.let(event.lost::classesOf).orEmpty())
    val now = ObjectReads(new, schemas.currentDefs)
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
        .filter { (name, heir) -> isTaken("$path.$heir", name, heir, was.properties[name], now.properties[heir]) }
    val refused = changed.filterNot { it in heirs || pair.isOver(it) }
    refused.forEach { changes += pair.refusal("$path.$it", it) }
    collectLostNames(path, event, was, now)
    val settled = refused + was.names.filter { pair.isOver(it) && !(it in was.lost && now.of(it).computed) }
    return settled.toSet().intersect(now.properties.keys) + heirs.values
}

/** Collects removed computed properties, removed type ids, and still-absent prior lost names (#10491). */
private fun Comparison.collectLostNames(path: String, event: EventRead, was: ObjectReads, now: ObjectReads) {
    val newlyLost = was.properties.keys.filter { name ->
        (was.of(name).computed || was.isTypeId(name)) && name !in now.names
    }
    val kept = newlyLost + was.lost.filter { it !in now.names }
    if (kept.isEmpty()) return
    val target = now.className
    if (target != null) {
        lostNames.addClass(target, kept)
    } else {
        kept.forEach { name ->
            changes += event.refusal(
                "$path.$name",
                "cannot keep lost name '$name' because the schema has no $CLASS_KEYWORD",
            )
        }
    }
}

/**
 * Tracks removed, carried and returning subtypes of a union in [Comparison.lostNames] (#10491).
 */
internal fun Comparison.compareSubtypeLoss(
    path: String,
    keyword: String,
    old: Map<String, Any?>,
    new: Map<String, Any?>,
) {
    val event = event ?: return
    val oldBase = unionKey(old, schemas.baselineDefs, path, baselineSide = true)
    val newBase = unionKey(new, schemas.currentDefs, path, baselineSide = false)
    val (before, after) = SubtypeIds.paired(old, schemas.baselineDefs, new, schemas.currentDefs)
    val priorSubtypes = oldBase?.let(event.lost::subtypesOf).orEmpty()
    val beforeById = before.mapNotNull { sub -> sub.id?.let { it to sub } }.toMap()
    val afterById = after.mapNotNull { sub -> sub.id?.let { it to sub } }.toMap()

    // If the union's type id can no longer be told while non-null alternatives remain, do not mark live subtypes
    // removed; carry prior lostNames.subtypes untouched so they stay guarded when the type id is clear again.
    val newAlts = SchemaShapes.requireList(new, keyword).orEmpty()
    val hasNonNullNew = newAlts.any { SchemaShapes.types(resolve(it, schemas.currentDefs)) != setOf(SchemaShapes.NULL) }
    if (afterById.isEmpty() && hasNonNullNew) {
        if (newBase != null) priorSubtypes.forEach { (id, names) -> lostNames.addSubtype(newBase, id, names) }
        return
    }

    beforeById.forEach { (id, removed) ->
        if (id !in afterById) recordRemovedSubtype(path, event, id, removed, newBase)
    }
    priorSubtypes.forEach { (id, priorNames) ->
        val returning = afterById[id]
        if (returning == null) {
            if (newBase != null) lostNames.addSubtype(newBase, id, priorNames)
        } else {
            checkReturningSubtype(
                "$path.$keyword[${returning.at}]${returning.bodyPath}",
                event,
                id,
                priorNames,
                returning,
                newBase
            )
        }
    }
}

private fun Comparison.recordRemovedSubtype(
    path: String,
    event: EventRead,
    id: String,
    removed: SubtypeIds.Subtype,
    newBase: String?,
) {
    val fields = SubtypeIds.storedFieldNames(removed, schemas.baselineDefs, event.lost.classes)
    if (fields.isEmpty()) return
    if (newBase != null) {
        lostNames.addSubtype(newBase, id, fields)
    } else {
        changes += event.refusal(
            path,
            "cannot keep lost names of removed subtype '$id' because neither the union nor its enclosing object has " +
                "$CLASS_KEYWORD",
            pinned = false,
        )
    }
}

@Suppress("LongParameterList")
private fun Comparison.checkReturningSubtype(
    subtypePath: String,
    event: EventRead,
    id: String,
    priorNames: Set<String>,
    returning: SubtypeIds.Subtype,
    newBase: String?,
) {
    val nowReads = ObjectReads(resolve(returning.body, schemas.currentDefs), schemas.currentDefs)
    val remaining = checkIncomingLostNames(
        subtypePath,
        event,
        nowReads,
        priorNames,
        "was in previously removed subtype '$id' and "
    )
    if (remaining.isEmpty()) return
    val targetClass = nowReads.className
    if (targetClass != null) {
        lostNames.addClass(targetClass, remaining)
    } else if (newBase != null) {
        lostNames.addSubtype(newBase, id, remaining)
    }
}

private fun Comparison.checkIncomingLostNames(
    ownerPath: String,
    event: EventRead,
    nowReads: ObjectReads,
    incoming: Collection<String>,
    qualifier: String,
): List<String> {
    val remaining = mutableListOf<String>()
    incoming.forEach { name ->
        when {
            nowReads.of(name).by.isNotEmpty() -> {
                changes += event.refusal(
                    "$ownerPath.$name",
                    "'$name' of ${nowReads.type} $qualifier${event.held.rule}",
                    pinned = true,
                )
            }
            name !in nowReads.names -> remaining += name
        }
    }
    return remaining
}

/**
 * Carries or transitions [LostNames] when a schema does not go through two-sided union comparison (#10491).
 */
internal fun Comparison.comparePolymorphicTransitions(
    path: String,
    resolvedOld: Map<String, Any?>,
    resolvedNew: Map<String, Any?>,
) {
    val event = event ?: return
    val oldShape = polymorphicShape(resolvedOld, schemas.baselineDefs)
    val newShape = polymorphicShape(resolvedNew, schemas.currentDefs)
    when {
        !oldShape.isUnion && !newShape.isUnion && oldShape.isPolymorphic && newShape.isPolymorphic ->
            carryLoneSubtypes(path, event, resolvedOld, resolvedNew)
        oldShape.isPolymorphic && !newShape.isPolymorphic && isObject(resolvedNew, schemas.currentDefs) ->
            transitionPolymorphicToPlain(path, event, oldShape.isMultiUnion, resolvedOld, resolvedNew)
        !oldShape.isPolymorphic && newShape.isMultiUnion && isObject(resolvedOld, schemas.baselineDefs) ->
            transitionPlainToUnion(path, event, resolvedOld, resolvedNew)
    }
}

private data class PolymorphicShape(
    val isUnion: Boolean,
    val isMultiUnion: Boolean,
    val isPolymorphic: Boolean,
)

private fun polymorphicShape(schema: Map<String, Any?>, defs: Map<String, Any?>): PolymorphicShape {
    val isUnion = SchemaCompatibility.ALTERNATIVES.any { it in schema }
    val isMultiUnion = isUnion && SubtypeIds.of(schema, defs).count { it.id != null } >= 2
    val isPolymorphic = isMultiUnion || soleMember(schema) != null || (isUnion && baseClassOf(schema, defs) != null)
    return PolymorphicShape(isUnion, isMultiUnion, isPolymorphic)
}

private fun Comparison.carryLoneSubtypes(
    path: String,
    event: EventRead,
    resolvedOld: Map<String, Any?>,
    resolvedNew: Map<String, Any?>,
) {
    val oldBase = unionKey(resolvedOld, schemas.baselineDefs, path, baselineSide = true) ?: return
    val newBase = unionKey(resolvedNew, schemas.currentDefs, path, baselineSide = false) ?: return
    event.lost.subtypesOf(oldBase).forEach { (id, names) -> lostNames.addSubtype(newBase, id, names) }
}

private fun Comparison.transitionPolymorphicToPlain(
    path: String,
    event: EventRead,
    oldIsUnion: Boolean,
    resolvedOld: Map<String, Any?>,
    resolvedNew: Map<String, Any?>,
) {
    val nowReads = ObjectReads(resolvedNew, schemas.currentDefs)
    val oldBase = unionKey(resolvedOld, schemas.baselineDefs, path, baselineSide = true)
    val priorFromSubtypes = oldBase?.let(event.lost::subtypesOf)?.values?.flatten().orEmpty()
    val oldSubtypes = if (oldIsUnion) SubtypeIds.of(resolvedOld, schemas.baselineDefs) else emptyList()
    val typeIds = oldSubtypes.mapNotNull { it.typeIdProperty }
    val survivorLive = oldSubtypes.flatMapTo(linkedSetOf()) { sub ->
        val body = resolve(sub.body, schemas.baselineDefs)
        val bodyReads = ObjectReads(body, schemas.baselineDefs)
        if (nowReads.className == null || bodyReads.className != nowReads.className) return@flatMapTo emptySet()
        val own = SchemaShapes.parts(body, schemas.baselineDefs).firstOrNull { TYPE in it && CLASS_KEYWORD in it } ?: body
        val ownProps = (own[SchemaShapes.PROPERTIES] as? Map<*, *>)?.keys?.map { it.toString() }
            ?.filterNot(bodyReads::isTypeId).orEmpty()
        ownProps + bodyReads.aliased
    }
    val priorSubtypeRetired = oldSubtypes.flatMap { sub ->
        val bodyReads = ObjectReads(resolve(sub.body, schemas.baselineDefs), schemas.baselineDefs)
        bodyReads.givenUp + bodyReads.className?.let(event.lost::classesOf).orEmpty()
    }
    val mustStayLost = (priorFromSubtypes + typeIds + priorSubtypeRetired).toSet()
        .filterNot { it in survivorLive || (it in typeIds && nowReads.isTypeId(it)) }
    val keptMustStay = if (mustStayLost.isNotEmpty()) {
        checkIncomingLostNames(path, event, nowReads, mustStayLost, "was in a removed subtype and ")
    } else {
        emptyList()
    }
    val removedLive = oldSubtypes.flatMap { sub ->
        val bodyReads = ObjectReads(resolve(sub.body, schemas.baselineDefs), schemas.baselineDefs)
        if (nowReads.className != null && bodyReads.className == nowReads.className) {
            emptyList()
        } else {
            SubtypeIds.storedFieldNames(sub, schemas.baselineDefs, event.lost.classes)
                .filterNot { it in nowReads.names || it in mustStayLost }
        }
    }
    val allRemaining = (keptMustStay + removedLive).toSet()
    nowReads.className?.let { lostNames.addClass(it, allRemaining) }
}

private fun Comparison.transitionPlainToUnion(
    path: String,
    event: EventRead,
    resolvedOld: Map<String, Any?>,
    resolvedNew: Map<String, Any?>,
) {
    val oldReads = ObjectReads(resolvedOld, schemas.baselineDefs)
    val priorLost = oldReads.className?.let(event.lost::classesOf).orEmpty() + oldReads.givenUp
    if (priorLost.isEmpty()) return
    val keyword = SchemaCompatibility.ALTERNATIVES.first { it in resolvedNew }
    val subtypes = SubtypeIds.of(resolvedNew, schemas.currentDefs).filter { it.id != null }
    if (subtypes.isEmpty()) return
    val newBase = unionKey(resolvedNew, schemas.currentDefs, path, baselineSide = false)
    val targets = SubtypeIds.matchingSubtype(resolvedOld, schemas.baselineDefs, subtypes, schemas.currentDefs)
        ?.let(::listOf) ?: subtypes
    targets.forEach { target ->
        val nowReads = ObjectReads(resolve(target.body, schemas.currentDefs), schemas.currentDefs)
        val subtypePath = "$path.$keyword[${target.at}]${target.bodyPath}"
        val remaining = checkIncomingLostNames(subtypePath, event, nowReads, priorLost, "")
        if (remaining.isEmpty()) return@forEach
        val targetClass = nowReads.className
        if (targetClass != null) {
            lostNames.addClass(targetClass, remaining)
        } else if (newBase != null && target.id != null) {
            lostNames.addSubtype(newBase, target.id, remaining)
        }
    }
}

/** Records each side's nearest enclosing named object so property-level unions keep a stable key. */
internal fun Comparison.updateEnclosingOwner(path: String, old: Map<String, Any?>, new: Map<String, Any?>) {
    val oldClass = objectOwnerClass(old, schemas.baselineDefs)
    val newClass = objectOwnerClass(new, schemas.currentDefs)
    if (oldClass != null || newClass != null) {
        enclosingOwner = enclosingOwner.update(path, oldClass, newClass)
    }
}

/** Key for [LostNames.subtypes] on a union: its own `x-wow-class`, else `<enclosing class>#<relative path>`. */
private fun Comparison.unionKey(
    schema: Map<String, Any?>,
    defs: Map<String, Any?>,
    path: String,
    baselineSide: Boolean,
): String? = baseClassOf(schema, defs) ?: enclosingOwner.keyFor(path, baselineSide)

/** The polymorphic base class `x-wow-class` of [schema] (unwrapping a nullable one-subtype union if needed). */
private fun baseClassOf(schema: Map<String, Any?>, defs: Map<String, Any?>): String? {
    (schema[CLASS_KEYWORD] as? String)?.let { return it }
    val keyword = SchemaCompatibility.ALTERNATIVES.singleOrNull { it in schema } ?: return null
    val alternatives = SchemaShapes.requireList(schema, keyword) ?: return null
    val nonNull = alternatives.filterNot { SchemaShapes.types(resolve(it, defs)) == setOf(SchemaShapes.NULL) }
    val sole = nonNull.singleOrNull() ?: return null
    return resolve(sole, defs)[CLASS_KEYWORD] as? String
}

/**
 * Whether a value stored as [old] is one of [new], at [path], and nothing in it is read otherwise, which is told there.
 */
private fun Comparison.isTaken(
    path: String,
    oldName: String,
    newName: String,
    old: Any?,
    new: Any?,
): Boolean {
    val owner = enclosingOwner.withAlias(oldName, newName)
    val taken = schemas.Comparison(
        direction,
        commandBody,
        comparing.toMutableSet(),
        event = event,
        enclosingOwner = owner
    )
    taken.compare(path, old, new, null)
    val (told, others) = taken.changes.partition { it.pinned || it.isWarned }
    changes += told
    lostNames.merge(taken.lostNames)
    return others.isEmpty() && told.none { it.pinned } &&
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
    get() = namesRewrite || ASSUMED_FORMER in description ||
        DERIVED_NAME_CHANGED in description || TIMERS_LEAVE_OUT in description

private const val LOST = "neither reads nor names as given up, so its value is lost without a word"
private const val AMONG_OTHERS = "reads among any other names now (an any-setter), no longer as the property it was"
private const val GIVE_UP = "in @JsonIgnoreProperties on that class to give the value up (with allowGetters = true where " +
    "the class computes it now)"
private const val TAKE_OVER = ", or list it as the @JsonAlias of the one new property of the same type"
private const val NOT_PLAIN = "Jackson does not read plainly (a @JsonUnwrapped member, @JsonIncludeProperties, " +
    "@JsonAppend, an any-setter, a reader or converter of its own, or names in @JsonIgnoreProperties on the property that " +
    "holds it), so an older node may leave its value out without a word"
private const val RULE = "a stored name is read as before, given up by name (@JsonIgnoreProperties), or taken over by " +
    "one new property of the same type (@JsonAlias)"
