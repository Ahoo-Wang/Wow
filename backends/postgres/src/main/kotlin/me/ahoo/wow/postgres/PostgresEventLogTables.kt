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

package me.ahoo.wow.postgres

import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * The tables and statements of one context's log. Names derive from the context and the aggregate
 * types ([PostgresIdentifiers]) and are part of the format, whose version is [FORMAT]:
 *
 * - `wow_log_partition__<context>`: one counter row per partition, the context's: the partition and its last
 *   sequence; its prefix is distinct from `wow_log__`, so no aggregate name can produce it;
 * - `wow_log__<context>__<aggregate>`: the streams of one aggregate type, and the voids of its requests
 *   ([AggregateLogTable]);
 * - [REGISTRY], shared by every context: which aggregate tables each context's log has, so that a tail finds them all,
 *   and the access walk of each one's type (`access_walk`, a nullable `jsonb` column:
 *   `{schema, heads: {partition: head}, cursor, walked, completed}`, null before the first claim).
 */
internal class PostgresEventLogTables(val context: String) {
    val partitionsBase = PostgresIdentifiers.of(PARTITIONS_PREFIX, context)
    val partitions = "\"$partitionsBase\""
    val partitionsPrimaryKey = PostgresIdentifiers.limited(partitionsBase, "pkey")

    fun ddl(): List<String> = listOf(
        """
        CREATE TABLE IF NOT EXISTS $partitions (
            partition integer CONSTRAINT "$partitionsPrimaryKey" PRIMARY KEY,
            sequence bigint NOT NULL
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS $REGISTRY (
            context text COLLATE "C" NOT NULL,
            aggregate text COLLATE "C" NOT NULL,
            log_table text COLLATE "C" NOT NULL CONSTRAINT "${REGISTRY}__log_table_key" UNIQUE,
            access_walk jsonb,
            CONSTRAINT "${REGISTRY}__pkey" PRIMARY KEY (context, aggregate)
        )
        """.trimIndent(),
    )

    /**
     * Creates the partition counters of an empty counter table, each at sequence 0; a table that has counters keeps
     * them. Run under the creation's lock, since its emptiness is read by the statement's own snapshot
     * ([PostgresLogCatalog.createSchema]).
     */
    fun initializePartitions(partitionCount: Int) =
        "INSERT INTO $partitions (partition, sequence) " +
            "SELECT p, 0 FROM generate_series(0, ${partitionCount - 1}) AS p " +
            "WHERE NOT EXISTS (SELECT 1 FROM $partitions) ON CONFLICT (partition) DO NOTHING"

    /** The table of [aggregate]. */
    fun aggregate(aggregate: String): AggregateLogTable =
        AggregateLogTable(aggregate, PostgresIdentifiers.of(PREFIX, context, aggregate), partitions)

    /** The access walk of an aggregate type: context, aggregate. */
    val walk = "SELECT access_walk FROM $REGISTRY WHERE context = ? AND aggregate = ?"

    /**
     * Records a new access walk while the recorded one is of a schema, or none is recorded when it is null: walk,
     * context, aggregate, schema. Concurrent claims serialize on the row, and each one after the first finds its schema
     * changed.
     */
    val claimWalk = "UPDATE $REGISTRY SET access_walk = ?::jsonb WHERE context = ? AND aggregate = ? " +
        "AND (access_walk ->> 'schema') IS NOT DISTINCT FROM ?"

    /**
     * Records how far the access walk is while the stored walk still matches the expected uncompleted state: progress,
     * context, aggregate, expected walk.
     */
    val advanceWalk = "UPDATE $REGISTRY SET access_walk = access_walk || ?::jsonb " +
        "WHERE context = ? AND aggregate = ? AND access_walk = ?::jsonb"

    /**
     * Records an aggregate table: context, aggregate, table, and the walk its creation records (null when the log
     * serves no schema for the aggregate). An existing record is kept, its walk with it.
     */
    val register = "INSERT INTO $REGISTRY (context, aggregate, log_table, access_walk) VALUES (?, ?, ?, ?::jsonb) " +
        "ON CONFLICT DO NOTHING"

    /** Who holds a table name: context, aggregate. */
    val holder = "SELECT context, aggregate FROM $REGISTRY WHERE log_table = ?"

    /** The aggregates of the context's log. */
    val registered = "SELECT aggregate FROM $REGISTRY WHERE context = ? ORDER BY aggregate"

    /** Cached SQL by shape, built once per distinct table/batch shape with no runtime `split` or `trimIndent`. */
    private val emptyTail: String =
        "SELECT counter.sequence AS head, entry.* FROM (SELECT sequence FROM $partitions WHERE partition = ?) " +
            "AS counter LEFT JOIN LATERAL (SELECT NULL::integer AS branch, NULL::bigint AS sequence WHERE false) " +
            "AS entry ON true ORDER BY entry.sequence"
    private val singleTableTail = ConcurrentHashMap<String, String>()
    private val tailCache = ConcurrentHashMap<List<String>, String>()
    private val singleTableGroupCache = ConcurrentHashMap<SingleGroupKey, String>()
    private val groupCache = ConcurrentHashMap<GroupKey, String>()
    private val singleTableGroupArrays = ConcurrentHashMap<String, String>()
    private val groupArraysCache = ConcurrentHashMap<List<String>, String>()
    private val singleTableAcross = ConcurrentHashMap<String, AtomicReferenceArray<String>>()
    private val singleTableAcrossLarge = ConcurrentHashMap<SingleAcrossKey, String>()
    private val acrossCache = ConcurrentHashMap<AcrossKey, String>()
    private val singleTableAcrossArrays = ConcurrentHashMap<String, String>()
    private val acrossArraysCache = ConcurrentHashMap<List<String>, String>()

