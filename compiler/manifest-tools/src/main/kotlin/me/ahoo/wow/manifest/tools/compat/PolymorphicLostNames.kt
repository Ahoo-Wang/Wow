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
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility.Comparison
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.resolve

/**
 * Tracks removed, carried and returning subtypes of a union in [Comparison.lostNames] (#10491).
 */
internal fun Comparison.compareSubtypeLoss(
    path: String,
    keyword: String,
    old: Map<String, Any?>,
    new: Map<String, Any?>,
    unmatchedOld: List<Int> = emptyList(),
) {
    val event = event ?: return
    // Two nullable types of one subtype whose type id neither says are carried as [comparePolymorphicTransitions] does.
    if (!comparesByTypeId(old, new) && unwrapLoneAlternative(old, schemas.baselineDefs) != null &&
        unwrapLoneAlternative(new, schemas.currentDefs) != null
    ) {
        return
    }
    val newBase = unionKey(new, schemas.currentDefs, path, baselineSide = false)
    val (before, after) = SubtypeIds.paired(old, schemas.baselineDefs, new, schemas.currentDefs)
    val priorSubtypes = mergedPriorSubtypes(old, path, event)
    val beforeById = before.mapNotNull { sub -> sub.id?.let { it to sub } }.toMap()
    val afterById = after.mapNotNull { sub -> sub.id?.let { it to sub } }.toMap()

    // If the union's type id can no longer be told while non-null alternatives remain, do not mark live subtypes
    // removed; carry prior lostNames.subtypes untouched so they stay guarded when the type id is clear again.
    if (afterById.isEmpty() && hasNonNullAlternative(new, keyword, schemas.currentDefs)) {
        if (newBase != null) priorSubtypes.forEach { (id, names) -> lostNames.addSubtype(newBase, id, names) }
        if (beforeById.isEmpty()) {
            val oldAlts = SchemaShapes.requireList(old, keyword).orEmpty()
            refuseUnidentifiedRemovals(path, keyword, event, oldAlts, unmatchedOld)
        }
        return
    }
    beforeById.forEach { (id, removed) ->
        if (id !in afterById) recordRemovedSubtype(path, event, id, removed, newBase)
    }
    carryOrCheckPriorSubtypes(path, keyword, event, priorSubtypes, afterById, newBase)
}

private fun hasNonNullAlternative(schema: Map<String, Any?>, keyword: String, defs: Map<String, Any?>): Boolean =
    SchemaShapes.requireList(schema, keyword).orEmpty().any {
        SchemaShapes.types(resolve(it, defs)) != setOf(SchemaShapes.NULL)
    }

internal fun Comparison.carryOrCheckPriorSubtypes(
    path: String,
    keyword: String,
    event: EventRead,
    priorSubtypes: Map<String, Set<String>>,
    afterById: Map<String, SubtypeIds.Subtype>,
    newBase: String?,
) {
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
                newBase,
            )
        }
    }
}

private fun Comparison.refuseUnidentifiedRemovals(
    path: String,
    keyword: String,
    event: EventRead,
    oldAlts: List<*>,
    unmatchedOld: List<Int>,
) {
    unmatchedOld.forEach { index ->
        val at = "$path.$keyword[$index]"
        val wasUnreadable = changes.any { it.path == at && it.kind == ChangeKind.UNREADABLE }
        if (!wasUnreadable) return@forEach
        val alt = resolve(oldAlts.getOrNull(index), schemas.baselineDefs)
        if (isObject(alt, schemas.baselineDefs) && ObjectReads(alt, schemas.baselineDefs).names.isNotEmpty()) {
            changes += event.refusal(
                at,
                "cannot keep lost names of removed alternative because the union's type id cannot be told",
                pinned = false,
            )
        }
    }
}

