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

package me.ahoo.wow.manifest.tools

import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SchemaWalk
import me.ahoo.wow.manifest.tools.SchemaShapes.ADDITIONAL_PROPERTIES
import me.ahoo.wow.manifest.tools.SchemaShapes.ITEMS
import me.ahoo.wow.manifest.tools.SchemaShapes.PREFIX_ITEMS
import me.ahoo.wow.manifest.tools.SchemaShapes.REF
import me.ahoo.wow.manifest.tools.SchemaShapes.isReadOnly
import me.ahoo.wow.manifest.tools.SchemaShapes.objectProperties
import me.ahoo.wow.manifest.tools.SchemaShapes.refers
import me.ahoo.wow.manifest.tools.SchemaShapes.requireList
import me.ahoo.wow.manifest.tools.SchemaShapes.resolve
import java.io.File

/**
 * The fields an event of the baseline once had at its current [revision] and later removed (#8486): each entry of
 * [fields] maps a removed property's path relative to the event body (`count`, `line.price`, `tags[].code`) to the
 * JSON Schema it last had, with any `$defs` those schemas refer to snapshotted in [defs] so they stay self-contained
 * across releases even if the current Manifest drops or changes those definitions.
 *
 * Raising the event's `@Revision` clears its tombstones, since its `@Upgrade` reads every record stored at earlier
 * revisions.
 */
internal data class EventTombstone(
    val revision: Int,
    val fields: Map<String, Any?>,
    val defs: Map<String, Any?> = emptyMap(),
)

/**
 * Tracks, serializes and checks per-event removed-field tombstones in a service's [Baseline] (#8486): when a field is
 * removed from an event at the same revision, Wow's JSON ignores the unknown name in older stored records, so the
 * removal breaks only readers; if a later release adds a field of the same name back at that revision with an
 * incompatible shape, older stored records still carry the previous value and fail to load.
 */
internal object EventTombstones {
    private const val REVISION = "revision"
    private const val FIELDS = "fields"
    private const val DEFS = "\$defs"

    /** Decodes [raw] from a baseline JSON object (`eventTombstones`), or empty when absent. */
    fun read(file: File, raw: Any?): Map<String, EventTombstone> {
        if (raw == null) return emptyMap()
        val entries = raw as? Map<*, *> ?: unreadable(
            file,
            "at ${Baseline.EVENT_TOMBSTONES}: expected a JSON object, got ${SchemaShapes.jsonTypeName(raw)}",
        )
        return entries.entries.associate { (key, value) ->
            val eventKey = key.toString()
            val entry = value as? Map<*, *> ?: unreadable(
                file,
                "at ${Baseline.EVENT_TOMBSTONES}.$eventKey: expected a JSON object, got ${SchemaShapes.jsonTypeName(value)}",
            )
            val revision = readRevision(file, eventKey, entry[REVISION])
            val fieldsRaw = entry[FIELDS] as? Map<*, *> ?: unreadable(
                file,
                "at ${Baseline.EVENT_TOMBSTONES}.$eventKey.$FIELDS: expected a JSON object, got " +
                    SchemaShapes.jsonTypeName(entry[FIELDS]),
            )
            val fields = fieldsRaw.entries.associate { (fieldKey, schema) ->
                val path = fieldKey.toString()
                if (schema !is Map<*, *> && schema !is Boolean) {
                    unreadable(
                        file,
                        "at ${Baseline.EVENT_TOMBSTONES}.$eventKey.$FIELDS.$path: expected a JSON Schema object or " +
                            "boolean, got ${SchemaShapes.jsonTypeName(schema)}",
                    )
                }
                path to schema
            }
            val defs = readDefs(file, eventKey, entry[DEFS])
            eventKey to EventTombstone(revision, fields, defs)
        }
    }

    private fun readRevision(file: File, eventKey: String, raw: Any?): Int = when (raw) {
        is Int -> raw
        is Long -> raw.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
            ?: unreadable(
                file,
                "at ${Baseline.EVENT_TOMBSTONES}.$eventKey.$REVISION: expected an integer, got $raw",
            )
        else -> unreadable(
            file,
            "at ${Baseline.EVENT_TOMBSTONES}.$eventKey.$REVISION: expected an integer, got " +
                SchemaShapes.jsonTypeName(raw),
        )
    }

