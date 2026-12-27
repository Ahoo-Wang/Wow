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
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ADDITIONAL_PROPERTIES
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.CONST
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ENUM
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ITEMS
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.PREFIX_ITEMS

internal object LostNamesWalk {
    private class WalkState(
        val renames: MutableMap<String, MutableSet<String>> = linkedMapOf(),
        val unionToPlain: MutableMap<String, String> = linkedMapOf(),
        val sanctionedClasses: MutableSet<String> = linkedSetOf(),
        val sanctionedUnions: MutableSet<String> = linkedSetOf(),
        val seen: MutableSet<Pair<Any?, Any?>> = mutableSetOf(),
    )

    fun walkParallelBodies(
        kept: List<LostNamesAudit.KeptBody>,
        oldDefs: Map<String, Any?>,
        newDefs: Map<String, Any?>,
    ): LostNamesAudit.ParallelWalkResult {
        val state = WalkState()
        kept.forEach { body ->
            walkPair(
                mapOf("\$ref" to body.oldSchema),
                mapOf("\$ref" to body.newSchema),
                oldDefs,
                newDefs,
                EnclosingOwner(),
                "",
                state,
            )
        }
        return LostNamesAudit.ParallelWalkResult(
            state.renames,
            state.unionToPlain,
            state.sanctionedClasses,
            state.sanctionedUnions,
        )
    }

    private fun walkPair(
        oldRaw: Any?,
        newRaw: Any?,
        oldDefs: Map<String, Any?>,
        newDefs: Map<String, Any?>,
        enclosing: EnclosingOwner,
        path: String,
        state: WalkState,
    ) {
        val pair = if (SchemaShapes.refers(oldRaw) && SchemaShapes.refers(newRaw)) oldRaw to newRaw else null
        if (pair != null && !state.seen.add(pair)) return
        val old = SchemaShapes.resolve(oldRaw, oldDefs)
        val new = SchemaShapes.resolve(newRaw, newDefs)
        val unionOld = asUnionAgainst(old, new, oldDefs)
        val unionNew = asUnionAgainst(new, old, newDefs)
        // Beside no union, a type of one subtype is walked as that subtype, as it compares (#10484).
        val oldValue = asSingleAgainst(old, oldDefs, other = unionNew)
        val newValue = asSingleAgainst(new, newDefs, other = unionOld)
        val oldIsUnion = SchemaCompatibility.ALTERNATIVES.any { it in unionOld }
        val newIsUnion = SchemaCompatibility.ALTERNATIVES.any { it in unionNew }
        recordRename(objectOwnerClass(oldValue, oldDefs), objectOwnerClass(newValue, newDefs), state.renames)
        recordPairMapping(old, new, oldIsUnion, newIsUnion, oldDefs, newDefs, enclosing, path, state)
        val nextEnclosing = nextEnclosing(enclosing, path, oldValue, newValue, oldDefs, newDefs)
        if (oldIsUnion && newIsUnion) {
            walkUnionAlternatives(unionOld, unionNew, oldDefs, newDefs, nextEnclosing, path, state)
        }
        walkObjectMembers(oldValue, newValue, oldDefs, newDefs, nextEnclosing, path, state)
        walkCollectionMembers(oldValue, newValue, oldDefs, newDefs, nextEnclosing, path, state)
    }

    private fun recordPairMapping(
        old: Map<String, Any?>,
        new: Map<String, Any?>,
        oldIsUnion: Boolean,
        newIsUnion: Boolean,
        oldDefs: Map<String, Any?>,
        newDefs: Map<String, Any?>,
        enclosing: EnclosingOwner,
        path: String,
        state: WalkState,
    ) {
        val newCls = objectOwnerClass(new, newDefs)
        if (oldIsUnion && newIsUnion) {
            recordRename(baseClassOf(old, oldDefs), baseClassOf(new, newDefs), state.renames)
        }
        val oldEffective = unwrapLoneAlternative(old, oldDefs) ?: old
        val newEffective = unwrapLoneAlternative(new, newDefs) ?: new
        val oldUnion = oldIsUnion || soleMember(oldEffective) != null ||
            SubtypeIds.loneSubtypeOf(oldEffective, oldDefs) != null
        val becamePlain = oldUnion && !newIsUnion && soleMember(newEffective) == null &&
            SubtypeIds.loneSubtypeOf(newEffective, newDefs) == null
        if (becamePlain && newCls != null) {
            listOfNotNull(baseClassOf(old, oldDefs), enclosing.keyFor(path, baselineSide = true)).forEach { key ->
                state.unionToPlain.putIfAbsent(key, newCls)
            }
        }
    }

