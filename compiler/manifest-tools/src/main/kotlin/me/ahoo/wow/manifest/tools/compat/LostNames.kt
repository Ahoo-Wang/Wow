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
            if (raw == null) return EMPTY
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
                classes = readClasses(file, map[CLASSES]),
                subtypes = readSubtypes(file, map[SUBTYPES]),
            )
        }

        private fun readClasses(file: File, raw: Any?): Map<String, Set<String>> {
            if (raw == null) return emptyMap()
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
            if (raw == null) return emptyMap()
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

        /**
         * Carries [lost] across an uncompared schema generator revision change (`!existing.isCompared`), pruning
         * entries whose class is no longer reachable from any kept same-revision event or kept stored command.
         */
        fun prune(
            lost: LostNames,
            existing: Manifest,
            current: Manifest,
            peers: List<Manifest>,
            existingStoredCommands: Set<String>,
        ): LostNames {
            if (lost.isEmpty()) return EMPTY
            val keptRefs = keptSchemaRefs(existing, current, peers, existingStoredCommands)
            val reachable = SchemaWalk.reachable(keptRefs.map(Manifest::schemaKey), existing.defs)
            val liveClasses = linkedSetOf<String>()
            reachable.values.forEach { collectClassNames(it, liveClasses) }
            return LostNames(
                classes = lost.classes.filterKeys { it in liveClasses }.toSortedMap(),
                subtypes = lost.subtypes.filterKeys { it in liveClasses }.toSortedMap(),
            )
        }

        private fun keptSchemaRefs(
            existing: Manifest,
            current: Manifest,
            peers: List<Manifest>,
            existingStoredCommands: Set<String>,
        ): Set<String> {
            val scheduledBefore = ScheduledCommands(existing, peers)
            val refs = linkedSetOf<String>()
            current.contexts.forEach { currentContext ->
                val oldContext = existing.contexts.firstOrNull { it.name == currentContext.name } ?: return@forEach
                currentContext.aggregates.forEach { currentAgg ->
                    val oldAgg = oldContext.aggregates.firstOrNull { it.name == currentAgg.name } ?: return@forEach
                    val scope = "${currentContext.name}.${currentAgg.name}"
                    collectAggregateRefs(oldAgg, currentAgg, scope, scheduledBefore, existingStoredCommands, refs)
                }
            }
            return refs
        }

        @Suppress("LongParameterList")
        private fun collectAggregateRefs(
            oldAgg: me.ahoo.wow.manifest.AggregateManifest,
            currentAgg: me.ahoo.wow.manifest.AggregateManifest,
            scope: String,
            scheduledBefore: ScheduledCommands,
            existingStoredCommands: Set<String>,
            refs: MutableSet<String>,
        ) {
            val same = { left: String, right: String -> sameStoredName(scope, left, right) }
            currentAgg.events.forEach { currentEvent ->
                val oldEvent = oldAgg.events.firstOrNull { it.name == currentEvent.name }
                    ?: oldAgg.events.firstOrNull { old -> currentEvent.aliases.any { same(old.name, it) } }
                    ?: return@forEach
                if (currentEvent.revision == oldEvent.revision) refs += oldEvent.schema
            }
            currentAgg.commands.forEach { currentCommand ->
                val oldCommand = oldAgg.commands.firstOrNull { it.name == currentCommand.name }
                    ?: oldAgg.commands.firstOrNull { old -> currentCommand.aliases.any { same(old.name, it) } }
                    ?: return@forEach
                val wasStored = "$scope.${oldCommand.name}" in existingStoredCommands ||
                    scheduledBefore.isScheduled(scope, oldCommand)
                if (wasStored) refs += oldCommand.schema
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
            val hasEvents = Baseline.LEGACY_EVENT_TOMBSTONES in tree && tree[Baseline.LEGACY_EVENT_TOMBSTONES] != null
            val events = if (hasEvents) readEvents(file, tree[Baseline.LEGACY_EVENT_TOMBSTONES]) else emptyMap()
            val commands = readCommandLegacy(tree[Baseline.STORED_COMMANDS])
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
                val entry = value as? Map<*, *> ?: throw UnreadableBaselineException(
                    file,
                    "at ${Baseline.LEGACY_EVENT_TOMBSTONES}.$entryKey: expected a JSON object, got " +
                        SchemaShapes.jsonTypeName(value),
                )
                val rev = (entry[REVISION] as? Number)?.toInt()
                val defs = (entry[DEFS] as? Map<*, *>).orEmpty().entries.associate { it.key.toString() to it.value }
                val fields = readFields(entry[FIELDS], defs)
                entryKey to LegacyEvent(rev, fields)
            }.toSortedMap()
        }

        private fun readCommandLegacy(raw: Any?): Map<String, List<LegacyField>> {
            val entries = raw as? Map<*, *> ?: return emptyMap()
            val result = sortedMapOf<String, List<LegacyField>>()
            entries.forEach { (key, value) ->
                val entry = value as? Map<*, *> ?: return@forEach
                if (FIELDS !in entry && DEFS !in entry) return@forEach
                val defs = (entry[DEFS] as? Map<*, *>).orEmpty().entries.associate { it.key.toString() to it.value }
                result[key.toString()] = readFields(entry[FIELDS], defs)
            }
            return result
        }

        private fun readFields(raw: Any?, defs: Map<String, Any?>): List<LegacyField> {
            val fields = raw as? Map<*, *> ?: return emptyList()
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
