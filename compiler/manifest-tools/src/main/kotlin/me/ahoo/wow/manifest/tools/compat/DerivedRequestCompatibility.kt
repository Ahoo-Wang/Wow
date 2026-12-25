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
import me.ahoo.wow.manifest.tools.Changes

/** The mark of a derived request name change ([compareDerivedCommandName]): [BaselineGate] warns of it when recorded. */
internal const val DERIVED_NAME_CHANGED = "derived request name changed from"

/**
 * The canonical command name used in derived request ids for [command] of aggregate [scope]: its first alias
 * (qualified with [scope] when it has no dot), else its current full type name (`"$scope.${command.name}"`).
 */
internal fun derivedCommandName(scope: String, command: CommandManifest): String =
    storedName(scope, command.aliases.firstOrNull() ?: command.name)

private val CommandManifest.isDomainCommand: Boolean
    get() = !system

/**
 * Guards derived request id stability across command renames (#10334, #11094): sagas and service-route retries derive
 * request ids from the command's first `@Alias` (or its current wire name when it has none), so appending later former
 * names keeps derived ids unchanged while reordering, prepending, dropping the first alias, or adding a first alias to
 * an unchanged command changes every derived request id for it. Checked on every domain command (decided and mounted)
 * of [scope] so the owner's gate protects peer sagas and service routes as well as local ones.
 */
internal fun Changes.compareDerivedCommandName(
    path: String,
    scope: String,
    baseline: CommandManifest,
    current: CommandManifest,
) {
    if (!baseline.isDomainCommand || !current.isDomainCommand) return
    val was = derivedCommandName(scope, baseline)
    val now = derivedCommandName(scope, current)
    if (was == now) return
    val remedy = if (was == storedName(scope, current.name)) {
        "Adding a first @Alias to an unchanged command changes the name derived requests use; remove the alias or " +
            "only add aliases when renaming the command"
    } else {
        "Keep \"${was.removePrefix("$scope.")}\" first in @Alias"
    }
    val affected = if (current.mounted) {
        "retried service routes"
    } else {
        "redelivered commits and retried service routes"
    }
    breaking(
        path,
        "$DERIVED_NAME_CHANGED $was to $now: $affected derive new request ids for this command and may commit it " +
            "twice. $remedy",
    )
}

/**
 * When a domain command [old] (decided or mounted) is removed beside one or more newly added domain commands of the
 * same kind in [current], it may be a rename that forgot `@Alias`: names the candidate(s), the `@Alias` values to keep
 * in order (preserving any existing aliases ahead of [old]'s current name), and the duplicate-commit consequence for
 * redelivered sagas and retried service routes. Empty when no matching new domain command was added, or for system
 * commands.
 */
internal fun removedCommandHint(
    old: CommandManifest,
    baseline: List<CommandManifest>,
    current: List<CommandManifest>,
    same: (String, String) -> Boolean,
): String {
    if (old.system) return ""
    val baselineNames = baseline.map { it.name }.toSet()
    val added = current.filter { candidate ->
        candidate.mounted == old.mounted && !candidate.system &&
            candidate.name !in baselineNames &&
            baselineNames.none { oldName -> candidate.aliases.any { same(oldName, it) } }
    }.map { it.name }
    if (added.isEmpty()) return ""
    val candidates = added.joinToString(" or ")
    val aliases = (old.aliases + old.name).joinToString(", ") { "\"$it\"" }
    val callers = if (old.mounted) {
        "clients and retried service routes"
    } else {
        "clients, redelivered sagas and retried service routes"
    }
    return ": if $candidates is ${old.name} renamed, annotate it @Alias($aliases) so $callers keep the same command " +
        "name and derived request ids (without it, retries derive new ids and may commit twice)"
}
