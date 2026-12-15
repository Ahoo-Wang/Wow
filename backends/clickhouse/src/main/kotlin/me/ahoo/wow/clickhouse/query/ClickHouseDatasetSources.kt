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

package me.ahoo.wow.clickhouse.query

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.clickhouse.sink.CatalogEntries
import me.ahoo.wow.clickhouse.sink.CatalogEntry
import me.ahoo.wow.clickhouse.sink.ClickHouseColumn
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkOptions
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkSchema
import me.ahoo.wow.clickhouse.sink.SinkTables
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetSource
import me.ahoo.wow.query.dataset.QueryDatasetSources
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.spi.json.WowJson
import java.util.concurrent.ConcurrentHashMap

/**
 * What the tables the ClickHouse Sink writes for the aggregates of [manifest] in [database] hold, as the Sink describes
 * them in `wow_catalog`: the same function ([CatalogEntries]) over the same Manifest, so a dataset over one of them
 * inherits the protection its state declares (`@Sensitive`), never a second copy of it.
 *
 * | Table | Column | Its source |
 * | --- | --- | --- |
 * | `_state_flat` | a flat column | the state's top-level property, masked as the state masks it |
 * | `_state` | a flat column (computed on it) | the same |
 * | `_state`, `_state_events` | `state`, `state_numbers` | the state's document, whole: protected paths in it |
 * | `_state_events` | `events` | each event's document, whole |
 * | `_events` | `body` | the event's document, whole |
 * | `_state_mv`, `_events_mv` | as `_state`, `_events` | the views that fill them (`TO`), which read as their target |
 *
 * A column of a whole document is [QueryDatasetSource.Opaque] when its source protects a path in it, as is
 * `state_numbers` when the state protects a top-level value. Each of these tables holds one aggregate's rows, its id in
 * `aggregate_id`, and each row's tenant in `tenant_id` ([QueryDatasetSource.aggregate], [QueryDatasetSource.tenant]),
 * as the Sink writes them ([ClickHouseSinkSchema]), and says whether the Manifest's aggregate declares access
 * attributes ([QueryDatasetSource.declaresAccess]). A table under the name a release candidate's Sink gave it
 * (`<ctx>_<agg>_<suffix>`, [ClickHouseSinkSchema.formerNamesOf]) is known as the one of the name it has now, since it
 * holds the same values until it is dropped, unless that name is an aggregate's name now, which wins: two valid
 * declarations never make one aggregate's former name another's name now, since a name now holds two runs of `__`
 * and a former one at most one, but a Manifest built in code may. Another table, or a table of another database, is
 * unknown (null), as is a table name two aggregates of the Manifest share, a former one among them.
 */
