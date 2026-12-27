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
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.TYPE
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
    if (unwrapNullableAlternative(old, schemas.baselineDefs) != null &&
        unwrapNullableAlternative(new, schemas.currentDefs) != null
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

private fun Comparison.carryOrCheckPriorSubtypes(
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

private fun Comparison.recordRemovedSubtype(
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
        oldShape.isLonePolymorphic && newShape.isLonePolymorphic ->
            carryLoneSubtypes(path, event, resolvedOld, resolvedNew)
        oldShape.isMultiUnion && newShape.isLoneTyped ->
            transitionUnionToLoneTyped(path, event, resolvedOld, resolvedNew)
        oldShape.isPolymorphic && newShape.isPlainObject ->
            transitionPolymorphicToPlain(path, event, oldShape.isMultiUnion, resolvedOld, resolvedNew)
        oldShape.isExpandableObject && newShape.isMultiUnion ->
            transitionPlainToUnion(path, event, resolvedOld, resolvedNew)
    }
}

private data class PolymorphicShape(
    val isUnion: Boolean,
    val isMultiUnion: Boolean,
    val isSoleMember: Boolean,
    val isLoneTyped: Boolean,
    val isPolymorphic: Boolean,
    val isObject: Boolean,
) {
    val isLonePolymorphic: Boolean get() = !isUnion && isPolymorphic
    val isPlainObject: Boolean get() = !isPolymorphic && isObject
    val isExpandableObject: Boolean get() = !isUnion && !isSoleMember && isObject
}

private fun polymorphicShape(schema: Map<String, Any?>, defs: Map<String, Any?>): PolymorphicShape {
    val nullableInner = unwrapNullableAlternative(schema, defs)
    val effective = nullableInner ?: schema
    val isUnion = nullableInner == null && SchemaCompatibility.ALTERNATIVES.any { it in schema }
    val isObj = isObject(effective, defs)
    val isMultiUnion = isUnion && SubtypeIds.of(schema, defs).count { it.id != null } >= 2
    val isSoleMember = !isUnion && soleMember(effective) != null
    val isLoneTyped = !isUnion && !isSoleMember && isObj && SubtypeIds.typeIdPropertyOf(effective, defs) != null
    val isPolymorphic = isMultiUnion || isSoleMember || isLoneTyped || (isUnion && baseClassOf(schema, defs) != null)
    return PolymorphicShape(isUnion, isMultiUnion, isSoleMember, isLoneTyped, isPolymorphic, isObj)
}

/** Unwraps `anyOf`/`oneOf` of `null` plus one non-null alternative (with only annotations beside it). */
internal fun unwrapNullableAlternative(schema: Map<String, Any?>, defs: Map<String, Any?>): Map<String, Any?>? {
    val keyword = SchemaCompatibility.ALTERNATIVES.singleOrNull { it in schema } ?: return null
    if (!schema.keys.all { it == keyword || SchemaShapes.annotates(it) }) return null
    val alts = SchemaShapes.requireList(schema, keyword) ?: return null
    val nonNull = alts.filterNot { SchemaShapes.types(resolve(it, defs)) == setOf(SchemaShapes.NULL) }
    if (nonNull.size != 1 || alts.size == 1) return null
    return resolve(nonNull.single(), defs)
}

private fun Comparison.mergedPriorSubtypes(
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
private fun Comparison.priorSubtypeEntries(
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

private fun Comparison.carryLoneSubtypes(
    path: String,
    event: EventRead,
    resolvedOld: Map<String, Any?>,
    resolvedNew: Map<String, Any?>,
) {
    val oldBody = unwrapNullableAlternative(resolvedOld, schemas.baselineDefs) ?: resolvedOld
    val newBody = unwrapNullableAlternative(resolvedNew, schemas.currentDefs) ?: resolvedNew
    val nowReads = ObjectReads(newBody, schemas.currentDefs)
    val oldType = SubtypeIds.typeIdPropertyOf(oldBody, schemas.baselineDefs)
    val newTypeId = SubtypeIds.typeIdPropertyOf(newBody, schemas.currentDefs)?.second
    val ownNew = baseClassOf(resolvedNew, schemas.currentDefs)
    val propNew = enclosingOwner.keyFor(path, baselineSide = false)
    val isNewSealed = soleMember(newBody) != null
    priorSubtypeEntries(resolvedOld, path, event).forEach { (oldKey, byId) ->
        val newBase = loneTargetBase(isNewSealed, '#' in oldKey, ownNew, propNew)
        carryOrCheckLoneById(path, event, byId, newTypeId, nowReads, newBase)
    }
    recordReplacedLoneSubtype(oldType, newTypeId, oldBody, event, loneTargetBase(isNewSealed, true, ownNew, propNew))
}

private fun loneTargetBase(isNewSealed: Boolean, preferProp: Boolean, ownNew: String?, propNew: String?): String? =
    when {
        isNewSealed && ownNew != null -> ownNew
        preferProp -> propNew ?: ownNew
        else -> ownNew ?: propNew
    }

private fun Comparison.recordReplacedLoneSubtype(
    oldType: Pair<String, String>?,
    newTypeId: String?,
    oldBody: Map<String, Any?>,
    event: EventRead,
    targetBase: String?,
) {
    if (oldType == null || newTypeId == null || targetBase == null) return
    if (oldType.second == newTypeId) return
    val sub = SubtypeIds.Subtype(0, oldType.second, oldBody, "", oldType.first)
    val oldFields = SubtypeIds.storedFieldNames(sub, schemas.baselineDefs, event.lost.classes)
    if (oldFields.isNotEmpty()) lostNames.addSubtype(targetBase, oldType.second, oldFields)
}

private fun Comparison.carryOrCheckLoneById(
    path: String,
    event: EventRead,
    byId: Map<String, Set<String>>,
    newTypeId: String?,
    nowReads: ObjectReads,
    newBase: String?,
) {
    byId.forEach { (id, names) ->
        if (newTypeId != null && id == newTypeId) {
            val remaining = checkIncomingLostNames(
                path,
                event,
                nowReads,
                names,
                "was in previously removed subtype '$id' and ",
            )
            recordClassOrRefuse(path, event, nowReads.className, remaining)
        } else if (newBase != null) {
            lostNames.addSubtype(newBase, id, names)
        }
    }
}

private fun Comparison.transitionUnionToLoneTyped(
    path: String,
    event: EventRead,
    resolvedOld: Map<String, Any?>,
    resolvedNew: Map<String, Any?>,
) {
    val newBody = unwrapNullableAlternative(resolvedNew, schemas.currentDefs) ?: resolvedNew
    val nowReads = ObjectReads(newBody, schemas.currentDefs)
    val oldSubtypes = SubtypeIds.of(resolvedOld, schemas.baselineDefs)
    val survivor = findLoneSurvivor(oldSubtypes, newBody, nowReads)
    val survivorClass = survivor?.let {
        val survivorBody = resolve(it.body, schemas.baselineDefs)
        compareReads(path, survivorBody, newBody)
        compareMatchedBodyNested(path, survivorBody, newBody)
        ObjectReads(survivorBody, schemas.baselineDefs).className
    }
    val oldBase = unionKey(resolvedOld, schemas.baselineDefs, path, baselineSide = true)
    val newBase = loneTypedSubtypeKey(oldBase, survivorClass, resolvedNew, path)
    oldSubtypes.filter { it !== survivor && it.id != null }.forEach { sub ->
        recordRemovedSubtype(path, event, sub.id!!, sub, newBase)
    }
    val newTypeId = SubtypeIds.typeIdPropertyOf(newBody, schemas.currentDefs)?.second
    priorSubtypeEntries(resolvedOld, path, event).forEach { (_, byId) ->
        carryOrCheckLoneById(path, event, byId, newTypeId, nowReads, newBase)
    }
}

private fun Comparison.findLoneSurvivor(
    oldSubtypes: List<SubtypeIds.Subtype>,
    newBody: Map<String, Any?>,
    nowReads: ObjectReads,
): SubtypeIds.Subtype? {
    val newTypeId = SubtypeIds.typeIdPropertyOf(newBody, schemas.currentDefs)?.second
    return oldSubtypes.firstOrNull { sub ->
        val bodyClass = ObjectReads(resolve(sub.body, schemas.baselineDefs), schemas.baselineDefs).className
        (newTypeId != null && sub.id == newTypeId) || (nowReads.className != null && bodyClass == nowReads.className)
    }
}

private fun Comparison.loneTypedSubtypeKey(
    oldBase: String?,
    survivorClass: String?,
    resolvedNew: Map<String, Any?>,
    path: String,
): String? {
    val ownNew = baseClassOf(resolvedNew, schemas.currentDefs)
    val propNew = enclosingOwner.keyFor(path, baselineSide = false)
    val keepsClassBase = oldBase != null && '#' !in oldBase && ownNew != null
    return if (keepsClassBase && ownNew != survivorClass) ownNew else propNew ?: ownNew
}

private fun Comparison.transitionPolymorphicToPlain(
    path: String,
    event: EventRead,
    oldIsUnion: Boolean,
    resolvedOld: Map<String, Any?>,
    resolvedNew: Map<String, Any?>,
) {
    val nowReads = ObjectReads(resolvedNew, schemas.currentDefs)
    val priorFromSubtypes = priorSubtypeEntries(resolvedOld, path, event).flatMap { (_, byId) -> byId.values.flatten() }
    val oldSubtypes = if (oldIsUnion) SubtypeIds.of(resolvedOld, schemas.baselineDefs) else emptyList()
    val typeIds = oldSubtypes.mapNotNull { it.typeIdProperty }
    val survivor = findPlainSurvivor(oldSubtypes, nowReads)
    val survivorBody = resolvePlainSurvivorBody(path, oldIsUnion, survivor, resolvedOld, resolvedNew, nowReads)
    val survivorLive = survivorLiveNames(survivorBody, nowReads)
    val priorSubtypeRetired = retiredNamesOfSubtypes(oldSubtypes, event)
    val mustStayLost = (priorFromSubtypes + typeIds + priorSubtypeRetired).toSet()
        .filterNot { it in survivorLive || (it in typeIds && nowReads.isTypeId(it)) }
    val keptMustStay = if (mustStayLost.isNotEmpty()) {
        checkIncomingLostNames(path, event, nowReads, mustStayLost, "was in a removed subtype and ")
    } else {
        emptyList()
    }
    val removedLive = oldSubtypes.filter { it !== survivor }.flatMap { sub ->
        SubtypeIds.storedFieldNames(sub, schemas.baselineDefs, event.lost.classes)
            .filterNot { it in nowReads.names || it in mustStayLost }
    }
    recordClassOrRefuse(path, event, nowReads.className, (keptMustStay + removedLive).toSet())
}

private fun Comparison.findPlainSurvivor(
    oldSubtypes: List<SubtypeIds.Subtype>,
    nowReads: ObjectReads,
): SubtypeIds.Subtype? = oldSubtypes.firstOrNull { sub ->
    val bodyClass = ObjectReads(resolve(sub.body, schemas.baselineDefs), schemas.baselineDefs).className
    nowReads.className != null && bodyClass == nowReads.className
}

private fun Comparison.resolvePlainSurvivorBody(
    path: String,
    oldIsUnion: Boolean,
    survivor: SubtypeIds.Subtype?,
    resolvedOld: Map<String, Any?>,
    resolvedNew: Map<String, Any?>,
    nowReads: ObjectReads,
): Map<String, Any?>? {
    if (survivor != null) {
        val body = resolve(survivor.body, schemas.baselineDefs)
        compareReads(path, body, resolvedNew)
        compareMatchedBodyNested(path, body, resolvedNew)
        return body
    }
    if (oldIsUnion || nowReads.className == null) return null
    val oldLone = unwrapNullableAlternative(resolvedOld, schemas.baselineDefs) ?: resolvedOld
    return oldLone.takeIf { ObjectReads(it, schemas.baselineDefs).className == nowReads.className }
}

private fun Comparison.retiredNamesOfSubtypes(
    oldSubtypes: List<SubtypeIds.Subtype>,
    event: EventRead,
): List<String> = oldSubtypes.flatMap { sub ->
    val bodyReads = ObjectReads(resolve(sub.body, schemas.baselineDefs), schemas.baselineDefs)
    val prior = bodyReads.className?.let {
        lostNames.markClassUsed(it)
        event.lost.classesOf(it)
    }.orEmpty()
    bodyReads.givenUp + prior
}

private fun Comparison.survivorLiveNames(survivorBody: Map<String, Any?>?, nowReads: ObjectReads): Set<String> {
    if (survivorBody == null) return emptySet()
    val nowLive = nowReads.properties.keys + nowReads.aliased
    val bodyReads = ObjectReads(survivorBody, schemas.baselineDefs)
    val own = SchemaShapes.parts(survivorBody, schemas.baselineDefs)
        .firstOrNull { TYPE in it && CLASS_KEYWORD in it } ?: survivorBody
    val ownProps = (own[SchemaShapes.PROPERTIES] as? Map<*, *>)?.keys?.map { it.toString() }
        ?.filterNot(bodyReads::isTypeId).orEmpty()
    return (ownProps + bodyReads.aliased).filterTo(linkedSetOf()) { it in nowLive }
}

private fun Comparison.transitionPlainToUnion(
    path: String,
    event: EventRead,
    resolvedOld: Map<String, Any?>,
    resolvedNew: Map<String, Any?>,
) {
    val keyword = SchemaCompatibility.ALTERNATIVES.first { it in resolvedNew }
    val subtypes = SubtypeIds.of(resolvedNew, schemas.currentDefs).filter { it.id != null }
    if (subtypes.isEmpty()) return
    val newBase = unionKey(resolvedNew, schemas.currentDefs, path, baselineSide = false)
    val oldBody = unwrapNullableAlternative(resolvedOld, schemas.baselineDefs) ?: resolvedOld
    carryPlainNamesToUnion(path, keyword, event, oldBody, subtypes, newBase)
    val afterById = subtypes.mapNotNull { sub -> sub.id?.let { it to sub } }.toMap()
    priorSubtypeEntries(resolvedOld, path, event).forEach { (_, byId) ->
        carryOrCheckPriorSubtypes(path, keyword, event, byId, afterById, newBase)
    }
}

private fun Comparison.carryPlainNamesToUnion(
    path: String,
    keyword: String,
    event: EventRead,
    oldBody: Map<String, Any?>,
    subtypes: List<SubtypeIds.Subtype>,
    newBase: String?,
) {
    val oldReads = ObjectReads(oldBody, schemas.baselineDefs)
    val priorClassLost = oldReads.className?.let {
        lostNames.markClassUsed(it)
        event.lost.classesOf(it)
    }.orEmpty()
    val priorLost = priorClassLost + oldReads.givenUp
    val oldComputed = oldReads.properties.keys.filter { oldReads.of(it).computed }
    val oldStored = (oldReads.properties.keys + oldReads.aliased) - oldComputed.toSet()
    if (priorLost.isEmpty() && oldComputed.isEmpty() && oldStored.isEmpty()) return
    val targets = SubtypeIds.matchingSubtype(oldBody, schemas.baselineDefs, subtypes, schemas.currentDefs)
        ?.let(::listOf) ?: subtypes
    targets.forEach { target ->
        val targetBody = resolve(target.body, schemas.currentDefs)
        val nowReads = ObjectReads(targetBody, schemas.currentDefs)
        val subtypePath = "$path.$keyword[${target.at}]${target.bodyPath}"
        val remainingPrior = checkIncomingLostNames(subtypePath, event, nowReads, priorLost + oldComputed, "")
        val remaining = (remainingPrior + oldStored.filterNot { it in nowReads.names }).distinct()
        recordSubtypeTarget(subtypePath, event, nowReads.className, newBase, target.id, remaining)
        compareMatchedBodyNested(subtypePath, oldBody, targetBody)
    }
}

/** Compares shared (or `@JsonAlias`-renamed) nested properties of a matched union/plain pair so nested guards survive. */
private fun Comparison.compareMatchedBodyNested(
    path: String,
    oldBody: Map<String, Any?>,
    newBody: Map<String, Any?>,
) {
    val oldProps = SchemaShapes.objectProperties(oldBody, schemas.baselineDefs)
    val newProps = SchemaShapes.objectProperties(newBody, schemas.currentDefs)
    if (oldProps.isEmpty() || newProps.isEmpty()) return
    val newReads = ObjectReads(newBody, schemas.currentDefs)
    val oldClass = objectOwnerClass(oldBody, schemas.baselineDefs)
    val newClass = objectOwnerClass(newBody, schemas.currentDefs)
    val nestedOwner = if (oldClass != null || newClass != null) {
        enclosingOwner.update(path, oldClass, newClass)
    } else {
        enclosingOwner
    }
    oldProps.forEach { (oldName, oldSchema) ->
        val targetName = when {
            oldName in newProps -> oldName
            else -> newReads.of(oldName).by.singleOrNull()?.takeIf { it in newProps }
        } ?: return@forEach
        val nested = schemas.Comparison(
            direction,
            commandBody,
            comparing.toMutableSet(),
            rewriteRevision,
            event,
            scheduled,
            nestedOwner.withAlias(oldName, targetName),
        )
        nested.compare("$path.$targetName", oldSchema, newProps[targetName], null)
        nested.changes.filter { it.pinned || it.isWarned }.forEach { change ->
            if (change !in changes) changes += change
        }
        lostNames.merge(nested.lostNames)
    }
}

private fun Comparison.recordSubtypeTarget(
    subtypePath: String,
    event: EventRead,
    targetClass: String?,
    newBase: String?,
    typeId: String?,
    remaining: List<String>,
) {
    if (remaining.isEmpty()) return
    when {
        targetClass != null -> lostNames.addClass(targetClass, remaining)
        newBase != null && typeId != null -> lostNames.addSubtype(newBase, typeId, remaining)
        else -> recordClassOrRefuse(subtypePath, event, null, remaining)
    }
}

private fun Comparison.recordClassOrRefuse(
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
private fun Comparison.unionKey(
    schema: Map<String, Any?>,
    defs: Map<String, Any?>,
    path: String,
    baselineSide: Boolean,
): String? = baseClassOf(schema, defs) ?: enclosingOwner.keyFor(path, baselineSide)
