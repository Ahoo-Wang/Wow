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
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility.Comparison
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.TYPE
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.resolve

/**
 * Carries or transitions [LostNames] when a schema does not go through two-sided union comparison (#10491):
 * lone-to-lone polymorphic shapes, union narrowing to a lone subtype (property, `WRAPPER_OBJECT`, or `WRAPPER_ARRAY`),
 * polymorphic-to-plain transitions, and plain/lone-to-union expansions. Nothing is left to do where the two sides, as
 * [compared], are unions told by the type id one of them says ([comparesByTypeId], #10484).
 */
internal fun Comparison.comparePolymorphicTransitions(
    path: String,
    resolvedOld: Map<String, Any?>,
    resolvedNew: Map<String, Any?>,
    compared: Pair<Map<String, Any?>, Map<String, Any?>>,
) {
    val event = event ?: return
    if (comparesByTypeId(compared.first, compared.second)) return
    val oldShape = polymorphicShape(resolvedOld, schemas.baselineDefs)
    val newShape = polymorphicShape(resolvedNew, schemas.currentDefs)
    when {
        oldShape.isLonePolymorphic && newShape.isLonePolymorphic ->
            carryLoneSubtypes(path, event, resolvedOld, resolvedNew)
        oldShape.isMultiUnion && newShape.isLoneTyped ->
            transitionUnionToLoneTyped(path, event, resolvedOld, resolvedNew)
        oldShape.isPolymorphic && newShape.isPlainObject ->
            transitionPolymorphicToPlain(path, event, oldShape.isMultiUnion, resolvedOld, resolvedNew)
        oldShape.isExpandable && newShape.isMultiUnion ->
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
    val isExpandable: Boolean get() = !isUnion && !isSoleMember && (isObject || isLoneTyped)
}

private fun polymorphicShape(schema: Map<String, Any?>, defs: Map<String, Any?>): PolymorphicShape {
    val loneInner = unwrapLoneAlternative(schema, defs)
    val effective = loneInner ?: schema
    val isUnion = loneInner == null && SchemaCompatibility.ALTERNATIVES.any { it in schema }
    val isObj = isObject(effective, defs)
    val isMultiUnion = isUnion && SubtypeIds.of(schema, defs).count { it.id != null } >= 2
    val isSoleMember = !isUnion && (soleMember(effective) != null || SubtypeIds.declaresUnion(schema))
    val isLoneTyped = !isUnion && !isSoleMember && SubtypeIds.loneSubtypeOf(effective, defs) != null
    val isPolymorphic = isMultiUnion || isSoleMember || isLoneTyped || (isUnion && baseClassOf(schema, defs) != null)
    return PolymorphicShape(isUnion, isMultiUnion, isSoleMember, isLoneTyped, isPolymorphic, isObj)
}

private fun Comparison.carryLoneSubtypes(
    path: String,
    event: EventRead,
    resolvedOld: Map<String, Any?>,
    resolvedNew: Map<String, Any?>,
) {
    val newEffective = unwrapLoneAlternative(resolvedNew, schemas.currentDefs) ?: resolvedNew
    val oldLone = SubtypeIds.loneSubtypeOf(resolvedOld, schemas.baselineDefs)
    val newLone = SubtypeIds.loneSubtypeOf(resolvedNew, schemas.currentDefs)
    val newBody = newLone?.let { resolve(it.body, schemas.currentDefs) } ?: newEffective
    val newBodyPath = if (newLone != null) "$path${newLone.bodyPath}" else path
    val nowReads = ObjectReads(newBody, schemas.currentDefs)
    val ownNew = baseClassOf(resolvedNew, schemas.currentDefs)
    val propNew = enclosingOwner.keyFor(path, baselineSide = false)
    val isNewSealed = soleMember(newEffective) != null || SubtypeIds.declaresUnion(resolvedNew)
    val isWrapperSelfClass = propNew != null && newLone?.bodyPath?.isNotEmpty() == true && ownNew == nowReads.className
    val baseOwn = ownNew.takeUnless { isWrapperSelfClass }
    priorSubtypeEntries(resolvedOld, path, event).forEach { (oldKey, byId) ->
        val newBase = loneTargetBase(isNewSealed, '#' in oldKey, baseOwn, propNew)
        carryOrCheckLoneById(newBodyPath, event, byId, newLone?.id, nowReads, newBase)
    }
    recordReplacedLoneSubtype(oldLone, newLone?.id, event, loneTargetBase(isNewSealed, true, baseOwn, propNew))
}

private fun loneTargetBase(isNewSealed: Boolean, preferProp: Boolean, ownNew: String?, propNew: String?): String? =
    when {
        isNewSealed && ownNew != null -> ownNew
        preferProp -> propNew ?: ownNew
        else -> ownNew ?: propNew
    }

private fun Comparison.recordReplacedLoneSubtype(
    oldLone: SubtypeIds.Subtype?,
    newTypeId: String?,
    event: EventRead,
    targetBase: String?,
) {
    val oldId = oldLone?.id ?: return
    if (newTypeId == null || targetBase == null || oldId == newTypeId) return
    val oldFields = SubtypeIds.storedFieldNames(oldLone, schemas.baselineDefs, event.lost.classes)
    if (oldFields.isNotEmpty()) lostNames.addSubtype(targetBase, oldId, oldFields)
}

private fun Comparison.carryOrCheckLoneById(
    bodyPath: String,
    event: EventRead,
    byId: Map<String, Set<String>>,
    newTypeId: String?,
    nowReads: ObjectReads,
    newBase: String?,
) {
    byId.forEach { (id, names) ->
        if (newTypeId != null && id == newTypeId) {
            val remaining = checkIncomingLostNames(
                bodyPath,
                event,
                nowReads,
                names,
                "was in previously removed subtype '$id' and ",
            )
            recordClassOrRefuse(bodyPath, event, nowReads.className, remaining)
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
    val newEffective = unwrapLoneAlternative(resolvedNew, schemas.currentDefs) ?: resolvedNew
    val newLone = SubtypeIds.loneSubtypeOf(resolvedNew, schemas.currentDefs)
    val newBody = newLone?.let { resolve(it.body, schemas.currentDefs) } ?: newEffective
    val newBodyPath = if (newLone != null) "$path${newLone.bodyPath}" else path
    val nowReads = ObjectReads(newBody, schemas.currentDefs)
    val oldSubtypes = SubtypeIds.of(resolvedOld, schemas.baselineDefs)
    val survivor = findLoneSurvivor(oldSubtypes, newLone, nowReads)
    val survivorClass = compareLoneSurvivor(newBodyPath, oldSubtypes, survivor, newBody)
    val oldBase = unionKey(resolvedOld, schemas.baselineDefs, path, baselineSide = true)
    val newBase = loneTypedSubtypeKey(oldBase, survivorClass, resolvedNew, path)
    oldSubtypes.filter { it !== survivor && it.id != null }.forEach { sub ->
        recordRemovedSubtype(path, event, sub.id!!, sub, newBase)
    }
    priorSubtypeEntries(resolvedOld, path, event).forEach { (_, byId) ->
        carryOrCheckLoneById(newBodyPath, event, byId, newLone?.id, nowReads, newBase)
    }
}

private fun Comparison.compareLoneSurvivor(
    newBodyPath: String,
    oldSubtypes: List<SubtypeIds.Subtype>,
    survivor: SubtypeIds.Subtype?,
    newBody: Map<String, Any?>,
): String? {
    if (survivor != null) {
        val survivorBody = resolve(survivor.body, schemas.baselineDefs)
        val settled = compareReads(newBodyPath, survivorBody, newBody)
        compareMatchedBodyNested(newBodyPath, survivorBody, newBody, settled)
        return ObjectReads(survivorBody, schemas.baselineDefs).className
    }
    oldSubtypes.forEach { sub ->
        compareMatchedBodyNested(newBodyPath, resolve(sub.body, schemas.baselineDefs), newBody, emptySet())
    }
    return null
}

private fun Comparison.findLoneSurvivor(
    oldSubtypes: List<SubtypeIds.Subtype>,
    newLone: SubtypeIds.Subtype?,
    nowReads: ObjectReads,
): SubtypeIds.Subtype? {
    val newTypeId = newLone?.id
    val newPlace = newLone?.place
    return oldSubtypes.firstOrNull { sub ->
        val bodyClass = ObjectReads(resolve(sub.body, schemas.baselineDefs), schemas.baselineDefs).className
        val sameId = newTypeId != null && sub.id == newTypeId && (newPlace == null || sub.place == newPlace)
        sameId || (nowReads.className != null && bodyClass == nowReads.className)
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
    val survivorBody = resolvePlainSurvivorBody(path, oldIsUnion, oldSubtypes, survivor, resolvedOld, resolvedNew)
    val survivorLive = survivorLiveNames(survivorBody, nowReads)
    val priorSubtypeRetired = retiredNamesOfSubtypes(oldSubtypes, event)
    val unmatchedComputed = if (survivor == null) computedOnlyNamesOfSubtypes(oldSubtypes) else emptyList()
    val mustStayLost = (priorFromSubtypes + typeIds + priorSubtypeRetired + unmatchedComputed).toSet()
        .filterNot { it in survivorLive || (it in typeIds && nowReads.isTypeId(it)) }
    val keptMustStay = if (mustStayLost.isNotEmpty()) {
        checkIncomingLostNames(path, event, nowReads, mustStayLost, "was in a removed subtype and ")
    } else {
        emptyList()
    }
    val wrapperKeys = oldSubtypes.mapNotNull { sub ->
        sub.id?.takeIf { sub.bodyPath.startsWith(".") && it !in nowReads.names && it !in mustStayLost }
    }
    val removedLive = oldSubtypes.filter { it !== survivor }.flatMap { sub ->
        SubtypeIds.storedFieldNames(sub, schemas.baselineDefs, event.lost.classes)
            .filterNot { it in nowReads.names || it in mustStayLost }
    }
    recordClassOrRefuse(path, event, nowReads.className, (keptMustStay + removedLive + wrapperKeys).toSet())
}

private fun Comparison.computedOnlyNamesOfSubtypes(oldSubtypes: List<SubtypeIds.Subtype>): List<String> {
    if (oldSubtypes.isEmpty()) return emptyList()
    val liveAnywhere = linkedSetOf<String>()
    val computed = linkedSetOf<String>()
    oldSubtypes.forEach { sub ->
        val reads = ObjectReads(resolve(sub.body, schemas.baselineDefs), schemas.baselineDefs)
        reads.properties.keys.forEach { name ->
            if (reads.of(name).computed) computed += name else liveAnywhere += name
        }
        liveAnywhere += reads.aliased
    }
    return computed.filterNot { it in liveAnywhere }
}

private fun Comparison.findPlainSurvivor(
    oldSubtypes: List<SubtypeIds.Subtype>,
    nowReads: ObjectReads,
): SubtypeIds.Subtype? = oldSubtypes.firstOrNull { sub ->
    val bodyClass = ObjectReads(resolve(sub.body, schemas.baselineDefs), schemas.baselineDefs).className
    nowReads.className != null && bodyClass == nowReads.className
}

@Suppress("LongParameterList")
private fun Comparison.resolvePlainSurvivorBody(
    path: String,
    oldIsUnion: Boolean,
    oldSubtypes: List<SubtypeIds.Subtype>,
    survivor: SubtypeIds.Subtype?,
    resolvedOld: Map<String, Any?>,
    resolvedNew: Map<String, Any?>,
): Map<String, Any?>? {
    if (survivor != null) {
        val body = resolve(survivor.body, schemas.baselineDefs)
        val settled = compareReads(path, body, resolvedNew)
        compareMatchedBodyNested(path, body, resolvedNew, settled)
        return body
    }
    if (oldIsUnion) {
        oldSubtypes.forEach { sub ->
            compareMatchedBodyNested(path, resolve(sub.body, schemas.baselineDefs), resolvedNew, emptySet())
        }
        return null
    }
    val oldEffective = unwrapLoneAlternative(resolvedOld, schemas.baselineDefs) ?: resolvedOld
    val oldLone = SubtypeIds.loneSubtypeOf(resolvedOld, schemas.baselineDefs)
    val oldBody = oldLone?.let { resolve(it.body, schemas.baselineDefs) } ?: oldEffective
    if (oldLone != null && oldLone.bodyPath.isNotEmpty()) {
        val settled = compareReads(path, oldBody, resolvedNew)
        compareMatchedBodyNested(path, oldBody, resolvedNew, settled)
    }
    return oldBody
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
    val oldEffective = unwrapLoneAlternative(resolvedOld, schemas.baselineDefs) ?: resolvedOld
    val oldLone = SubtypeIds.loneSubtypeOf(resolvedOld, schemas.baselineDefs)
    val afterById = subtypes.mapNotNull { sub -> sub.id?.let { it to sub } }.toMap()
    val samePlace = oldLone != null && oldLone.place == subtypes.first().place
    val matchedTarget = if (samePlace) oldLone.id?.let(afterById::get) else null
    if (samePlace && matchedTarget == null && oldLone.id != null) {
        recordRemovedSubtype(path, event, oldLone.id, oldLone, newBase)
    } else {
        val oldBody = oldLone?.let { resolve(it.body, schemas.baselineDefs) } ?: oldEffective
        carryPlainNamesToUnion(path, keyword, event, oldBody, subtypes, newBase, matchedTarget)
    }
    priorSubtypeEntries(resolvedOld, path, event).forEach { (_, byId) ->
        carryOrCheckPriorSubtypes(path, keyword, event, byId, afterById, newBase)
    }
}

@Suppress("LongParameterList")
private fun Comparison.carryPlainNamesToUnion(
    path: String,
    keyword: String,
    event: EventRead,
    oldBody: Map<String, Any?>,
    subtypes: List<SubtypeIds.Subtype>,
    newBase: String?,
    matchedTarget: SubtypeIds.Subtype? = null,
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
    val targets = matchedTarget?.let(::listOf)
        ?: SubtypeIds.matchingSubtype(oldBody, schemas.baselineDefs, subtypes, schemas.currentDefs)?.let(::listOf)
        ?: subtypes
    targets.forEach { target ->
        val targetBody = resolve(target.body, schemas.currentDefs)
        val nowReads = ObjectReads(targetBody, schemas.currentDefs)
        val subtypePath = "$path.$keyword[${target.at}]${target.bodyPath}"
        val remainingPrior = checkIncomingLostNames(subtypePath, event, nowReads, priorLost + oldComputed, "")
        val remaining = (remainingPrior + oldStored.filterNot { it in nowReads.names }).distinct()
        recordSubtypeTarget(subtypePath, event, nowReads.className, newBase, target.id, remaining)
        compareMatchedBodyNested(subtypePath, oldBody, targetBody, emptySet())
    }
}

/** Compares shared (or `@JsonAlias`-renamed) nested properties of a matched union/plain pair so nested guards survive. */
private fun Comparison.compareMatchedBodyNested(
    path: String,
    oldBody: Map<String, Any?>,
    newBody: Map<String, Any?>,
    settled: Set<String>,
) {
    val oldProps = SchemaShapes.objectProperties(oldBody, schemas.baselineDefs)
    val newProps = SchemaShapes.objectProperties(newBody, schemas.currentDefs)
    if (oldProps.isEmpty() || newProps.isEmpty()) return
    val oldReads = ObjectReads(oldBody, schemas.baselineDefs)
    val newReads = ObjectReads(newBody, schemas.currentDefs)
    val nestedOwner = nestedOwnerFor(path, oldBody, newBody)
    oldProps.forEach { (oldName, oldSchema) ->
        if (oldReads.of(oldName).computed) return@forEach
        val targetName = matchedNestedTarget(oldName, newProps, newReads) ?: return@forEach
        if (!shouldCompareNested(targetName, settled, newReads)) return@forEach
        compareNestedProperty(path, oldName, targetName, oldSchema, newProps[targetName], nestedOwner)
    }
}

private fun Comparison.nestedOwnerFor(
    path: String,
    oldBody: Map<String, Any?>,
    newBody: Map<String, Any?>,
): EnclosingOwner {
    val oldClass = objectOwnerClass(oldBody, schemas.baselineDefs)
    val newClass = objectOwnerClass(newBody, schemas.currentDefs)
    return if (oldClass != null || newClass != null) enclosingOwner.update(path, oldClass, newClass) else enclosingOwner
}

private fun matchedNestedTarget(
    oldName: String,
    newProps: Map<String, Any?>,
    newReads: ObjectReads,
): String? = if (oldName in newProps) {
    oldName
} else {
    newReads.of(oldName).by.singleOrNull()?.takeIf { it in newProps }
}

private fun shouldCompareNested(targetName: String, settled: Set<String>, newReads: ObjectReads): Boolean {
    if (targetName in settled) return false
    val read = newReads.of(targetName)
    return !read.computed && !read.givenUp && read.by.isNotEmpty()
}

@Suppress("LongParameterList")
private fun Comparison.compareNestedProperty(
    path: String,
    oldName: String,
    targetName: String,
    oldSchema: Any?,
    newSchema: Any?,
    nestedOwner: EnclosingOwner,
) {
    val nested = schemas.Comparison(
        direction,
        commandBody,
        comparing.toMutableSet(),
        rewriteRevision,
        event,
        scheduled,
        nestedOwner.withAlias(oldName, targetName),
    )
    nested.compare("$path.$targetName", oldSchema, newSchema, null)
    nested.changes.filter { it.pinned || it.isWarned }.forEach { change ->
        if (change !in changes) changes += change
    }
    lostNames.merge(nested.lostNames)
}

@Suppress("LongParameterList")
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
