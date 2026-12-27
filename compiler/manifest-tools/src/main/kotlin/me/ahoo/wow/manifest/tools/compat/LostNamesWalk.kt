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

import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ADDITIONAL_PROPERTIES
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ITEMS
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.PREFIX_ITEMS

internal object LostNamesWalk {
    fun walkParallelBodies(
        kept: List<LostNamesAudit.KeptBody>,
        oldDefs: Map<String, Any?>,
        newDefs: Map<String, Any?>,
    ): LostNamesAudit.ParallelWalkResult {
        val renames = linkedMapOf<String, String>()
        val unionToPlain = linkedMapOf<String, String>()
        val seen = mutableSetOf<Pair<Any?, Any?>>()
        kept.forEach { body ->
            walkPair(
                mapOf("\$ref" to body.oldSchema),
                mapOf("\$ref" to body.newSchema),
                oldDefs,
                newDefs,
                EnclosingOwner(),
                "",
                renames,
                unionToPlain,
                seen,
            )
        }
        return LostNamesAudit.ParallelWalkResult(renames, unionToPlain)
    }

    private fun walkPair(
        oldRaw: Any?,
        newRaw: Any?,
        oldDefs: Map<String, Any?>,
        newDefs: Map<String, Any?>,
        enclosing: EnclosingOwner,
        path: String,
        renames: MutableMap<String, String>,
        unionToPlain: MutableMap<String, String>,
        seen: MutableSet<Pair<Any?, Any?>>,
    ) {
        val pair = if (SchemaShapes.refers(oldRaw) && SchemaShapes.refers(newRaw)) oldRaw to newRaw else null
        if (pair != null && !seen.add(pair)) return
        val old = SchemaShapes.resolve(oldRaw, oldDefs)
        val new = SchemaShapes.resolve(newRaw, newDefs)
        val unionOld = asUnionAgainst(old, new, oldDefs)
        val unionNew = asUnionAgainst(new, old, newDefs)
        val oldIsUnion = SchemaCompatibility.ALTERNATIVES.any { it in unionOld }
        val newIsUnion = SchemaCompatibility.ALTERNATIVES.any { it in unionNew }
        recordPairMapping(old, new, oldIsUnion, newIsUnion, oldDefs, newDefs, enclosing, path, renames, unionToPlain)
        val nextEnclosing = nextEnclosing(enclosing, path, old, new, oldDefs, newDefs)
        if (oldIsUnion && newIsUnion) {
            walkUnionAlternatives(
                unionOld,
                unionNew,
                oldDefs,
                newDefs,
                nextEnclosing,
                path,
                renames,
                unionToPlain,
                seen,
            )
        }
        walkObjectMembers(old, new, oldDefs, newDefs, nextEnclosing, path, renames, unionToPlain, seen)
        walkCollectionMembers(old, new, oldDefs, newDefs, nextEnclosing, path, renames, unionToPlain, seen)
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
        renames: MutableMap<String, String>,
        unionToPlain: MutableMap<String, String>,
    ) {
        val oldCls = objectOwnerClass(old, oldDefs)
        val newCls = objectOwnerClass(new, newDefs)
        recordRename(oldCls, newCls, renames)
        if (oldIsUnion && newIsUnion) {
            recordRename(baseClassOf(old, oldDefs), baseClassOf(new, newDefs), renames)
        }
        val oldUnion = oldIsUnion || soleMember(old) != null
        val becamePlain = oldUnion && !newIsUnion && soleMember(new) == null
        if (becamePlain && newCls != null) {
            listOfNotNull(baseClassOf(old, oldDefs), enclosing.keyFor(path, baselineSide = true)).forEach { key ->
                unionToPlain.putIfAbsent(key, newCls)
            }
        }
    }

    private fun recordRename(oldName: String?, newName: String?, renames: MutableMap<String, String>) {
        if (oldName != null && newName != null && oldName != newName) renames.putIfAbsent(oldName, newName)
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
        renames: MutableMap<String, String>,
        unionToPlain: MutableMap<String, String>,
        seen: MutableSet<Pair<Any?, Any?>>,
    ) {
        val (before, after) = SubtypeIds.paired(old, oldDefs, new, newDefs)
        val afterById = after.mapNotNull { sub -> sub.id?.let { it to sub } }.toMap()
        before.forEach { oldSub ->
            val newSub = oldSub.id?.let(afterById::get) ?: return@forEach
            walkPair(oldSub.body, newSub.body, oldDefs, newDefs, enclosing, path, renames, unionToPlain, seen)
        }
    }

