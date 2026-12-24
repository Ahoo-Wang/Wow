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

import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SchemaWalk
import me.ahoo.wow.manifest.tools.ChangeKind
import me.ahoo.wow.manifest.tools.ManifestChange
import me.ahoo.wow.manifest.tools.SchemaDirection
import me.ahoo.wow.manifest.tools.compat.StoredPlaces.holdsOthers
import me.ahoo.wow.manifest.tools.compat.StoredPlaces.isObject
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ADDITIONAL_PROPERTIES
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ITEMS
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.PREFIX_ITEMS
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.REF
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.covers
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.effectiveTypes
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.isReadOnly
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.objectProperties
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.refers
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.requireList
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.resolve
import me.ahoo.wow.manifest.tools.schema.StoredNames
import java.io.File

/**
 * The fields an event of the baseline once had at its current [revision] and later removed (#8486): each entry of
 * [fields] maps a removed property's path relative to the event body (`count`, `line.price`, `tags[].code`, and in an
 * alternative of a polymorphic value, named by its type id, `payment.anyOf[kind="card"].number`:
 * [TombstoneAlternatives]) to the JSON Schema it last had, with any `$defs` those schemas refer to snapshotted in
 * [defs] so they stay self-contained across releases even if the current Manifest drops or changes those definitions.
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
 * removed from an event at the same revision, Wow's JSON ignores the unknown name in older stored records, which the
 * event's class has to answer for ([lostEventFields]); if a later release adds a field of the same name back at that
 * revision with an incompatible shape, older stored records still carry the previous value and fail to load. The walk
 * that keeps and checks the removed fields ([nextRemoved], [readded]) and the reading of an entry serve the body of a
 * command timers store as well ([StoredCommands], #8837).
 */
internal object EventTombstones {
    private const val REVISION = "revision"
    const val FIELDS = "fields"
    const val DEFS = "\$defs"

    /** Decodes [raw] from a baseline JSON object (`eventTombstones`), or empty when absent. */
    fun read(file: File, raw: Any?): Map<String, EventTombstone> =
        entries(file, Baseline.EVENT_TOMBSTONES, raw).mapValues { (eventKey, entry) ->
            val at = "${Baseline.EVENT_TOMBSTONES}.$eventKey"
            EventTombstone(
                readRevision(file, at, entry[REVISION]),
                readFields(file, at, entry[FIELDS], optional = false),
                readDefs(file, at, entry[DEFS]),
            )
        }

    /** The entries of the baseline's member [member], each a JSON object by its key; empty when [raw] is absent. */
    fun entries(file: File, member: String, raw: Any?): Map<String, Map<*, *>> {
        if (raw == null) return emptyMap()
        val entries = raw as? Map<*, *> ?: unreadable(
            file,
            "at $member: expected a JSON object, got ${SchemaShapes.jsonTypeName(raw)}",
        )
        return entries.entries.associate { (key, value) ->
            val entryKey = key.toString()
            val entry = value as? Map<*, *> ?: unreadable(
                file,
                "at $member.$entryKey: expected a JSON object, got ${SchemaShapes.jsonTypeName(value)}",
            )
            entryKey to entry
        }
    }

    /**
     * The removed fields of the entry at [at], each the JSON Schema it last had by its path; empty when [raw] is absent
     * and [optional].
     */
    fun readFields(file: File, at: String, raw: Any?, optional: Boolean): Map<String, Any?> {
        if (raw == null && optional) return emptyMap()
        val fields = raw as? Map<*, *> ?: unreadable(
            file,
            "at $at.$FIELDS: expected a JSON object, got ${SchemaShapes.jsonTypeName(raw)}",
        )
        return fields.entries.associate { (fieldKey, schema) ->
            val path = fieldKey.toString()
            if (schema !is Map<*, *> && schema !is Boolean) {
                unreadable(
                    file,
                    "at $at.$FIELDS.$path: expected a JSON Schema object or boolean, got " +
                        SchemaShapes.jsonTypeName(schema),
                )
            }
            path to schema
        }
    }

    private fun readRevision(file: File, at: String, raw: Any?): Int = when (raw) {
        is Int -> raw
        is Long -> raw.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
            ?: unreadable(file, "at $at.$REVISION: expected an integer, got $raw")
        else -> unreadable(file, "at $at.$REVISION: expected an integer, got ${SchemaShapes.jsonTypeName(raw)}")
    }