internal fun Comparison.recordRemovedSubtype(
    path: String,
    event: EventRead,
    id: String,
    removed: SubtypeIds.Subtype,
    newBase: String?,
) {
    ObjectReads(resolve(removed.body, schemas.baselineDefs), schemas.baselineDefs).className?.let {
        lostNames.markClassUsed(it)
    }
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
        "was in previously removed subtype '$id' and ",
    )
    if (remaining.isEmpty()) return
    val targetClass = nowReads.className
    if (targetClass != null) {
        lostNames.addClass(targetClass, remaining)
    } else if (newBase != null) {
        lostNames.addSubtype(newBase, id, remaining)
    }
}

internal fun Comparison.checkIncomingLostNames(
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
 * Whether [old] and [new] compare as two unions of which one says where its type id is (`x-wow-type-id`, #10484).
 * [compareSubtypeLoss] then tells the subtypes of both, of a type of one subtype too, and leaves no transition between
 * them.
 */
internal fun comparesByTypeId(old: Map<String, Any?>, new: Map<String, Any?>): Boolean =
    listOf(old, new).all { side -> SchemaCompatibility.ALTERNATIVES.any { it in side } } &&
        (SubtypeIds.declaresUnion(old) || SubtypeIds.declaresUnion(new))

/**
 * Unwraps `anyOf`/`oneOf` of one non-null alternative (with only annotations beside it): one beside `null`, or one
 * alone in a union that says where its type id is, as a type of one subtype is written (#10484).
 */
internal fun unwrapLoneAlternative(schema: Map<String, Any?>, defs: Map<String, Any?>): Map<String, Any?>? {
    val keyword = SchemaCompatibility.ALTERNATIVES.singleOrNull { it in schema } ?: return null
    if (!schema.keys.all { it == keyword || SchemaShapes.annotates(it) }) return null
    val alts = SchemaShapes.requireList(schema, keyword) ?: return null
    val nonNull = alts.filterNot { SchemaShapes.types(resolve(it, defs)) == setOf(SchemaShapes.NULL) }
    if (nonNull.size != 1 || alts.size == 1 && !SubtypeIds.declaresUnion(schema)) return null
    return resolve(nonNull.single(), defs)
}

internal fun Comparison.mergedPriorSubtypes(
    schema: Map<String, Any?>,
    path: String,
    event: EventRead,
): Map<String, Set<String>> {
    val merged = linkedMapOf<String, MutableSet<String>>()
    priorSubtypeEntries(schema, path, event).forEach { (_, byId) ->
        byId.forEach { (id, names) -> merged.getOrPut(id) { linkedSetOf() } += names }
    }
    return merged
}

/** All candidate `lostNames.subtypes` keys for [schema] on the baseline side (own class and enclosing property path). */
internal fun Comparison.priorSubtypeEntries(
    schema: Map<String, Any?>,
    path: String,
    event: EventRead,
): List<Pair<String, Map<String, Set<String>>>> {
    val keys = listOfNotNull(
        baseClassOf(schema, schemas.baselineDefs),
        enclosingOwner.keyFor(path, baselineSide = true),
    ).distinct()
    return keys.mapNotNull { key ->
        lostNames.markSubtypeUsed(key)
        event.lost.subtypesOf(key).takeIf { it.isNotEmpty() }?.let { key to it }
    }
}

internal fun Comparison.recordClassOrRefuse(
    path: String,
    event: EventRead,
    className: String?,
    names: Collection<String>,
) {
    if (names.isEmpty()) return
    if (className != null) {
        lostNames.addClass(className, names)
    } else {
        names.forEach { name ->
            changes += event.refusal(
                "$path.$name",
                "cannot keep lost name '$name' because the schema has no $CLASS_KEYWORD",
            )
        }
    }
}

/** Key for [LostNames.subtypes] on a union: its own `x-wow-class`, else `<enclosing class>#<relative path>`. */
internal fun Comparison.unionKey(
    schema: Map<String, Any?>,
    defs: Map<String, Any?>,
    path: String,
    baselineSide: Boolean,
): String? = baseClassOf(schema, defs) ?: enclosingOwner.keyFor(path, baselineSide)
