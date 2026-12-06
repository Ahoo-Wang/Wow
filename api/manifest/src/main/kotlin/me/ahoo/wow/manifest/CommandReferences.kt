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
package me.ahoo.wow.manifest

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * The wire names of the commands a subscription refers to ([SubscriptionManifest.derives],
 * [SubscriptionManifest.calls], [SubscriptionManifest.rejected], [SubscriptionManifest.committed],
 * [SubscriptionManifest.schedules]), an aggregate schedules ([AggregateManifest.schedules]) and a command transforms
 * to ([CommandManifest.transformsTo]), as some Manifests decide them. A module that does not decide a command refers
 * to it by its class (`#/$defs/<binary name>`, [Manifest.schemaRef]); such a reference names, on the wire:
 *
 * - the full type name (`inventory.stock.ReserveStock`) of the one command of that schema an aggregate of the
 *   Manifests decides, a mounted command left out as [CommandIndex] leaves it;
 * - the system name (`wow.lifecycle.TransferOwner`) of a system command a saga sends, by its class: no aggregate
 *   lists it under its class, so its owner's registry names it ([systemCommands]);
 * - nothing when several commands share the class, or none of the Manifests decides it: it stays a schema reference.
 *
 * A reference that is no schema reference is a wire name already.
 *
 * [systemCommands] are the system names of the commands a saga sends, by the binary names of their classes: the
 * same set wherever a service's Manifest is assembled or compared (`SystemCommandGroups.SENT_BY_A_SAGA` of `wow-spi`,
 * which this module does not see).
 */
@InternalWowApi
class CommandReferences(manifests: List<Manifest>, systemCommands: Map<String, String>) {
    private val names: Map<String, String>

    init {
        val decided = manifests.flatMap { it.contexts }.flatMap { context ->
            context.aggregates.flatMap { aggregate ->
                aggregate.commands.filterNot { it.mounted || it.system }
                    .map { it.schema to "${context.name}.${aggregate.name}.${it.name}" }
            }
        }.groupBy({ it.first }, { it.second }).mapValues { (_, types) -> types.distinct() }
        // No aggregate decides a system command by its class: the two never name one reference.
        names = systemCommands.mapKeys { Manifest.schemaRef(it.key) } +
            decided.filterValues { it.size == 1 }.mapValues { it.value.single() }
    }

    /** The wire name of the command [reference] names; null for a schema reference that names no one command. */
    fun wireNameOf(reference: String): String? = if (Manifest.isSchemaRef(reference)) names[reference] else reference

    /**
     * [manifest] with every command its subscriptions, schedules and commands' [CommandManifest.transformsTo] refer to
     * named by its wire name where it has one, each list distinct and sorted again, and without the schemas of `$defs`
     * only the references rewritten held: the command's schema is its own context's to publish. A Manifest none of
     * whose references changes is itself.
     */
    fun resolve(manifest: Manifest): Manifest {
        val references = manifest.contexts.flatMap { context ->
            context.aggregates.flatMap { aggregate ->
                aggregate.schedules.orEmpty() + aggregate.commands.flatMap { it.transformsTo.orEmpty() }
            } + context.commands.flatMap { it.transformsTo.orEmpty() } + context.subscriptions
                .flatMap { subscription -> REFERENCES.flatMap { list -> list(subscription).orEmpty() } }
        }
        if (references.none(names::containsKey)) {
            return manifest
        }
        val named = manifest.copyWith(
            contexts = manifest.contexts.map { context ->
                context.copyWith(
                    aggregates = context.aggregates.map { aggregate ->
                        aggregate.copyWith(
                            commands = aggregate.commands.map { it.copyWith(transformsTo = named(it.transformsTo)) },
                            schedules = named(aggregate.schedules),
                        )
                    },
                    commands = context.commands.map { it.copyWith(transformsTo = named(it.transformsTo)) },
                    subscriptions = context.subscriptions.map {
                        it.copyWith(
                            derives = named(it.derives),
                            calls = named(it.calls),
                            rejected = named(it.rejected),
                            committed = named(it.committed),
                            schedules = named(it.schedules),
                        )
                    },
                )
            },
        )
        val held = PeerContracts.referenced(manifest.schemaRefs, manifest.defs).keys
        val holds = PeerContracts.referenced(named.schemaRefs, manifest.defs).keys
        return named.copyWith(defs = manifest.defs.filterKeys { it !in held || it in holds })
    }

    /** [references] with each named where it has a name, distinct and sorted again; itself when none has. */
    private fun named(references: List<String>?): List<String>? {
        if (references == null || references.none(names::containsKey)) return references
        return references.map { names[it] ?: it }.distinct().sorted()
    }
}

/** The lists of a subscription that refer to commands. */
private val REFERENCES: List<(SubscriptionManifest) -> List<String>?> =
    listOf({ it.derives }, { it.calls }, { it.rejected }, { it.committed }, { it.schedules })
