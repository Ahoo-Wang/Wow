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
 * to it by its schema reference (`#/$defs/<key>`, [Manifest.schemaRef]), whose definition carries `x-wow-class`;
 * such a reference names, on the wire:
 *
 * - the full type name (`inventory.stock.ReserveStock`) of the one command of that `x-wow-class` an aggregate of the
 *   Manifests decides, a mounted command left out as [CommandIndex] leaves it;
 * - the system name (`wow.lifecycle.TransferOwner`) of a system command a saga sends, by its `x-wow-class` or its
 *   system schema key: no aggregate lists it as a domain command, so its owner's registry names it ([systemCommands]);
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
    private val namesByClass: Map<String, String>
    private val systemNames: Set<String> = systemCommands.values.toSet()
    private val classesByRef: Map<String, String>

    init {
        val decided = manifests.flatMap { manifest ->
            manifest.contexts.flatMap { context ->
                context.aggregates.flatMap { aggregate ->
                    aggregate.commands.filterNot { it.mounted || it.system }.mapNotNull { command ->
                        manifest.schemas.classNameAt(command.schema)?.let { binary ->
                            binary to "${context.name}.${aggregate.name}.${command.name}"
                        }
                    }
                }
            }
        }.groupBy({ it.first }, { it.second }).mapValues { (_, types) -> types.distinct() }
        // No aggregate decides a system command by its class: the two never name one reference.
        namesByClass = systemCommands + decided.filterValues { it.size == 1 }.mapValues { it.value.single() }
        classesByRef = HashMap<String, String>().also { map ->
            manifests.forEach { manifest ->
                val schemas = manifest.schemas
                schemas.keys.forEach { key ->
                    schemas.classNameOf(key)?.let { map.putIfAbsent(Manifest.schemaRef(key), it) }
                }
            }
        }
    }

    /**
     * The wire name of the command [reference] names, reading `x-wow-class` from [schemas] (else from the Manifests
     * this instance was built from); null for a schema reference that names no one command.
     */
    fun wireNameOf(reference: String, schemas: Schemas): String? {
        if (!Manifest.isSchemaRef(reference)) return reference
        val key = Manifest.schemaKey(reference)
        if (key in systemNames) return key
        val binary = schemas.classNameOf(key) ?: classesByRef[reference] ?: return null
        return namesByClass[binary]
    }

    /**
     * The wire name of the command [reference] names, reading `x-wow-class` from [defs] when given (else from the
     * Manifests this instance was built from); null for a schema reference that names no one command.
     */
    fun wireNameOf(reference: String, defs: Map<String, Any?> = emptyMap()): String? =
        wireNameOf(reference, if (defs.isEmpty()) EmptySchemas else Schemas(defs))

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
                .flatMap { subscription ->
                    REFERENCES.flatMap { list -> list(subscription).orEmpty() } +
                        subscription.handlers.flatMap { handler ->
                            HANDLER_REFERENCES.flatMap { list -> list(handler).orEmpty() }
                        }
                }
        }
        val rewritten = references.filter(Manifest::isSchemaRef).distinct()
            .mapNotNull { ref -> wireNameOf(ref, manifest.schemas)?.let { ref to it } }.toMap()
        if (rewritten.isEmpty()) {
            return manifest
        }
        val named = manifest.copyWith(
            contexts = manifest.contexts.map { context ->
                context.copyWith(
                    aggregates = context.aggregates.map { aggregate ->
                        aggregate.copyWith(
                            commands = aggregate.commands.map {
                                it.copyWith(
                                    transformsTo = named(it.transformsTo, rewritten)
                                )
                            },
                            schedules = named(aggregate.schedules, rewritten),
                        )
                    },
                    commands = context.commands.map { it.copyWith(transformsTo = named(it.transformsTo, rewritten)) },
                    subscriptions = context.subscriptions.map {
                        it.copyWith(
                            derives = named(it.derives, rewritten),
                            calls = named(it.calls, rewritten),
                            rejected = named(it.rejected, rewritten),
                            committed = named(it.committed, rewritten),
                            schedules = named(it.schedules, rewritten),
                            handlers = it.handlers.map { handler ->
                                handler.copyWith(
                                    derives = named(handler.derives, rewritten),
                                    calls = named(handler.calls, rewritten),
                                    schedules = named(handler.schedules, rewritten),
                                )
                            },
                        )
                    },
                )
            },
        )
        return named.copyWith(defs = PeerContracts.pruneUnusedDefs(manifest, named))
    }

    /** [references] with each named where it has a name in [rewritten], distinct and sorted again; itself when none has. */
    private fun named(references: List<String>?, rewritten: Map<String, String>): List<String>? {
        if (references == null || references.none(rewritten::containsKey)) return references
        return references.map { rewritten[it] ?: it }.distinct().sorted()
    }
}

/** The lists of a subscription that refer to commands. */
private val REFERENCES: List<(SubscriptionManifest) -> List<String>?> =
    listOf({ it.derives }, { it.calls }, { it.rejected }, { it.committed }, { it.schedules })

/** The lists of a shared subscription's member handler that refer to commands. */
private val HANDLER_REFERENCES: List<(SubscriptionHandlerManifest) -> List<String>?> =
    listOf({ it.derives }, { it.calls }, { it.schedules })