    private fun recordRename(oldName: String?, newName: String?, renames: MutableMap<String, MutableSet<String>>) {
        if (oldName != null && newName != null) {
            renames.getOrPut(oldName) { linkedSetOf() } += newName
        }
    }

    private fun nextEnclosing(
        enclosing: EnclosingOwner,
        path: String,
        old: Map<String, Any?>,
        new: Map<String, Any?>,
        oldDefs: Map<String, Any?>,
        newDefs: Map<String, Any?>,
    ): EnclosingOwner {
        val oldCls = objectOwnerClass(old, oldDefs)
        val newCls = objectOwnerClass(new, newDefs)
        return if (oldCls != null || newCls != null) enclosing.update(path, oldCls, newCls) else enclosing
    }

    private fun walkUnionAlternatives(
        old: Map<String, Any?>,
        new: Map<String, Any?>,
        oldDefs: Map<String, Any?>,
        newDefs: Map<String, Any?>,
        enclosing: EnclosingOwner,
        path: String,
        state: WalkState,
    ) {
        val (before, after) = SubtypeIds.paired(old, oldDefs, new, newDefs)
        val afterById = after.mapNotNull { sub -> sub.id?.let { it to sub } }.toMap()
        before.forEach { oldSub ->
            val newSub = oldSub.id?.let(afterById::get) ?: return@forEach
            walkPair(oldSub.body, newSub.body, oldDefs, newDefs, enclosing, path, state)
        }
    }

    private fun walkObjectMembers(
        old: Map<String, Any?>,
        new: Map<String, Any?>,
        oldDefs: Map<String, Any?>,
        newDefs: Map<String, Any?>,
        enclosing: EnclosingOwner,
        path: String,
        state: WalkState,
    ) {
        val oldProps = SchemaShapes.objectProperties(old, oldDefs)
        val newProps = SchemaShapes.objectProperties(new, newDefs)
        if (oldProps.isEmpty()) return
        val newReads = ObjectReads(new, newDefs)
        oldProps.forEach { (oldName, oldSchema) ->
            val targetName = when {
                oldName in newProps -> oldName
                else -> newReads.of(oldName).by.singleOrNull()?.takeIf { it in newProps }
            }
            if (targetName == null) {
                if (oldName in newReads.givenUp || newReads.of(oldName).computed) {
                    recordSanctionedDrop(oldSchema, oldDefs, enclosing, "$path.$oldName", state)
                }
                return@forEach
            }
            val newPropSchema = newProps[targetName]
            if (newReads.of(targetName).computed || isWidenedFreeObject(oldSchema, newPropSchema, oldDefs, newDefs)) {
                recordSanctionedDrop(oldSchema, oldDefs, enclosing, "$path.$oldName", state)
            }
            val childOwner = enclosing.withAlias(oldName, targetName)
            walkPair(oldSchema, newPropSchema, oldDefs, newDefs, childOwner, "$path.$targetName", state)
        }
    }

    private fun isWidenedFreeObject(
        oldRaw: Any?,
        newRaw: Any?,
        oldDefs: Map<String, Any?>,
        newDefs: Map<String, Any?>,
    ): Boolean {
        val newResolved = SchemaShapes.resolve(newRaw, newDefs)
        val oldResolved = SchemaShapes.resolve(oldRaw, oldDefs)
        val hadGuardedShape = objectOwnerClass(oldResolved, oldDefs) != null ||
            isPolymorphicNode(oldResolved, oldDefs)
        return hadGuardedShape && isFreeJsonValue(newResolved, newDefs)
    }

