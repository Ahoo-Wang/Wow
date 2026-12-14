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

package me.ahoo.wow.compiler.model.subscription

import me.ahoo.wow.compiler.model.aggregate.AggregateBinding
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.PeerContracts
import me.ahoo.wow.manifest.schemaClassName
import tools.jackson.databind.json.JsonMapper
import java.io.File
import java.util.zip.ZipFile

/**
 * The `@Suppress` name that silences the warning for `@OnEvent` handlers of one `@Saga` reading the same source
 * aggregate and sending commands to the same target aggregate from separate subscriptions (#7454).
 */
internal const val UNORDERED_SAGA_HANDLERS = "UnorderedSagaHandlers"

/**
 * Peer command and event ownership read from peer contracts (`wow.peer.contracts`): maps each unambiguous binary
 * class name to its owning `context.aggregate`.
 */
internal data class PeerTargets(
    val commands: Map<String, String> = emptyMap(),
    val events: Map<String, String> = emptyMap(),
) {
    companion object {
        val EMPTY = PeerTargets()

        private val MAPPER = JsonMapper.builder().build()

        /** Parses a [File.pathSeparator]-delimited list of peer contract JSON files, directories or jars. */
        fun parse(option: String?): PeerTargets {
            if (option.isNullOrBlank()) return EMPTY
            val contracts = option.split(File.pathSeparator)
                .map(String::trim)
                .filter(String::isNotEmpty)
                .mapNotNull { readContract(File(it)) }
            if (contracts.isEmpty()) return EMPTY
            val commands = unambiguous(
                contracts.flatMap { contract ->
                    contract.contexts.flatMap { context ->
                        context.aggregates.flatMap { aggregate ->
                            val target = "${context.name}.${aggregate.name}"
                            aggregate.commands.filterNot { it.mounted }.mapNotNull { command ->
                                schemaClassName(command.schema, contract.defs)?.let { it to target }
                            }
                        }
                    }
                },
            )
            val events = unambiguous(
                contracts.flatMap { contract ->
                    contract.contexts.flatMap { context ->
                        context.aggregates.flatMap { aggregate ->
                            val source = "${context.name}.${aggregate.name}"
                            aggregate.events.mapNotNull { event ->
                                schemaClassName(event.schema, contract.defs)?.let { it to source }
                            }
                        }
                    }
                },
            )
            return PeerTargets(commands, events)
        }

        private fun readContract(entry: File): Manifest? {
            val text = when {
                entry.isDirectory -> File(entry, PeerContracts.RESOURCE)
                    .takeIf(File::isFile)?.readText(Charsets.UTF_8)
                entry.isFile && entry.name.endsWith(".json", ignoreCase = true) -> entry.readText(Charsets.UTF_8)
                entry.isFile -> runCatching {
                    ZipFile(entry).use { zip ->
                        zip.getEntry(PeerContracts.RESOURCE)?.let { resource ->
                            zip.getInputStream(resource).reader(Charsets.UTF_8).readText()
                        }
                    }
                }.getOrNull()
                else -> null
            } ?: return null
            @Suppress("UNCHECKED_CAST")
            return runCatching {
                val tree = MAPPER.readValue(text, Map::class.java) as Map<String, Any?>
                ManifestTree.read(tree) {}
            }.getOrNull()
        }

        internal fun unambiguous(pairs: List<Pair<String, String>>): Map<String, String> =
            pairs.groupBy({ it.first }, { it.second })
                .mapNotNull { (key, values) -> values.distinct().singleOrNull()?.let { key to it } }
                .toMap()
    }
}

/**
 * Source-state and command/event aggregate ownership known when resolving a saga's handlers: the module's own
 * aggregates plus any peer contracts handed to the compiler.
 */
internal data class SagaTargets(
    val sourcesByState: Map<String, List<String>>,
    val commandsByClass: Map<String, String>,
    val eventsByClass: Map<String, String>,
) {
    companion object {
        fun of(
            context: String?,
            aggregates: List<AggregateBinding>,
            peers: PeerTargets,
        ): SagaTargets {
            val sourcesByState = aggregates.groupBy({ it.state }) { qualified(context, it.aggregateName) }
            val localCommands = PeerTargets.unambiguous(
                aggregates.flatMap { aggregate ->
                    val target = qualified(context, aggregate.aggregateName)
                    aggregate.commands.map { it.type to target }
                },
            )
            return SagaTargets(
                sourcesByState = sourcesByState,
                commandsByClass = peers.commands + localCommands,
                eventsByClass = peers.events,
            )
        }

        private fun qualified(context: String?, aggregate: String): String =
            if (context == null) aggregate else "$context.$aggregate"
    }
}

/**
 * Checks a `@Saga`'s `@OnEvent` subscriptions for handlers that read the same source aggregate type and send commands
 * (`derives`, `calls`, `schedules`) to a common target aggregate type from separate subscriptions (#7454).
 *
 * Emits one warning per `(source, target)` pair naming the active (unsuppressed) subscriptions in declaration order.
 * Putting `@Suppress("UnorderedSagaHandlers")` on the saga or on either handler of a pair silences it.
 */
internal object UnorderedSagaHandlers {
    fun warnings(
        handlers: List<HandlerBinding>,
        targets: SagaTargets,
        sagaSuppressed: Boolean,
    ): List<String> {
        if (sagaSuppressed) return emptyList()
        val byPair = linkedMapOf<Pair<String, String>, MutableList<HandlerBinding>>()
        handlers.filter { it.job == null && !it.suppressUnordered }.forEach { handler ->
            val sources = sourcesOf(handler, targets)
            val destination = targetsOf(handler, targets)
            sources.forEach { source ->
                destination.forEach { target ->
                    byPair.getOrPut(source to target) { mutableListOf() }.add(handler)
                }
            }
        }
        return byPair.entries
            .filter { it.value.size >= 2 }
            .sortedWith(compareBy({ it.key.first }, { it.key.second }))
            .map { (pair, group) ->
                val (source, target) = pair
                val names = group.joinToString { it.subscription }
                "handlers $names read $source and send commands to $target from separate subscriptions, so their " +
                    "commands may reach $target out of order: share one subscription with " +
                    "@OnEvent(subscription = \"…\") (see \"Order between handlers\" in the sagas guide), or silence " +
                    "with @Suppress(\"$UNORDERED_SAGA_HANDLERS\") if they are independent"
            }
    }

    private fun sourcesOf(handler: HandlerBinding, targets: SagaTargets): Set<String> {
        if (handler.aggregates.isNotEmpty()) {
            return handler.aggregates.toSet()
        }
        val peerEvents = handler.event?.peerEvents.orEmpty() +
            handler.members.flatMap { it.event?.peerEvents.orEmpty() }
        if (peerEvents.isNotEmpty()) {
            return peerEvents.mapNotNull { targets.eventsByClass[it] }.toSet()
        }
        return handler.state?.let { targets.sourcesByState[it] }.orEmpty().toSet()
    }

    private fun targetsOf(handler: HandlerBinding, targets: SagaTargets): Set<String> =
        (handler.sends.derives + handler.sends.calls + handler.sends.schedules)
            .mapNotNull { targets.commandsByClass[it.binary] }
            .toSet()
}
