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
package me.ahoo.wow.manifest.tools.codegen

import me.ahoo.wow.api.naming.NameRules
import me.ahoo.wow.manifest.CommandReferences
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.spi.SystemCommandGroups

/**
 * The commands the subscriptions of a [baseline] Manifest and of the [current] one refer to (`derives`, `calls`,
 * `rejected`, `committed`), each by its name on the wire, so that the gate compares names and not classes. An
 * assembled Manifest already names them ([CommandReferences]); a reference still written by its class
 * (`#/$defs/<binary name>`) is named through its own side's commands, a recorded one else through the [peers], and
 * stands as written when neither can name it. A recorded name that a command keeps as an alias is that command, as an aggregate's own
 * comparison takes a rename: a command of the current Manifest, or of a peer.
 *
 * The [peers] are the peer contracts on the build's class path, the ones the merge named the current references by.
 * They are read for these two things alone: a peer's command renamed with its old name kept as an alias is no change
 * for the service that sends it, and a baseline that refers to a peer's command by its class, as a Manifest once did,
 * is compared under the command's name. What a peer's contract changed otherwise is its own gate's to say. A name of
 * a context neither the current Manifest nor a peer contract holds is one the gate cannot tell of ([hint]).
 */
internal class ReferencedCommands(
    private val baseline: Manifest,
    private val current: Manifest,
    peers: List<Manifest>
) {
    private val systemCommands = SystemCommandGroups.SENT_BY_A_SAGA.namesByClass
    private val recordedNames = CommandReferences(listOf(baseline), systemCommands)
    private val builtNames = CommandReferences(listOf(current), systemCommands)
    private val peerNames = CommandReferences(peers, systemCommands)

    /** The contexts whose commands, and so their aliases, are read: the current Manifest's and the peers'. */
    private val known: Set<String> = (listOf(current) + peers).flatMap { it.contexts }.mapTo(HashSet()) { it.name }

    /** The current full type name of each former name of a command, unless a command of its aggregate still has it. */
    private val renamed: Map<String, String> = (listOf(current) + peers).flatMap { it.contexts }.flatMap { context ->
        context.aggregates.flatMap { aggregate ->
            val target = "${context.name}.${aggregate.name}"
            val held = aggregate.commands.map { "$target.${it.name}" }.toSet()
            aggregate.commands.flatMap { command ->
                // An alias is a simple name or a full one (`shop.cart.AddItem`), as AliasCheck takes it.
                command.aliases.map { "$target.${it.removePrefix("$target.")}" to "$target.${command.name}" }
            }.filter { (former, _) -> former !in held }
        }
    }.toMap()

    /** The names of the [references] the baseline holds, each as the command is named now. */
    fun recorded(references: List<String>): List<String> = references.map { reference ->
        val name = recordedNames.wireNameOf(reference, baseline.schemas)
            ?: peerNames.wireNameOf(reference, baseline.schemas)
            ?: reference
        renamed[name] ?: name
    }

    /**
     * The names of the [references] the current Manifest holds: its assembly named every one the peer contracts name,
     * so a class left there is one they do not.
     */
    fun built(references: List<String>): List<String> = references.map {
        builtNames.wireNameOf(it, current.schemas) ?: it
    }

    /**
     * What a [removed] name may be when a name was added beside it, which the gate cannot tell: a reference written by
     * a class no Manifest names is another class now, and a command of a context whose contract is not on the class
     * path may be renamed there with its old name kept as an alias. Empty for a command of a context that is read, and
     * for a system command (`wow.lifecycle.TransferOwner`), which belongs to no context and has no alias.
     */
    fun hint(removed: String): String = when {
        Manifest.isSchemaRef(removed) ->
            " (the recorded Manifest refers to it by its class: if a name added is that command, record the baseline " +
                "anew)"

        NameRules.isFrameworkName(removed) -> ""

        known.none { removed.startsWith("$it.") } ->
            " (no contract of its context is on the class path: if that context renamed it keeping this name as an " +
                "alias, it is the same command, and its api module on the class path says so)"

        else -> ""
    }
}