    private val acrossMiddle: String =
        "),\n" +
            "links AS (\n" +
            "    SELECT input.ord, row_number() OVER (\n" +
            "        PARTITION BY input.branch, input.tenant_id, input.aggregate_id ORDER BY input.version\n" +
            "    ) AS link\n" +
            "    FROM input\n" +
            "),\n" +
            "fits AS (\n" +
            "    SELECT input.*, row_number() OVER (PARTITION BY input.part ORDER BY input.ord) AS rank,\n" +
            "        count(*) OVER (PARTITION BY input.part) AS total\n" +
            "    FROM input JOIN current ON current.ord = input.ord JOIN links ON links.ord = input.ord\n" +
            "    WHERE input.version - current.version = links.link\n" +
            "), counts AS (\n" +
            "    SELECT part, count(*) AS taken FROM fits GROUP BY part\n" +
            "), locked AS (\n" +
            "    SELECT partition FROM $partitions WHERE partition IN (SELECT part FROM counts)\n" +
            "    ORDER BY partition FOR UPDATE\n" +
            "), bump AS (\n" +
            "    UPDATE $partitions SET sequence = $partitions.sequence + counts.taken\n" +
            "    FROM counts WHERE $partitions.partition = counts.part\n" +
            "        AND $partitions.partition IN (SELECT partition FROM locked)\n" +
            "    RETURNING $partitions.partition, $partitions.sequence\n" +
            ")"

    /**
     * The tail of a partition across [tables], in one statement and so one snapshot: the partition's counter (`head`,
     * on every row, and on one row with no entry when there is none) and the first `limit` entries after a sequence,
     * merged by sequence from each table's first `limit`. Each entry's `branch` is the index of its table in [tables].
     * Because a counter bump commits with its insert and holds the counter row until then, a snapshot that sees the
     * counter at `head` sees every entry up to it: fewer entries than `head` calls for means a table missing from
     * [tables]. Parameters: partition, then per table partition, after, limit, then limit.
     */
    fun tail(tables: List<AggregateLogTable>): String {
        if (tables.isEmpty()) return emptyTail
        if (tables.size == 1) {
            return bounded(singleTableTail, tables[0].base) { buildTail(tables) }
        }
        return bounded(tailCache, tableBases(tables)) { buildTail(tables) }
    }

    private fun buildTail(tables: List<AggregateLogTable>): String {
        val branches = tables.withIndex().joinToString(" UNION ALL ") { (index, table) ->
            "(SELECT $index AS branch, sequence, ${AggregateLogTable.FACTS}, transport FROM ${table.log} " +
                "WHERE partition = ? AND sequence > ? ORDER BY sequence LIMIT ?)"
        }
        val entries = "SELECT * FROM ($branches) AS merged ORDER BY sequence LIMIT ?"
        return "SELECT counter.sequence AS head, entry.* FROM (SELECT sequence FROM $partitions WHERE partition = ?) " +
            "AS counter LEFT JOIN LATERAL ($entries) AS entry ON true ORDER BY entry.sequence"
    }

    /** A partition's counter is the sequence of its last committed entry: the bump commits with the insert. */
    val head = "SELECT sequence FROM $partitions WHERE partition = ?"

    /** The counters of the partitions an `integer[]` names, each with its partition. */
    val heads = "SELECT partition, sequence FROM $partitions WHERE partition = ANY(?)"

    /**
     * The group commit of streams of [partition] across [tables] as one autocommitted statement, the multi-row form of
     * [AggregateLogTable.append]; [branches] is the index in [tables] of each stream's table, in the group's order:
     *
     * - `input` holds the streams, each with its place in the group (`ord`) and its table (`branch`);
     * - `current` reads each aggregate's version from its table, `fits` keeps the streams that follow it: an aggregate's
     *   n-th stream of the group (`links`, by version) fits when it is n versions ahead, so its streams fit together
     *   or not at all, ranked in the group's order;
     * - `bump` takes as many sequences from the partition's counter as streams fit (locking its row until the statement
     *   commits), none when none fits;
     * - one insert per table writes its fitting streams at `bump - fits + rank`: the group's sequences are contiguous
     *   and in its order, whichever tables they land in.
     *
     * A concurrent append that took a version a fitting stream needed, or a request key a stream repeats, makes the
     * insert hit a unique key, which rolls the whole statement back, the bump included: no sequence is ever skipped.
     * **Lock order.** Groups of different partitions do not share a counter row, but may insert one request key
     * (`(tenant_id, request_id)` is unique per table, not per partition): the second waits for the first to end. Taken
     * in two orders, two groups would wait for each other (a deadlock). So every group takes them in one order: its
     * tables in the order of [tables], which the log sorts by name, and each table's rows by tenant and request id
     * (their sequences stay in the group's order). The other keys cannot be shared: a version key belongs to one
     * aggregate, so to one partition, whose appends queue on its counter row, and the position key holds the partition.
     *
     * Parameters per stream: [AggregateLogTable.STREAM_PARAMETERS] of it. Returns per stream, in the group's order:
     * `ord`, the aggregate's current `version`, and the `sequence` it was committed at, null when it did not fit.
     */
    fun appendGroup(partition: Int, tables: List<AggregateLogTable>, branches: List<Int>): String =
        if (tables.size == 1 && allZero(branches)) {
            appendGroup(partition, tables[0], branches.size)
        } else {
            appendGroup(partition, tables, IntArray(branches.size) { branches[it] })
        }

