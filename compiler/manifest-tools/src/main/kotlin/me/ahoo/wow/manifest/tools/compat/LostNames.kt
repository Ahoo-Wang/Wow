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
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SchemaWalk
import me.ahoo.wow.manifest.tools.ManifestChange
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import java.io.File

/**
 * Field names stored values may still hold that no class in the baseline's `$defs` names in `x-wow-given-up` (#10491):
 * - [classes]: per JVM class (`x-wow-class`), removed computed (`readOnly`) properties and type-id properties left
 *   behind when a polymorphic type became a plain class;
 * - [subtypes]: per polymorphic base class (`x-wow-class`) and subtype type id, the field names of a subtype removed
 *   whole.
 *
 * A name a class explicitly gave up via `@JsonIgnoreProperties` lives in `$defs` (`x-wow-given-up`) and is not repeated
 * here. Raising an event's `@Revision` clears its unreachable entries; scheduled commands have no revision.
 */
internal data class LostNames(
    val classes: Map<String, Set<String>> = emptyMap(),
    val subtypes: Map<String, Map<String, Set<String>>> = emptyMap(),
) {
    fun isEmpty(): Boolean = classes.isEmpty() && subtypes.isEmpty()

    fun classesOf(className: String): Set<String> = classes[className].orEmpty()

    fun subtypesOf(baseClass: String): Map<String, Set<String>> = subtypes[baseClass].orEmpty()

    /** Result of checking and pruning [LostNames] + old `x-wow-given-up` across an uncompared generator revision. */
    data class UncomparedCheck(val lostNames: LostNames, val refusals: List<ManifestChange>)

    /** Mutable accumulator filled during a [SchemaCompatibility.Comparison] and merged across matched alternatives. */
    class Collector {
        private val classes = linkedMapOf<String, MutableSet<String>>()
        private val subtypes = linkedMapOf<String, MutableMap<String, MutableSet<String>>>()

        fun addClass(className: String, names: Collection<String>) {
            if (names.isEmpty()) return
            classes.getOrPut(className) { linkedSetOf() } += names
        }

        fun addSubtype(baseClass: String, typeId: String, names: Collection<String>) {
            if (names.isEmpty()) return
            subtypes.getOrPut(baseClass) { linkedMapOf() }.getOrPut(typeId) { linkedSetOf() } += names
        }

        fun merge(other: Collector) {
            other.classes.forEach { (className, names) -> addClass(className, names) }
            other.subtypes.forEach { (base, byId) ->
                byId.forEach { (typeId, names) -> addSubtype(base, typeId, names) }
            }
        }

        fun build(): LostNames = LostNames(
            classes = classes.filterValues { it.isNotEmpty() }.mapValues { (_, names) -> names.toSortedSet() }
                .toSortedMap(),
            subtypes = subtypes.mapValues { (_, byId) ->
                byId.filterValues { it.isNotEmpty() }.mapValues { (_, names) -> names.toSortedSet() }.toSortedMap()
            }.filterValues { it.isNotEmpty() }.toSortedMap(),
        )
    }

    companion object {
        val EMPTY = LostNames()
        private const val CLASSES = "classes"
        private const val SUBTYPES = "subtypes"
        private val ALLOWED_KEYS = setOf(CLASSES, SUBTYPES)

        fun read(file: File, raw: Any?): LostNames {
            val map = raw as? Map<*, *> ?: unreadable(
                file,
                "at ${Baseline.LOST_NAMES}: expected a JSON object, got ${SchemaShapes.jsonTypeName(raw)}",
            )
            map.keys.forEach { key ->
                val name = key.toString()
                if (name !in ALLOWED_KEYS) {
                    unreadable(
                        file,
                        "at ${Baseline.LOST_NAMES}.$name: unexpected property (expected $CLASSES or $SUBTYPES)",
                    )
                }
            }
            return LostNames(
                classes = if (CLASSES in map) readClasses(file, map[CLASSES]) else emptyMap(),
                subtypes = if (SUBTYPES in map) readSubtypes(file, map[SUBTYPES]) else emptyMap(),
            )
        }

        private fun readClasses(file: File, raw: Any?): Map<String, Set<String>> {
            val map = raw as? Map<*, *> ?: unreadable(
                file,
                "at ${Baseline.LOST_NAMES}.$CLASSES: expected a JSON object, got ${SchemaShapes.jsonTypeName(raw)}",
            )
            return map.entries.associate { (key, value) ->
                val className = key.toString()
                className to readNameList(file, "${Baseline.LOST_NAMES}.$CLASSES.$className", value)
            }.filterValues { it.isNotEmpty() }.toSortedMap()
        }

        private fun readSubtypes(file: File, raw: Any?): Map<String, Map<String, Set<String>>> {
            val map = raw as? Map<*, *> ?: unreadable(
                file,
                "at ${Baseline.LOST_NAMES}.$SUBTYPES: expected a JSON object, got ${SchemaShapes.jsonTypeName(raw)}",
            )
            return map.entries.associate { (baseKey, byIdRaw) ->
                val base = baseKey.toString()
                val byId = byIdRaw as? Map<*, *> ?: unreadable(
                    file,
                    "at ${Baseline.LOST_NAMES}.$SUBTYPES.$base: expected a JSON object, got " +
                        SchemaShapes.jsonTypeName(byIdRaw),
                )
                base to byId.entries.associate { (idKey, namesRaw) ->
                    val typeId = idKey.toString()
                    typeId to readNameList(file, "${Baseline.LOST_NAMES}.$SUBTYPES.$base.$typeId", namesRaw)
                }.filterValues { it.isNotEmpty() }.toSortedMap()
            }.filterValues { it.isNotEmpty() }.toSortedMap()
        }

        private fun readNameList(file: File, at: String, raw: Any?): Set<String> {
            val list = raw as? List<*> ?: unreadable(
                file,
                "at $at: expected a JSON array, got ${SchemaShapes.jsonTypeName(raw)}",
            )
            return list.mapTo(sortedSetOf()) { element ->
                (element as? String)?.takeIf { it.isNotBlank() } ?: unreadable(
                    file,
                    "at $at: expected a non-blank string, got ${SchemaShapes.jsonTypeName(element)}",
                )
            }
        }

        fun write(lost: LostNames): Map<String, Any?> = linkedMapOf<String, Any?>().apply {
            if (lost.classes.isNotEmpty()) {
                put(
                    CLASSES,
                    lost.classes.toSortedMap().mapValues { (_, names) -> names.sorted() },
                )
            }
            if (lost.subtypes.isNotEmpty()) {
                put(
                    SUBTYPES,
                    lost.subtypes.toSortedMap().mapValues { (_, byId) ->
                        byId.toSortedMap().mapValues { (_, names) -> names.sorted() }
                    },
                )
            }
        }

        private data class KeptBody(val path: String, val oldSchema: String, val newSchema: String, val held: HeldBy)

        /**
         * Across an uncompared schema generator revision change (`!existing.isCompared`), verifies by name that no
         * surviving same-revision event or stored/scheduled command class reuses any name from [existing]'s
         * [Baseline.lostNames] or `$defs` `x-wow-given-up`, nor drops an earlier `x-wow-given-up`, and prunes
         * [Baseline.lostNames] to the still-absent names of surviving classes (#10491).
         */
        fun checkAndPruneUncompared(
            existing: Baseline,
            current: Manifest,
            peers: List<Manifest>,
        ): UncomparedCheck {
            val kept = keptBodies(existing.manifest, current, peers, existing.storedCommands)
            if (kept.isEmpty()) return UncomparedCheck(EMPTY, emptyList())
            val oldGivenUp = collectOldGivenUp(kept, existing.manifest.defs)
            val currentObjects = collectCurrentObjects(kept, current.defs)
            val currentClasses = collectAllReachableClasses(kept.map { it.newSchema }, current.defs)
            val refusals = mutableListOf<ManifestChange>()
            val nextClasses = sortedMapOf<String, Set<String>>()
            currentObjects.forEach { (cls, entry) ->
                val (at, held, reads) = entry
                val eventRead = EventRead(held)
                val keptLost = checkClassLostNames(
                    cls,
                    at,
                    reads,
                    eventRead,
                    existing.lostNames.classesOf(cls),
                    refusals
                )
                if (keptLost.isNotEmpty()) nextClasses[cls] = keptLost
                checkClassGivenUp(cls, at, reads, eventRead, oldGivenUp[cls].orEmpty(), refusals)
            }
            val nextSubtypes = existing.lostNames.subtypes
                .filterKeys { it.substringBefore('#') in currentClasses }
                .toSortedMap()
            return UncomparedCheck(LostNames(nextClasses, nextSubtypes), refusals)
        }

        private fun checkClassLostNames(
            cls: String,
            at: String,
            reads: ObjectReads,
            eventRead: EventRead,
            priorLost: Set<String>,
            refusals: MutableList<ManifestChange>,
        ): Set<String> {
            val remaining = sortedSetOf<String>()
            priorLost.forEach { name ->
                when {
                    reads.of(name).by.isNotEmpty() ->
                        refusals += eventRead.refusal("$at.$name", "'$name' of $cls ${eventRead.held.rule}")
                    name !in reads.givenUp -> remaining += name
                }
            }
            return remaining
        }

        private fun checkClassGivenUp(
            cls: String,
            at: String,
            reads: ObjectReads,
            eventRead: EventRead,
            priorGivenUp: Set<String>,
            refusals: MutableList<ManifestChange>,
        ) {
            priorGivenUp.forEach { name ->
                when {
                    reads.of(name).by.isNotEmpty() ->
                        refusals += eventRead.refusal("$at.$name", "'$name' of $cls ${eventRead.held.rule}")
                    name !in reads.givenUp ->
                        refusals += eventRead.refusal(
                            "$at.$name",
                            "'$name' of $cls was given up before and ${eventRead.held.rule}",
                        )
                }
            }
        }

        private fun keptBodies(
            existing: Manifest,
            current: Manifest,
            peers: List<Manifest>,
            existingStoredCommands: Set<String>,
        ): List<KeptBody> {
            val scheduledBefore = ScheduledCommands(existing, peers)
            val bodies = mutableListOf<KeptBody>()
            current.contexts.forEach { currentContext ->
                val oldContext = existing.contexts.firstOrNull { it.name == currentContext.name } ?: return@forEach
                currentContext.aggregates.forEach { currentAgg ->
                    val oldAgg = oldContext.aggregates.firstOrNull { it.name == currentAgg.name } ?: return@forEach
                    val scope = "${currentContext.name}.${currentAgg.name}"
                    val basePath = "contexts[${currentContext.name}].aggregates[${currentAgg.name}]"
                    collectAggregateBodies(
                        oldAgg,
                        currentAgg,
                        scope,
                        basePath,
                        scheduledBefore,
                        existingStoredCommands,
                        bodies
                    )
                }
            }
            return bodies
        }

        @Suppress("LongParameterList")
        private fun collectAggregateBodies(
            oldAgg: me.ahoo.wow.manifest.AggregateManifest,
            currentAgg: me.ahoo.wow.manifest.AggregateManifest,
            scope: String,
            basePath: String,
            scheduledBefore: ScheduledCommands,
            existingStoredCommands: Set<String>,
            bodies: MutableList<KeptBody>,
        ) {
            val same = { left: String, right: String -> sameStoredName(scope, left, right) }
            currentAgg.events.forEach { currentEvent ->
                val oldEvent = oldAgg.events.firstOrNull { it.name == currentEvent.name }
                    ?: oldAgg.events.firstOrNull { old -> currentEvent.aliases.any { same(old.name, it) } }
                    ?: return@forEach
                if (currentEvent.revision == oldEvent.revision) {
                    bodies += KeptBody(
                        "$basePath.events[${currentEvent.name}].schema",
                        oldEvent.schema,
                        currentEvent.schema,
                        HeldBy.records(oldEvent.revision),
                    )
                }
            }
            currentAgg.commands.forEach { currentCommand ->
                val oldCommand = oldAgg.commands.firstOrNull { it.name == currentCommand.name }
                    ?: oldAgg.commands.firstOrNull { old -> currentCommand.aliases.any { same(old.name, it) } }
                    ?: return@forEach
                val wasStored = "$scope.${oldCommand.name}" in existingStoredCommands ||
                    scheduledBefore.isScheduled(scope, oldCommand)
                if (wasStored) {
                    bodies += KeptBody(
                        "$basePath.commands[${currentCommand.name}].schema",
                        oldCommand.schema,
                        currentCommand.schema,
                        HeldBy.timers("$scope.${currentCommand.name}"),
                    )
                }
            }
        }

        private fun collectOldGivenUp(kept: List<KeptBody>, defs: Map<String, Any?>): Map<String, Set<String>> {
            val reachable = SchemaWalk.reachable(kept.map { Manifest.schemaKey(it.oldSchema) }, defs)
            val result = linkedMapOf<String, MutableSet<String>>()
            reachable.values.forEach { node ->
                collectObjectSchemas(node, defs) { reads ->
                    val cls = reads.className ?: return@collectObjectSchemas
                    if (reads.givenUp.isNotEmpty()) result.getOrPut(cls) { linkedSetOf() } += reads.givenUp
                }
            }
            return result
        }

        private fun collectCurrentObjects(
            kept: List<KeptBody>,
            defs: Map<String, Any?>,
        ): Map<String, Triple<String, HeldBy, ObjectReads>> {
            val result = linkedMapOf<String, Triple<String, HeldBy, ObjectReads>>()
            kept.forEach { body ->
                val reachable = SchemaWalk.reachable(listOf(Manifest.schemaKey(body.newSchema)), defs)
                reachable.values.forEach { node ->
                    collectObjectSchemas(node, defs) { reads ->
                        val cls = reads.className ?: return@collectObjectSchemas
                        result.putIfAbsent(cls, Triple(body.path, body.held, reads))
                    }
                }
            }
            return result
        }

        private fun collectAllReachableClasses(refs: List<String>, defs: Map<String, Any?>): Set<String> {
            val reachable = SchemaWalk.reachable(refs.map(Manifest::schemaKey), defs)
            val classes = linkedSetOf<String>()
            reachable.values.forEach { collectClassNames(it, classes) }
            return classes
        }

        private fun collectObjectSchemas(node: Any?, defs: Map<String, Any?>, onObject: (ObjectReads) -> Unit) {
            when (node) {
                is Map<*, *> -> {
                    @Suppress("UNCHECKED_CAST")
                    val map = node as Map<String, Any?>
                    if (CLASS_KEYWORD in map) onObject(ObjectReads(map, defs))
                    map.values.forEach { collectObjectSchemas(it, defs, onObject) }
                }
                is List<*> -> node.forEach { collectObjectSchemas(it, defs, onObject) }
            }
        }

        private fun collectClassNames(node: Any?, into: MutableSet<String>) {
            when (node) {
                is Map<*, *> -> {
                    (node[CLASS_KEYWORD] as? String)?.let { into += it }
                    node.values.forEach { collectClassNames(it, into) }
                }
                is List<*> -> node.forEach { collectClassNames(it, into) }
            }
        }

        private fun unreadable(file: File, reason: String): Nothing = throw UnreadableBaselineException(file, reason)
    }
}

