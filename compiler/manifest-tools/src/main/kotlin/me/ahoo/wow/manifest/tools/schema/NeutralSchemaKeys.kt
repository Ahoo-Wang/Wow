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

package me.ahoo.wow.manifest.tools.schema

import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SAME_NAME_ADVICE
import me.ahoo.wow.manifest.SchemaWalk
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.spi.SystemCommandGroups

/**
 * Keys the definitions [SchemaIntrospector] writes under their classes' JVM binary names by what each one is, keeping
 * the binary name in its `x-wow-class` alone. The context and the class decide a key; who else uses the class, and how
 * often, never does:
 *
 * - An aggregate's state is `<context>.<aggregate>`.
 * - A command or an event is `<context>.<aggregate>.<name>`, always: one several aggregates take is a definition of
 *   each, with the description its aggregate's entry gives it.
 * - A system command is its system name (`wow.lifecycle.TransferOwner`), named by its class or by that name.
 * - Any other class, and a parameterized one, is keyed by its class ([ClassKeys]).
 *
 * A payload held as a value (a route that answers a state, a state that holds itself), or that a subscription, a
 * schedule or a transforming command names by its class, is referred to by its own key; the class of several payloads
 * has several, so it is referred to by its class's, under which it is then defined too.
 *
 * Two classes of one key stop the build, which names both: a suffix that told them apart would depend on the other
 * class. A class reached through another context's command or event alone is no part of this context's contract, and
 * leaves the Manifest once the assembly names that command: it takes its key after the context's own, numbered (`_2`)
 * where that one is taken.
 *
 * A definition the fragment already holds keeps its key.
 */
internal object NeutralSchemaKeys {
    /** The system commands' names, by the binary names of their classes. */
    private val SYSTEM_BY_CLASS: Map<String, String> = SystemCommandGroups.ALL.namesByClass

    /**
     * [fragment] with the [generated] definitions, by binary name, in its `$defs` under their keys, and every reference
     * to one rewritten; [loadOrNull] finds a class, which its `@Name` is read from.
     *
     * @throws IllegalStateException when two classes of a context have one key, naming every such pair.
     */
    fun rewrite(
        fragment: Manifest,
        generated: Map<String, Map<String, Any?>>,
        loadOrNull: (String) -> Class<*>?,
    ): Manifest {
        val written = fragment.defs + withoutAliases(generated)
        val loose = written.keys - fragment.schemaRefs.map(Manifest::schemaKey).toSet() -
            (written.values + fragment.contexts.flatMap { it.routes }.flatMap { it.parameters }.map { it.schema })
                .flatMap(SchemaWalk::refKeys).toSet()
        val contexts = fragment.contexts.map { context ->
            ContextKeys(context, fragment.defs.keys, written, loose, ClassKeys(context.name, loadOrNull))
        }
        val clashes = contexts.flatMap { it.clashes }
        check(clashes.isEmpty()) {
            "The Manifest's schemas name two classes of one context alike:\n" +
                clashes.joinToString("\n") { "- $it" } + "\nFor each, $SAME_NAME_ADVICE"
        }
        return fragment.copyWith(
            contexts = contexts.map { NeutralSchemaRewriter.rewrite(it.context, it.references, it::payloadRef) },
            defs = (fragment.defs + contexts.flatMap { it.definitions.entries }.associate { it.toPair() }).toSortedMap(),
        )
    }

    /**
     * [generated] without a system command's alias: a command referred to both by its system name and by its class is
     * written under the class, its system name only a reference to that, which the definition itself takes the place of.
     */
    private fun withoutAliases(generated: Map<String, Map<String, Any?>>): Map<String, Map<String, Any?>> =
        generated.mapValues { (key, schema) ->
            val target = schema.takeIf { it.size == 1 }?.let(SchemaWalk::refKeys)?.singleOrNull()
            generated[target]?.takeIf { SYSTEM_BY_CLASS[target] == key } ?: schema
        }

    /** What a context's entry (a state, a command, an event) holds: its class [type], under the entry's own [key]. */
    private class Payload(val key: String, val type: String, val role: String, val description: String? = null)