    /** Single-table fast path of [appendGroup], avoiding branch-list and table-list key allocations. */
    fun appendGroup(partition: Int, table: AggregateLogTable, batchSize: Int): String =
        bounded(singleTableGroupCache, SingleGroupKey(partition, table.base, batchSize)) {
            buildAppendGroup(partition, listOf(table), batchSize, branches = null)
        }

    fun appendGroup(partition: Int, tables: List<AggregateLogTable>, branches: IntArray): String =
        bounded(groupCache, GroupKey(partition, tableBases(tables), IntArrayKey(branches))) {
            buildAppendGroup(partition, tables, branches.size, branches)
        }

    private fun buildAppendGroup(
        partition: Int,
        tables: List<AggregateLogTable>,
        batchSize: Int,
        branches: IntArray?,
    ): String =
        buildString(512 + batchSize * 180 + tables.size * 384) {
            append("WITH input (ord, branch, ").append(AggregateLogTable.COLUMNS).append(") AS (VALUES ")
            for (ord in 0 until batchSize) {
                if (ord > 0) append(", ")
                append('(').append(ord).append(", ").append(branches?.get(ord) ?: 0).append(GROUP_VALUE_TAIL)
            }
            append("),\ncurrent AS (")
            appendCurrentBranches(this, tables)
            append(GROUP_MIDDLE_PREFIX)
            append("    UPDATE ").append(partitions).append(" SET sequence = sequence + (SELECT count(*) FROM fits)\n")
            append("    WHERE partition = ").append(partition).append(" AND EXISTS (SELECT 1 FROM fits)\n")
            append("    RETURNING sequence\n)")
            for (branch in tables.indices) {
                val table = tables[branch]
                append(", appended_").append(branch).append(" AS (INSERT INTO ").append(table.log)
                    .append(" (partition, sequence, ").append(AggregateLogTable.COLUMNS).append(") SELECT ")
                    .append(partition).append(", bump.sequence - fits.total + fits.rank, ")
                    .append(AggregateLogTable.FITS_COLUMNS)
                    .append(" FROM fits, bump WHERE fits.branch = ").append(branch)
                    .append(" ORDER BY fits.tenant_id, fits.request_id RETURNING sequence)")
            }
            append(GROUP_SELECT_TAIL)
        }

    /**
     * [appendGroup] with one text whatever the group's size or partition, for groups above
     * [PostgresBatches.ARRAYS_ABOVE] rows: the rows are [GROUP_ARRAYS] parameters — the branches array, one array per
     * column of [AggregateLogTable.COLUMNS] (the transport as hex text, decoded here), unnested in the order given
     * (`WITH ORDINALITY`), and the partition as the final scalar integer parameter.
     */
    fun appendGroupArrays(tables: List<AggregateLogTable>): String {
        if (tables.size == 1) {
            return bounded(singleTableGroupArrays, tables[0].base) { buildAppendGroupArrays(tables) }
        }
        return bounded(groupArraysCache, tableBases(tables)) { buildAppendGroupArrays(tables) }
    }

    private fun buildAppendGroupArrays(tables: List<AggregateLogTable>): String =
        buildString(GROUP_UNNEST_INPUT.length + 512 + tables.size * 384) {
            append(GROUP_UNNEST_INPUT)
            append(",\ncurrent AS (")
            appendCurrentBranches(this, tables)
            append(GROUP_MIDDLE_PREFIX)
            append("    UPDATE ").append(partitions).append(" SET sequence = sequence + (SELECT count(*) FROM fits)\n")
            append("    WHERE partition = ?::integer AND EXISTS (SELECT 1 FROM fits)\n")
            append("    RETURNING partition, sequence\n)")
            for (branch in tables.indices) {
                val table = tables[branch]
                append(", appended_").append(branch).append(" AS (INSERT INTO ").append(table.log)
                    .append(" (partition, sequence, ").append(AggregateLogTable.COLUMNS).append(") SELECT ")
                    .append("bump.partition, bump.sequence - fits.total + fits.rank, ")
                    .append(AggregateLogTable.FITS_COLUMNS)
                    .append(" FROM fits, bump WHERE fits.branch = ").append(branch)
                    .append(" ORDER BY fits.tenant_id, fits.request_id RETURNING sequence)")
            }
            append(GROUP_SELECT_TAIL)
        }