    /** The `$defs` of the entry at [at], which its fields' schemas refer to; empty when [raw] is absent. */
    fun readDefs(file: File, at: String, raw: Any?): Map<String, Any?> {
        if (raw == null) return emptyMap()
        val map = raw as? Map<*, *> ?: unreadable(
            file,
            "at $at.$DEFS: expected a JSON object, got ${SchemaShapes.jsonTypeName(raw)}",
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
     * - carries forward prior tombstones of events kept (or renamed via `@Alias`) at the same revision, including
     *   across a schema generator revision change without comparing schemas of different generator revisions (#8944);
     * - adds newly removed fields (top-level and nested) with their snapshotted schemas and reachable `$defs` when on
     *   the same schema generator revision, and each former name (`@JsonAlias`) its property lists no more;
     * - clears a field's tombstone once the event holds a live non-`readOnly` field at that path again (while keeping
     *   tombstones for any sub-fields that were absent in a re-added object);
     * - clears all tombstones of an event whose revision changed, or that was retired/removed.
     */
    fun next(
        existing: Baseline?,
        current: Manifest,
        generatorRevision: Int = SchemaIntrospector.REVISION,
    ): Map<String, EventTombstone> {
        if (existing == null) return emptyMap()
        val revisionChanged = existing.generatorRevision != generatorRevision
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
                    val (fields, defs) = if (revisionChanged) {
                        carryPrior(prior?.fields.orEmpty(), prior?.defs.orEmpty())
                    } else {
                        nextRemoved(
                            oldEvent.schema,
                            currentEvent.schema,
                            existing.manifest.defs,
                            current.defs,
                            prior?.fields.orEmpty(),
                            prior?.defs.orEmpty(),
                        )
                    }
                    if (fields.isNotEmpty()) {
                        result["$scope.${currentEvent.name}"] = EventTombstone(currentEvent.revision, fields, defs)
                    }
                }
            }
        }
        return result
    }

    /**
     * Carries [priorFields] and their reachable [priorDefs] across a schema generator revision change without
     * comparing schemas from different generator revisions (#8944).
     */
    internal fun carryPrior(
        priorFields: Map<String, Any?>,
        priorDefs: Map<String, Any?>,
    ): Pair<Map<String, Any?>, Map<String, Any?>> =
        priorFields.toSortedMap() to pruneDefs(priorFields.values, priorDefs).toSortedMap()

    /**
     * The fields a stored body has lost, as the baseline keeps them once the body's schema moves from [oldSchema] to
     * [newSchema]: [priorFields] (with their [priorDefs]) and each field [newSchema] removes, with its last schema, a
     * key kept at a type's own path named by the alternative its values are read as where [newSchema] makes the type
     * a union ([OwnPathKeys.persisted], #8980), less each that [newSchema] holds again, with the sub-fields the re-added
     * object leaves out; then the `$defs` those schemas reach. Both sorted, either empty. A field [newSchema] computes
     * and the old one stored is removed as well: nothing reads the stored value back. What is lost under no name a key
     * tells is added to [closed], by its path ([recordRemoved]).
     */
    fun nextRemoved(
        oldSchema: String,
        newSchema: String,
        oldDefs: Map<String, Any?>,
        currentDefs: Map<String, Any?>,
        priorFields: Map<String, Any?>,
        priorDefs: Map<String, Any?>,
        closed: MutableMap<String, Untold> = mutableMapOf(),
    ): Pair<Map<String, Any?>, Map<String, Any?>> {
        val fields = priorFields.toMutableMap()
        val defs = priorDefs.toMutableMap()
        val liveCurrent by lazy { StoredPlaces.live(newSchema, currentDefs) }
        // A field re-added as a live (non-readOnly) property is now guarded by the current schema; preserve tombstones
        // for any sub-fields of a tombstoned object that the re-added object leaves out.
        val readded = { paths: List<String> ->
            paths.forEach { path ->
                val liveSchema = liveCurrent[path]?.schema ?: return@forEach
                val priorSchema = fields.remove(path)
                recordRemoved(path, priorSchema, liveSchema, defs, currentDefs, fields, defs, closed)
            }
        }
        readded(fields.keys.toList())
        recordRemoved(
            prefix = "",
            oldRaw = mapOf(REF to oldSchema),
            newRaw = mapOf(REF to newSchema),
            oldDefs = oldDefs,
            newDefs = currentDefs,
            fields = fields,
            tombstoneDefs = defs,
            closed = closed,
        )
        // A key moved onto a field the type's one subtype holds again is cleared as such a field is.
        val moved = OwnPathKeys.persisted(fields, defs, oldSchema, oldDefs, newSchema, currentDefs)
            .filterValues { it !in fields }
            .map { (key, readAs) -> readAs.also { fields[it] = fields.remove(key) } }
        readded(moved)
        return fields.toSortedMap() to pruneDefs(fields.values, defs).toSortedMap()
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
        baselineDefs: Map<String, Any?>,
        currentDefs: Map<String, Any?>,
        baselineSource: String,
        currentSource: String,
    ): List<ManifestChange> {
        if (tombstone == null || tombstone.revision != baseline.revision || current.revision > baseline.revision) {
            return emptyList()
        }
        val comparator = SchemaCompatibility(tombstone.defs, currentDefs, baselineSource, currentSource)
        val bodies = baseline.schema to baselineDefs
        return readded("$path.schema", bodies, current.schema, tombstone.fields, comparator) { fieldPath, change ->
            change.copy(
                description = "${change.description}: field '$fieldPath' was previously removed from " +
                    "${baseline.name} at revision ${baseline.revision}, so records stored before its removal " +
                    "still hold its earlier value and no longer read as written. Raise the event's " +
                    "@Revision, with its @Upgrade from revision ${baseline.revision}, or use a new field name",
            )
        }
    }

    /**
     * Each field of [removed] that the body of [currentSchema] holds again as a live property, compared with the schema
     * it last had as a stored value is ([SchemaDirection.STORED]) by [comparator], whose baseline `$defs` are those
     * [removed]'s schemas reach: its [ChangeKind.UNREADABLE] changes, at [schemaPath] and the path the comparison of the
     * two bodies reports the field at (an alternative by its index), each as [describe] words it for the field, by the
     * key the baseline keeps. A key kept at a type's own path is read as the alternative its values are read as, which
     * the baseline's body tells ([baseline], its schema and its `$defs`; [OwnPathKeys.read], #8980).
     */
    fun readded(
        schemaPath: String,
        baseline: Pair<String, Map<String, Any?>>,
        currentSchema: String,
        removed: Map<String, Any?>,
        comparator: SchemaCompatibility,
        describe: (String, ManifestChange) -> ManifestChange,
    ): List<ManifestChange> {
        if (removed.isEmpty()) return emptyList()
        val live = StoredPlaces.live(currentSchema, comparator.currentDefs)
        val places = live.keys.associateWith(TombstoneAlternatives::placed)
        val (baselineSchema, baselineDefs) = baseline
        val readAs = OwnPathKeys.read(
            removed,
            comparator.baselineDefs,
            baselineSchema,
            baselineDefs,
            currentSchema,
            comparator.currentDefs,
        )
        return removed.entries.flatMap { (fieldPath, oldSchema) ->
            val key = readAs[fieldPath] ?: fieldPath
            (live[key]?.let(::listOf) ?: atStoredPlace(key, live, places)).flatMap { field ->
                comparator.Comparison(SchemaDirection.STORED, commandBody = false)
                    .also { it.compare("$schemaPath.${field.at}", oldSchema, field.schema, null) }
                    .reported
                    .filter { it.kind == ChangeKind.UNREADABLE }
                    .map { describe(fieldPath, it) }
            }
        }
    }

    /**
     * The live fields a removed field no live field has the key of is checked against: those at its place in the
     * stored JSON that name, wherever both name one, the same alternatives ([TombstoneAlternatives.Placed.agrees]), so
     * that a field keeps its name taken when a type on its path becomes polymorphic, stops being so, or gains or loses
     * its one subtype's place among several, at any depth (#8960); [places] are the live keys read so.
     */
    private fun atStoredPlace(
        key: String,
        live: Map<String, LiveProperty>,
        places: Map<String, TombstoneAlternatives.Placed>,
    ): List<LiveProperty> {
        val removed = TombstoneAlternatives.placed(key)
        return live.filterKeys { removed.agrees(places.getValue(it)) }.values.toList()
    }

    /** [segment] after [prefix], a property's name or an alternative's segment joined by a dot; none for an empty one. */
    fun join(prefix: String, segment: String): String = when {
        prefix.isEmpty() -> segment
        segment.isEmpty() -> prefix
        else -> "$prefix.$segment"
    }

    /**
     * Walks [oldRaw] and [newRaw] in parallel and snapshots every property removed from [oldRaw] into [fields]. What a
     * key does not tell is added to [closed] by its path, with what it is ([Untold]).
     */
    fun recordRemoved(
        prefix: String,
        oldRaw: Any?,
        newRaw: Any?,
        oldDefs: Map<String, Any?>,
        newDefs: Map<String, Any?>,
        fields: MutableMap<String, Any?>,
        tombstoneDefs: MutableMap<String, Any?>,
        closed: MutableMap<String, Untold>,
        seen: MutableSet<Pair<Any?, Any?>> = mutableSetOf(),
    ) {
        val pair = if (refers(oldRaw) && refers(newRaw)) oldRaw to newRaw else null
        if (pair != null && !seen.add(pair)) return
        val resolvedOld = resolve(oldRaw, oldDefs)
        val resolvedNew = resolve(newRaw, newDefs)
        // A type that has one subtype against no union: its one subtype, at the type's own key (#8960).
        val soleOld = TombstoneAlternatives.atOwnKey(resolvedOld, oldDefs, resolvedNew)
        val soleNew = TombstoneAlternatives.atOwnKey(resolvedNew, newDefs, resolvedOld)
        if (soleOld != null || soleNew != null) {
            val (old, new) = (soleOld ?: oldRaw) to (soleNew ?: newRaw)
            recordRemoved(prefix, old, new, oldDefs, newDefs, fields, tombstoneDefs, closed, seen)
        } else {
            // A type that has one subtype against a union, read as the comparison reads it: a union of that one.
            val old = asUnionAgainst(resolvedOld, resolvedNew)
            val new = asUnionAgainst(resolvedNew, resolvedOld)
            if (old !== SchemaShapes.FALSE && new !== SchemaShapes.FALSE) {
                recordRemovedProperties(prefix, old, new, oldDefs, newDefs, fields, tombstoneDefs, closed, seen)
                recordRemovedContainers(prefix, old, new, oldDefs, newDefs, fields, tombstoneDefs, closed, seen)
                recordRemovedAlternatives(prefix, old, new, oldDefs, newDefs, fields, tombstoneDefs, closed, seen)
            }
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
        closed: MutableMap<String, Untold>,
        seen: MutableSet<Pair<Any?, Any?>>,
    ) {
        val oldProps = objectProperties(old, oldDefs)
        val newProps = objectProperties(new, newDefs)
        val reads = { name: String -> name in newProps && !isReadOnly(newProps[name], newDefs) }
        val remove = { name: String, schema: Any?, known: Boolean ->
            val propPath = join(prefix, name)
            if (propPath !in fields || !known) fields[propPath] = snapshot(schema, oldDefs, tombstoneDefs)
            if (name.any { it in PATH_MARKS } && !isTold(schema, oldDefs)) closed[propPath] = Untold.NAME
        }
        oldProps.forEach { (name, oldProp) ->
            val computed = isReadOnly(oldProp, oldDefs)
            if (name !in newProps || !reads(name) && !computed) {
                // What a removed computed property last was says nothing of a value stored before it was computed.
                remove(name, oldProp, computed)
            } else {
                val propPath = join(prefix, name)
                recordRemoved(propPath, oldProp, newProps[name], oldDefs, newDefs, fields, tombstoneDefs, closed, seen)
            }
        }
        // A former name (`@JsonAlias`) its property lists no more: the records may hold it, with a value that property
        // read, which says less of it than what is recorded.
        val readNow = StoredNames.takenOver(SchemaShapes.parts(new, newDefs), newProps)
        StoredNames.takenOver(SchemaShapes.parts(old, oldDefs), oldProps)
            .filter { (name, reader) -> readNow[name] != reader && !reads(name) }
            .forEach { (name, reader) -> remove(name, oldProps[reader], true) }
    }

    private fun recordRemovedContainers(
        prefix: String,
        old: Map<String, Any?>,
        new: Map<String, Any?>,
        oldDefs: Map<String, Any?>,
        newDefs: Map<String, Any?>,
        fields: MutableMap<String, Any?>,
        tombstoneDefs: MutableMap<String, Any?>,
        closed: MutableMap<String, Untold>,
        seen: MutableSet<Pair<Any?, Any?>>,
    ) {
        if (holdsOthers(old, oldDefs) && !holdsOthers(new, newDefs) && isObject(new, newDefs)) {
            closed["$prefix{}"] = Untold.OTHERS
        }
        if (ITEMS in old && ITEMS in new) {
            recordRemoved("$prefix[]", old[ITEMS], new[ITEMS], oldDefs, newDefs, fields, tombstoneDefs, closed, seen)
        }
        val oldAdditional = old[ADDITIONAL_PROPERTIES]
        val newAdditional = new[ADDITIONAL_PROPERTIES]
        if (oldAdditional is Map<*, *> && newAdditional is Map<*, *>) {
            recordRemoved("$prefix{}", oldAdditional, newAdditional, oldDefs, newDefs, fields, tombstoneDefs, closed, seen)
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
                    closed,
                    seen,
                )
            }
        }
    }

    /**
     * The alternatives of a polymorphic value both [old] and [new] hold ([TombstoneAlternatives.paired]), matched by type
     * id, walked in parallel; one [old] holds and [new] does not is removed whole, its fields walked against its type id
     * alone. An alternative no type id tells is walked against each of [new]'s, and [closed] when none reads all of it.
     */
    private fun recordRemovedAlternatives(
        prefix: String,
        old: Map<String, Any?>,
        new: Map<String, Any?>,
        oldDefs: Map<String, Any?>,
        newDefs: Map<String, Any?>,
        fields: MutableMap<String, Any?>,
        tombstoneDefs: MutableMap<String, Any?>,
        closed: MutableMap<String, Untold>,
        seen: MutableSet<Pair<Any?, Any?>>,
    ) {
        val (before, after) = TombstoneAlternatives.paired(old, oldDefs, new, newDefs)
        val current = after.associateBy { it.key }
        val told = before.takeIf { current.isNotEmpty() }.orEmpty()
        told.forEach { alternative ->
            val now = current[alternative.key]?.schema ?: alternative.discriminator
            val path = join(prefix, alternative.key)
            recordRemoved(path, alternative.schema, now, oldDefs, newDefs, fields, tombstoneDefs, closed, seen)
        }
        (alternativesOf(old) - told.map { it.at }.toSet()).forEach { (at, alternative) ->
            val held = kindsOf(alternative, oldDefs)
            // One of no kind it holds reads none of it: with no other, the comparison refuses the alternative.
            val readers = alternativesOf(new).values.filter { reader ->
                val read = kindsOf(reader, newDefs)
                held == null || read == null || held.any { covers(read, it) }
            }
            val whole = readers.any { reader ->
                val lost = mutableMapOf<String, Any?>()
                val defs = mutableMapOf<String, Any?>()
                val shut = mutableMapOf<String, Untold>()
                recordRemoved("", alternative, reader, oldDefs, newDefs, lost, defs, shut, seen.toMutableSet())
                shut.isEmpty() && lost.values.all { isTold(it, defs) }
            }
            if (readers.isNotEmpty() && !whole) closed[join(prefix, at)] = Untold.ALTERNATIVE
        }
    }

    /** The JSON types of [schema]'s values but `null`; null for any. */
    private fun kindsOf(schema: Any?, defs: Map<String, Any?>): Set<String>? =
        effectiveTypes(schema, defs)?.minus(SchemaShapes.NULL)

    /** The alternatives of the union [resolved], each by the segment the comparison reports it at (`anyOf[0]`). */
    private fun alternativesOf(resolved: Map<String, Any?>): Map<String, Any?> =
        SchemaCompatibility.ALTERNATIVES.flatMap { keyword ->
            requireList(resolved, keyword).orEmpty().mapIndexed { index, schema -> "$keyword[$index]" to schema }
        }.toMap()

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
