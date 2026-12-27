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
import me.ahoo.wow.manifest.tools.ChangeKind
import me.ahoo.wow.manifest.tools.ManifestChange
import me.ahoo.wow.manifest.tools.SchemaDirection
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.PROPERTIES
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.TYPE

internal object LostNamesAudit {
    private const val CLASSES = "classes"
    private const val SUBTYPES = "subtypes"

    internal data class KeptBody(val path: String, val oldSchema: String, val newSchema: String, val held: HeldBy)

    private data class MergedClassReads(
        val path: String,
        val held: HeldBy,
        val readNames: MutableSet<String>,
        val computedNames: MutableSet<String>,
        val givenUp: MutableSet<String>,
    )

    internal data class BodyOrigin(val path: String, val held: HeldBy)

    internal data class ReachableKeys(
        val classes: Map<String, BodyOrigin>,
        val unions: Map<String, BodyOrigin>,
    )

    internal data class ParallelWalkResult(
        val renames: Map<String, String>,
        val unionToPlain: Map<String, String>,
    )

    fun checkAndPruneUncompared(
        existing: Baseline,
        current: Manifest,
        peers: List<Manifest>,
    ): LostNames.UncomparedCheck {
        val kept = keptBodies(existing.manifest, current, peers, existing.storedCommands)
        if (kept.isEmpty()) {
            val unmatched = unmatchedRefusals(existing.manifest, current, existing.lostNames, emptySet(), emptySet())
            return LostNames.UncomparedCheck(LostNames.EMPTY, unmatched)
        }
        val walk = LostNamesWalk.walkParallelBodies(kept, existing.manifest.defs, current.defs)
        val renames = walk.renames
        val carried = existing.lostNames.remap(renames)
        val refusals = mutableListOf<ManifestChange>()
        val collector = LostNames.Collector()
        val schemas = SchemaCompatibility(current.defs, current.defs, "baseline", "current")
        kept.forEach { body ->
            val changes = schemas.compare(
                body.path,
                body.newSchema,
                body.newSchema,
                direction = SchemaDirection.STORED,
                event = EventRead(body.held, carried),
                lostNames = collector,
            )
            refusals += changes.filter { it.kind == ChangeKind.UNREADABLE }
        }
        val oldReachable = LostNamesWalk.collectReachable(kept, existing.manifest.defs, renames)
        val oldGivenUp = collectOldGivenUp(kept, existing.manifest.defs, renames)
        val currentByClass = collectCurrentObjects(kept, current.defs)
        applyUncomparedUnionToPlain(
            walk.unionToPlain,
            existing.lostNames,
            renames,
            currentByClass,
            collector,
            refusals,
        )
        checkUncomparedClasses(carried, oldReachable, currentByClass, refusals)
        checkUncomparedGivenUp(oldGivenUp, oldReachable, currentByClass, refusals)
        checkUncomparedSubtypes(carried, oldReachable, collector, refusals)
        refusals += unmatchedRefusals(
            existing.manifest,
            current,
            existing.lostNames,
            collector.usedClasses,
            collector.usedSubtypes,
            renames,
        )
        return LostNames.UncomparedCheck(collector.build(), refusals)
    }

    private fun applyUncomparedUnionToPlain(
        unionToPlain: Map<String, String>,
        existingLost: LostNames,
        renames: Map<String, String>,
        currentByClass: Map<String, MergedClassReads>,
        collector: LostNames.Collector,
        refusals: MutableList<ManifestChange>,
    ) {
        unionToPlain.forEach { (oldKey, newCls) ->
            val byId = existingLost.subtypesOf(oldKey)
            if (byId.isEmpty()) return@forEach
            collector.markSubtypeUsed(oldKey)
            val owner = oldKey.substringBefore('#')
            collector.markSubtypeUsed((renames[owner] ?: owner) + oldKey.substring(owner.length))
            val info = currentByClass[newCls] ?: return@forEach
            val eventRead = EventRead(info.held)
            val remaining = mutableSetOf<String>()
            byId.values.flatten().distinct().forEach { name ->
                when {
                    name in info.readNames ->
                        refusals += eventRead.refusal(
                            "${info.path}.$name",
                            "'$name' of $newCls was in a removed subtype and ${eventRead.held.rule}",
                        )
                    name !in info.givenUp && name !in info.computedNames -> remaining += name
                }
            }
            if (remaining.isNotEmpty()) collector.addClass(newCls, remaining)
        }
    }