    /**
     * The group commit of streams of several partitions across [tables] as one autocommitted statement
     * on PostgreSQL: [appendGroup] with each stream's partition in [parts], in the group's
     * order beside [branches]. Each partition takes its own run of sequences, bumping its own counter by the streams
     * of it that fit, ranked in the group's order, so each partition's sequences stay contiguous and in order.
     *
     * **Lock order.** The statement locks the counter rows of its partitions first, in partition order (`locked`, a
     * `FOR UPDATE` above the sort), before it bumps them or inserts anything: two groups that share partitions take
     * them in one order, and every group takes its counters before the request keys, which it then takes in
     * [appendGroup]'s order. A group waiting on a counter holds no request key, so no cycle forms.
     *
     * The partitions are parameters, not literals, so the statement's text depends on the group's shape alone (its
     * size and its tables) and PostgreSQL plans it once per shape, as it does [appendGroup].
     *
     * Parameters per stream: its partition, then [AggregateLogTable.STREAM_PARAMETERS] of it
     * ([ACROSS_STREAM_PARAMETERS] in all). Returns per stream, in the group's order: `ord`, the aggregate's current
     * `version`, and the `sequence` it was committed at in its partition, null when it did not fit.
     */
    fun appendGroupAcross(tables: List<AggregateLogTable>, branches: List<Int>): String =
        if (tables.size == 1 && allZero(branches)) {
            appendGroupAcross(tables[0], branches.size)
        } else {
            appendGroupAcross(tables, IntArray(branches.size) { branches[it] })
        }

    /** Single-table fast path of [appendGroupAcross], using the direct array cache up to [DIRECT_BATCH_CACHE_LIMIT]. */
    fun appendGroupAcross(table: AggregateLogTable, batchSize: Int): String {
        if (batchSize in 1..DIRECT_BATCH_CACHE_LIMIT) {
            val slots = singleTableAcross.computeIfAbsent(table.base) {
                AtomicReferenceArray(DIRECT_BATCH_CACHE_LIMIT + 1)
            }
            slots[batchSize]?.let { return it }
            val built = buildAppendGroupAcross(listOf(table), batchSize, branches = null)
            return if (slots.compareAndSet(batchSize, null, built)) built else slots[batchSize]
        }
        return bounded(singleTableAcrossLarge, SingleAcrossKey(table.base, batchSize)) {
            buildAppendGroupAcross(listOf(table), batchSize, branches = null)
        }
    }

    fun appendGroupAcross(tables: List<AggregateLogTable>, branches: IntArray): String =
        bounded(acrossCache, AcrossKey(tableBases(tables), IntArrayKey(branches))) {
            buildAppendGroupAcross(tables, branches.size, branches)
        }

    private fun buildAppendGroupAcross(
        tables: List<AggregateLogTable>,
        batchSize: Int,
        branches: IntArray?,
    ): String =
        buildString(768 + batchSize * 192 + tables.size * 384) {
            append("WITH input (ord, branch, part, ").append(AggregateLogTable.COLUMNS).append(") AS (VALUES ")
            for (ord in 0 until batchSize) {
                if (ord > 0) append(", ")
                append('(').append(ord).append(", ").append(branches?.get(ord) ?: 0).append(ACROSS_VALUE_TAIL)
            }
            append(')')
            appendAcrossBody(this, tables)
        }

    /**
     * [appendGroupAcross] with one text whatever the group's size, for groups above [PostgresBatches.ARRAYS_ABOVE]
     * rows: the rows are [ACROSS_ARRAYS] array parameters, the branches, the partitions, then one per column of
     * [AggregateLogTable.COLUMNS] (the transport as hex text, decoded here), unnested in the order they are given
     * (`WITH ORDINALITY`): `ord` is that order, from which each partition's sequences are allotted as the values list
     * allots them.
     */
    fun appendGroupAcrossArrays(tables: List<AggregateLogTable>): String {
        if (tables.size == 1) {
            return bounded(singleTableAcrossArrays, tables[0].base) { buildAppendGroupAcrossArrays(tables) }
        }
        return bounded(acrossArraysCache, tableBases(tables)) { buildAppendGroupAcrossArrays(tables) }
    }

    private fun buildAppendGroupAcrossArrays(tables: List<AggregateLogTable>): String =
        buildString(UNNEST_INPUT.length + 768 + tables.size * 384) {
            append(UNNEST_INPUT)
            appendAcrossBody(this, tables)
        }

    private fun appendAcrossBody(out: StringBuilder, tables: List<AggregateLogTable>) {
        out.append(",\ncurrent AS (")
        appendCurrentBranches(out, tables)
        out.append(acrossMiddle)
        for (branch in tables.indices) {
            val table = tables[branch]
            out.append(", appended_").append(branch).append(" AS (INSERT INTO ").append(table.log)
                .append(" (partition, sequence, ").append(AggregateLogTable.COLUMNS)
                .append(") SELECT fits.part, bump.sequence - fits.total + fits.rank, ")
                .append(AggregateLogTable.FITS_COLUMNS)
                .append(" FROM fits JOIN bump ON bump.partition = fits.part WHERE fits.branch = ").append(branch)
                .append(" ORDER BY fits.tenant_id, fits.request_id RETURNING sequence)")
        }
        out.append(ACROSS_SELECT_TAIL)
    }

