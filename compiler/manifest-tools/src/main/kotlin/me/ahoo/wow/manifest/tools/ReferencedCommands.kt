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

import me.ahoo.wow.manifest.CommandReferences
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.spi.SystemCommandGroups

/**
 * The commands the subscriptions of a [baseline] Manifest and of the [current] one refer to (`derives`, `calls`,
 * `rejected`, `committed`), each by its name on the wire, so that the gate compares names and not classes. An
 * assembled Manifest already names them ([CommandReferences]); a reference still written by its class
 * (`#/$defs/<binary name>`) is named through its own side's commands, and stands as written when that side cannot name
 * it. A recorded name that a command of the current Manifest keeps as an alias is that command, as an aggregate's own
 * comparison takes a rename. A peer's contract is not the gate's to read: a peer's rename with an alias reads as one
 * name removed and another added ([hint]).
 */
internal class ReferencedCommands(baseline: Manifest, private val current: Manifest) {
    private val recordedNames = CommandReferences(listOf(baseline), SystemCommandGroups.SENT_BY_A_SAGA.namesByClass)
    private val builtNames = CommandReferences(listOf(current), SystemCommandGroups.SENT_BY_A_SAGA.namesByClass)

    /** The current full type name of each former name of a command of [current], unless a command still has it. */
    private val renamed: Map<String, String> = current.contexts.flatMap { context ->
        context.aggregates.flatMap { aggregate ->
            val target = "${context.name}.${aggregate.name}"
            val held = aggregate.commands.map { "$target.${it.name}" }.toSet()
            aggregate.commands.flatMap { command ->
                // An alias is a simple name or a full one (`shop.cart.AddItem`), as AliasCheck takes it.
                command.aliases.map { "$target.${it.removePrefix("$target.")}" to "$target.${command.name}" }
            }.filter { (former, _) -> former !in held }
        }
    }.toMap()

    /** The names of the [references] the baseline holds, each as the current Manifest names that command. */
    fun recorded(references: List<String>): List<String> =
        references.map { reference -> (recordedNames.wireNameOf(reference) ?: reference).let { renamed[it] ?: it } }

    /** The names of the [references] the current Manifest holds. */
    fun built(references: List<String>): List<String> = references.map { builtNames.wireNameOf(it) ?: it }

    /**
     * What a [removed] name may be when a name was added beside it, which the gate cannot tell: a reference written by
     * a class is another class now, and a command of a context the current Manifest does not hold may be renamed
     * there with its old name kept as an alias. Empty for a command of the service's own, whose aliases are read.
     */
    fun hint(removed: String): String = when {
        Manifest.isSchemaRef(removed) ->
            " (the recorded Manifest refers to it by its class: if a name added is that command, record the baseline " +
                "anew)"

        current.contexts.none { removed.startsWith("${it.name}.") } ->
            " (a peer may have renamed it keeping the old name as an alias: then record the baseline anew)"

        else -> ""
    }
}