    private fun readDefs(file: File, eventKey: String, raw: Any?): Map<String, Any?> {
        if (raw == null) return emptyMap()
        val map = raw as? Map<*, *> ?: unreadable(
            file,
            "at ${Baseline.EVENT_TOMBSTONES}.$eventKey.$DEFS: expected a JSON object, got ${SchemaShapes.jsonTypeName(raw)}",
        )
        return map.entries.associate { (key, value) -> key.toString() to value }
    }

    private fun unreadable(file: File, reason: String): Nothing = throw UnreadableBaselineException(file, reason)

    /** Encodes [tombstones] into a deterministic sorted JSON tree, omitting empty `$defs`. */
    fun write(tombstones: Map<String, EventTombstone>): Map<String, Any?> =
        tombstones.toSortedMap().mapValues { (_, tombstone) ->
            linkedMapOf<String, Any?>(
                REVISION to tombstone.revision,
                FIELDS to tombstone.fields.toSortedMap(),
            ).also { entry ->
                if (tombstone.defs.isNotEmpty()) {
                    entry[DEFS] = tombstone.defs.toSortedMap()
                }
            }
        }

    /**
     * Computes the tombstones to store alongside [current] given the [existing] baseline:
     * - carries forward prior tombstones of events kept (or renamed via `@Alias`) at the same revision;
     * - adds newly removed fields (top-level and nested) with their snapshotted schemas and reachable `$defs`;
     * - clears a field's tombstone once the event holds a live non-`readOnly` field at that path again (while keeping
     *   tombstones for any sub-fields that were absent in a re-added object);
     * - clears all tombstones of an event whose revision changed, or that was retired/removed.
     */
    fun next(
        existing: Baseline?,
        current: Manifest,
        generatorRevision: Int = SchemaIntrospector.REVISION,
    ): Map<String, EventTombstone> {
        if (existing == null || existing.generatorRevision != generatorRevision) return emptyMap()
        val result = sortedMapOf<String, EventTombstone>()
        current.contexts.forEach { currentContext ->
            val oldContext = existing.manifest.contexts.firstOrNull { it.name == currentContext.name }
                ?: return@forEach
            currentContext.aggregates.forEach { currentAgg ->
                val oldAgg = oldContext.aggregates.firstOrNull { it.name == currentAgg.name } ?: return@forEach
                val scope = "${currentContext.name}.${currentAgg.name}"
                val same = { left: String, right: String -> sameStoredName(scope, left, right) }
                currentAgg.events.forEach { currentEvent ->
                    val oldEvent = oldAgg.events.firstOrNull { it.name == currentEvent.name }
                        ?: oldAgg.events.firstOrNull { old -> currentEvent.aliases.any { same(old.name, it) } }
                        ?: return@forEach
                    if (currentEvent.revision != oldEvent.revision) return@forEach
                    val prior = existing.eventTombstones["$scope.${oldEvent.name}"]
                        ?.takeIf { it.revision == currentEvent.revision }
                    nextForEvent(oldEvent, currentEvent, existing.manifest.defs, current.defs, prior)?.let {
                        result["$scope.${currentEvent.name}"] = it
                    }
                }
            }
        }
        return result
    }

    private fun nextForEvent(
        oldEvent: EventManifest,
        currentEvent: EventManifest,
        oldDefs: Map<String, Any?>,
        currentDefs: Map<String, Any?>,
        prior: EventTombstone?,
    ): EventTombstone? {
        val fields = prior?.fields?.toMutableMap() ?: linkedMapOf()
        val defs = prior?.defs?.toMutableMap() ?: linkedMapOf()
        val liveCurrent = collectLiveProperties(mapOf(REF to currentEvent.schema), currentDefs)
        // A field re-added as a live (non-readOnly) property is now guarded by the current schema; preserve tombstones
        // for any sub-fields of a tombstoned object that the re-added object leaves out.
        fields.keys.toList().forEach { path ->
            val liveSchema = liveCurrent[path] ?: return@forEach
            val priorSchema = fields.remove(path)
            recordRemoved(path, priorSchema, liveSchema, defs, currentDefs, fields, defs)
        }
        recordRemoved(
            prefix = "",
            oldRaw = mapOf(REF to oldEvent.schema),
            newRaw = mapOf(REF to currentEvent.schema),
            oldDefs = oldDefs,
            newDefs = currentDefs,
            fields = fields,
            tombstoneDefs = defs,
        )
        if (fields.isEmpty()) return null
        val prunedDefs = pruneDefs(fields.values, defs)
        return EventTombstone(currentEvent.revision, fields.toSortedMap(), prunedDefs.toSortedMap())
    }