    /**
     * The keys of what [context] holds and refers to, among the definitions [written] by binary name, those of [kept]
     * under theirs, and of the [loose] ones nothing refers to (a nested map's type, beside the map written in place).
     */
    private class ContextKeys(
        val context: ContextManifest,
        private val kept: Set<String>,
        private val written: Map<String, Any?>,
        loose: Set<String>,
        private val names: ClassKeys,
    ) {
        private val payloads: List<Payload> = payloadsOf(context)
        private val payloadTypes: Set<String> = payloads.mapTo(HashSet()) { it.type }

        /** The one key of each class that is the payload of one entry, or of several of one key. */
        private val single: Map<String, String> = payloads.groupBy({ it.type }, { it.key })
            .mapNotNull { (type, keys) -> keys.distinct().singleOrNull()?.let { type to it } }.toMap()

        /** The classes each key was given, with what each of them is. */
        private val holders = LinkedHashMap<String, LinkedHashMap<String, String>>()

        /** The key a reference to a class, held as a value or named by a member, names; by the class's binary name. */
        val references = LinkedHashMap<String, String>()

        /** The definitions of this context, by key. */
        val definitions = LinkedHashMap<String, Any?>()

        init {
            val named = namedByClass(context)
            keyOwn(named.filter { it in payloadTypes })
            keyOthers(named.filterNot { it in payloadTypes } + loose)
            payloads.forEach { define(fixed(it.type) ?: it.key, it.type, it.description) }
            references.forEach { (type, key) -> define(key, type) }
        }

        /** The keys two classes have, each with what its classes are. */
        val clashes: List<String> = holders.filterValues { it.size > 1 }
            .map { (key, held) -> "$key: ${held.values.joinToString(" and ")}" }

        /** The reference of the entry of [key] whose payload is the class [ref] refers to. */
        fun payloadRef(key: String, ref: String): String = Manifest.schemaRef(fixed(Manifest.schemaKey(ref)) ?: key)

        /** Keys what the context's own members reach, and those of its payloads that its members [name][named] by class. */
        private fun keyOwn(named: List<String>) {
            kept.forEach { hold(it, it, "a definition of the fragment") }
            payloads.filter { fixed(it.type) == null }.forEach { hold(it.key, it.type, it.role) }
            val held = systemCommandsOf(context) + routeTypesOf(context)
            (held + named + referredBy(payloadTypes + held)).filter { it in written }.forEach { type ->
                val key = keyOf(type) ?: names.keyOf(type, ::keyOf)
                hold(key, SYSTEM_BY_CLASS[type] ?: type, type)
                references[type] = key
            }
        }

        /** Keys [types] that are no part of the contract, and what they alone reach: an argument's class first. */
        private fun keyOthers(types: List<String>) {
            (types + referredBy(types)).distinct().filter { it in written && it !in references }
                .sortedWith(compareBy({ it.count { char -> char == '(' } }, { it }))
                .forEach { type -> references[type] = keyOf(type) ?: free(names.keyOf(type, ::keyOf), type) }
        }

        /** The key [type] has whatever holds it: of a definition the fragment holds already, or of a system command. */
        private fun fixed(type: String): String? =
            type.takeIf { it in kept || it in SystemCommandGroups.ALL.names } ?: SYSTEM_BY_CLASS[type]

        /** The key [type] has other than its class's: a fixed one, its one payload's, or the one it was given. */
        private fun keyOf(type: String): String? = fixed(type) ?: single[type] ?: references[type]

        private fun hold(key: String, type: String, role: String) {
            holders.getOrPut(key, ::LinkedHashMap).putIfAbsent(type, role)
        }

        /** [key] for [type], or where another class has it the first of `<name>_2`, `<name>_3`, … none has. */
        private fun free(key: String, type: String): String {
            val name = key.substringBefore('(')
            val arguments = key.removePrefix(name)
            val numbered = generateSequence(2) { it + 1 }.map { "${name}_$it$arguments" }
            return (sequenceOf(key) + numbered).first { it !in holders }.also { hold(it, type, type) }
        }

        @Suppress("UNCHECKED_CAST")
        private fun define(key: String, type: String, description: String? = null) {
            if (key in definitions || type !in written) return
            val schema = NeutralSchemaRewriter.rewriteNode(written[type], references)
            definitions[key] = when (description) {
                null -> schema
                else -> SchemaWords.entryDescription(schema as Map<String, Any?>, description)
            }
        }

        /** The classes the schemas of [types] refer to, and those theirs do, transitively. */
        private fun referredBy(types: Collection<String>): Set<String> =
            SchemaWalk.reachable(types, written).values.flatMapTo(LinkedHashSet(), SchemaWalk::refKeys)
    }

    private fun payloadsOf(context: ContextManifest): List<Payload> = context.aggregates.flatMap { aggregate ->
        val owner = "${context.name}.${aggregate.name}"
        fun payload(name: String, kind: String, schema: String, description: String?): Payload {
            val type = Manifest.schemaKey(schema)
            return Payload("$owner.$name", type, "the $kind $type", description)
        }
        val state = Manifest.schemaKey(aggregate.state.schema)
        listOf(Payload(owner, state, "the state $state")) +
            aggregate.commands.filterNot { it.system }.map { payload(it.name, "command", it.schema, it.description) } +
            aggregate.events.map { payload(it.name, "event", it.schema, it.description) }
    }

    /** The system commands: those among an aggregate's, and a context's own, which are all system ones. */
    private fun systemCommandsOf(context: ContextManifest): List<String> =
        (context.aggregates.flatMap { it.commands }.filter { it.system } + context.commands)
            .map { Manifest.schemaKey(it.schema) }

    private fun routeTypesOf(context: ContextManifest): List<String> = context.routes.flatMap { route ->
        (listOfNotNull(route.request, route.response) + route.parameters.map { it.schema }).flatMap(SchemaWalk::refKeys)
    }

    /** The classes [context]'s members name by their schemas: another context's, and a command several aggregates take. */
    private fun namedByClass(context: ContextManifest): Set<String> {
        val commands = context.aggregates.flatMap { it.commands } + context.commands
        val references = commands.flatMap { it.transformsTo.orEmpty() } +
            context.aggregates.flatMap { it.schedules.orEmpty() } +
            context.subscriptions.flatMap { subscription ->
                subscription.source.eventSchemas + subscription.derives.orEmpty() + subscription.calls.orEmpty() +
                    subscription.rejected.orEmpty() + subscription.committed.orEmpty() + subscription.schedules.orEmpty() +
                    subscription.handlers.flatMap { it.derives.orEmpty() + it.calls.orEmpty() + it.schedules.orEmpty() }
            }
        return references.filter(Manifest::isSchemaRef).mapTo(LinkedHashSet(), Manifest::schemaKey)
    }
}
