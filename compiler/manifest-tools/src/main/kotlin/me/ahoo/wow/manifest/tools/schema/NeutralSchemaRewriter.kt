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

import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.copyWith

/** Rewrites the references of a context's members and of a schema from classes' binary names to [NeutralSchemaKeys]'s keys. */
internal object NeutralSchemaRewriter {
    private const val REF = "\$ref"

    /**
     * [context] with each state, domain command and event referring to its own definition, which [payload] gives by the
     * entry's own key (`<context>.<aggregate>`, or that and its name) and its reference, and every other reference to a
     * class naming its key in [references].
     */
    fun rewrite(
        context: ContextManifest,
        references: Map<String, String>,
        payload: (key: String, ref: String) -> String,
    ): ContextManifest = context.copyWith(
        aggregates = context.aggregates.map { rewrite(it, "${context.name}.${it.name}", references, payload) },
        commands = context.commands.map { rewrite(it, references) },
        subscriptions = context.subscriptions.map { rewrite(it, references) },
        routes = context.routes.map { rewrite(it, references) },
    )

    private fun rewrite(
        aggregate: AggregateManifest,
        owner: String,
        references: Map<String, String>,
        payload: (key: String, ref: String) -> String,
    ): AggregateManifest = aggregate.copyWith(
        state = aggregate.state.copyWith(schema = payload(owner, aggregate.state.schema)),
        commands = aggregate.commands.map { command ->
            val own = if (command.system) command.schema else payload("$owner.${command.name}", command.schema)
            rewrite(command, references).copyWith(schema = own)
        },
        events = aggregate.events.map { it.copyWith(schema = payload("$owner.${it.name}", it.schema)) },
        schedules = rewriteRefs(aggregate.schedules, references),
    )

    private fun rewrite(command: CommandManifest, references: Map<String, String>): CommandManifest =
        command.copyWith(
            schema = rewriteRef(command.schema, references),
            transformsTo = rewriteRefs(command.transformsTo, references),
        )

    private fun rewrite(subscription: SubscriptionManifest, references: Map<String, String>): SubscriptionManifest =
        subscription.copyWith(
            source = subscription.source.copyWith(
                eventSchemas = rewriteRefs(subscription.source.eventSchemas, references).orEmpty(),
            ),
            derives = rewriteRefs(subscription.derives, references),
            calls = rewriteRefs(subscription.calls, references),
            rejected = rewriteRefs(subscription.rejected, references),
            committed = rewriteRefs(subscription.committed, references),
            schedules = rewriteRefs(subscription.schedules, references),
            handlers = subscription.handlers.map { handler ->
                handler.copyWith(
                    derives = rewriteRefs(handler.derives, references),
                    calls = rewriteRefs(handler.calls, references),
                    schedules = rewriteRefs(handler.schedules, references),
                )
            },
        )

    @Suppress("UNCHECKED_CAST")
    private fun rewrite(route: ServiceRouteManifest, references: Map<String, String>): ServiceRouteManifest {
        fun rewritten(schema: Map<String, Any?>) = rewriteNode(schema, references) as Map<String, Any?>
        return route.copyWith(
            parameters = route.parameters.map { it.copyWith(schema = rewritten(it.schema)) },
            request = route.request?.let(::rewritten),
            response = route.response?.let(::rewritten),
        )
    }

    private fun rewriteRefs(refs: List<String>?, references: Map<String, String>): List<String>? =
        refs?.map { rewriteRef(it, references) }

    private fun rewriteRef(ref: String, references: Map<String, String>): String =
        if (Manifest.isSchemaRef(ref)) references[Manifest.schemaKey(ref)]?.let(Manifest::schemaRef) ?: ref else ref

    /** The schema [node] with every reference to a class of [references] naming its key; a value it holds is left as it is. */
    fun rewriteNode(node: Any?, references: Map<String, String>): Any? = when (node) {
        is Map<*, *> -> rewriteMap(node, references)
        is List<*> -> node.map { rewriteNode(it, references) }
        else -> node
    }

    private fun rewriteMap(node: Map<*, *>, references: Map<String, String>): Map<String, Any?> =
        LinkedHashMap<String, Any?>().also { out ->
            node.forEach { (rawKey, value) ->
                val keyword = rawKey.toString()
                out[keyword] = when {
                    keyword == REF && value is String -> rewriteRef(value, references)
                    SensitiveSchemas.holdsValues(keyword) -> value
                    keyword in SensitiveSchemas.NAMED && value is Map<*, *> ->
                        LinkedHashMap<String, Any?>().also { named ->
                            value.forEach { (member, schema) -> named[member.toString()] = rewriteNode(schema, references) }
                        }
                    else -> rewriteNode(value, references)
                }
            }
        }
}
