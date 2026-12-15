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

package me.ahoo.wow.clickhouse.sink

import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.policy.GovernedAccessPolicy
import me.ahoo.wow.spi.json.WowJson

/**
 * The `wow_catalog` entries of one aggregate's tables ([CatalogEntry]), from the Manifest: the
 * aggregate's identity and ownership, and the `x-wow-sensitive`, `x-wow-mask` and `x-wow-reference` keywords of its
 * state's and its events' schemas in `$defs`, each at its path from the column that holds the value, a `writeOnly`
 * property marked whole, `confidential`, as a scheduled command is: never answered (#7711), and written as committed:
 *
 * | Table | Paths |
 * | --- | --- |
 * | `_state_events` | `state.<path>`, `state_numbers`, each event's `events.body.<path>`, a schedule's `events.body.command` |
 * | `_state` | `state.<path>`, `state_numbers`, the flat column of each top-level property |
 * | `_events` | each event's `body.<path>`, a schedule's `body.command` |
 * | `_state_flat` | the flat column of a top-level property |
 *
 * A schedule's event, `wow.schedule.ScheduleSet`, holds the body of the command it will send (`command`), which any
 * decision of any aggregate may schedule, a command of another context's included: no schema this node has bounds it,
 * so it is marked whole, `confidential`, in every aggregate's tables that hold events, whatever its commands are
 * ([SCHEDULED_COMMAND]).
 *
 * A path goes through an object's properties (`.name`), a map's values (`.{key}`) and an array's items (no segment,
 * as a query path does), a tuple's positions (`prefixItems`, a `WRAPPER_ARRAY` type id's `[id, value]`) among them; a
 * `$ref` is followed, a recursive one not again; `allOf`, `anyOf` and `oneOf` branches are all read. A value marked
 * twice keeps its highest level.
 */
internal object CatalogEntries {
    const val STATE_EVENTS: String = "state_events"
    const val STATE: String = "state"
    const val EVENTS: String = "events"
    const val STATE_FLAT: String = "state_flat"

    /** A schedule's command, marked whole: what any scheduled command, of any context, may hold. */
    private val SCHEDULED_COMMAND = listOf(
        Mark(
            path = "command",
            level = WireNames.of(SensitivityLevel.CONFIDENTIAL),
            event = Schedules.SCHEDULE_SET,
            revision = 1,
        ),
    )

    private const val TENANT_COLUMN = "tenant_id"
    private const val OWNER_COLUMN = "owner_id"
    private const val SPACE_COLUMN = "space_id"
    private const val STATE_NUMBERS = "state_numbers"

    /** The entries of [aggregate]'s tables in [schema], its rows read as [access] says ([CatalogEntry.access]). */
    fun of(
        manifest: Manifest,
        aggregate: AggregateManifest,
        schema: ClickHouseSinkSchema,
        access: String = "",
        policy: GovernedAccessPolicy? = null,
    ): List<CatalogEntry> {
        val marks = SchemaMarks(manifest.defs, schema.type.context)
        val stateWalk = marks.walkOf(aggregate.state.schema, STATE, event = "", revision = 0)
        val state = stateWalk.marks
        val eventWalks = aggregate.events.map { marks.walkOf(it.schema, "", it.name, it.revision) }
        val events = eventWalks.map { it.marks } + listOf(SCHEDULED_COMMAND)
        val eventDeclared = (eventWalks.flatMap { it.declaredPaths } + SCHEDULED_COMMAND.map { it.path }).distinct()
        fun withPrefix(prefix: String): List<Mark> = events.flatten().map {
            it.copy(path = if (it.path.isEmpty()) prefix else "$prefix.${it.path}")
        }
        fun declaredWithPrefix(prefix: String): List<String> =
            eventDeclared.map { "$prefix.$it" }
        val columns = schema.expected.associate { it.name to it.all }
        val stateAccessAttributes = accessAttributesOf(aggregate.access)
        fun entry(
            table: String,
            role: String,
            marked: List<Mark>,
            declaredPaths: List<String>,
            accessAttributes: List<CatalogAccessAttribute> = emptyList(),
        ): CatalogEntry = CatalogEntry(
            table = table,
            role = role,
            service = manifest.service?.name.orEmpty(),
            context = schema.type.context,
            aggregate = schema.type.name,
            ownership = WireNames.of(aggregate.ownership),
            tenantColumn = TENANT_COLUMN,
            ownerColumn = if (aggregate.ownership == Ownership.OWNER) OWNER_COLUMN else "",
            spaceColumn = SPACE_COLUMN,
            sensitive = marked.mapNotNull { it.sensitive },
            references = marked.mapNotNull { it.reference }.distinct(),
            eventRevisions = aggregate.events.associate { it.name to it.revision },
            columnsHash = ClickHouseCatalog.columnsHash(columns.getValue(table)),
            access = access,
            declaredPaths = declaredPaths.distinct().sorted(),
            accessAttributes = accessAttributes,
            accessPolicyMode = policy?.mode.orEmpty(),
            accessPolicyDigest = policy?.digest.orEmpty(),
            accessPolicyRule = policy?.ruleJson.orEmpty(),
        )
        val flat = flat(state, schema.flatColumns)
        val numbers = stateNumbers(state)
        return buildList {
            if (schema.aggregate.history) {
                add(
                    entry(
                        schema.stateEvents,
                        STATE_EVENTS,
                        state + numbers + withPrefix("events.body"),
                        stateWalk.declaredPaths + declaredWithPrefix("events.body"),
                    ),
                )
            }
            add(entry(schema.state, STATE, state + flat + numbers, stateWalk.declaredPaths, stateAccessAttributes))
            if (schema.aggregate.history) {
                add(entry(schema.events, EVENTS, withPrefix("body"), declaredWithPrefix("body")))
            }
            add(entry(schema.stateFlat, STATE_FLAT, flat, emptyList(), stateAccessAttributes))
        }
    }