    /**
     * Compares live (non-`readOnly`) properties of [current] against [tombstone] at the same revision as stored
     * records ([SchemaDirection.STORED]), returning any [ChangeKind.UNREADABLE] incompatibilities.
     */
    fun check(
        path: String,
        baseline: EventManifest,
        current: EventManifest,
        tombstone: EventTombstone?,
        currentDefs: Map<String, Any?>,
        baselineSource: String,
        currentSource: String,
    ): List<ManifestChange> {
        if (tombstone == null || tombstone.revision != baseline.revision || current.revision > baseline.revision) {
            return emptyList()
        }
        val live = collectLiveProperties(mapOf(REF to current.schema), currentDefs)
        if (live.isEmpty()) return emptyList()
        val comparator = SchemaCompatibility(tombstone.defs, currentDefs, baselineSource, currentSource)
        return tombstone.fields.entries.flatMap { (fieldPath, oldSchema) ->
            val newSchema = live[fieldPath] ?: return@flatMap emptyList()
            val fullPath = "$path.schema.$fieldPath"
            comparator.Comparison(SchemaDirection.STORED, commandBody = false)
                .also { it.compare(fullPath, oldSchema, newSchema, null) }
                .reported
                .filter { it.kind == ChangeKind.UNREADABLE }
                .map { change ->
                    change.copy(
                        description = "${change.description}: field '$fieldPath' was previously removed from " +
                            "${baseline.name} at revision ${baseline.revision}, so records stored before its removal " +
                            "still hold its earlier value and no longer read as written. Raise the event's " +
                            "@Revision, with its @Upgrade from revision ${baseline.revision}, or use a new field name",
                    )
                }
        }
    }

    /** Collects every live (non-`readOnly`) property schema reachable from [root], keyed by its relative path. */
    private fun collectLiveProperties(
        root: Any?,
        defs: Map<String, Any?>,
        prefix: String = "",
        seen: MutableSet<Any?> = mutableSetOf(),
        out: MutableMap<String, Any?> = linkedMapOf(),
    ): Map<String, Any?> {
        if (refers(root) && !seen.add(root)) return out
        val resolved = resolve(root, defs)
        if (resolved === SchemaShapes.FALSE) return out
        objectProperties(resolved, defs).forEach { (name, prop) ->
            val propPath = if (prefix.isEmpty()) name else "$prefix.$name"
            if (!isReadOnly(prop, defs)) {
                out[propPath] = prop
                collectLiveProperties(prop, defs, propPath, seen, out)
            }
        }
        if (ITEMS in resolved) {
            collectLiveProperties(resolved[ITEMS], defs, "$prefix[]", seen, out)
        }
        val additional = resolved[ADDITIONAL_PROPERTIES]
        if (additional is Map<*, *>) {
            collectLiveProperties(additional, defs, "$prefix{}", seen, out)
        }
        requireList(resolved, PREFIX_ITEMS)?.forEachIndexed { index, item ->
            collectLiveProperties(item, defs, "$prefix[$index]", seen, out)
        }
        if (refers(root)) seen.remove(root)
        return out
    }

    /** Walks [oldRaw] and [newRaw] in parallel and snapshots every property removed from [oldRaw] into [fields]. */
    private fun recordRemoved(
        prefix: String,
        oldRaw: Any?,
        newRaw: Any?,
        oldDefs: Map<String, Any?>,
        newDefs: Map<String, Any?>,
        fields: MutableMap<String, Any?>,
        tombstoneDefs: MutableMap<String, Any?>,
        seen: MutableSet<Pair<Any?, Any?>> = mutableSetOf(),
    ) {
        val pair = if (refers(oldRaw) && refers(newRaw)) oldRaw to newRaw else null
        if (pair != null && !seen.add(pair)) return
        val old = resolve(oldRaw, oldDefs)
        val new = resolve(newRaw, newDefs)
        if (old !== SchemaShapes.FALSE && new !== SchemaShapes.FALSE) {
            recordRemovedProperties(prefix, old, new, oldDefs, newDefs, fields, tombstoneDefs, seen)
            recordRemovedContainers(prefix, old, new, oldDefs, newDefs, fields, tombstoneDefs, seen)
        }
        if (pair != null) seen.remove(pair)
    }

