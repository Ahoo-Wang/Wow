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

import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.CommandReferences
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.schemaClassName
import me.ahoo.wow.manifest.tools.ChangeKind
import me.ahoo.wow.manifest.tools.Changes
import me.ahoo.wow.manifest.tools.SchemaDirection
import me.ahoo.wow.spi.SystemCommandGroups

// Scheduled commands whose bodies are persisted in `wow.schedule.ScheduleSet`, snapshot schedules and timer rows
// (`wow_timer__<context>__<aggregate>`) and later decoded by `ContextTimers` via `ClusterCodec.storedCommand` (#8482).

/**
 * The commands the baseline Manifest may have persisted in pending timers: every command referenced by any aggregate's
 * `schedules` (`@OnCommand(schedules)`) or any subscription's `schedules` (`@Sends(schedules)`, including `@OnSchedule`
 * jobs), resolved to its wire name where known, and by its class where it has no one name: a command class several
 * aggregates take is a definition of each, and the reference names the class's own.
 */
internal class ScheduledCommands(private val baseline: Manifest, peers: List<Manifest>) {
    private val names: Set<String>
    private val classes: Set<String>

    init {
        val systemCommands = SystemCommandGroups.SENT_BY_A_SAGA.namesByClass
        val recorded = CommandReferences(listOf(baseline), systemCommands)
        val peerNames = CommandReferences(peers, systemCommands)
        val resolvedNames = hashSetOf<String>()
        val unnamedClasses = hashSetOf<String>()
        baseline.contexts.forEach { context ->
            val refs = context.aggregates.flatMap { it.schedules.orEmpty() } +
                context.subscriptions.flatMap { it.schedules.orEmpty() }
            refs.forEach { ref ->
                val name = recorded.wireNameOf(ref, baseline.defs) ?: peerNames.wireNameOf(ref, baseline.defs)
                if (name != null) {
                    resolvedNames += name
                } else if (Manifest.isSchemaRef(ref)) {
                    unnamedClasses += classOf(ref)
                }
            }
        }
        names = resolvedNames
        classes = unnamedClasses
    }

    /** The class of the definition [ref] refers to; the reference itself when the definition names none. */
    private fun classOf(ref: String): String = schemaClassName(ref, baseline.defs) ?: ref

    /** Whether pending timers may hold a stored body of [command] of the aggregate [scope] (`context.aggregate`). */
    fun isScheduled(scope: String, command: CommandManifest): Boolean {
        if (command.mounted) return false
        if (classOf(command.schema) in classes) return true
        return (listOf(command.name) + command.aliases).any { storedName(scope, it) in names }
    }
}

/**
 * Whether timers may hold [command]'s body, the aggregate [scope]'s: the baseline schedules it
 * ([ScheduledCommands.isScheduled]), or it has an entry ([StoredCommand]), which a command that left `schedules` keeps
 * for the timers stored while it was scheduled (#8943). The one witness of #8482's checks.
 */
internal fun Changes.isStored(scope: String, command: CommandManifest): Boolean =
    scheduled.isScheduled(scope, command) || "$scope.${command.name}" in storedCommands

/** How a refusal names a command whose body timers store, and the timers that hold it under a name. */
private class TimerWords(val command: String, val timers: String)

/**
 * The words of a refusal for [command], held under [name]: a command the baseline schedules has pending timers; one
 * that left `schedules` has the timers stored while it was scheduled, which may still be pending (#8943).
 */
private fun Changes.timerWords(scope: String, command: CommandManifest, name: String): TimerWords =
    if (scheduled.isScheduled(scope, command)) {
        TimerWords("scheduled command", "pending timers holding ${storedName(scope, name)}")
    } else {
        TimerWords(
            "formerly scheduled command",
            "timers stored while it was scheduled, which may still be pending, holding ${storedName(scope, name)}",
        )
    }

/**
 * A command removed from the aggregate [scope]: always breaks clients, and when timers may hold its stored body
 * ([isStored]) also leaves those timers unreadable, which no version allows (#8482, #8943).
 */
internal fun Changes.removedCommand(path: String, scope: String, command: CommandManifest, hint: String) {
    breaking(path, "command removed$hint")
    if (!isStored(scope, command)) return
    val words = timerWords(scope, command, command.name)
    unreadable(
        path,
        "${words.command} removed: ${words.timers} can no longer decode their command when they fire. Keep the " +
            "command, or if it was renamed keep its former name with @Alias(\"${command.name}\")",
    )
}

/**
 * Former names removed from [baseline], a command whose body timers store ([isStored]): the timers written under an
 * earlier name fail to resolve the command type when they fire (#8482).
 */
internal fun Changes.compareScheduledCommandAliases(
    path: String,
    scope: String,
    baseline: CommandManifest,
    current: List<String>,
    same: (String, String) -> Boolean,
) {
    baseline.aliases.filter { old -> current.none { same(old, it) } }.forEach { alias ->
        val words = timerWords(scope, baseline, alias)
        unreadable(
            path,
            "${words.command} alias $alias removed: ${words.timers} can no longer decode their command when they " +
                "fire. Keep it with @Alias(\"$alias\")",
        )
    }
}

/**
 * The body schema of a command whose body timers store ([isStored]) compared as stored JSON
 * ([SchemaDirection.STORED]): `ClusterCodec.storedCommand` ignores unknown properties and has no revision or
 * `@Upgrade`, so removing a field stays a client break alone while any narrowing or new required field leaves those
 * timers unreadable (#8482, #8943).
 */
internal fun Changes.compareScheduledCommandSchema(
    path: String,
    scope: String,
    baseline: CommandManifest,
    current: CommandManifest,
) {
    schemas.compare(path, baseline.schema, current.schema, direction = SchemaDirection.STORED)
        .filter { it.kind == ChangeKind.UNREADABLE }
        .forEach { change ->
            unreadable(
                change.path,
                "${change.description}: ${timerWords(scope, baseline, baseline.name).timers} can no longer decode " +
                    "their stored command body (scheduled commands have no revision or @Upgrade). Keep the field " +
                    "optional or give it a default, or keep the former type",
            )
        }
}

/**
 * The fields [baseline]'s body lost while timers stored it ([StoredCommand]) that [current]'s holds again, compared as
 * stored JSON ([SchemaDirection.STORED]) with the schema each last had, as an event's are with its tombstones (#8486):
 * a timer stored before the removal still holds the earlier value, which a field back at a shape that does not read it
 * leaves unreadable, whether the command is still scheduled or not (#8837). Each such change takes the place of the
 * additive one the comparison of the two bodies found at its field.
 */
internal fun Changes.compareStoredCommandFields(
    path: String,
    scope: String,
    baseline: CommandManifest,
    current: CommandManifest,
) {
    val stored = storedCommands["$scope.${baseline.name}"] ?: return
    val comparator = SchemaCompatibility(
        stored.defs,
        schemas.currentDefs,
        schemas.baselineSource,
        schemas.currentSource,
    )
    val bodies = baseline.schema to schemas.baselineDefs
    val readded = EventTombstones.readded(path, bodies, current.schema, stored.fields, comparator) { field, change ->
        change.copy(
            description = "${change.description}: field '$field' was previously removed from ${baseline.name}, so " +
                "timers stored before its removal still hold its earlier value and no longer read when they fire (a " +
                "scheduled command has no revision or @Upgrade). Use a new field name, or keep the former type",
        )
    }
    if (readded.isEmpty()) return
    list.removeAll { change ->
        change.kind == ChangeKind.ADDITIVE && readded.any { it.path == change.path || it.path.isUnder(change.path) }
    }
    list += readded
}