    private fun accessAttributesOf(declared: List<AccessAttributeManifest>): List<CatalogAccessAttribute> =
        (AccessColumns.BUILT_IN + declared).map { attr ->
            val type = when (attr.type) {
                AccessAttributeManifest.Type.STRING -> "string"
                AccessAttributeManifest.Type.INTEGER -> "integer"
                AccessAttributeManifest.Type.BOOLEAN -> "boolean"
            }
            CatalogAccessAttribute(attr.name, type, attr.multiple)
        }

    /** The marks of the top-level properties that are flat columns, by the column's name. */
    private fun flat(state: List<Mark>, columns: List<FlatColumn>): List<Mark> {
        val byProperty = columns.associateBy { it.property }
        return state.mapNotNull { mark ->
            val property = mark.path.removePrefix("$STATE.").takeUnless { it == mark.path || '.' in it }
            property?.let(byProperty::get)?.let { mark.copy(path = it.name) }
        }
    }

    /** `state_numbers` holds top-level numbers of `state`: marked whole when `state` or a top-level property is sensitive. */
    private fun stateNumbers(state: List<Mark>): List<Mark> {
        val topLevel = state.filter { mark ->
            mark.level != null && (
                mark.path == STATE || mark.path.removePrefix("$STATE.").let { it != mark.path && '.' !in it }
                )
        }
        val highest = topLevel.maxWithOrNull(SchemaMarks.LEVEL_ORDER) ?: return emptyList()
        return listOf(Mark(path = STATE_NUMBERS, level = highest.level, writeOnly = topLevel.any { it.writeOnly }))
    }
}

/** What a schema says of the value at [path]: its [level] and [mask] if it is sensitive, the aggregate it refers to. */
internal data class Mark(
    val path: String,
    val level: String? = null,
    val mask: String = "",
    val event: String = "",
    val revision: Int = 0,
    val referenceContext: String? = null,
    val referenceAggregate: String? = null,
    /** Whether the value is a property its schema marks write-only (#7711): its mask is the whole one. */
    val writeOnly: Boolean = false,
) {
    val sensitive: CatalogSensitive?
        get() = level?.let { CatalogSensitive(path, it, mask, event, revision) }

    val reference: CatalogReference?
        get() = referenceAggregate?.let { CatalogReference(path, referenceContext.orEmpty(), it) }
}

/** The marks and declared sub-paths collected by walking one schema ([SchemaMarks.walkOf]). */
internal data class SchemaWalk(val marks: List<Mark>, val declaredPaths: List<String>)

/** Reads the marks and declared sub-paths of a Manifest schema of [defs] ([CatalogEntries]); [context] is the one a reference omits. */
internal class SchemaMarks(private val defs: Map<String, Any?>, private val context: String) {
    /** The marks of the schema [ref] points at, its paths below [prefix], each of [event] at [revision]. */
    fun of(ref: String, prefix: String, event: String, revision: Int): List<Mark> =
        walkOf(ref, prefix, event, revision).marks

    /**
     * The marks and declared sub-paths of the schema [ref] points at, its paths below [prefix], each of [event] at
     * [revision]. Only paths constrained by the schema (`properties`, typed `additionalProperties`, `items`,
     * `prefixItems`, compositions) are declared; open objects (`additionalProperties: true` or empty `{}`) declare no
     * sub-paths below themselves (#7829).
     */
    fun walkOf(ref: String, prefix: String, event: String, revision: Int): SchemaWalk {
        val found = mutableListOf<Mark>()
        val declared = linkedSetOf<String>()
        walk(mapOf(REF to ref), prefix, emptySet(), declare = true) { path, node, emitDeclared ->
            if (emitDeclared && path.isNotEmpty() && path != prefix) {
                declared += path
            }
            mark(path, node, event, revision)?.let(found::add)
        }
        return SchemaWalk(merge(found), declared.sorted())
    }