    private fun walkObjectMembers(
        old: Map<String, Any?>,
        new: Map<String, Any?>,
        oldDefs: Map<String, Any?>,
        newDefs: Map<String, Any?>,
        enclosing: EnclosingOwner,
        path: String,
        renames: MutableMap<String, String>,
        unionToPlain: MutableMap<String, String>,
        seen: MutableSet<Pair<Any?, Any?>>,
    ) {
        val oldProps = SchemaShapes.objectProperties(old, oldDefs)
        val newProps = SchemaShapes.objectProperties(new, newDefs)
        if (oldProps.isEmpty() || newProps.isEmpty()) return
        val newReads = ObjectReads(new, newDefs)
        oldProps.forEach { (oldName, oldSchema) ->
            val targetName = when {
                oldName in newProps -> oldName
                else -> newReads.of(oldName).by.singleOrNull()?.takeIf { it in newProps }
            } ?: return@forEach
            val childOwner = enclosing.withAlias(oldName, targetName)
            walkPair(
                oldSchema,
                newProps[targetName],
                oldDefs,
                newDefs,
                childOwner,
                "$path.$targetName",
                renames,
                unionToPlain,
                seen,
            )
        }
    }

    private fun walkCollectionMembers(
        old: Map<String, Any?>,
        new: Map<String, Any?>,
        oldDefs: Map<String, Any?>,
        newDefs: Map<String, Any?>,
        enclosing: EnclosingOwner,
        path: String,
        renames: MutableMap<String, String>,
        unionToPlain: MutableMap<String, String>,
        seen: MutableSet<Pair<Any?, Any?>>,
    ) {
        if (ITEMS in old && ITEMS in new) {
            walkPair(old[ITEMS], new[ITEMS], oldDefs, newDefs, enclosing, "$path[]", renames, unionToPlain, seen)
        }
        val oldPrefix = SchemaShapes.requireList(old, PREFIX_ITEMS).orEmpty()
        val newPrefix = SchemaShapes.requireList(new, PREFIX_ITEMS).orEmpty()
        oldPrefix.zip(newPrefix).forEachIndexed { idx, (o, n) ->
            walkPair(o, n, oldDefs, newDefs, enclosing, "$path[$idx]", renames, unionToPlain, seen)
        }
        val oldAdd = old[ADDITIONAL_PROPERTIES] as? Map<*, *>
        val newAdd = new[ADDITIONAL_PROPERTIES] as? Map<*, *>
        if (oldAdd != null && newAdd != null) {
            walkPair(oldAdd, newAdd, oldDefs, newDefs, enclosing, "$path{}", renames, unionToPlain, seen)
        }
    }

    fun collectReachable(
        bodies: List<LostNamesAudit.KeptBody>,
        defs: Map<String, Any?>,
        renames: Map<String, String>,
    ): LostNamesAudit.ReachableKeys {
        val classes = linkedMapOf<String, LostNamesAudit.BodyOrigin>()
        val unions = linkedMapOf<String, LostNamesAudit.BodyOrigin>()
        bodies.forEach { body ->
            val origin = LostNamesAudit.BodyOrigin(body.path, body.held)
            val seen = mutableSetOf<Any?>()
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
        renames: Map<String, String>,
        classes: MutableMap<String, LostNamesAudit.BodyOrigin>,
        unions: MutableMap<String, LostNamesAudit.BodyOrigin>,
        seen: MutableSet<Any?>,
    ) {
        if (SchemaShapes.refers(raw) && !seen.add(raw)) return
        val resolved = SchemaShapes.resolve(raw, defs)
        recordReachableNode(resolved, defs, enclosing, path, origin, renames, classes, unions)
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
        renames: Map<String, String>,
        classes: MutableMap<String, LostNamesAudit.BodyOrigin>,
        unions: MutableMap<String, LostNamesAudit.BodyOrigin>,
    ) {
        objectOwnerClass(resolved, defs)?.let { cls ->
            classes.putIfAbsent(renames[cls] ?: cls, origin)
        }
        if (!isPolymorphicNode(resolved, defs)) return
        val keys = listOfNotNull(baseClassOf(resolved, defs), enclosing.keyFor(path, baselineSide = true))
        keys.forEach { key ->
            val owner = key.substringBefore('#')
            val mapped = (renames[owner] ?: owner) + key.substring(owner.length)
            unions.putIfAbsent(mapped, origin)
        }
    }

    private fun isPolymorphicNode(resolved: Map<String, Any?>, defs: Map<String, Any?>): Boolean {
        if (SchemaCompatibility.ALTERNATIVES.any { it in resolved } || soleMember(resolved) != null) return true
        return isObject(resolved, defs) && SubtypeIds.typeIdPropertyOf(resolved, defs) != null
    }

    private fun walkReachableChildren(
        resolved: Map<String, Any?>,
        defs: Map<String, Any?>,
        enclosing: EnclosingOwner,
        path: String,
        origin: LostNamesAudit.BodyOrigin,
        renames: Map<String, String>,
        classes: MutableMap<String, LostNamesAudit.BodyOrigin>,
        unions: MutableMap<String, LostNamesAudit.BodyOrigin>,
        seen: MutableSet<Any?>,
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