    private fun checkUncomparedClasses(
        carried: LostNames,
        oldReachable: ReachableKeys,
        currentByClass: Map<String, MergedClassReads>,
        refusals: MutableList<ManifestChange>,
    ) {
        carried.classes.forEach { (cls, priorLost) ->
            val info = currentByClass[cls]
            if (info != null) {
                val eventRead = EventRead(info.held)
                priorLost.filter { it in info.readNames }.forEach { name ->
                    refusals += eventRead.refusal("${info.path}.$name", "'$name' of $cls ${eventRead.held.rule}")
                }
            } else {
                val origin = oldReachable.classes[cls] ?: return@forEach
                val eventRead = EventRead(origin.held)
                priorLost.forEach { name ->
                    refusals += eventRead.refusal(
                        "${origin.path}.$name",
                        "'$name' of $cls was lost before, and $cls could not be matched across the generator " +
                            "revision change",
                    )
                }
            }
        }
    }

    private fun checkUncomparedGivenUp(
        oldGivenUp: Map<String, Pair<Set<String>, BodyOrigin>>,
        oldReachable: ReachableKeys,
        currentByClass: Map<String, MergedClassReads>,
        refusals: MutableList<ManifestChange>,
    ) {
        oldGivenUp.forEach { (cls, entry) ->
            val (priorGivenUp, origin) = entry
            val info = currentByClass[cls]
            if (info != null) {
                checkClassGivenUp(cls, info, EventRead(info.held), priorGivenUp, refusals)
            } else {
                val bodyOrigin = oldReachable.classes[cls] ?: origin
                val eventRead = EventRead(bodyOrigin.held)
                priorGivenUp.forEach { name ->
                    refusals += eventRead.refusal(
                        "${bodyOrigin.path}.$name",
                        "'$name' of $cls was given up before, and $cls could not be matched across the generator " +
                            "revision change",
                    )
                }
            }
        }
    }

    private fun checkUncomparedSubtypes(
        carried: LostNames,
        oldReachable: ReachableKeys,
        collector: LostNames.Collector,
        refusals: MutableList<ManifestChange>,
    ) {
        carried.subtypes.forEach { (key, byId) ->
            if (key in collector.usedSubtypes) return@forEach
            val origin = oldReachable.unions[key] ?: return@forEach
            val eventRead = EventRead(origin.held)
            val fields = byId.entries.joinToString(", ") { (id, names) -> "$id=${names.sorted()}" }
            refusals += eventRead.refusal(
                origin.path,
                "lost subtype fields of $key ($fields) could not be matched across the generator revision change",
            )
        }
    }

    fun unmatchedRefusals(
        existing: Manifest,
        current: Manifest,
        existingLost: LostNames,
        usedClasses: Set<String>,
        usedSubtypes: Set<String>,
        remappedClasses: Map<String, String> = emptyMap(),
    ): List<ManifestChange> {
        if (existingLost.isEmpty()) return emptyList()
        val dropped = collectDroppedReachable(existing, current)
        val refusals = mutableListOf<ManifestChange>()
        existingLost.classes.keys.sorted().forEach { cls ->
            val mapped = remappedClasses[cls] ?: cls
            if (cls !in usedClasses && mapped !in usedClasses && cls !in dropped.classes) {
                refusals += ManifestChange(
                    ChangeKind.UNREADABLE,
                    "${Baseline.LOST_NAMES}.$CLASSES[$cls]",
                    "${Baseline.LOST_NAMES}.$CLASSES entry '$cls' matched no kept event or stored command in the " +
                        "baseline; fix the class name or remove the stale entry",
                    pinned = false,
                )
            }
        }
        existingLost.subtypes.keys.sorted().forEach { key ->
            val owner = key.substringBefore('#')
            val mapped = (remappedClasses[owner] ?: owner) + key.substring(owner.length)
            if (key !in usedSubtypes && mapped !in usedSubtypes && key !in dropped.unions) {
                refusals += ManifestChange(
                    ChangeKind.UNREADABLE,
                    "${Baseline.LOST_NAMES}.$SUBTYPES[$key]",
                    "${Baseline.LOST_NAMES}.$SUBTYPES entry '$key' matched no polymorphic union in any kept event " +
                        "or stored command; for a property-level union use '<nearest enclosing class>#<path>', " +
                        "or if the type is now a plain class name the fields in @JsonIgnoreProperties on that " +
                        "class (or under ${Baseline.LOST_NAMES}.$CLASSES)",
                    pinned = false,
                )
            }
        }
        return refusals
    }