    private fun recordRemovedProperties(
        prefix: String,
        old: Map<String, Any?>,
        new: Map<String, Any?>,
        oldDefs: Map<String, Any?>,
        newDefs: Map<String, Any?>,
        fields: MutableMap<String, Any?>,
        tombstoneDefs: MutableMap<String, Any?>,
        seen: MutableSet<Pair<Any?, Any?>>,
    ) {
        val oldProps = objectProperties(old, oldDefs)
        val newProps = objectProperties(new, newDefs)
        oldProps.forEach { (name, oldProp) ->
            val propPath = if (prefix.isEmpty()) name else "$prefix.$name"
            if (name !in newProps) {
                fields[propPath] = snapshot(oldProp, oldDefs, tombstoneDefs)
            } else {
                recordRemoved(propPath, oldProp, newProps[name], oldDefs, newDefs, fields, tombstoneDefs, seen)
            }
        }
    }

    private fun recordRemovedContainers(
        prefix: String,
        old: Map<String, Any?>,
        new: Map<String, Any?>,
        oldDefs: Map<String, Any?>,
        newDefs: Map<String, Any?>,
        fields: MutableMap<String, Any?>,
        tombstoneDefs: MutableMap<String, Any?>,
        seen: MutableSet<Pair<Any?, Any?>>,
    ) {
        if (ITEMS in old && ITEMS in new) {
            recordRemoved("$prefix[]", old[ITEMS], new[ITEMS], oldDefs, newDefs, fields, tombstoneDefs, seen)
        }
        val oldAdditional = old[ADDITIONAL_PROPERTIES]
        val newAdditional = new[ADDITIONAL_PROPERTIES]
        if (oldAdditional is Map<*, *> && newAdditional is Map<*, *>) {
            recordRemoved("$prefix{}", oldAdditional, newAdditional, oldDefs, newDefs, fields, tombstoneDefs, seen)
        }
        val oldPrefix = requireList(old, PREFIX_ITEMS)
        val newPrefix = requireList(new, PREFIX_ITEMS)
        if (oldPrefix != null && newPrefix != null) {
            for (index in 0 until minOf(oldPrefix.size, newPrefix.size)) {
                recordRemoved(
                    "$prefix[$index]",
                    oldPrefix[index],
                    newPrefix[index],
                    oldDefs,
                    newDefs,
                    fields,
                    tombstoneDefs,
                    seen,
                )
            }
        }
    }

    /**
     * Snapshots [schema] and all `$defs` it transitively references from [sourceDefs] into [targetDefs], renaming any
     * `$defs` key that collides with a different definition already in [targetDefs].
     */
    private fun snapshot(
        schema: Any?,
        sourceDefs: Map<String, Any?>,
        targetDefs: MutableMap<String, Any?>,
    ): Any? {
        val directKeys = SchemaWalk.schemaRefs(schema).map(Manifest::schemaKey)
        if (directKeys.isEmpty()) return schema
        val reachable = SchemaWalk.reachable(directKeys, sourceDefs)
        if (reachable.isEmpty()) return schema
        val renames = linkedMapOf<String, String>()
        reachable.forEach { (key, def) ->
            val existing = targetDefs[key]
            if (existing != null && existing != def) {
                var suffix = 2
                var candidate = "$key#$suffix"
                while (candidate in targetDefs && targetDefs[candidate] != def) {
                    suffix++
                    candidate = "$key#$suffix"
                }
                renames[key] = candidate
            }
        }
        val rewrite = { value: Any? -> if (renames.isEmpty()) value else rewriteRefs(value, renames) }
        reachable.forEach { (key, def) ->
            targetDefs[renames[key] ?: key] = rewrite(def)
        }
        return rewrite(schema)
    }

    private fun rewriteRefs(node: Any?, renames: Map<String, String>): Any? = when (node) {
        is Map<*, *> -> node.entries.associateTo(linkedMapOf()) { (k, v) ->
            val key = k.toString()
            val rewritten = if (key == REF && v is String && Manifest.isSchemaRef(v)) {
                val target = Manifest.schemaKey(v)
                renames[target]?.let(Manifest::schemaRef) ?: v
            } else {
                rewriteRefs(v, renames)
            }
            key to rewritten
        }
        is List<*> -> node.map { rewriteRefs(it, renames) }
        else -> node
    }

    private fun pruneDefs(schemas: Collection<Any?>, defs: Map<String, Any?>): Map<String, Any?> {
        if (defs.isEmpty()) return emptyMap()
        val roots = schemas.flatMap(SchemaWalk::schemaRefs).map(Manifest::schemaKey)
        return SchemaWalk.reachable(roots, defs)
    }
}
