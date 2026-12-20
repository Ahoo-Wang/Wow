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

import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.SchemaDialect.Role
import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.manifest.tools.codegen.ManifestPayload
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.query.EventFields
import me.ahoo.wow.spi.json.query.EventStreamFields
import me.ahoo.wow.spi.json.query.OperatorFields
import me.ahoo.wow.spi.json.query.SnapshotFields

/**
 * The build's check of the `@QueryAlias` paths a query model refuses. An alias is the full query path of one field
 * (`state.oldName`), and `x-wow-alias` sits on the property's schema in its class's definition ([QueryKeywords]), so
 * it holds wherever that class is held. The reader (`wow-query`'s `LogicalQuerySchema`) refuses an alias that names two
 * fields, one that is itself the path of a field (another one's, its own, or a system field's), and one under a map's
 * values (a dynamic key, which no alias names). Two query models read aliases: each aggregate's snapshot model, its
 * state at `state`, and each aggregate's `events` model, every event's body at one path, `events.body` (so two events
 * that hold a class under one name hold it at one place). A refusal failed every snapshot query of the aggregate (and
 * the start of a node whose backend manages its indexes), or every events query of it. The build refuses it here
 * instead, naming the payload and the places as the model names them ([problems]). A payload's mask reads no alias
 * (`PayloadMasks`), so a command, which no query model holds, is not walked; that every alias is a query path, a
 * command's too, is [QueryKeywords]'s check as it writes the alias, and the walk repeats it for an alias a schema
 * override or a hand-written definition carries.
 *
 * An alias belongs to the model its path's root names: a `state` alias is the snapshot model's (ignored by the
 * `events` model), an `events` alias is the `events` model's (ignored by the snapshot model), and every other root is
 * checked by whichever model holds its class. Syntax is checked first, so a malformed alias fails in either model.
 *
 * The walk reads what the reader reads: properties whose names are one query path segment (the reader leaves any other
 * out), array items and tuple positions at their array's path, a map's values below a key, and `allOf`, `anyOf` and
 * `oneOf` at the path they are at. A `writeOnly` property is never read, and below a recursive reference the reader
 * reads nothing, so neither is walked. The system fields are those the two models' profiles declare, by the names they
 * take them from ([SnapshotFields], [EventStreamFields], [EventFields], [OperatorFields], [AccessValues]), with the
 * aggregate's declared access attributes.
 */
internal object QueryAliasPlaces {
    private const val REF = "\$ref"
    private const val PROPERTIES = "properties"
    private const val ITEMS = "items"
    private const val MAP_VALUES = "additionalProperties"
    private const val DEPRECATED = "deprecated"
    private const val KEY = "{key}"
    internal val AT_PATH = SchemaDialect.keywords(Role.POSITION, Role.PART, Role.ALTERNATIVE)
    private const val EVENT_BODIES = "${EventStreamFields.EVENTS}.${EventFields.BODY}"

    private val OPERATOR_FIELDS = listOf(OperatorFields.ID, OperatorFields.TENANT_ID, OperatorFields.ACTED_ELSEWHERE)

    private fun operator(field: String): List<String> = listOf(field) + OPERATOR_FIELDS.map { "$field.$it" }