    private fun appendCurrentBranches(out: StringBuilder, tables: List<AggregateLogTable>) {
        for (branch in tables.indices) {
            if (branch > 0) out.append(" UNION ALL ")
            val table = tables[branch]
            out.append("SELECT input.ord, coalesce((SELECT max(log.version) FROM ").append(table.log)
                .append(" AS log WHERE log.aggregate_id = input.aggregate_id AND log.tenant_id = input.tenant_id), ")
                .append("0) AS version FROM input WHERE input.branch = ").append(branch)
        }
    }

    private fun tableBases(tables: List<AggregateLogTable>): List<String> = List(tables.size) { tables[it].base }

    private fun allZero(branches: List<Int>): Boolean {
        for (index in branches.indices) {
            if (branches[index] != 0) return false
        }
        return true
    }

    private fun <K : Any> bounded(cache: ConcurrentHashMap<K, String>, key: K, build: () -> String): String {
        cache[key]?.let { return it }
        val built = build()
        return if (cache.size < MAX_CACHED_SHAPES) cache.putIfAbsent(key, built) ?: built else built
    }

    private data class SingleGroupKey(val partition: Int, val table: String, val size: Int)

    private data class SingleAcrossKey(val table: String, val size: Int)

    private data class GroupKey(val partition: Int, val tables: List<String>, val branches: IntArrayKey)

    private data class AcrossKey(val tables: List<String>, val branches: IntArrayKey)

    private class IntArrayKey(private val values: IntArray) {
        private val hash: Int = values.contentHashCode()
        override fun hashCode(): Int = hash
        override fun equals(other: Any?): Boolean = other is IntArrayKey && values.contentEquals(other.values)
    }

    companion object {
        /**
         * The version of this layout: the keys compare by code point (`COLLATE "C"`) and the version key leads with
         * the tenant.
         */
        const val FORMAT = 1

        /** The parameters of a stream in [appendGroupAcross]: its partition, then its own. */
        const val ACROSS_STREAM_PARAMETERS = AggregateLogTable.STREAM_PARAMETERS + 1

        /** The array parameters of [appendGroupAcrossArrays]: the branches, the partitions, then one per column. */
        const val ACROSS_ARRAYS = AggregateLogTable.STREAM_PARAMETERS + 2

        /** The parameters of [appendGroupArrays]: the branches array, one array per column, then the partition. */
        const val GROUP_ARRAYS = AggregateLogTable.STREAM_PARAMETERS + 2

        /** The registry of aggregate tables, shared by the logs of every context. */
        const val REGISTRY = "wow_log_aggregate"

        const val PREFIX = "wow_log"
        const val PARTITIONS_PREFIX = "wow_log_partition"

        /** Direct zero-allocation cache bound for single-table cross-partition group sizes. */
        private const val DIRECT_BATCH_CACHE_LIMIT = 64

        /** Upper bound per dynamic SQL shape map so pathological multi-table permutations stay bounded. */
        private const val MAX_CACHED_SHAPES = 512

        private const val GROUP_VALUE_TAIL =
            ", ?::text, ?::text, ?::integer, ?::text, ?::text, ?::text, ?::bigint, ?::jsonb, ?::text, " +
                "?::text, ?::text, ?::text, ?::text, ?::text, ?::bytea, ?::text, ?::text, ?::boolean, ?::jsonb, " +
                "?::integer)"

        private const val ACROSS_VALUE_TAIL =
            ", ?::integer, ?::text, ?::text, ?::integer, ?::text, ?::text, ?::text, ?::bigint, " +
                "?::jsonb, ?::text, ?::text, ?::text, ?::text, ?::text, ?::text, ?::bytea, ?::text, ?::text, ?::boolean, " +
                "?::jsonb, ?::integer)"

        private const val STREAM_UNNEST_PARAMS =
            "?::text[], ?::text[], ?::integer[], ?::text[], ?::text[], ?::text[], ?::bigint[], ?::jsonb[], " +
                "?::text[], ?::text[], ?::text[], ?::text[], ?::text[], ?::text[], ?::text[], ?::text[], " +
                "?::text[], ?::boolean[], ?::jsonb[], ?::integer[]"

        private val UNNEST_INPUT =
            "WITH input (ord, branch, part, ${AggregateLogTable.COLUMNS}) AS (" +
                "SELECT (t.ord - 1)::integer, t.branch, t.part, ${AggregateLogTable.UNNEST_COLUMNS} " +
                "FROM unnest(?::integer[], ?::integer[], $STREAM_UNNEST_PARAMS) " +
                "WITH ORDINALITY AS t (branch, part, ${AggregateLogTable.COLUMNS}, ord))"

        private val GROUP_UNNEST_INPUT =
            "WITH input (ord, branch, ${AggregateLogTable.COLUMNS}) AS (" +
                "SELECT (t.ord - 1)::integer, t.branch, ${AggregateLogTable.UNNEST_COLUMNS} " +
                "FROM unnest(?::integer[], $STREAM_UNNEST_PARAMS) " +
                "WITH ORDINALITY AS t (branch, ${AggregateLogTable.COLUMNS}, ord))"

        private const val GROUP_MIDDLE_PREFIX =
            "),\n" +
                "links AS (\n" +
                "    SELECT input.ord, row_number() OVER (\n" +
                "        PARTITION BY input.branch, input.tenant_id, input.aggregate_id ORDER BY input.version\n" +
                "    ) AS link\n" +
                "    FROM input\n" +
                "),\n" +
                "fits AS (\n" +
                "    SELECT input.*, row_number() OVER (ORDER BY input.ord) AS rank, count(*) OVER () AS total\n" +
                "    FROM input JOIN current ON current.ord = input.ord JOIN links ON links.ord = input.ord\n" +
                "    WHERE input.version - current.version = links.link\n" +
                "), bump AS (\n"

        private const val GROUP_SELECT_TAIL =
            "\nSELECT current.ord, current.version, bump.sequence - fits.total + fits.rank AS sequence\n" +
                "FROM current LEFT JOIN fits ON fits.ord = current.ord LEFT JOIN bump ON true\n" +
                "ORDER BY current.ord"

        private const val ACROSS_SELECT_TAIL =
            "\nSELECT current.ord, current.version, bump.sequence - fits.total + fits.rank AS sequence\n" +
                "FROM current LEFT JOIN fits ON fits.ord = current.ord LEFT JOIN bump ON bump.partition = fits.part\n" +
                "ORDER BY current.ord"
    }
}

