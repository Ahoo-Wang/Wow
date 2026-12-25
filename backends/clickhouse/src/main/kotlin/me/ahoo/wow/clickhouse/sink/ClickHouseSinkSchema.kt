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

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.naming.NameRules
import me.ahoo.wow.clickhouse.ClickHouseColumn
import me.ahoo.wow.clickhouse.ClickHouseSql
import me.ahoo.wow.clickhouse.ClickHouseSql.identifier
import me.ahoo.wow.clickhouse.DistributedFinal
import me.ahoo.wow.spi.Ddl
import java.security.MessageDigest

/**
 * A table or view of the Sink: its [name], the stored [columns] it has, or null when only its existence or
 * materialized view definition is checked, the columns it [computes][computed], which it has at least, each of its
 * definition ([ComputedColumn.comment]), for a table how it keeps its rows ([engine]), and for a materialized view its
 * expected [view] definition.
 */
@InternalWowApi
data class ClickHouseObject(
    val name: String,
    val columns: List<ClickHouseColumn>?,
    val computed: List<ComputedColumn> = emptyList(),
    val engine: ClickHouseEngine? = null,
    val view: ClickHouseMaterializedView? = null,
) {
    /** Every column it has, as `system.columns` lists them: the stored ones, then the computed ones. */
    val all: List<ClickHouseColumn> get() = columns.orEmpty() + computed.map { ClickHouseColumn(it.name, it.type) }

    /**
     * Why the [actual] columns are not these, or null when they are: a stored column it expects missing, unless Wow
     * added it within the format ([lacking]), or of another type, or computed; or a computed column of another
     * definition (its type or expression changed, which ClickHouse cannot change without rewriting every row), or
     * stored. Other columns, in any order, are no reason: an operator's own, or a later version's within the format. A
     * computed column it lacks is [missing].
     */
    fun mismatch(actual: List<ClickHouseColumn>): String? {
        val byName = actual.associateBy { it.name }
        val stored = columns.orEmpty().mapNotNull { column ->
            val found = byName[column.name]
            when {
                found == null -> if (column.added == null) "no ${column.name} ${column.type}" else null
                found.computed != null -> "${column.name} computed (${found.computed}), where it is a stored column"
                found.type != column.type -> "${column.name} ${found.type}, not ${column.type}"
                else -> null
            }
        }
        if (stored.isNotEmpty()) {
            val format = ClickHouseSinkSchema.FORMAT
            return "$name has ${stored.joinToString("; ")}: not the columns of the Sink's format $format"
        }
        val changed = computed.mapNotNull { column ->
            val found = byName[column.name] ?: return@mapNotNull null
            when (found.computed) {
                column.comment -> null
                null -> "${column.name} ${found.type}, a stored column, which this version computes as ${column.type}"
                else ->
                    "${column.name} ${found.type} (${found.computed}), which this version computes as " +
                        "${column.type} (${column.comment})"
            }
        }
        return changed.takeIf { it.isNotEmpty() }?.let {
            "$name has ${it.joinToString("; ")}: ClickHouse cannot change a column's definition without rewriting " +
                "every row"
        }
    }

    /** The stored columns Wow added within the format ([ClickHouseColumn.added]) that the [actual] columns lack. */
    fun lacking(actual: List<ClickHouseColumn>): List<ClickHouseColumn> =
        columns.orEmpty().filter { column -> column.added != null && actual.none { it.name == column.name } }

    /** The computed columns the [actual] columns lack, in order. */
    fun missing(actual: List<ClickHouseColumn>): List<ComputedColumn> =
        computed.filter { column -> actual.none { it.name == column.name } }
}