    /**
     * Whether [schema] accepts any arbitrary JSON object without fixing a class, union, enum/const, named properties,
     * or typed map values (`JsonNode`, `ObjectNode`, `Any`, `Map<String, Any?>`). Unions and typed maps (`Map<String, Int>`)
     * are NOT free values and stay governed by uncompared-revision matching refusals (#10491).
     */
    private fun isFreeJsonValue(schema: Map<String, Any?>, defs: Map<String, Any?>): Boolean {
        val effective = unwrapLoneAlternative(schema, defs) ?: schema
        if (SubtypeIds.declaresUnion(schema) || SchemaCompatibility.ALTERNATIVES.any { it in effective }) return false
        if (!SchemaShapes.admitsObject(effective, defs) || ENUM in effective || CONST in effective) return false
        if (SchemaShapes.parts(effective, defs).any { CLASS_KEYWORD in it }) return false
        if (SchemaShapes.objectProperties(effective, defs).isNotEmpty()) return false
        val additional = SchemaShapes.additionalPropertiesOf(effective, defs)
        return additional == true ||
            (additional is Map<*, *> && additional.keys.all { SchemaShapes.annotates(it.toString()) })
    }

    private fun recordSanctionedDrop(
        oldSchema: Any?,
        oldDefs: Map<String, Any?>,
        enclosing: EnclosingOwner,
        path: String,
        state: WalkState,
    ) {
        val classes = linkedMapOf<String, LostNamesAudit.BodyOrigin>()
        val unions = linkedMapOf<String, LostNamesAudit.BodyOrigin>()
        val origin = LostNamesAudit.BodyOrigin("", HeldBy.records(1))
        walkReachable(oldSchema, oldDefs, enclosing, path, origin, emptyMap(), classes, unions, mutableSetOf())
        state.sanctionedClasses += classes.keys
        state.sanctionedUnions += unions.keys
    }

    private fun walkCollectionMembers(
        old: Map<String, Any?>,
        new: Map<String, Any?>,
        oldDefs: Map<String, Any?>,
        newDefs: Map<String, Any?>,
        enclosing: EnclosingOwner,
        path: String,
        state: WalkState,
    ) {
        if (ITEMS in old && ITEMS in new) {
            walkPair(old[ITEMS], new[ITEMS], oldDefs, newDefs, enclosing, "$path[]", state)
        }
        val oldPrefix = SchemaShapes.requireList(old, PREFIX_ITEMS).orEmpty()
        val newPrefix = SchemaShapes.requireList(new, PREFIX_ITEMS).orEmpty()
        oldPrefix.zip(newPrefix).forEachIndexed { idx, (o, n) ->
            walkPair(o, n, oldDefs, newDefs, enclosing, "$path[$idx]", state)
        }
        val oldAdd = old[ADDITIONAL_PROPERTIES] as? Map<*, *>
        val newAdd = new[ADDITIONAL_PROPERTIES] as? Map<*, *>
        if (oldAdd != null && newAdd != null) {
            walkPair(oldAdd, newAdd, oldDefs, newDefs, enclosing, "$path{}", state)
        }
    }

    fun collectReachable(
        bodies: List<LostNamesAudit.KeptBody>,
        defs: Map<String, Any?>,
        renames: Map<String, Set<String>>,
    ): LostNamesAudit.ReachableKeys {
        val classes = linkedMapOf<String, LostNamesAudit.BodyOrigin>()
        val unions = linkedMapOf<String, LostNamesAudit.BodyOrigin>()
        bodies.forEach { body ->
            val origin = LostNamesAudit.BodyOrigin(body.path, body.held)
            val seen = mutableSetOf<Pair<Any?, String?>>()
            walkReachable(
                mapOf("\$ref" to body.oldSchema),
                defs,
                EnclosingOwner(),
                "",
                origin,
                renames,
                classes,
                unions,
                seen,
            )
        }
        return LostNamesAudit.ReachableKeys(classes, unions)
    }

