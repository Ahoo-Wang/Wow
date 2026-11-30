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

import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest

/**
 * The build's check of the `@QueryAlias` paths no read can take. An alias is the full query path of one field
 * (`state.oldName`), and `x-wow-alias` sits on the property's schema in its class's definition ([QueryKeywords]), so
 * it holds wherever that class is held. The reader (`wow-query`'s `LogicalQuerySchema`) refuses an alias that names two
 * fields and one under a map's values (a dynamic key, which no alias names). It builds one such schema for each
 * aggregate's state (its snapshots, its masked state), one for each aggregate's events (every event's body at one
 * path, `body`, so two events holding a class under one name hold it at one place) and one for each masked command; a
 * refusal there failed every query and every masked read of the payload, the published stream's included. The build
 * refuses it here instead, naming the payload and the places ([problems]).
 *
 * The walk reads what the reader reads: properties whose names a query path takes, array items and tuple positions at
 * their array's path, a map's values below a key, and `allOf`, `anyOf` and `oneOf` at the path they are at. A
 * `writeOnly` property is never read, and below a recursive reference the reader reads nothing, so neither is walked.
 */
internal object QueryAliasPlaces {
    private const val REF = "\$ref"
    private const val PROPERTIES = "properties"
    private const val WRITE_ONLY = "writeOnly"
    private const val ITEMS = "items"
    private const val MAP_VALUES = "additionalProperties"
    private const val KEY = "{key}"
    private val AT_PATH = listOf("prefixItems", "allOf", "anyOf", "oneOf")
    private const val STATE = "state"
    private const val BODY = "body"

    /** Where the payloads of [contexts] hold an alias no read can take, each by its payload and places. */
    fun problems(contexts: List<ContextManifest>, defs: Map<String, Any?>): List<String> =
        payloads(contexts).flatMap { payload ->
            val aliases = Aliases()
            payload.roots.forEach { root -> Walk(defs, aliases, root.where).walk(mapOf(REF to root.ref), root.path) }
            aliases.problems().map { "${payload.label}: $it" }
        }.distinct()

    /** The failure of [problems]: each place, and the way out. */
    fun problem(problems: List<String>): String =
        "Query aliases no read can take, which every query and masked read of their payload would refuse: " +
            "${problems.joinToString("; ")}. A @QueryAlias value is the full query path of one field, and it holds " +
            "wherever its class is held: on a class held at two places of one payload (two properties of its type, " +
            "or two events that hold it under different names), it names several fields, and below a map's values no " +
            "path names it. Put the alias on a property its payload holds at one place, or drop it."

    /** A payload the reader builds one schema for: its [label] and the schemas held in it, each at its [Root]. */
    private class Payload(val label: String, val roots: List<Root>)

    /** A schema [ref] held at [path], [where] naming it beside the path when its payload holds several. */
    private class Root(val ref: String, val path: String, val where: String? = null)

    private fun payloads(contexts: List<ContextManifest>): List<Payload> = contexts.flatMap { context ->
        context.commands.map { command(context.name, it.name, it.schema) } +
            context.aggregates.flatMap { aggregate ->
                val owner = "${context.name}.${aggregate.name}"
                val events = aggregate.events.filter { Manifest.isSchemaRef(it.schema) }
                    .map { Root(it.schema, BODY, "event ${it.name}") }
                listOf(Payload("$owner state", listOf(Root(aggregate.state.schema, STATE))), Payload("$owner events", events)) +
                    aggregate.commands.map { command(owner, it.name, it.schema) }
            }
    }.map { payload -> Payload(payload.label, payload.roots.filter { Manifest.isSchemaRef(it.ref) }) }

    private fun command(owner: String, name: String, schema: String) =
        Payload("$owner command $name", listOf(Root(schema, BODY)))

    /** The aliases one payload's walks met: each with the paths it names, and those met below a map's values. */
    private class Aliases {
        private val named = LinkedHashMap<String, LinkedHashMap<String, String>>()
        private val underMaps = LinkedHashSet<String>()

        fun met(alias: String, path: String, where: String?) {
            if (KEY in path) {
                underMaps += "the alias [$alias] of $path is under a map's values"
            } else {
                named.getOrPut(alias, ::LinkedHashMap).putIfAbsent(path, where?.let { "$path ($it)" } ?: path)
            }
        }

        fun problems(): List<String> = named.filterValues { it.size > 1 }
            .map { (alias, places) -> "the alias [$alias] names ${places.values.joinToString(" and ")}" } + underMaps
    }

    /** A walk of one schema through [defs], each alias it meets told to [aliases] with its path and [where]. */
    private class Walk(private val defs: Map<String, Any?>, private val aliases: Aliases, private val where: String?) {
        private val walking = ArrayList<String>()

        fun walk(node: Any?, path: String) {
            val schema = node as? Map<*, *> ?: return
            (schema[QueryKeywords.ALIAS_KEYWORD] as? List<*>)?.forEach { aliases.met(it.toString(), path, where) }
            (schema[REF] as? String)?.takeIf(Manifest::isSchemaRef)?.let(Manifest::schemaKey)?.let { key ->
                // Below a recursive reference the reader reads nothing.
                if (key !in walking) {
                    walking += key
                    walk(defs[key], path)
                    walking.removeAt(walking.lastIndex)
                }
            }
            (schema[PROPERTIES] as? Map<*, *>)?.forEach { (name, property) ->
                if ((property as? Map<*, *>)?.get(WRITE_ONLY) != true && QueryField.isPath("x.$name")) {
                    walk(property, "$path.$name")
                }
            }
            walk(schema[ITEMS], path)
            walk(schema[MAP_VALUES], "$path.$KEY")
            AT_PATH.forEach { branch -> (schema[branch] as? List<*>)?.forEach { walk(it, path) } }
        }
    }
}
