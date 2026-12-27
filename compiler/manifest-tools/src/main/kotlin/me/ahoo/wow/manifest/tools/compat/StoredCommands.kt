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

import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import java.io.File

/**
 * Reads, writes and carries the baseline's once-scheduled commands ([Baseline.STORED_COMMANDS]), keyed
 * `context.aggregate.Command` (#8943, #10491).
 *
 * A command that leaves `schedules` gets an empty `{ }` entry and keeps it while the command exists, since timers
 * stored while it was scheduled may still fire with no revision and no `@Upgrade`. Names the command's class gave up
 * live in `$defs` (`x-wow-given-up`); removed computed properties, type ids and removed subtypes live in [LostNames].
 */
internal object StoredCommands {
    private val LEGACY_KEYS = setOf("fields", "\$defs")

    /** Decodes [raw] from a baseline JSON object (`storedCommands`), or empty when absent. */
    fun read(file: File, raw: Any?): Set<String> {
        if (raw == null) return emptySet()
        val entries = raw as? Map<*, *> ?: unreadable(
            file,
            "at ${Baseline.STORED_COMMANDS}: expected a JSON object, got ${SchemaShapes.jsonTypeName(raw)}",
        )
        return entries.entries.mapTo(sortedSetOf()) { (key, value) ->
            val entryKey = key.toString()
            val entry = value as? Map<*, *> ?: unreadable(
                file,
                "at ${Baseline.STORED_COMMANDS}.$entryKey: expected a JSON object, got " +
                    SchemaShapes.jsonTypeName(value),
            )
            entry.keys.forEach { memberKey ->
                val member = memberKey.toString()
                if (member !in LEGACY_KEYS) {
                    unreadable(
                        file,
                        "at ${Baseline.STORED_COMMANDS}.$entryKey.$member: unexpected property (expected {})",
                    )
                }
            }
            entryKey
        }
    }

    /** Encodes [stored] into a deterministic sorted JSON tree, each entry an empty object `{ }`. */
    fun write(stored: Set<String>): Map<String, Any?> =
        stored.toSortedSet().associateWith { emptyMap<String, Any?>() }

    /**
     * The commands to keep in [Baseline.STORED_COMMANDS] alongside [current] given the [existing] baseline: every
     * command of [current] that matches one of [existing] (by name or `@Alias`) and either already had an entry there
     * or left `schedules` in this release (`wasScheduled && !isScheduled`). A command still scheduled with no prior
     * entry needs none: `schedules` already records it.
     */
    fun next(
        existing: Baseline?,
        current: Manifest,
        peers: List<Manifest>,
    ): Set<String> {
        if (existing == null) return emptySet()
        val wasScheduled = ScheduledCommands(existing.manifest, peers)
        val isScheduled = ScheduledCommands(current, peers)
        val result = sortedSetOf<String>()
        current.contexts.forEach { currentContext ->
            val oldContext = existing.manifest.contexts.firstOrNull { it.name == currentContext.name }
                ?: return@forEach
            currentContext.aggregates.forEach { currentAgg ->
                val oldAgg = oldContext.aggregates.firstOrNull { it.name == currentAgg.name } ?: return@forEach
                val scope = "${currentContext.name}.${currentAgg.name}"
                currentAgg.commands.forEach { currentCommand ->
                    val oldCommands = oldAgg.commands.filter { old ->
                        old.name == currentCommand.name ||
                            currentCommand.aliases.any { sameStoredName(scope, old.name, it) }
                    }
                    if (oldCommands.isEmpty()) return@forEach
                    val keep = oldCommands.any { oldCommand ->
                        "$scope.${oldCommand.name}" in existing.storedCommands ||
                            wasScheduled.isScheduled(scope, oldCommand) &&
                            !isScheduled.isScheduled(scope, currentCommand)
                    }
                    if (keep) {
                        result += "$scope.${currentCommand.name}"
                    }
                }
            }
        }
        return result
    }

    private fun unreadable(file: File, reason: String): Nothing = throw UnreadableBaselineException(file, reason)
}
