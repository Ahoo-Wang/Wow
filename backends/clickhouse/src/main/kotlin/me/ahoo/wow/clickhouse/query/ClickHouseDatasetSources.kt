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
import me.ahoo.wow.clickhouse.DistributedFinal
import me.ahoo.wow.clickhouse.sink.CatalogEntries
import me.ahoo.wow.clickhouse.sink.CatalogEntry
import me.ahoo.wow.clickhouse.sink.ClickHouseColumn
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkOptions
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkSchema
import me.ahoo.wow.clickhouse.sink.FlatColumn
import me.ahoo.wow.clickhouse.sink.SinkTables
import me.ahoo.wow.manifest.Manifest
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
 * attributes ([QueryDatasetSource.declaresAccess]). Another table, or a table of another database, is
 * unknown (null), as is a table name two aggregates of the Manifest share.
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

    private val tables: Map<String, QueryDatasetSource> = sinkTables.types
        .flatMap { sourcesOf(sinkTables, it) }
        .groupBy({ it.first }, { it.second })
        .filterValues { it.size == 1 }
        .mapValues { it.value.single() }

    /**
     * The tables and views the Sink creates for each aggregate of [manifest] in [database], under their current names:
     * used as provisional schema facts on cold start before the Sink creates them.
     */
    private val provisionalTables: Map<String, ProvisionalSinkTable> = sinkTables.types
        .flatMap { type ->
            provisionalTablesOf(sinkTables.schemaOf(type)).map { (name, table) ->
                name to ProvisionalSinkTable(table, type)
            }
        }
        .groupBy({ it.first }, { it.second })
        .filterValues { it.size == 1 }
        .mapValues { it.value.single() }

    /**
     * For each unambiguous Sink table or view of [manifest] in [database], its owning aggregate type and the backing
     * tables or materialized views that feed it.
     */
    private val lineages: Map<String, SinkTableLineage> = sinkTables.types
        .flatMap { lineageOf(sinkTables.schemaOf(it)) }
        .groupBy({ it.first }, { it.second })
        .filterValues { it.size == 1 }
        .mapValues { it.value.single() }

    override fun sourceOf(dataset: QueryDataset): QueryDatasetSource? {
        val storage = ClickHouseDatasetStorage.of(dataset, database)
        return if (storage.database == database) tables[storage.table] else null
    }

    /**
     * The ClickHouse table or view the Sink creates for [storage] together with its aggregate type, or `null` when
     * [storage] does not name a current Sink table of [manifest] in [database].
     */
    internal fun provisionalTable(storage: ClickHouseDatasetStorage): ProvisionalSinkTable? =
        if (storage.database == database) provisionalTables[storage.table] else null

    /**
     * The owning aggregate type and backing Sink objects of [storage], or `null` when [storage] is not a Sink table of
     * [manifest] in [database].
     */
    internal fun lineage(storage: ClickHouseDatasetStorage): SinkTableLineage? =
        if (storage.database == database) lineages[storage.table] else null

    private fun lineageOf(schema: ClickHouseSinkSchema): List<Pair<String, SinkTableLineage>> {
        val type = schema.type
        return listOf(
            schema.stateFlat to SinkTableLineage(
                type,
                alwaysBacking = listOf(schema.state),
                historyBacking = listOf(schema.stateEvents, schema.stateView),
            ),
            schema.state to SinkTableLineage(
                type,
                alwaysBacking = emptyList(),
                historyBacking = listOf(schema.stateEvents, schema.stateView),
            ),
            schema.stateEvents to SinkTableLineage(type, alwaysBacking = emptyList(), historyBacking = emptyList()),
            schema.events to SinkTableLineage(
                type,
                alwaysBacking = listOf(schema.stateEvents, schema.eventsView),
                historyBacking = emptyList(),
            ),
            schema.stateView to SinkTableLineage(
                type,
                alwaysBacking = listOf(schema.stateEvents, schema.state),
                historyBacking = emptyList(),
            ),
            schema.eventsView to SinkTableLineage(
                type,
                alwaysBacking = listOf(schema.stateEvents, schema.events),
                historyBacking = emptyList(),
            ),
        )
    }

    private fun provisionalTablesOf(schema: ClickHouseSinkSchema): List<Pair<String, ClickHouseTable>> {
        val stateColumns =
            ClickHouseSinkSchema.STATE_COLUMNS + schema.computed.map { ClickHouseColumn(it.name, it.type) }
        val flatColumns = ClickHouseSinkSchema.FLAT_SYSTEM_COLUMNS +
            schema.accessColumns.map { ClickHouseColumn(it.name, it.type) } +
            schema.flatColumns.map { ClickHouseColumn(it.name, it.type) }
        return listOf(
            schema.stateFlat to ClickHouseTable(database, schema.stateFlat, VIEW_ENGINE, flatColumns),
            schema.state to ClickHouseTable(database, schema.state, DistributedFinal.REPLACING_MERGE_TREE, stateColumns),
            schema.stateEvents to ClickHouseTable(
                database,
                schema.stateEvents,
                DistributedFinal.REPLACING_MERGE_TREE,
                ClickHouseSinkSchema.BASE_COLUMNS,
            ),
            schema.events to ClickHouseTable(
                database,
                schema.events,
                DistributedFinal.REPLACING_MERGE_TREE,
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

    /** The sources of [type]'s tables. */
    private fun sourcesOf(
        sink: SinkTables,
        type: AggregateType,
    ): List<Pair<String, QueryDatasetSource>> {
        val schema = sink.schemaOf(type)
        val entries = sink.catalogOf(schema).associateBy { it.role }
        val flat = flatOf(schema, entries[CatalogEntries.STATE_FLAT])
        fun source(table: String, columns: Map<String, QueryDatasetSource.Column>) = table to QueryDatasetSource(
            "$database.$table, the ClickHouse Sink's table of $type",
            columns,
            aggregate = type,
            id = AGGREGATE_ID,
            declaresAccess = type in declaringAccess,
            tenant = TENANT_ID,
        )
        // `state_numbers` holds the text of the state's top-level numbers, so it is as protected as they are.
        val numbers = sink.protectedNumbersOf(type).takeIf { it.isNotEmpty() }
            ?.let { mapOf(STATE_NUMBERS to QueryDatasetSource.Opaque(it)) }.orEmpty()
        val state = flat + documentsOf(entries[CatalogEntries.STATE], STATE) + numbers
        val events = entries[CatalogEntries.EVENTS]?.let { documentsOf(it, BODY) }
        // A materialized view `TO` a table reads as that table: the Sink's two, with the history.
        val columns = listOfNotNull(
            schema.stateFlat to flat,
            schema.state to state,
            entries[CatalogEntries.STATE_EVENTS]?.let {
                schema.stateEvents to documentsOf(it, STATE, EVENTS) + numbers
            },
            entries[CatalogEntries.STATE_EVENTS]?.let { schema.stateView to state },
            events?.let { schema.events to it },
            events?.let { schema.eventsView to it },
        )
        return columns.map { (table, of) -> source(table, of) }
    }

    /**
     * Each flat column the state protects: its property's value, at its level and mask; one of a property the state
     * marks write-only ([FlatColumn.writeOnly]) says so.
     */
    private fun flatOf(schema: ClickHouseSinkSchema, entry: CatalogEntry?): Map<String, QueryDatasetSource.Column> {
        val columns = schema.flatColumns.associateBy { it.name }
        return entry?.sensitive.orEmpty().associate { mark ->
            val column = columns.getValue(mark.path)
            mark.path to QueryDatasetSource.Masked(
                "$STATE.${column.property}",
                levelOf(mark.path, mark.level),
                maskOf(mark.mask),
                writeOnly = column.writeOnly,
            )
        }
    }

    /** The mask `wow_catalog` records, the state's `x-wow-mask` as written: read as a snapshot read reads it. */
    private fun maskOf(mask: String): QueryMask =
        if (mask.isBlank()) QueryMask.FULL else QueryMask.ofKeyword(WowJson.mapper.readValue(mask, Map::class.java))

    /**
     * Each document column of [names] (`state`, `events`, `body`) with protected paths in it, by the path's first
     * segment. Flat column marks on `_state` are outside [names] and stay [QueryDatasetSource.Masked].
     */
    private fun documentsOf(entry: CatalogEntry?, vararg names: String): Map<String, QueryDatasetSource.Column> {
        val allowed = names.toSet()
        return entry?.sensitive.orEmpty().map { it.path }.distinct()
            .groupBy { it.substringBefore('.') }
            .filterKeys { it in allowed }
            .mapValues { (_, protected) -> QueryDatasetSource.Opaque(protected) }
    }

    override fun toString(): String = "ClickHouseDatasetSources($database, ${tables.keys})"

    internal data class SinkTableLineage(
        val type: AggregateType,
        val alwaysBacking: List<String>,
        val historyBacking: List<String>,
    )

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

/** A cold-start Sink [table] paired with the [aggregate] whose event log populates it. */
internal data class ProvisionalSinkTable(val table: ClickHouseTable, val aggregate: AggregateType)