/**
 * The tables and views of one aggregate [type], in [database], named after the
 * type (`<ctx>__<agg>__<suffix>`, [nameOf]):
 *
 * - `<ctx>__<agg>__state_events`, the base table the Sink inserts into: a ReplacingMergeTree partitioned by the month
 *   of `commit_time`, ordered by `(tenant_id, aggregate_id, version)`, one row per commit ([ClickHouseRows]); with a TTL
 *   on `commit_time` when [AggregateSinkOptions.historyTtl] is set.
 * - `<ctx>__<agg>__state`, a ReplacingMergeTree(replacing_order) ordered by `(tenant_id, aggregate_id)`, the current
 *   state: the newest commit's row stays, and of one commit's rows the one whose access attributes are of the highest
 *   `(access_as_of, access_as_of_epoch)` pair ([ReplacingOrder]), whatever order they were inserted in. It is filled by
 *   the materialized view `<ctx>__<agg>__state_mv` from the base table, with the base table's columns but the events and
 *   the headers, which the history keeps ([STATE_COLUMNS]); and the columns ClickHouse computes from them when a row is
 *   inserted ([computed]): its replacing order, an access column per access attribute ([accessColumns]), then a flat
 *   column per top-level scalar of the state ([flatColumns]), each with its fingerprint in its comment.
 * - `<ctx>__<agg>__events`, a ReplacingMergeTree ordered by `(tenant_id, aggregate_id, version, event_index)`, one row
 *   per event: filled by `<ctx>__<agg>__events_mv`, which `ARRAY JOIN`s the
 *   base table's `events`; under the same TTL.
 * - `<ctx>__<agg>__state_flat`, a view of `_state FINAL`: the system columns and the flat columns `_state` computes
 *   ([FlatColumns]); its definition's [flatFingerprint] and those of the writers before it are kept
 *   in its comment ([FlatLineage]), so that during a rolling upgrade an older writer leaves a newer
 *   writer's view as it is.
 *
 * Without the history ([AggregateSinkOptions.history] false) only `_state` and `_state_flat` exist, and the Sink
 * inserts into `_state` directly ([target]).
 *
 * Every table and view carries the format of the Sink's tables in its comment ([FORMAT_COMMENT], `wow-sink-format:1`),
 * which the Sink checks before it writes: a table or view without it is not the Sink's ([hasFormat]).
 *
 * Every table remembers the last [deduplicationWindow] insert blocks (`non_replicated_deduplication_window`), so an
 * insert retried with the same token is dropped from the base table and, the inserts setting
 * `deduplicate_blocks_in_dependent_materialized_views`, from the views' tables too. Beyond that window (a replay
 * from an earlier checkpoint, an old owner beside the new one, a batch made up differently), the history tables'
 * `ReplacingMergeTree` engine, keyed by `ref@version` (and the event's index in its commit), merges a replayed row away:
 * a read with `FINAL` counts every commit and event once.
 */