/**
 * The log table of one aggregate type. A stream's facts take one column each, so the log can be queried in place;
 * the scope is two nullable columns and the causation two more, both null or both set. The operator
 * is three nullable columns, `operator_id`, `operator_tenant_id` and `operator_acted_elsewhere`, null for an anonymous
 * caller. The schedules are among the events. The aggregate's access attributes are a nullable `jsonb` column,
 * `{name: value | [values]}` in their stored form ([me.ahoo.wow.spi.access.AccessValues]): null for a stream not
 * stamped (imported without them); `access_version` the version they are of, the stream's own when appended with
 * them, a later one's once a stamp wrote them ([stamp]). The keys its commit reserved and released are a nullable
 * `text` column, `key_changes`: the text of the stream's [me.ahoo.wow.spi.log.KeyChanges], stored and given back
 * unchanged, never read into, null for a commit that changed none. The transport is its own nullable `bytea` column: the bytes
 * the runtime encoded, stored and given back unchanged; only the tail and the recovery read return it. The table has
 * no aggregate name column: the table is the aggregate type. Its keys are the position `(partition, sequence)`, the
 * version `(tenant_id, aggregate_id, version)` and the request `(tenant_id, request_id)`, all within the type, the
 * text ones compared by code point (`COLLATE "C"`, as the snapshots' are), whatever the database's default. A void of
 * a request ([void]) is a row of the request key alone, in partition [VOID_PARTITION] at the position after the last
 * void's, every stream column `NULL`; [shape] allows a row to be either, and the events queries read the streams alone.
 */
internal class AggregateLogTable(val aggregate: String, val base: String, private val partitions: String) {
    val log = "\"$base\""
    val primaryKey = PostgresIdentifiers.limited(base, "pkey")
    val versionKey = PostgresIdentifiers.limited(base, "version_key")
    val requestKey = PostgresIdentifiers.limited(base, "request_key")

    /** The check that a row is either a whole stream in a partition of the log, or a void ([VOID_PARTITION]). */
    val shape = PostgresIdentifiers.limited(base, "shape")

    /**
     * The table. A void ([AggregateLogTable.void]) is a row of the request key alone: its partition [VOID_PARTITION],
     * its sequence the one after the table's last void's, every column of a stream's NULL; [shape] keeps a row from
     * being half of each. A read by aggregate or by partition never meets one, and a query of the streams scopes them
     * out by `version IS NOT NULL`. The rows are all a void is, so a copy of them carries the voids whole.
     */
    fun ddl(): String = """
        CREATE TABLE IF NOT EXISTS $log (
            partition integer NOT NULL,
            sequence bigint NOT NULL,
            tenant_id text COLLATE "C" NOT NULL,
            aggregate_id text COLLATE "C",
            version integer,
            command_id text,
            request_id text COLLATE "C" NOT NULL,
            command_type text,
            commit_time bigint,
            events jsonb,
            owner_id text,
            space_id text,
            correlation_id text,
            causation_id text,
            headers text,
            key_changes text,
            transport bytea,
            operator_id text,
            operator_tenant_id text,
            operator_acted_elsewhere boolean,
            access jsonb,
            access_version integer,
            CONSTRAINT "$primaryKey" PRIMARY KEY (partition, sequence),
            CONSTRAINT "$versionKey" UNIQUE (${VERSION_KEY.joinToString()}),
            CONSTRAINT "$requestKey" UNIQUE (${REQUEST_KEY.joinToString()}),
            CONSTRAINT "$shape" CHECK (
                (partition = $VOID_PARTITION AND ${STREAM_FACTS.joinToString(" AND ") { "$it IS NULL" }})
                OR (partition >= 0 AND ${STREAM_FACTS.joinToString(" AND ") { "$it IS NOT NULL" }})
            )
        )
    """.trimIndent()

