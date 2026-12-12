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

import me.ahoo.wow.manifest.Manifest
import java.io.File

/**
 * A command of the baseline whose body pending timers store or stored ([ScheduledCommands]), and the [fields] its body
 * has lost since: each removed property's path relative to the body (`note`, `line.price`) mapped to the JSON Schema it
 * last had, the `$defs` those schemas reach snapshotted in [defs], as an event's [EventTombstone] keeps them (#8486). A
 * timer reads the body it stored when it fires, with no revision and no `@Upgrade` (`ClusterCodec.storedCommand`), so a
 * field removed in one release and added back at another shape in a later one leaves every timer stored before the
 * removal holding a value of the former shape (#8837). Nothing clears an entry while its command exists: a field leaves
 * [fields] only once it is back at a shape its earlier value reads as, and an entry with no field left still says that
 * timers stored the command's body.
 */
internal data class StoredCommand(
    val fields: Map<String, Any?> = emptyMap(),
    val defs: Map<String, Any?> = emptyMap(),
)

/** Reads, writes and carries the baseline's [StoredCommand]s ([Baseline.STORED_COMMANDS]), keyed `context.aggregate.Command`. */
internal object StoredCommands {
    /** Decodes [raw] from a baseline JSON object (`storedCommands`), or empty when absent; an entry's parts may be absent. */
    fun read(file: File, raw: Any?): Map<String, StoredCommand> =
        EventTombstones.entries(file, Baseline.STORED_COMMANDS, raw).mapValues { (key, entry) ->
            val at = "${Baseline.STORED_COMMANDS}.$key"
            StoredCommand(
                EventTombstones.readFields(file, at, entry[EventTombstones.FIELDS], optional = true),
                EventTombstones.readDefs(file, at, entry[EventTombstones.DEFS]),
            )
        }

    /** Encodes [stored] into a deterministic sorted JSON tree, each entry leaving out an empty `fields` or `$defs`. */
    fun write(stored: Map<String, StoredCommand>): Map<String, Any?> =
        stored.toSortedMap().mapValues { (_, command) ->
            linkedMapOf<String, Any?>().also { entry ->
                if (command.fields.isNotEmpty()) entry[EventTombstones.FIELDS] = command.fields.toSortedMap()
                if (command.defs.isNotEmpty()) entry[EventTombstones.DEFS] = command.defs.toSortedMap()
            }
        }

    /**
     * The entries to store alongside [current] given the [existing] baseline, for each command of [current] that one
     * of [existing] is (by its name, or a former one its `@Alias` keeps) and that either has an entry there or is one
     * [existing]'s aggregates or subscriptions schedule ([ScheduledCommands], [peers] resolving a reference to another
     * context): the entry's fields less those back at a shape their earlier value reads as, plus each field the body
     * removed, under the command's current name. A command scheduled with no field removed gets none. A command of
     * [current] no longer scheduled keeps its entry, since the timers its earlier releases stored still fire. One
     * removed loses it: while [existing] schedules it, its removal is refused (`removedCommand`, #8482) unless the
     * history is given up; one no longer scheduled, and a command unscheduled before it lost a field, are #8943's.
     */
    fun next(
        existing: Baseline?,
        current: Manifest,
        peers: List<Manifest>,
        generatorRevision: Int = SchemaIntrospector.REVISION,
    ): Map<String, StoredCommand> {
        if (existing == null || existing.generatorRevision != generatorRevision) return emptyMap()
        val scheduled = ScheduledCommands(existing.manifest, peers)
        val result = sortedMapOf<String, StoredCommand>()
        current.contexts.forEach { currentContext ->
            val oldContext = existing.manifest.contexts.firstOrNull { it.name == currentContext.name }
                ?: return@forEach
            currentContext.aggregates.forEach { currentAgg ->
                val oldAgg = oldContext.aggregates.firstOrNull { it.name == currentAgg.name } ?: return@forEach
                val scope = "${currentContext.name}.${currentAgg.name}"
                currentAgg.commands.forEach { currentCommand ->
                    val oldCommand = oldAgg.commands.firstOrNull { it.name == currentCommand.name }
                        ?: oldAgg.commands.firstOrNull { old ->
                            currentCommand.aliases.any { sameStoredName(scope, old.name, it) }
                        }
                        ?: return@forEach
                    val prior = existing.storedCommands["$scope.${oldCommand.name}"]
                    if (prior == null && !scheduled.isScheduled(scope, oldCommand)) return@forEach
                    val (fields, defs) = EventTombstones.nextRemoved(
                        oldCommand.schema,
                        currentCommand.schema,
                        existing.manifest.defs,
                        current.defs,
                        prior?.fields.orEmpty(),
                        prior?.defs.orEmpty(),
                    )
                    if (prior != null || fields.isNotEmpty()) {
                        result["$scope.${currentCommand.name}"] = StoredCommand(fields, defs)
                    }
                }
            }
        }
        return result
    }
}