@InternalWowApi
class ClickHouseSinkSchema(
    val type: AggregateType,
    val database: String,
    val aggregate: AggregateSinkOptions,
    val flatColumns: List<FlatColumn>,
    private val deduplicationWindow: Int = ClickHouseSinkOptions.DEFAULT_DEDUPLICATION_WINDOW,
    /** The access columns of `_state`: the built-in `owner` and `space`, then one per declared attribute ([AccessColumns]). */
    val accessColumns: List<ComputedColumn> = emptyList(),
) {
    /** The columns `_state` computes, in its order: the replacing order, the access columns, then the flat ones. */
    val computed: List<ComputedColumn> =
        listOf(ReplacingOrder.COLUMN) + accessColumns + flatColumns.map(ComputedColumn::of)

    val stateEvents: String = nameOf(type, STATE_EVENTS)
    val state: String = stateOf(type)
    val events: String = nameOf(type, EVENTS)
    val stateFlat: String = nameOf(type, STATE_FLAT)
    val stateView: String = nameOf(type, STATE_MV)
    val eventsView: String = nameOf(type, EVENTS_MV)

    /** The table the Sink inserts into: the base table, or `_state` without the history. */
    val target: String get() = if (aggregate.history) stateEvents else state

    /** [name] in [database], quoted. */
    fun qualified(name: String): String = "${identifier(database)}.${identifier(name)}"

    /**
     * The statements that create what is missing, in order: the tables, then the materialized views that fill them.
     * The flat view is not among them: it is replaced only when its writers' lineage allows ([flatView]).
     */
    val ddl: List<String>
        get() = buildList {
            if (aggregate.history) {
                add(createTable(stateEvents, BASE_COLUMNS, mergeTree(BASE_ORDER)))
            }
            add(
                createTable(
                    state,
                    STATE_COLUMNS,
                    "${DistributedFinal.REPLACING_MERGE_TREE}(${ReplacingOrder.NAME})\nORDER BY (tenant_id, aggregate_id)\n" + settings(),
                    computed,
                )
            )
            if (aggregate.history) {
                add(createTable(events, EVENT_COLUMNS, mergeTree(EVENT_ORDER)))
                add(materializedView(stateView, state, stateViewSelect()))
                add(materializedView(eventsView, events, eventsViewSelect()))
            }
        }

    /** The `SELECT` query of [stateView] reading from [source]. */
    internal fun stateViewSelect(source: String = qualified(stateEvents)): String =
        "SELECT ${STATE_COLUMNS.joinToString(", ") { it.name }}\nFROM $source"

    /** The `SELECT` query of [eventsView] reading from [source]. */
    internal fun eventsViewSelect(source: String = qualified(stateEvents)): String =
        "SELECT ${EVENT_SELECT.joinToString(", ")}\nFROM $source\n" +
            "ARRAY JOIN events AS event, arrayEnumerate(events) AS event_index"

    /**
     * The materialized view the Sink expects for [name], reading from [source] and writing to [target] (defaulting to
     * this schema's tables in [database]; on a cluster, the Sink passes the `Distributed` tables' local tables).
     */
    internal fun expectedView(
        name: String,
        source: String = qualified(stateEvents),
        target: String? = null,
    ): ClickHouseMaterializedView? = when (name) {
        stateView -> ClickHouseMaterializedView.expected(target ?: qualified(state), stateViewSelect(source))
        eventsView -> ClickHouseMaterializedView.expected(target ?: qualified(events), eventsViewSelect(source))
        else -> null
    }

    /**
     * A materialized view [name] that fills [to] with [select]. The `SELECT` is in parentheses: after a plain `FROM
     * <table>` ClickHouse would read `COMMENT` as the table's alias.
     */
    private fun materializedView(name: String, to: String, select: String): String =
        "CREATE MATERIALIZED VIEW IF NOT EXISTS ${qualified(name)} TO ${qualified(to)} AS\n($select)\n" + comment()

    /**
     * The fingerprint of the flat view's definition: the first 16 hex digits of the SHA-256 of its
     * `SELECT`, its database aside, so that every writer of the same state schema has the same.
     */
    val flatFingerprint: String by lazy {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(flatDefinition(identifier(state)).toByteArray(Charsets.UTF_8))
        digest.joinToString("") { "%02x".format(it) }.take(FINGERPRINT_LENGTH)
    }

    /**
     * The statement that creates or replaces the flat view, its comment the format and the writers' [lineage], this
     * one's last: `wow-sink-format:1 wow-sink-flat:<fingerprint>,…`.
     */
    fun flatView(lineage: FlatLineage): String =
        "CREATE OR REPLACE VIEW ${qualified(stateFlat)} AS\n" + flatDefinition(qualified(state)) +
            "\nCOMMENT ${ClickHouseSql.literal("$FORMAT_COMMENT ${lineage.comment}")}"

    private fun flatDefinition(from: String): String = "SELECT ${flatSelect().joinToString(", ")}\nFROM $from FINAL"

    /**
     * The statements that add the computed columns [missing] to `_state`, each after the column before it in
     * [computed]'s order (the stored columns' last for the first), so that the table lists its columns as a table
     * created with them would. Metadata only: a part written before is computed when it is read, until it is merged.
     */
    fun addColumns(missing: List<ComputedColumn>): List<String> = missing.map { column ->
        val before = computed.getOrNull(computed.indexOf(column) - 1)?.name ?: STATE_COLUMNS.last().name
        "ALTER TABLE ${qualified(state)} ADD COLUMN IF NOT EXISTS ${column.definition} AFTER ${identifier(before)}"
    }

    /**
     * The statements that add the stored columns [lacking], which Wow added within the format, to [table], each with
     * its default ([ClickHouseColumn.added]): metadata only, a part written before reads the default until it is
     * merged.
     */
    fun addStoredColumns(table: String, lacking: List<ClickHouseColumn>): List<String> = lacking.map { column ->
        val definition = "${identifier(column.name)} ${column.type} DEFAULT ${checkNotNull(column.added)}" +
            CODECS[column.name]?.let { " CODEC($it)" }.orEmpty()
        "ALTER TABLE ${qualified(table)} ADD COLUMN IF NOT EXISTS $definition"
    }

    /**
     * What [Ddl.VALIDATE] checks: every table and view with its columns, engine or materialized view definition; each
     * of them with the format in its comment ([hasFormat]).
     */
    val expected: List<ClickHouseObject>
        get() = buildList {
            if (aggregate.history) {
                add(ClickHouseObject(stateEvents, BASE_COLUMNS, engine = historyEngine(BASE_ORDER)))
            }
            add(ClickHouseObject(state, STATE_COLUMNS, computed, STATE_ENGINE))
            if (aggregate.history) {
                add(ClickHouseObject(events, EVENT_COLUMNS, engine = historyEngine(EVENT_ORDER)))
                add(ClickHouseObject(stateView, null, view = expectedView(stateView)))
                add(ClickHouseObject(eventsView, null, view = expectedView(eventsView)))
            }
            add(
                ClickHouseObject(
                    stateFlat,
                    FLAT_SYSTEM_COLUMNS +
                        accessColumns.map { ClickHouseColumn(it.name, it.type) } +
                        flatColumns.map { ClickHouseColumn(it.name, it.type) },
                )
            )
        }

    private fun createTable(
        name: String,
        columns: List<ClickHouseColumn>,
        engine: String,
        computed: List<ComputedColumn> = emptyList(),
    ): String = "CREATE TABLE IF NOT EXISTS ${qualified(name)}\n(\n" +
        (columns.map(::definitionOf) + computed.map { it.definition })
            .joinToString(",\n") { "    $it" } +
        "\n)\nENGINE = $engine\n" + comment()

    private fun comment(): String = "COMMENT ${ClickHouseSql.literal(FORMAT_COMMENT)}"

    /**
     * A history table: by the month of its commits, kept for the history's TTL; a row of the same key, a replayed
     * commit or event (the same facts), replaces the one before it.
     */
    private fun mergeTree(order: String): String = buildString {
        append("${DistributedFinal.REPLACING_MERGE_TREE}\nPARTITION BY $HISTORY_PARTITION\nORDER BY ($order)\n")
        historyTtl?.let { append("TTL ").append(it).append('\n') }
        append(settings())
    }

    /** The TTL of the history tables as ClickHouse writes it back: by commit time, for [AggregateSinkOptions.historyTtl]. */
    private val historyTtl: String? =
        aggregate.historyTtl?.let { "toDateTime(commit_time) + toIntervalSecond(${it.inWholeSeconds})" }

    /** How a history table ordered by [order] keeps its rows. */
    private fun historyEngine(order: String): ClickHouseEngine =
        ClickHouseEngine(DistributedFinal.REPLACING_MERGE_TREE, null, order, HISTORY_PARTITION, historyTtl)

    /**
     * The statement that gives the table [name], whose engine is [actual], the TTL [expected] says, a history table's
     * ([AggregateSinkOptions.historyTtl]): `MODIFY TTL`, which ClickHouse then applies to the rows already stored as a
     * mutation, or `REMOVE TTL`; of the local table, on its cluster, when [name] is a `Distributed` one in front of it.
     */
    fun ttlStatement(name: String, expected: ClickHouseEngine, actual: ClickHouseEngine): String {
        val table = (actual.table ?: qualified(name)) + (actual.cluster?.let { " ON CLUSTER $it" } ?: "")
        return expected.ttl?.let { "ALTER TABLE $table MODIFY TTL $it" } ?: "ALTER TABLE $table REMOVE TTL"
    }

    private fun settings(): String = "SETTINGS non_replicated_deduplication_window = $deduplicationWindow"

    private fun flatSelect(): List<String> =
        (FLAT_SYSTEM_COLUMNS.map { it.name } + accessColumns.map { it.name } + flatColumns.map { it.name })
            .map(::identifier)

    override fun toString(): String = "ClickHouseSinkSchema($database.${prefixOf(type)})"

    @InternalWowApi
    companion object {
        /** The format of the Sink's tables and views; raised only by an incompatible change of them. */
        const val FORMAT: Int = 1

        private const val FORMAT_PREFIX: String = "wow-sink-format:"

        /** What the comment of each of the Sink's tables and views says: their [FORMAT]. */
        const val FORMAT_COMMENT: String = "$FORMAT_PREFIX$FORMAT"

        /** Whether a table's or view's [comment] says it is of the Sink's [FORMAT], among its words. */
        fun hasFormat(comment: String?): Boolean = comment?.split(' ')?.contains(FORMAT_COMMENT) == true

        /**
         * The format number a table's or view's [comment] declares after `wow-sink-format:`, among its whitespace-
         * separated words, or null when the comment declares no format.
         */
        internal fun formatOf(comment: String?): String? =
            comment?.split(' ', '\t', '\n', '\r')
                ?.firstOrNull { it.startsWith(FORMAT_PREFIX) && it.length > FORMAT_PREFIX.length }
                ?.removePrefix(FORMAT_PREFIX)

        /** The columns of the base table, one row per commit ([ClickHouseRows]). */
        val BASE_COLUMNS: List<ClickHouseColumn> = listOf(
            ClickHouseColumn("id", "String"),
            ClickHouseColumn("tenant_id", "String"),
            ClickHouseColumn("aggregate_id", "String"),
            ClickHouseColumn("version", "UInt32"),
            ClickHouseColumn("command_id", "String"),
            ClickHouseColumn("request_id", "String"),
            ClickHouseColumn("command_type", "LowCardinality(String)"),
            ClickHouseColumn("commit_time", "DateTime64(3, 'UTC')"),
            ClickHouseColumn("owner_id", "String"),
            ClickHouseColumn("space_id", "String"),
            ClickHouseColumn("deleted", "Bool"),
            ClickHouseColumn("access", "String"),
            ClickHouseColumn("correlation_id", "String"),
            ClickHouseColumn("causation_id", "String"),
            ClickHouseColumn("headers", "Map(String, String)"),
            ClickHouseColumn("operator_id", "String"),
            ClickHouseColumn("operator_tenant_id", "String"),
            ClickHouseColumn("operator_acted_elsewhere", "Bool"),
            ClickHouseColumn("events", "Array(Tuple(name LowCardinality(String), revision UInt32, body String))"),
            ClickHouseColumn("state", "String"),
            ClickHouseColumn("schema_fingerprint", "String"),
            ClickHouseColumn("state_numbers", "Map(String, String)"),
            // The version and claim epoch the access attributes are of; 0 when absent or unclaimed. Neither name
            // collides with an access attribute column (`access_<name>`): attribute names never contain `_`.
            ClickHouseColumn("access_as_of", "UInt32"),
            ClickHouseColumn("access_as_of_epoch", "UInt32"),
        )

        /**
         * The codec of each stored column the Sink creates, by name, in place of ClickHouse's LZ4: ZSTD(1), one level
         * for every one, and the delta first for the version and the commit time, which grow along the sorting key.
         * A codec is not part of a column's type (`system.columns.type`), so the Sink neither validates it nor
         * changes an existing table's: such a table keeps its codecs until its operator changes them.
         */
        private val CODECS: Map<String, String> = buildMap {
            listOf(
                "id", "tenant_id", "command_id", "request_id", "owner_id", "space_id", "access", "correlation_id",
                "causation_id", "headers", "operator_id", "operator_tenant_id", "schema_fingerprint", "state_numbers",
                "state", "events", "body",
            ).forEach { put(it, "ZSTD(1)") }
            listOf("version", "commit_time", "access_as_of", "access_as_of_epoch").forEach { put(it, "Delta, ZSTD(1)") }
        }

        /** The definition the Sink creates a stored [column] with: its name, its type and its codec, if it has one. */
        internal fun definitionOf(column: ClickHouseColumn): String =
            "${identifier(column.name)} ${column.type}" + CODECS[column.name]?.let { " CODEC($it)" }.orEmpty()

        /** The columns only the history keeps: `_state` has the others. */
        private val HISTORY_ONLY = setOf("headers", "events")

        /**
         * The columns of `_state`, the current state: the base table's, but the events and the headers, which only the
         * history needs. The Sink inserts these alone when it keeps no history. A column added to them is named
         * `wow_…`: any other name would rename the flat column of a property that has it ([FlatColumns]).
         */
        val STATE_COLUMNS: List<ClickHouseColumn> = BASE_COLUMNS.filterNot { it.name in HISTORY_ONLY }

        /** The columns of `_events`, one row per event. */
        val EVENT_COLUMNS: List<ClickHouseColumn> = listOf(
            ClickHouseColumn("id", "String"),
            ClickHouseColumn("tenant_id", "String"),
            ClickHouseColumn("aggregate_id", "String"),
            ClickHouseColumn("version", "UInt32"),
            ClickHouseColumn("event_index", "UInt32"),
            ClickHouseColumn("event_name", "LowCardinality(String)"),
            ClickHouseColumn("event_revision", "UInt32"),
            ClickHouseColumn("body", "String"),
            ClickHouseColumn("command_id", "String"),
            ClickHouseColumn("request_id", "String"),
            ClickHouseColumn("command_type", "LowCardinality(String)"),
            ClickHouseColumn("commit_time", "DateTime64(3, 'UTC')"),
            ClickHouseColumn("owner_id", "String"),
            ClickHouseColumn("space_id", "String"),
            ClickHouseColumn("correlation_id", "String"),
            ClickHouseColumn("causation_id", "String"),
        )

        /** The system columns `_state_flat` starts with, as `_state` has them. */
        val FLAT_SYSTEM_COLUMNS: List<ClickHouseColumn> =
            listOf("id", "tenant_id", "aggregate_id", "version", "commit_time", "owner_id", "space_id", "deleted", "access")
                .map { name -> STATE_COLUMNS.first { it.name == name } }

        private const val HISTORY_PARTITION = "toYYYYMM(commit_time)"

        /** How `_state` keeps its rows: the latest of each aggregate ([ReplacingOrder]). */
        private val STATE_ENGINE = ClickHouseEngine(
            DistributedFinal.REPLACING_MERGE_TREE,
            ReplacingOrder.NAME,
            "tenant_id, aggregate_id",
            "",
            null,
        )

        private const val BASE_ORDER = "tenant_id, aggregate_id, version"
        private const val EVENT_ORDER = "tenant_id, aggregate_id, version, event_index"

        private val EVENT_SELECT: List<String> = EVENT_COLUMNS.map {
            when (it.name) {
                "event_index" -> "toUInt32(event_index) AS event_index"
                "event_name" -> "event.name AS event_name"
                "event_revision" -> "event.revision AS event_revision"
                "body" -> "event.body AS body"
                else -> it.name
            }
        }

        /**
         * The names of [type]'s tables start with `<ctx>__<agg>`, each part folded as every store folds it, and joined
         * with `__` as every store joins them (`wow_snapshot__<ctx>__<agg>`).
         */
        fun prefixOf(type: AggregateType): String =
            NameRules.storagePart(type.context) + SEPARATOR + NameRules.storagePart(type.name)

        /** The name of [type]'s table or view [suffix] (`state`, `state_events`, ...): `<ctx>__<agg>__<suffix>`. */
        private fun nameOf(type: AggregateType, suffix: String): String = prefixOf(type) + SEPARATOR + suffix

        /**
         * The name of [type]'s `_state`, its current state: one row per aggregate after `FINAL`, its newest commit's,
         * with the access attributes after it, which a dataset bound to [type] reads its rows by.
         */
        fun stateOf(type: AggregateType): String = nameOf(type, STATE)

        /** The name of [type]'s `_state_flat` view, reading `_state FINAL` with access and flat columns. */
        fun stateFlatOf(type: AggregateType): String = nameOf(type, STATE_FLAT)

        /**
         * The backing `_state` table name of a Sink `_state_flat` view (`<ctx>__<agg>__state_flat` ->
         * `<ctx>__<agg>__state`), or null when [view] does not carry that suffix.
         */
        fun backingStateOf(view: String): String? =
            if (view.endsWith(STATE_FLAT_SUFFIX) && view.length > STATE_FLAT_SUFFIX.length) {
                view.removeSuffix(STATE_FLAT_SUFFIX) + STATE_SUFFIX
            } else {
                null
            }

        /** The name of [type]'s `_state_events` history table. */
        internal fun stateEventsOf(type: AggregateType): String = nameOf(type, STATE_EVENTS)

        /** The name of [type]'s `_state_mv` materialized view. */
        internal fun stateViewOf(type: AggregateType): String = nameOf(type, STATE_MV)

        /** The names of every table and view of [type], whether it keeps its history or not. */
        fun namesOf(type: AggregateType): List<String> = SUFFIXES.map { nameOf(type, it) }

        /**
         * The tables and views that several of [types] would share; empty when there is none, else by name, each with
         * the aggregates that would share it. A context folds to no `_` run and no `_` at its end (`ContextName`), an
         * aggregate to no `__`, and no suffix holds `__`, so the context is what comes before a name's first `__` and
         * the suffix what comes after its last: two names meet only for two aggregates of one context whose names fold
         * to one part (`order-item` and `order_item`, `Order` and `order`). Reading a Manifest refuses those for every
         * store; this check also holds a Manifest built in code, which nothing read.
         */
        fun collisionsOf(types: Collection<AggregateType>): Map<String, List<AggregateType>> =
            types.distinct()
                .flatMap { type -> namesOf(type).map { it to type } }
                .groupBy({ it.first }, { it.second })
                .filterValues { it.size > 1 }
                .toSortedMap()

        /** What joins the context, the aggregate and the suffix in a name, as in every store's names. */
        private const val SEPARATOR = "__"
        private const val STATE_EVENTS = "state_events"
        private const val STATE = "state"
        private const val EVENTS = "events"
        private const val STATE_FLAT = "state_flat"
        private const val STATE_FLAT_SUFFIX = "$SEPARATOR$STATE_FLAT"
        private const val STATE_SUFFIX = "$SEPARATOR$STATE"
        private const val STATE_MV = "state_mv"
        private const val EVENTS_MV = "events_mv"
        private val SUFFIXES = listOf(STATE_EVENTS, STATE, EVENTS, STATE_FLAT, STATE_MV, EVENTS_MV)
        private const val FINGERPRINT_LENGTH = 16
    }
}

