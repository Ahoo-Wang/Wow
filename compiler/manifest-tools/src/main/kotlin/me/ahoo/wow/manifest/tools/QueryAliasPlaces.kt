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
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.query.EventFields
import me.ahoo.wow.spi.json.query.EventStreamFields
import me.ahoo.wow.spi.json.query.OperatorFields
import me.ahoo.wow.spi.json.query.SnapshotFields

/**
 * The build's check of the `@QueryAlias` paths no read can take. An alias is the full query path of one field
 * (`state.oldName`), and `x-wow-alias` sits on the property's schema in its class's definition ([QueryKeywords]), so
 * it holds wherever that class is held. The reader (`wow-query`'s `LogicalQuerySchema`) refuses an alias that names two
 * fields, one that is itself the path of a field (its own, another one's, or a system field's), and one under a map's
 * values (a dynamic key, which no alias names). It builds one such schema for each aggregate's state (its snapshots,
 * its masked state, at `state`), one for each aggregate's events (every event's body at one path, `events.body`, so
 * two events holding a class under one name hold it at one place), and one for each masked event and command, whose
 * body a masked read reads at `state`; a refusal there failed every query and every masked read of the payload, the
 * published stream's included. The build refuses it here instead, naming the payload and the places ([problems]), each
 * an event's or a command's body shown at `body`.
 *
 * The walk reads what the reader reads: properties whose names a query path takes, array items and tuple positions at
 * their array's path, a map's values below a key, and `allOf`, `anyOf` and `oneOf` at the path they are at. A
 * `writeOnly` property is never read, and below a recursive reference the reader reads nothing, so neither is walked.
 * The system fields are those the snapshot and the `events` profiles declare, from the same names ([SnapshotFields],
 * [EventStreamFields]), with the aggregate's declared access attributes.
 */
internal object QueryAliasPlaces {
    private const val REF = "\$ref"
    private const val PROPERTIES = "properties"
    private const val WRITE_ONLY = "writeOnly"
    private const val ITEMS = "items"
    private const val MAP_VALUES = "additionalProperties"
    private const val KEY = "{key}"
    private val AT_PATH = listOf("prefixItems", "allOf", "anyOf", "oneOf")
    private const val STATE = SnapshotFields.STATE
    private const val BODY = EventFields.BODY
    private const val EVENT_BODIES = "${EventStreamFields.EVENTS}.${EventFields.BODY}"

    private val OPERATOR_FIELDS = listOf(OperatorFields.ID, OperatorFields.TENANT_ID, OperatorFields.ACTED_ELSEWHERE)

    private fun operator(field: String): List<String> = listOf(field) + OPERATOR_FIELDS.map { "$field.$it" }

    /** The snapshot model's system fields beside `state`. */
    private val SNAPSHOT_SYSTEM: Set<String> = setOf(
        SnapshotFields.TENANT_ID,
        SnapshotFields.AGGREGATE_ID,
        SnapshotFields.VERSION,
        SnapshotFields.OWNER_ID,
        SnapshotFields.SPACE_ID,
        SnapshotFields.DELETED,
        SnapshotFields.ACCESS,
        SnapshotFields.FIRST_EVENT_TIME,
        SnapshotFields.LAST_EVENT_TIME,
        SnapshotFields.SCHEDULES,
    ) + operator(SnapshotFields.OPERATOR) + operator(SnapshotFields.FIRST_OPERATOR)

    /** The `events` model's system fields beside the events' bodies; its access holds the built-in owner and space. */
    private val EVENTS_SYSTEM: Set<String> = setOf(
        EventStreamFields.AGGREGATE_ID,
        EventStreamFields.TENANT_ID,
        EventStreamFields.VERSION,
        EventStreamFields.COMMIT_TIME,
        EventStreamFields.COMMAND_ID,
        EventStreamFields.REQUEST_ID,
        EventStreamFields.COMMAND_TYPE,
        EventStreamFields.OWNER_ID,
        EventStreamFields.SPACE_ID,
        EventStreamFields.ACCESS,
        "${EventStreamFields.ACCESS}.${AccessValues.OWNER}",
        "${EventStreamFields.ACCESS}.${AccessValues.SPACE}",
        EventStreamFields.EVENTS,
        "${EventStreamFields.EVENTS}.${EventFields.NAME}",
        "${EventStreamFields.EVENTS}.${EventFields.REVISION}",
    ) + operator(EventStreamFields.OPERATOR)

    /** Where the payloads of [contexts] hold an alias no read can take, each by its payload and places. */
    fun problems(contexts: List<ContextManifest>, defs: Map<String, Any?>): List<String> =
        payloads(contexts).flatMap { payload ->
            val aliases = Aliases(payload.system, payload.placed)
            payload.roots.forEach { root ->
                Walk(defs, aliases, root.where).walk(mapOf(REF to root.ref), root.path, root.shown)
            }
            aliases.problems().map { "${payload.label}: $it" }
        }.distinct()