    /**
     * The whole append as one autocommitted statement, so it costs one round trip and holds the partition row's lock
     * only until that statement commits:
     *
     * - `current` reads the aggregate's version from this table;
     * - `bump` takes the partition's next sequence from the context's counter (locking its row), but only when the
     *   aggregate is exactly one version behind, so a version gap neither bumps nor inserts;
     * - the insert into this table uses that sequence. A concurrent append of the same version passes `bump` too (its
     *   subquery reads the statement's snapshot) and then hits the unique version key, which rolls the whole statement
     *   back, the bump included: no sequence is ever skipped.
     *
     * Returns the sequence, or no row when the version did not fit.
     */
    val append = """
        WITH current AS (
            SELECT coalesce(max(version), 0) AS version FROM $log WHERE aggregate_id = ? AND tenant_id = ?
        ), bump AS (
            UPDATE $partitions SET sequence = sequence + 1
            WHERE partition = ? AND (SELECT version FROM current) = ?
            RETURNING sequence
        )
        INSERT INTO $log (partition, sequence, tenant_id, aggregate_id, version, command_id, request_id,
            command_type, commit_time, events, owner_id, space_id, correlation_id, causation_id, headers, key_changes,
            transport, operator_id, operator_tenant_id, operator_acted_elsewhere, access, access_version)
        SELECT ?, bump.sequence, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?::bytea, ?, ?, ?, ?::jsonb, ?
        FROM bump
        RETURNING sequence
    """.trimIndent()

    val currentVersion = "SELECT coalesce(max(version), 0) FROM $log WHERE aggregate_id = ? AND tenant_id = ?"

    /** The highest surviving stream position in this table (partition and sequence), if any; voids are ignored. */
    val highestEntry = "SELECT partition, sequence FROM $log WHERE partition >= 0 " +
        "ORDER BY partition DESC, sequence DESC LIMIT 1"

    /** A page of an aggregate's streams by version ([me.ahoo.wow.spi.log.VersionPages]): from, to, and the page's size last. */
    val read = "SELECT $FACTS FROM $log WHERE aggregate_id = ? AND tenant_id = ? AND version BETWEEN ? AND ? " +
        "ORDER BY version LIMIT ?"

    /**
     * The tail of an aggregate from a version and the request keys of its latest streams before it, one statement:
     * both branches scan the version key backwards from the aggregate's latest version; the second
     * leaves the stream's other facts out (`part` 1, NULL in their columns).
     */
    val tail = "SELECT 0 AS part, $FACTS FROM $log WHERE aggregate_id = ? AND tenant_id = ? AND version >= ? " +
        "UNION ALL (SELECT 1 AS part, tenant_id, aggregate_id, version, NULL, request_id, command_type, NULL, " +
        "NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL FROM $log WHERE aggregate_id = ? " +
        "AND tenant_id = ? AND version < ? ORDER BY version DESC LIMIT ?) ORDER BY part, version"

    /**
     * An aggregate's snapshot in [snapshot] and its [tail] from the snapshot's version, in one statement and so one
     * snapshot of the database: the snapshot row is `part` 2, its columns named `s_` plus those of
     * [PostgresSnapshotTables.READ_COLUMNS]; without a snapshot the tail is every stream and no earlier keys follow.
     * The parameters: the snapshot's tenant and id, the tail's id and tenant, the earlier keys' id, tenant and limit.
     */
    fun tailWithSnapshot(
        snapshot: String
    ): String = tailsWithSnapshot.computeIfAbsent(snapshot, ::buildTailWithSnapshot)

    /** [tailWithSnapshot] by snapshot table, built once each. */
    private val tailsWithSnapshot = ConcurrentHashMap<String, String>()

    private fun buildTailWithSnapshot(snapshot: String): String {
        val typedNulls = PostgresSnapshotTables.READ_COLUMNS.joinToString(
            ", "
        ) { (name, type) -> "NULL::$type AS s_$name" }
        val nulls = PostgresSnapshotTables.READ_COLUMNS.joinToString(", ") { "NULL" }
        val factNulls = FACTS.split(",").joinToString(", ") { "NULL" }
        val read = PostgresSnapshotTables.READ_COLUMNS.joinToString(", ") { (name, type) -> "s.$name::$type" }
        return "WITH s AS (SELECT * FROM $snapshot WHERE tenant_id = ? AND aggregate_id = ?) " +
            "SELECT 0 AS part, $FACTS, $typedNulls FROM $log WHERE aggregate_id = ? AND tenant_id = ? " +
            "AND version >= coalesce((SELECT version FROM s), 1) " +
            "UNION ALL (SELECT 1 AS part, tenant_id, aggregate_id, version, NULL, request_id, command_type, NULL, " +
            "NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, $nulls FROM $log " +
            "WHERE aggregate_id = ? " +
            "AND tenant_id = ? AND version < (SELECT version FROM s) ORDER BY version DESC LIMIT ?) " +
            "UNION ALL SELECT 2 AS part, $factNulls, $read FROM s ORDER BY part, version"
    }

    /** A page of an aggregate's entries by version ([me.ahoo.wow.spi.log.VersionPages]), as [read]'s. */
    val entries = "SELECT partition, sequence, $FACTS, transport FROM $log WHERE aggregate_id = ? AND tenant_id = ? " +
        "AND version BETWEEN ? AND ? ORDER BY version LIMIT ?"

    val position = "SELECT partition, sequence FROM $log WHERE aggregate_id = ? AND tenant_id = ? AND version = ?"