/**
 * The fingerprints of the flat view's definitions that writers created it with, oldest first, as its comment keeps
 * them (`wow-sink-flat:<fingerprint>,<fingerprint>`, after the format, [ClickHouseSinkSchema.flatView]): the last is
 * the view's definition.
 *
 * During a rolling upgrade, instances of two versions start and restart in turn, each creating the view of its own
 * state schema. A writer replaces the view only when its own fingerprint is not in the lineage yet, a newer
 * definition than every one before it; one whose fingerprint is there but not last was replaced by a newer writer and
 * leaves the view as it is. The lineage keeps the last [MAX] fingerprints; a view without one (created by an
 * operator) has an empty lineage, which the first writer replaces.
 */
@InternalWowApi
class FlatLineage(val fingerprints: List<String>) {
    /** The fingerprint of the view's definition; null when the lineage is empty. */
    val current: String? get() = fingerprints.lastOrNull()

    /** The comment that keeps this lineage. */
    val comment: String get() = PREFIX + fingerprints.joinToString(",")

    /** Whether a writer after the one of [fingerprint] replaced the view: that writer's definition is older. */
    fun supersedes(fingerprint: String): Boolean = fingerprint in fingerprints && current != fingerprint

    /** This lineage with [fingerprint] last, the oldest dropped beyond [MAX]. */
    fun then(fingerprint: String): FlatLineage = FlatLineage((fingerprints - fingerprint + fingerprint).takeLast(MAX))

    override fun equals(other: Any?): Boolean = this === other || other is FlatLineage && fingerprints == other.fingerprints

    override fun hashCode(): Int = fingerprints.hashCode()

    override fun toString(): String = "FlatLineage($fingerprints)"

    @InternalWowApi
    companion object {
        const val PREFIX: String = "wow-sink-flat:"
        const val MAX: Int = 16
        val EMPTY: FlatLineage = FlatLineage(emptyList())

        /** The lineage a view's [comment] keeps, from [PREFIX] on (after the format); empty when it keeps none. */
        fun of(comment: String?): FlatLineage {
            if (comment == null) {
                return EMPTY
            }
            val at = comment.indexOf(PREFIX)
            if (at < 0) {
                return EMPTY
            }
            val fingerprints = comment.substring(at + PREFIX.length).split(',')
            return FlatLineage(fingerprints.map { it.trim() }.filter { it.isNotEmpty() })
        }
    }
}