    /** The snapshot model's system fields beside `state`; an index's keys are its leaves ([QueryIndexes]). */
    val SNAPSHOT_SYSTEM: Set<String> = setOf(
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

    /** The system fields of each query model of [contexts], by its label: what the reader's profiles declare. */
    fun systemFields(contexts: List<ContextManifest>): Map<String, Set<String>> =
        models(contexts).associate { it.label to it.system }

    /** Where the query models of [contexts] would refuse an alias, each by its payload and places. */
    fun problems(contexts: List<ContextManifest>, defs: Map<String, Any?>): List<String> =
        models(contexts).flatMap { model ->
            val aliases = Aliases(model.system, model.ignoredRoot)
            model.roots.forEach { root ->
                Walk(defs, aliases, root.where).walk(mapOf(REF to root.ref), root.path)
            }
            aliases.problems().map { "${model.label}: $it" }
        }.distinct()

    /** The failure of [problems]: each place, what it failed, and the way out. */
    fun problem(problems: List<String>): String =
        "Query aliases a query model would refuse, which failed every snapshot query of a state's aggregate (and the " +
            "start of a node whose backend manages its indexes) or every events query of an aggregate: " +
            "${problems.joinToString("; ")}. A @QueryAlias value is the full query path of one field, and it holds " +
            "wherever its class is held: on a class a state holds at two places, or two events hold under different " +
            "names, it names several fields; one that is the path of a field (another one's, its own or a system " +
            "field's) names that field too; below a map's values no path names it; and one that is no query path names " +
            "nothing. Put the alias on a property held at one place, under a path no field has, or drop it."

    /** A query model the reader builds of a Manifest: its [label], schemas, [system] fields and [ignoredRoot]. */
    private class Model(
        val label: String,
        val roots: List<Root>,
        val system: Set<String>,
        val ignoredRoot: String,
    )

    /** A schema [ref] the model reads at [path]; [where] names it beside the path when the model holds several. */
    private class Root(val ref: String, val path: String, val where: String? = null)

    private fun models(contexts: List<ContextManifest>): List<Model> {
        val attributes = contexts.flatMap { context ->
            context.aggregates.map { aggregate ->
                "${context.name}.${aggregate.name}" to aggregate.access.map { "${SnapshotFields.ACCESS}.${it.name}" }
            }
        }.toMap()
        val payloads = ManifestPayload.of(contexts)
        val states = payloads.filter { it.kind == ManifestPayload.Kind.STATE }.map { state ->
            val access = attributes[state.owner].orEmpty()
            Model(
                label = state.label,
                roots = listOf(Root(state.ref, SnapshotFields.STATE)),
                system = SNAPSHOT_SYSTEM + access,
                ignoredRoot = EventStreamFields.EVENTS,
            )
        }
        val events = payloads.filter { it.kind == ManifestPayload.Kind.EVENT }.groupBy { it.owner }.map { (owner, held) ->
            val roots = held.map { Root(it.ref, EVENT_BODIES, "event ${it.name}") }
            Model("$owner events", roots, EVENTS_SYSTEM + attributes[owner].orEmpty(), SnapshotFields.STATE)
        }
        return states + events
    }

    /**
     * The aliases and the fields one model's walks met: each alias with the paths it names, the fields by their paths,
     * and the aliases met below a map's values; the model's [system] fields beside them, skipping [ignoredRoot].
     */
    private class Aliases(private val system: Set<String>, private val ignoredRoot: String) {
        private val named = LinkedHashMap<String, LinkedHashMap<String, String>>()
        private val fields = HashSet<String>()
        private val others = LinkedHashSet<String>()

        /** A field the model holds at [path]; one below a map's values holds its key's mark, which no alias can name. */
        fun field(path: String) {
            fields += path
        }

        fun met(alias: String, path: String, where: String?) {
            val place = where?.let { "$path ($it)" } ?: path
            when {
                !QueryField.isPath(alias) -> others += "the alias [$alias] of $place is no query path"
                alias.substringBefore('.') == ignoredRoot -> Unit
                KEY in path -> others += "the alias [$alias] of $place is under a map's values"
                else -> named.getOrPut(alias, ::LinkedHashMap).putIfAbsent(path, place)
            }
        }

        fun deprecated(path: String, where: String?) {
            if (KEY in path) {
                val place = where?.let { "$path ($it)" } ?: path
                others += "the deprecated field $place is under a map's values"
            }
        }

        fun problems(): List<String> = buildList {
            named.forEach { (alias, places) ->
                if (places.size > 1) add("the alias [$alias] names ${places.values.joinToString(" and ")}")
                val first = places.values.first()
                if (alias in fields) add("the alias [$alias] of $first names the field $alias")
                if (alias in system) add("the alias [$alias] of $first names the system field $alias")
            }
            addAll(others)
        }
    }

    /** A walk of one schema through [defs], each field and alias it meets told to [aliases], with [where]. */
    private class Walk(private val defs: Map<String, Any?>, private val aliases: Aliases, private val where: String?) {
        private val walking = ArrayList<String>()

        fun walk(node: Any?, path: String) {
            val schema = node as? Map<*, *> ?: return
            aliases.field(path)
            (schema[QueryKeywords.ALIAS_KEYWORD] as? List<*>)?.forEach { alias ->
                aliases.met(alias.toString(), path, where)
            }
            if (schema[DEPRECATED] == true) {
                aliases.deprecated(path, where)
            }
            (schema[REF] as? String)?.takeIf(Manifest::isSchemaRef)?.let(Manifest::schemaKey)?.let { key ->
                // Below a recursive reference the reader reads nothing.
                if (key !in walking) {
                    walking += key
                    walk(defs[key], path)
                    walking.removeAt(walking.lastIndex)
                }
            }
            (schema[PROPERTIES] as? Map<*, *>)?.forEach { (name, property) ->
                if (!SensitiveSchemas.writeOnly(property, defs) && QueryField.isSegment(name.toString())) {
                    walk(property, "$path.$name")
                }
            }
            walk(schema[ITEMS], path)
            walk(schema[MAP_VALUES], "$path.$KEY")
            AT_PATH.forEach { branch -> (schema[branch] as? List<*>)?.forEach { walk(it, path) } }
        }
    }
}