    private fun walk(
        node: Map<*, *>,
        path: String,
        resolving: Set<String>,
        declare: Boolean,
        visit: (String, Map<*, *>, Boolean) -> Unit,
    ) {
        visit(path, node, declare)
        (node[REF] as? String)?.takeIf { Manifest.isSchemaRef(it) }?.let { ref ->
            val key = Manifest.schemaKey(ref)
            val target = defs[key] as? Map<*, *>
            if (target != null && key !in resolving) {
                walk(target, path, resolving + key, declare, visit)
            }
        }
        COMPOSITIONS.forEach { composition ->
            (node[composition] as? List<*>)?.filterIsInstance<Map<*, *>>()?.forEach {
                walk(it, path, resolving, declare, visit)
            }
        }
        (node["properties"] as? Map<*, *>)?.forEach { (name, child) ->
            (child as? Map<*, *>)?.let { walk(it, join(path, name.toString()), resolving, declare, visit) }
        }
        (node["items"] as? Map<*, *>)?.let { walk(it, path, resolving, declare, visit) }
        (node["prefixItems"] as? List<*>)?.filterIsInstance<Map<*, *>>()?.forEach {
            walk(it, path, resolving, declare, visit)
        }
        (node["additionalProperties"] as? Map<*, *>)?.let { child ->
            val constrained = declare && child.keys.any { it in SCHEMA_SHAPE_KEYS }
            walk(child, join(path, KEY), resolving, constrained, visit)
        }
    }

    private fun mark(path: String, node: Map<*, *>, event: String, revision: Int): Mark? {
        // The Manifest names a level by its wire name, and the catalog's column keeps it as written, known to this
        // version or not: a reader that does not know a level reads it as the strongest it enforces
        // (SensitivityLevel), and a later one reads the level itself. Never dropped, which would read as no level.
        // A write-only property is never answered (#7711), and the Sink writes records as committed: marked whole,
        // confidential, as a scheduled command is, whatever level or mask a @Sensitive beside it says.
        val writeOnly = node[WRITE_ONLY] == true
        val level = WireNames.of(SensitivityLevel.CONFIDENTIAL).takeIf { writeOnly }
            ?: ((node[SENSITIVE] as? Map<*, *>)?.get("level") as? String)?.takeIf { it.isNotBlank() }
        val reference = node[REFERENCE] as? Map<*, *>
        val aggregate = reference?.get("aggregate") as? String
        if (level == null && aggregate == null) {
            return null
        }
        return Mark(
            path = path,
            level = level,
            mask = (node[MASK] as? Map<*, *>)?.takeIf { !writeOnly }
                ?.let { WowJson.mapper.writeValueAsString(it) }.orEmpty(),
            event = event,
            revision = revision,
            referenceContext = aggregate?.let { reference["context"] as? String ?: context },
            referenceAggregate = aggregate,
            writeOnly = writeOnly,
        )
    }

    /**
     * One mark per path: the highest level with its mask, and the first reference. A level this version does not
     * know ranks above every one it does, as its readers read it ([SensitivityLevel]).
     */
    private fun merge(marks: List<Mark>): List<Mark> = marks.groupBy { it.path }.map { (_, same) ->
        // Of one level, the mask that keeps nothing: a write-only mark's, whatever a @Sensitive beside it keeps.
        val sensitive = same.filter { it.level != null }.maxWithOrNull(LEVEL_ORDER.thenBy { it.mask.isEmpty() })
        val reference = same.firstOrNull { it.referenceAggregate != null }
        Mark(
            path = same.first().path,
            level = sensitive?.level,
            // A write-only mark keeps the whole mask, whatever level ranks first (#7711).
            mask = if (same.any { it.writeOnly }) "" else sensitive?.mask.orEmpty(),
            event = same.first().event,
            revision = same.first().revision,
            referenceContext = reference?.referenceContext,
            referenceAggregate = reference?.referenceAggregate,
            writeOnly = same.any { it.writeOnly },
        )
    }

    private fun join(path: String, name: String): String = if (path.isEmpty()) name else "$path.$name"

    internal companion object {
        const val REF = "\$ref"
        const val KEY = "{key}"
        const val SENSITIVE = "x-wow-sensitive"
        const val MASK = "x-wow-mask"
        const val WRITE_ONLY = "writeOnly"
        const val REFERENCE = "x-wow-reference"
        val COMPOSITIONS = listOf("allOf", "anyOf", "oneOf")

        /** Keywords that constrain an `additionalProperties` value schema rather than leaving it open (`{}`). */
        val SCHEMA_SHAPE_KEYS: Set<String> = setOf(
            "type",
            REF,
            "properties",
            "items",
            "prefixItems",
            "additionalProperties",
            "enum",
            "const",
        ) + COMPOSITIONS

        /** The sensitivity levels as the catalog stores them, by their wire names, lowest first. */
        val LEVELS = SensitivityLevel.entries.map(WireNames::of)

        /** Ranks sensitivity levels lowest first, with any level this version does not know above all known ones. */
        val LEVEL_ORDER: Comparator<Mark> = compareBy { mark ->
            LEVELS.indexOf(mark.level).takeIf { it >= 0 } ?: LEVELS.size
        }
    }
}