@InternalWowApi
class ClickHouseDatasetSources(
    private val manifest: Manifest,
    private val database: String,
) : QueryDatasetSources {
    /** The aggregates of [manifest] that declare access attributes. */
    private val declaringAccess: Set<AggregateType> = manifest.contexts.flatMap { context ->
        context.aggregates.filter { it.access.isNotEmpty() }.map { AggregateType(context.name, it.name) }
    }.toSet()

    private val sinkTables: SinkTables = SinkTables(manifest, ClickHouseSinkOptions(database))

    private val tables: Map<String, QueryDatasetSource> = sinkTables
        .let { sink ->
            val current = sink.types.flatMapTo(HashSet()) { ClickHouseSinkSchema.namesOf(it) }
            sink.types.flatMap { sourcesOf(sink, it, current) }
        }
        .groupBy({ it.first }, { it.second })
        .filterValues { it.size == 1 }
        .mapValues { it.value.single() }

    /**
     * The tables and views the Sink creates for each aggregate of [manifest] in [database], under their current names:
     * used as provisional schema facts on cold start before the Sink creates them.
     */
    private val provisionalTables: Map<String, ClickHouseTable> = sinkTables.types
        .flatMap { provisionalTablesOf(sinkTables.schemaOf(it)) }
        .groupBy({ it.first }, { it.second })
        .filterValues { it.size == 1 }
        .mapValues { it.value.single() }

    override fun sourceOf(dataset: QueryDataset): QueryDatasetSource? {
        val storage = ClickHouseDatasetStorage.of(dataset, database)
        return if (storage.database == database) tables[storage.table] else null
    }

    /**
     * The ClickHouse table or view the Sink creates for [storage], or `null` when [storage] does not name a current
     * Sink table of [manifest] in [database].
     */
    internal fun provisionalTable(storage: ClickHouseDatasetStorage): ClickHouseTable? =
        if (storage.database == database) provisionalTables[storage.table] else null

    private fun provisionalTablesOf(schema: ClickHouseSinkSchema): List<Pair<String, ClickHouseTable>> {
        val stateColumns =
            ClickHouseSinkSchema.STATE_COLUMNS + schema.computed.map { ClickHouseColumn(it.name, it.type) }
        val flatColumns = ClickHouseSinkSchema.FLAT_SYSTEM_COLUMNS +
            schema.accessColumns.map { ClickHouseColumn(it.name, it.type) } +
            schema.flatColumns.map { ClickHouseColumn(it.name, it.type) }
        return listOf(
            schema.stateFlat to ClickHouseTable(database, schema.stateFlat, VIEW_ENGINE, flatColumns),
            schema.state to ClickHouseTable(database, schema.state, REPLACING_ENGINE, stateColumns),
            schema.stateEvents to ClickHouseTable(
                database,
                schema.stateEvents,
                REPLACING_ENGINE,
                ClickHouseSinkSchema.BASE_COLUMNS,
            ),
            schema.events to ClickHouseTable(
                database,
                schema.events,
                REPLACING_ENGINE,
                ClickHouseSinkSchema.EVENT_COLUMNS,
            ),
            schema.stateView to ClickHouseTable(database, schema.stateView, MATERIALIZED_VIEW_ENGINE, stateColumns),
            schema.eventsView to ClickHouseTable(
                database,
                schema.eventsView,
                MATERIALIZED_VIEW_ENGINE,
                ClickHouseSinkSchema.EVENT_COLUMNS,
            ),
        )
    }

    /**
     * The sources of [type]'s tables, under their names and their former ones; a former name that is any aggregate's
     * [current] name is left out, so that a table the Sink writes is never made unknown by another's former name.
     */
    private fun sourcesOf(
        sink: SinkTables,
        type: AggregateType,
        current: Set<String>,
    ): List<Pair<String, QueryDatasetSource>> {
        val schema = sink.schemaOf(type)
        val entries = sink.catalogOf(schema).associateBy { it.role }
        val flat = flatOf(schema, entries[CatalogEntries.STATE_FLAT], writeOnlyOf(type))
        fun source(table: String, columns: Map<String, QueryDatasetSource.Column>) = table to QueryDatasetSource(
            "$database.$table, the ClickHouse Sink's table of $type",
            columns,
            aggregate = type,
            id = AGGREGATE_ID,
            declaresAccess = type in declaringAccess,
            tenant = TENANT_ID,
        )
        val state = flat + documentsOf(entries[CatalogEntries.STATE], STATE)
        val events = entries[CatalogEntries.EVENTS]?.let { documentsOf(it, BODY) }
        // A materialized view `TO` a table reads as that table: the Sink's two, with the history.
        val columns = listOfNotNull(
            schema.stateFlat to flat,
            schema.state to state,
            entries[CatalogEntries.STATE_EVENTS]?.let { schema.stateEvents to documentsOf(it, STATE, EVENTS) },
            entries[CatalogEntries.STATE_EVENTS]?.let { schema.stateView to state },
            events?.let { schema.events to it },
            events?.let { schema.eventsView to it },
        )
        // A table a release candidate's Sink left under its former name holds the same values, unmasked, until it is
        // dropped: a dataset over it is held to them as over the table of the name it has now.
        val former = ClickHouseSinkSchema.formerNamesOf(type).entries.associate { (old, now) -> now to old }
        return columns.map { (table, of) -> source(table, of) } +
            columns.mapNotNull { (table, of) -> former.getValue(table).takeIf { it !in current }?.let { source(it, of) } }
    }

    /**
     * Each flat column the state protects: its property's value, at its level and mask; one of a property the state
     * marks write-only ([writeOnly]) says so.
     */
    private fun flatOf(
        schema: ClickHouseSinkSchema,
        entry: CatalogEntry?,
        writeOnly: Set<String>,
    ): Map<String, QueryDatasetSource.Column> = entry?.sensitive.orEmpty().associate { mark ->
        val property = schema.flatColumns.first { it.name == mark.path }.property
        mark.path to QueryDatasetSource.Masked(
            "$STATE.$property",
            levelOf(mark.path, mark.level),
            maskOf(mark.mask),
            writeOnly = property in writeOnly,
        )
    }

    /** The top-level properties [type]'s state schema marks write-only (#7711): what its flat columns hold. */
    private fun writeOnlyOf(type: AggregateType): Set<String> {
        val aggregate = manifest.contexts.firstOrNull { it.name == type.context }
            ?.aggregates?.firstOrNull { it.name == type.name } ?: return emptySet()
        val ref = aggregate.state.schema
        val state = (if (Manifest.isSchemaRef(ref)) manifest.defs[Manifest.schemaKey(ref)] else null) as? Map<*, *>
            ?: return emptySet()
        return (state["properties"] as? Map<*, *>).orEmpty()
            .filter { (_, property) -> SensitiveSchemas.writeOnly(property, manifest.defs) }
            .keys.mapTo(HashSet()) { "$it" }
    }

    /** The mask `wow_catalog` records, the state's `x-wow-mask` as written: read as a snapshot read reads it. */
    private fun maskOf(mask: String): QueryMask =
        if (mask.isBlank()) QueryMask.FULL else QueryMask.ofKeyword(WowJson.mapper.readValue(mask, Map::class.java))

    /**
     * Each document column of [names] (`state`, `events`, `body`) with protected paths in it, by the path's first
     * segment; and `state_numbers`, which holds the text of the state's top-level numbers, when the state protects a
     * top-level value. Flat column marks on `_state` are outside [names] and stay [QueryDatasetSource.Masked].
     */
    private fun documentsOf(entry: CatalogEntry?, vararg names: String): Map<String, QueryDatasetSource.Column> {
        val allowed = names.toSet()
        val paths = entry?.sensitive.orEmpty().map { it.path }.distinct()
            .filter { it.substringBefore('.') in allowed }
        val documents = paths.groupBy { it.substringBefore('.') }
        val topLevel = documents[STATE].orEmpty().filter { it == STATE || it.count { char -> char == '.' } == 1 }
        return (documents + listOfNotNull(topLevel.takeIf { it.isNotEmpty() }?.let { STATE_NUMBERS to it }))
            .mapValues { (_, protected) -> QueryDatasetSource.Opaque(protected) }
    }

    override fun toString(): String = "ClickHouseDatasetSources($database, ${tables.keys})"

    internal companion object {
        const val STATE = "state"
        const val STATE_NUMBERS = "state_numbers"
        const val EVENTS = "events"
        const val BODY = "body"

        /** The column of each row's aggregate id in every table of the Sink ([ClickHouseSinkSchema.BASE_COLUMNS]). */
        const val AGGREGATE_ID = "aggregate_id"

        /** The column of each row's tenant in every table of the Sink ([ClickHouseSinkSchema.BASE_COLUMNS]). */
        const val TENANT_ID = "tenant_id"
        private const val VIEW_ENGINE = "View"
        private const val MATERIALIZED_VIEW_ENGINE = "MaterializedView"
        private const val REPLACING_ENGINE = "ReplacingMergeTree"
        private val logger = KotlinLogging.logger {}

        /** The levels this JVM's sources read that this version does not know, each warned of once. */
        internal val unknownLevels: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /**
         * The level [path] is marked at, by its wire name. One this version does not know is read as
         * [SensitivityLevel.CONFIDENTIAL], the strongest it enforces, masked and never compared: a level added within
         * 10.x protects no more ([SensitivityLevel]). Warned of once per value.
         */
        fun levelOf(path: String, level: String): SensitivityLevel =
            WireNames.entryOf<SensitivityLevel>(level) ?: SensitivityLevel.CONFIDENTIAL.also {
                if (unknownLevels.add(level)) {
                    logger.warn {
                        "The sensitivity level $level of $path is not one this version of Wow knows: read as " +
                            "confidential, the strongest it enforces, masked and never compared."
                    }
                }
            }
    }
}
