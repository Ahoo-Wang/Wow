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
import me.ahoo.wow.manifest.tools.ChangeKind
import me.ahoo.wow.manifest.tools.Changes
import me.ahoo.wow.manifest.tools.ManifestChange
import me.ahoo.wow.manifest.tools.SchemaDirection
import me.ahoo.wow.spi.SystemCommandGroups

// Scheduled commands whose bodies are persisted in `wow.schedule.ScheduleSet`, snapshot schedules and timer rows
// (`wow_timer__<context>__<aggregate>`) and later decoded by `ContextTimers` via `ClusterCodec.storedCommand` (#8482).

/**
 * The notice a field added to a scheduled command's body carries (#10339): [BaselineGate] prints it in the report and
 * on the console without failing an otherwise additive change.
 */
internal const val TIMERS_LEAVE_OUT =
    "until every node runs this release, an earlier one that sets or fires a timer of this command drops the value " +
        "(or rejects it when a timer fires into another context) instead of applying it: finish the rollout before " +
        "anything schedules it with the new value"

/**
 * The commands [manifest] may have persisted in pending timers: every command referenced by any aggregate's
 * `schedules` (`@OnCommand(schedules)`) or any subscription's `schedules` (`@Sends(schedules)`, including `@OnSchedule`
 * jobs), resolved to its wire name where known, and by its class where it has no one name: a command class several
 * aggregates take is a definition of each, and the reference names the class's own.
 */
internal class ScheduledCommands(private val manifest: Manifest, peers: List<Manifest>) {
    private val names: Set<String>
    private val classes: Set<String>

    init {
        val systemCommands = SystemCommandGroups.SENT_BY_A_SAGA.namesByClass
        val recorded = CommandReferences(listOf(manifest), systemCommands)
        val peerNames = CommandReferences(peers, systemCommands)
        val resolvedNames = hashSetOf<String>()
        val unnamedClasses = hashSetOf<String>()
        manifest.contexts.forEach { context ->
            val refs = context.aggregates.flatMap { it.schedules.orEmpty() } +
                context.subscriptions.flatMap { it.schedules.orEmpty() }
            refs.forEach { ref ->
                val name = recorded.wireNameOf(ref, manifest.schemas) ?: peerNames.wireNameOf(ref, manifest.schemas)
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
    private fun classOf(ref: String): String = manifest.schemas.classNameAt(ref) ?: ref

    /** Whether pending timers may hold a stored body of [command] of the aggregate [scope] (`context.aggregate`). */
    fun isScheduled(scope: String, command: CommandManifest): Boolean {
        if (command.mounted) return false
        if (classOf(command.schema) in classes) return true
        return (listOf(command.name) + command.aliases).any { storedName(scope, it) in names }
    }
}

/**
 * Whether timers may hold [command]'s body, the aggregate [scope]'s: the baseline schedules it
 * ([ScheduledCommands.isScheduled]), or it has an entry in [storedCommands], which a command that left `schedules`
 * keeps for the timers stored while it was scheduled (#8943, #10491). The one witness of #8482's checks.
 */
internal fun Changes.isStored(scope: String, command: CommandManifest): Boolean =
    scheduled.isScheduled(scope, command) || "$scope.${command.name}" in storedCommands

/** Whether the current build schedules [command] of aggregate [scope], null for context-own commands (#10339). */
internal fun Changes.isScheduledNow(scope: String?, command: CommandManifest): Boolean =
    scope != null && scheduledNow.isScheduled(scope, command)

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
 * The body schema of a command whose body timers store ([isStored]) compared as stored JSON ([SchemaDirection.STORED]).
 * `ClusterCodec.storedCommand` drops a name its class does not have without a word, and a command has no revision and no
 * `@Upgrade`, so what it reads is fixed for good, by the rule that fixes an event's at its revision ([EventRead], #10338,
 * #10491): a stored name is read as it was, given up by its class, or taken over by one new property. A narrowing and a
 * new required field leave those timers unreadable as well (#8482, #8943). What breaks clients alone, and the rollout
 * notice when a currently scheduled command's body gains a field (#10339), are reported by the comparison of the body as
 * an input; any `ADDITIVE` line superseded by an unreadable change at the same or nested path is stripped.
 */
internal fun Changes.compareScheduledCommandSchema(
    path: String,
    scope: String,
    baseline: CommandManifest,
    current: CommandManifest,
) {
    val timers = timerWords(scope, baseline, baseline.name).timers
    val reads = reads(HeldBy.timers(timers))
    val added = mutableListOf<ManifestChange>()
    schemas.compare(
        path,
        baseline.schema,
        current.schema,
        direction = SchemaDirection.STORED,
        event = reads,
        lostNames = nextLostNames,
    ).forEach { change ->
        when {
            change.pinned || change.isWarned -> added += change
            change.kind == ChangeKind.UNREADABLE -> added += ManifestChange(
                ChangeKind.UNREADABLE,
                change.path,
                "${change.description}: $timers can no longer decode their stored command body (scheduled commands " +
                    "have no revision or @Upgrade). Keep the field optional or give it a default, or keep the " +
                    "former type",
            )
        }
    }
    val unreadable = added.filter { it.kind == ChangeKind.UNREADABLE }
    if (unreadable.isNotEmpty()) {
        list.removeAll { change ->
            change.kind == ChangeKind.ADDITIVE &&
                unreadable.any { it.path == change.path || it.path.isUnder(change.path) }
        }
    }
    list += added
}