/**
 * Legacy removed-field members (`eventTombstones`, or `fields` / `$defs` inside `storedCommands`) found in an older
 * baseline file (#10491): refused with a listing of every recorded field and step-by-step migration instructions.
 */
internal data class LegacyRemovedFields(
    val eventTombstones: Map<String, LegacyEvent>,
    val storedCommands: Map<String, List<LegacyField>>,
) {
    data class LegacyEvent(val revision: Int?, val fields: List<LegacyField>)

    data class LegacyField(val path: String, val note: String?) {
        fun render(): String = if (note == null) path else "$path ($note)"
    }

    fun listingLines(): List<String> = buildList {
        eventTombstones.toSortedMap().forEach { (key, event) ->
            val rev = event.revision?.let { ", revision $it" }.orEmpty()
            val fields = event.fields.joinToString(", ") { it.render() }.ifEmpty { "(no fields)" }
            add("eventTombstones of $key$rev: $fields")
        }
        storedCommands.toSortedMap().forEach { (key, fields) ->
            val rendered = fields.joinToString(", ") { it.render() }.ifEmpty { "(legacy \$defs)" }
            add("storedCommands of $key: $rendered")
        }
    }

    fun refusalMessage(owner: String, baselineName: String, updateTask: String): String = buildString {
        append("$owner has a Manifest baseline ($baselineName) that keeps removed fields with the shape each had. ")
        append("A baseline keeps names alone now (#10491). It lists:\n")
        listingLines().forEach { append("  - ").append(it).append('\n') }
        append(
            "1. Name each in @JsonIgnoreProperties on the class that held it, unless it is named there already " +
                "(with allowGetters = true where the class computes it now), or raise the event's @Revision with an " +
                "@Upgrade. Where an object on the path is computed now or gone, name that object. A field of a " +
                "subtype the type no longer has goes into $baselineName by hand: " +
                "\"${Baseline.LOST_NAMES}\": {\"subtypes\": {\"<class of the type>\": {\"<type id>\": [\"<name>\"]}}}.\n",
        )
        append(
            "2. Delete ${Baseline.LEGACY_EVENT_TOMBSTONES}, and fields and \$defs of each " +
                "${Baseline.STORED_COMMANDS} entry; keep the entry as {}.\n",
        )
        append("3. Run $updateTask, review the diff and commit it.\n")
        append(
            "A name left out of step 1 is no longer guarded. " +
                "-Pwow.manifest.allowBreaking -Pwow.manifest.discardHistory does step 2 and still compares the rest.",
        )
    }

    companion object {
        private const val REVISION = "revision"
        private const val FIELDS = "fields"
        private const val DEFS = "\$defs"

        fun read(file: File, tree: Map<*, *>): LegacyRemovedFields? {
            val hasEvents = Baseline.LEGACY_EVENT_TOMBSTONES in tree
            val events = if (hasEvents) readEvents(file, tree[Baseline.LEGACY_EVENT_TOMBSTONES]) else emptyMap()
            val commands = readCommandLegacy(file, tree[Baseline.STORED_COMMANDS])
            if (!hasEvents && commands.isEmpty()) return null
            return LegacyRemovedFields(events, commands)
        }

        private fun readEvents(file: File, raw: Any?): Map<String, LegacyEvent> {
            val entries = raw as? Map<*, *> ?: throw UnreadableBaselineException(
                file,
                "at ${Baseline.LEGACY_EVENT_TOMBSTONES}: expected a JSON object, got ${SchemaShapes.jsonTypeName(raw)}",
            )
            return entries.entries.associate { (key, value) ->
                val entryKey = key.toString()
                val at = "${Baseline.LEGACY_EVENT_TOMBSTONES}.$entryKey"
                val entry = value as? Map<*, *> ?: throw UnreadableBaselineException(
                    file,
                    "at $at: expected a JSON object, got ${SchemaShapes.jsonTypeName(value)}",
                )
                val rev = (entry[REVISION] as? Number)?.toInt()
                val defs = readLegacyObject(file, "$at.$DEFS", entry, DEFS)
                val fields = readFields(file, "$at.$FIELDS", entry, defs)
                entryKey to LegacyEvent(rev, fields)
            }.toSortedMap()
        }

        private fun readCommandLegacy(file: File, raw: Any?): Map<String, List<LegacyField>> {
            val entries = raw as? Map<*, *> ?: return emptyMap()
            val result = sortedMapOf<String, List<LegacyField>>()
            entries.forEach { (key, value) ->
                val entry = value as? Map<*, *> ?: return@forEach
                if (FIELDS !in entry && DEFS !in entry) return@forEach
                val at = "${Baseline.STORED_COMMANDS}.$key"
                val defs = readLegacyObject(file, "$at.$DEFS", entry, DEFS)
                result[key.toString()] = readFields(file, "$at.$FIELDS", entry, defs)
            }
            return result
        }

        private fun readLegacyObject(file: File, at: String, entry: Map<*, *>, key: String): Map<String, Any?> {
            if (key !in entry) return emptyMap()
            val raw = entry[key] as? Map<*, *> ?: throw UnreadableBaselineException(
                file,
                "at $at: expected a JSON object, got ${SchemaShapes.jsonTypeName(entry[key])}",
            )
            return raw.entries.associate { it.key.toString() to it.value }
        }

        private fun readFields(
            file: File,
            at: String,
            entry: Map<*, *>,
            defs: Map<String, Any?>,
        ): List<LegacyField> {
            if (FIELDS !in entry) return emptyList()
            val fields = entry[FIELDS] as? Map<*, *> ?: throw UnreadableBaselineException(
                file,
                "at $at: expected a JSON object, got ${SchemaShapes.jsonTypeName(entry[FIELDS])}",
            )
            return fields.entries.sortedBy { it.key.toString() }.map { (key, schema) ->
                val path = key.toString()
                val note = when {
                    SchemaShapes.isReadOnly(schema, defs) -> "computed"
                    SubtypeIds.isTypeId(schema) -> "a type id"
                    "anyOf[" in path || "oneOf[" in path -> "of a subtype"
                    else -> null
                }
                LegacyField(path, note)
            }
        }
    }
}