    /**
     * Stamps the access attributes over a range of an aggregate's versions, by the version key, on the streams not
     * stamped as of a later version ([me.ahoo.wow.spi.access.AccessStamps]).
     */
    val stamp = "UPDATE $log SET access = ?::jsonb, access_version = ? WHERE aggregate_id = ? AND tenant_id = ? " +
        "AND version >= ? AND version < ? AND (access_version IS NULL OR access_version <= ?)"

    /**
     * [stamp] of many ranges of distinct streams in one statement, each a row of the arrays (`unnest`): attributes,
     * the version they are of, aggregate id, tenant, from and until.
     */
    val stampRows = "UPDATE $log AS l SET access = s.access::jsonb, access_version = s.as_of FROM " +
        "unnest(?::text[], ?::int[], ?::text[], ?::text[], ?::int[], ?::int[]) " +
        "AS s(access, as_of, aggregate_id, tenant_id, from_version, until_version) " +
        "WHERE l.aggregate_id = s.aggregate_id AND l.tenant_id = s.tenant_id AND l.version >= s.from_version " +
        "AND l.version < s.until_version AND (l.access_version IS NULL OR l.access_version <= s.as_of)"

    /**
     * The first page of the table's aggregates, by the version key: each one's first stream, in the key's order
     * (tenant, then aggregate id). Parameter: limit.
     */
    val firstAggregates = "SELECT aggregate_id, tenant_id FROM $log WHERE version = 1 " +
        "ORDER BY tenant_id, aggregate_id LIMIT ?"

    /** The page of the table's aggregates after one, as [firstAggregates]: tenant, aggregate id, limit. */
    val aggregatesAfter = "SELECT aggregate_id, tenant_id FROM $log WHERE (tenant_id, aggregate_id) > (?, ?) " +
        "AND version = 1 ORDER BY tenant_id, aggregate_id LIMIT ?"

    val byRequest = "SELECT $FACTS FROM $log WHERE tenant_id = ? AND request_id = ?"

    /**
     * Writes a void of a request where no row holds its key yet, at the position after the table's last void's (the
     * primary key's last entry in [VOID_PARTITION]: one index probe); returns a row only when it wrote one. Two voids
     * of the table at once may take one position: the position key refuses the later (`23505`), which runs this again.
     * On a conflict on the request key, [byRequest], a statement of its own, reads what holds the key: a snapshot
     * taken before the conflicting row committed would not see it. Parameters: the tenant, the request id.
     */
    val void = "INSERT INTO $log (partition, sequence, tenant_id, request_id) " +
        "SELECT $VOID_PARTITION, coalesce(max(sequence), 0) + 1, ?, ? FROM $log WHERE partition = $VOID_PARTITION " +
        "ON CONFLICT (${REQUEST_KEY.joinToString()}) DO NOTHING RETURNING 1"

    companion object {
        /** The version key's columns, led by the tenant: one commit an aggregate and version. */
        val VERSION_KEY: List<String> = listOf("tenant_id", "aggregate_id", "version")

        /** The request key's columns, led by the tenant: one commit a request. */
        val REQUEST_KEY: List<String> = listOf("tenant_id", "request_id")

        /** The partition of a void: no partition of the log, so that no tail, head or append addresses it. */
        const val VOID_PARTITION = -1

        /** The columns every stream has and no void does ([shape]). */
        val STREAM_FACTS: List<String> =
            listOf("aggregate_id", "version", "command_id", "command_type", "commit_time", "events", "headers")

        /**
         * The columns the log's tenant-led keys lead with: the tenant, and the column after it. A query is scoped to
         * its tenant, so a sort by one of them reads in an index's order
         * ([me.ahoo.wow.postgres.query.PostgresEventStorageAdapter]); the position key leads with the partition.
         */
        val INDEX_LEADS: Set<String> = listOf(VERSION_KEY, REQUEST_KEY).flatMap { it.take(2) }.toSet()

        /** The columns a stream is written to besides its position, in the order of its parameters. */
        const val COLUMNS = "tenant_id, aggregate_id, version, command_id, request_id, command_type, commit_time, " +
            "events, owner_id, space_id, correlation_id, causation_id, headers, key_changes, transport, operator_id, " +
            "operator_tenant_id, operator_acted_elsewhere, access, access_version"

        /** [COLUMNS] qualified with `fits.` for group-append inserts, precomputed once. */
        val FITS_COLUMNS: String = COLUMNS.split(", ").joinToString(", ") { "fits.$it" }

        /** [COLUMNS] qualified with `t.` (and `transport` hex-decoded) for array group-append inserts. */
        val UNNEST_COLUMNS: String = COLUMNS.split(", ").joinToString(", ") {
            if (it == "transport") "decode(t.transport, 'hex')" else "t.$it"
        }

        /** The parameters of one stream in [PostgresEventLogTables.appendGroup]: one per column of [COLUMNS]. */
        const val STREAM_PARAMETERS = 20

        /** The facts of a stream: every column but the position and the transport. */
        const val FACTS = "tenant_id, aggregate_id, version, command_id, request_id, command_type, commit_time, " +
            "events, owner_id, space_id, correlation_id, causation_id, headers, key_changes, operator_id, " +
            "operator_tenant_id, operator_acted_elsewhere, access, access_version"
    }
}