    /** The failure of [problems]: each place, and the way out. */
    fun problem(problems: List<String>): String =
        "Query aliases no read can take, which every query and masked read of their payload would refuse: " +
            "${problems.joinToString("; ")}. A @QueryAlias value is the full query path of one field, and it holds " +
            "wherever its class is held: on a class held at two places of one payload (two properties of its type, " +
            "or two events that hold it under different names), it names several fields; one that is the path of a " +
            "field (its own, another one's or a system field's) names that field too; and below a map's values no " +
            "path names it. Put the alias on a property its payload holds at one place, under a path no field has, or " +
            "drop it."

    /**
     * A payload the reader builds one schema for: its [label], the schemas held in it, each at its [Root], its [system]
     * fields, and whether its places are checked here ([placed]) or by the payload of every event already.
     */
    private class Payload(
        val label: String,
        val roots: List<Root>,
        val system: Set<String> = emptySet(),
        val placed: Boolean = true,
    )

    /**
     * A schema [ref] the reader reads at [path], shown at [shown]; [where] names it beside the path when its payload
     * holds several.
     */
    private class Root(val ref: String, val path: String, val shown: String = path, val where: String? = null)

    private fun payloads(contexts: List<ContextManifest>): List<Payload> = contexts.flatMap { context ->
        context.commands.map { command(context.name, it.name, it.schema) } +
            context.aggregates.flatMap { aggregate ->
                val owner = "${context.name}.${aggregate.name}"
                val attributes = aggregate.access.map { "${SnapshotFields.ACCESS}.${it.name}" }
                val events = aggregate.events.filter { Manifest.isSchemaRef(it.schema) }
                listOf(
                    Payload("$owner state", listOf(Root(aggregate.state.schema, STATE)), SNAPSHOT_SYSTEM + attributes),
                    Payload(
                        "$owner events",
                        events.map { Root(it.schema, EVENT_BODIES, BODY, "event ${it.name}") },
                        EVENTS_SYSTEM + attributes,
                    ),
                ) +
                    // An event's masked body is read alone, at `state`: its places are the events' payload's already.
                    events.map { Payload("$owner event ${it.name}", listOf(Root(it.schema, STATE, BODY)), placed = false) } +
                    aggregate.commands.map { command(owner, it.name, it.schema) }
            }
    }.map { payload ->
        Payload(payload.label, payload.roots.filter { Manifest.isSchemaRef(it.ref) }, payload.system, payload.placed)
    }

    private fun command(owner: String, name: String, schema: String) =
        Payload("$owner command $name", listOf(Root(schema, STATE, BODY)))

    /**
     * The aliases and the fields one payload's walks met: each alias with the paths it names, the fields by their paths,
     * and the aliases met below a map's values; the [system] fields beside them, and whether [placed] checks places.
     */
    private class Aliases(private val system: Set<String>, private val placed: Boolean) {
        private val named = LinkedHashMap<String, LinkedHashMap<String, String>>()
        private val fields = HashMap<String, String>()
        private val underMaps = LinkedHashSet<String>()

        /** A field the payload holds at [path], shown at [shown]: not one below a map's values, whose key varies. */
        fun field(path: String, shown: String) {
            if (KEY !in path) fields.putIfAbsent(path, shown)
        }

        fun met(alias: String, path: String, shown: String, where: String?) {
            if (KEY in path) {
                if (placed) underMaps += "the alias [$alias] of $shown is under a map's values"
            } else {
                named.getOrPut(alias, ::LinkedHashMap).putIfAbsent(path, where?.let { "$shown ($it)" } ?: shown)
            }
        }

        fun problems(): List<String> = buildList {
            named.forEach { (alias, places) ->
                if (placed && places.size > 1) add("the alias [$alias] names ${places.values.joinToString(" and ")}")
                val first = places.values.first()
                fields[alias]?.let { add("the alias [$alias] of $first names the field $it") }
                if (alias in system) add("the alias [$alias] of $first names the system field $alias")
            }
            addAll(underMaps)
        }
    }

    /** A walk of one schema through [defs], each field and alias it meets told to [aliases], with [where]. */
    private class Walk(private val defs: Map<String, Any?>, private val aliases: Aliases, private val where: String?) {
        private val walking = ArrayList<String>()

        fun walk(node: Any?, path: String, shown: String) {
            val schema = node as? Map<*, *> ?: return
            aliases.field(path, shown)
            (schema[QueryKeywords.ALIAS_KEYWORD] as? List<*>)?.forEach { alias ->
                aliases.met(alias.toString(), path, shown, where)
            }
            (schema[REF] as? String)?.takeIf(Manifest::isSchemaRef)?.let(Manifest::schemaKey)?.let { key ->
                // Below a recursive reference the reader reads nothing.
                if (key !in walking) {
                    walking += key
                    walk(defs[key], path, shown)
                    walking.removeAt(walking.lastIndex)
                }
            }
            (schema[PROPERTIES] as? Map<*, *>)?.forEach { (name, property) ->
                if ((property as? Map<*, *>)?.get(WRITE_ONLY) != true && QueryField.isPath("x.$name")) {
                    walk(property, "$path.$name", "$shown.$name")
                }
            }
            walk(schema[ITEMS], path, shown)
            walk(schema[MAP_VALUES], "$path.$KEY", "$shown.$KEY")
            AT_PATH.forEach { branch -> (schema[branch] as? List<*>)?.forEach { walk(it, path, shown) } }
        }
    }
}