    private fun collectDroppedReachable(existing: Manifest, current: Manifest): ReachableKeys {
        val droppedSchemas = mutableListOf<String>()
        existing.contexts.forEach { oldContext ->
            val currentContext = current.contexts.firstOrNull { it.name == oldContext.name }
            oldContext.aggregates.forEach { oldAgg ->
                val currentAgg = currentContext?.aggregates?.firstOrNull { it.name == oldAgg.name }
                val scope = "${oldContext.name}.${oldAgg.name}"
                val same = { left: String, right: String -> sameStoredName(scope, left, right) }
                oldAgg.events.forEach { oldEvent ->
                    val matched = currentAgg?.events?.firstOrNull {
                        it.name == oldEvent.name || it.aliases.any { alias -> same(oldEvent.name, alias) }
                    }
                    if (matched == null || matched.revision != oldEvent.revision) {
                        droppedSchemas += oldEvent.schema
                    }
                }
                oldAgg.commands.forEach { oldCommand ->
                    val matched = currentAgg?.commands?.firstOrNull {
                        it.name == oldCommand.name || it.aliases.any { alias -> same(oldCommand.name, alias) }
                    }
                    if (matched == null) droppedSchemas += oldCommand.schema
                }
            }
        }
        val bodies = droppedSchemas.map { KeptBody("", it, it, HeldBy.records(1)) }
        return LostNamesWalk.collectReachable(bodies, existing.defs, emptyMap())
    }

    private fun checkClassGivenUp(
        cls: String,
        info: MergedClassReads,
        eventRead: EventRead,
        priorGivenUp: Set<String>,
        refusals: MutableList<ManifestChange>,
    ) {
        priorGivenUp.forEach { name ->
            when {
                name in info.readNames ->
                    refusals += eventRead.refusal("${info.path}.$name", "'$name' of $cls ${eventRead.held.rule}")
                name !in info.givenUp ->
                    refusals += eventRead.refusal(
                        "${info.path}.$name",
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
            oldAgg.events.filter { old ->
                old.name == currentEvent.name || currentEvent.aliases.any { same(old.name, it) }
            }.forEach { oldEvent ->
                if (currentEvent.revision == oldEvent.revision) {
                    bodies += KeptBody(
                        "$basePath.events[${currentEvent.name}].schema",
                        oldEvent.schema,
                        currentEvent.schema,
                        HeldBy.records(oldEvent.revision),
                    )
                }
            }
        }
        currentAgg.commands.forEach { currentCommand ->
            oldAgg.commands.filter { old ->
                old.name == currentCommand.name || currentCommand.aliases.any { same(old.name, it) }
            }.forEach { oldCommand ->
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
    }

    private fun collectOldGivenUp(
        kept: List<KeptBody>,
        defs: Map<String, Any?>,
        renames: Map<String, String>,
    ): Map<String, Pair<Set<String>, BodyOrigin>> {
        val names = linkedMapOf<String, MutableSet<String>>()
        val origins = linkedMapOf<String, BodyOrigin>()
        kept.forEach { body ->
            val origin = BodyOrigin(body.path, body.held)
            val reachable = SchemaWalk.reachable(listOf(Manifest.schemaKey(body.oldSchema)), defs)
            reachable.values.forEach { node ->
                collectObjectSchemas(node, defs) { reads ->
                    val cls = reads.className?.let { renames[it] ?: it } ?: return@collectObjectSchemas
                    if (reads.givenUp.isNotEmpty()) {
                        names.getOrPut(cls) { linkedSetOf() } += reads.givenUp
                        origins.putIfAbsent(cls, origin)
                    }
                }
            }
        }
        return names.mapValues { (cls, set) -> set to origins.getValue(cls) }
    }

    private fun collectCurrentObjects(
        kept: List<KeptBody>,
        defs: Map<String, Any?>,
    ): Map<String, MergedClassReads> {
        val result = linkedMapOf<String, MergedClassReads>()
        kept.forEach { body ->
            val reachable = SchemaWalk.reachable(listOf(Manifest.schemaKey(body.newSchema)), defs)
            reachable.values.forEach { node ->
                collectObjectSchemas(node, defs) { reads ->
                    val cls = reads.className ?: return@collectObjectSchemas
                    val bucket = result.getOrPut(cls) {
                        MergedClassReads(body.path, body.held, linkedSetOf(), linkedSetOf(), linkedSetOf())
                    }
                    reads.names.filter { reads.of(it).by.isNotEmpty() }.forEach { bucket.readNames += it }
                    reads.properties.keys.filter { reads.of(it).computed }.forEach { bucket.computedNames += it }
                    bucket.givenUp += reads.givenUp
                }
            }
        }
        return result
    }

    private fun collectObjectSchemas(node: Any?, defs: Map<String, Any?>, onObject: (ObjectReads) -> Unit) {
        when (node) {
            is Map<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                val map = node as Map<String, Any?>
                val isObjectNode = SchemaCompatibility.ALTERNATIVES.none { it in map } &&
                    (TYPE in map || PROPERTIES in map)
                if (isObjectNode && CLASS_KEYWORD in map) onObject(ObjectReads(map, defs))
                map.values.forEach { collectObjectSchemas(it, defs, onObject) }
            }
            is List<*> -> node.forEach { collectObjectSchemas(it, defs, onObject) }
        }
    }
}