    private fun walkReachable(
        raw: Any?,
        defs: Map<String, Any?>,
        enclosing: EnclosingOwner,
        path: String,
        origin: LostNamesAudit.BodyOrigin,
        renames: Map<String, Set<String>>,
        classes: MutableMap<String, LostNamesAudit.BodyOrigin>,
        unions: MutableMap<String, LostNamesAudit.BodyOrigin>,
        seen: MutableSet<Pair<Any?, String?>>,
    ) {
        val resolved = SchemaShapes.resolve(raw, defs)
        recordReachableNode(resolved, defs, enclosing, path, origin, renames, classes, unions)
        if (SchemaShapes.refers(raw) && !seen.add(raw to enclosing.oldClass)) return
        val nextCls = objectOwnerClass(resolved, defs)
        val nextEnclosing = if (nextCls != null) enclosing.update(path, nextCls, nextCls) else enclosing
        walkReachableChildren(resolved, defs, nextEnclosing, path, origin, renames, classes, unions, seen)
    }

    private fun recordReachableNode(
        resolved: Map<String, Any?>,
        defs: Map<String, Any?>,
        enclosing: EnclosingOwner,
        path: String,
        origin: LostNamesAudit.BodyOrigin,
        renames: Map<String, Set<String>>,
        classes: MutableMap<String, LostNamesAudit.BodyOrigin>,
        unions: MutableMap<String, LostNamesAudit.BodyOrigin>,
    ) {
        objectOwnerClass(resolved, defs)?.let { cls ->
            val targets = renames[cls].orEmpty().ifEmpty { setOf(cls) }
            targets.forEach { target -> classes.putIfAbsent(target, origin) }
        }
        if (!isPolymorphicNode(resolved, defs)) return
        val keys = listOfNotNull(baseClassOf(resolved, defs), enclosing.keyFor(path, baselineSide = true))
        keys.forEach { key ->
            val owner = key.substringBefore('#')
            val suffix = key.substring(owner.length)
            val targets = renames[owner].orEmpty().ifEmpty { setOf(owner) }
            targets.forEach { target -> unions.putIfAbsent(target + suffix, origin) }
        }
    }

    private fun isPolymorphicNode(resolved: Map<String, Any?>, defs: Map<String, Any?>): Boolean {
        if (SubtypeIds.declaresUnion(resolved)) return true
        val effective = unwrapLoneAlternative(resolved, defs) ?: resolved
        if (SchemaCompatibility.ALTERNATIVES.any { it in effective } || soleMember(effective) != null) return true
        return SubtypeIds.loneSubtypeOf(effective, defs) != null
    }

    private fun walkReachableChildren(
        resolved: Map<String, Any?>,
        defs: Map<String, Any?>,
        enclosing: EnclosingOwner,
        path: String,
        origin: LostNamesAudit.BodyOrigin,
        renames: Map<String, Set<String>>,
        classes: MutableMap<String, LostNamesAudit.BodyOrigin>,
        unions: MutableMap<String, LostNamesAudit.BodyOrigin>,
        seen: MutableSet<Pair<Any?, String?>>,
    ) {
        SchemaShapes.objectProperties(resolved, defs).forEach { (name, propSchema) ->
            walkReachable(propSchema, defs, enclosing, "$path.$name", origin, renames, classes, unions, seen)
        }
        if (ITEMS in resolved) {
            walkReachable(resolved[ITEMS], defs, enclosing, "$path[]", origin, renames, classes, unions, seen)
        }
        SchemaShapes.requireList(resolved, PREFIX_ITEMS).orEmpty().forEachIndexed { idx, item ->
            walkReachable(item, defs, enclosing, "$path[$idx]", origin, renames, classes, unions, seen)
        }
        (resolved[ADDITIONAL_PROPERTIES] as? Map<*, *>)?.let {
            walkReachable(it, defs, enclosing, "$path{}", origin, renames, classes, unions, seen)
        }
        SchemaCompatibility.ALTERNATIVES.forEach { kw ->
            SchemaShapes.requireList(resolved, kw).orEmpty().forEach { alt ->
                walkReachable(alt, defs, enclosing, path, origin, renames, classes, unions, seen)
            }
        }
    }
}
