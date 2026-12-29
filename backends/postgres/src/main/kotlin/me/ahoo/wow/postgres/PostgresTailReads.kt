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

import kotlinx.coroutines.CoroutineDispatcher
import me.ahoo.wow.spi.log.LogEntry
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.util.concurrent.ConcurrentHashMap
import javax.sql.DataSource
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** The reads of a partition of a [PostgresEventLog]: its entries in sequence order, and its head. */
internal class PostgresTailReads(
    private val dataSource: DataSource,
    private val dispatcher: CoroutineDispatcher,
    private val context: String,
    private val partitions: Int,
    private val tailBatch: Int,
    private val catalog: PostgresLogCatalog,
    private val tables: PostgresEventLogTables,
    private val logRows: PostgresLogRows,
) {
    /** The filtered tails' SQL by shape, each built once: at most about [MAX_CACHED_SHAPES] of them. */
    private val filteredTails = ConcurrentHashMap<FilteredShape, String>()

    /**
     * One read of the tail after [last]: the contiguous run of entries from `last + 1`, and whether to read again at
     * once. A run shorter than the partition's counter calls for means an aggregate table this log does not know yet:
     * it reads the registry and, when that finds new tables, reads again at once.
     *
     * With [aggregates] named, the batch holds their entries alone, and the rows of the others are read by position,
     * their payloads never sent ([filteredTail], #11619). The run is of the rows of every table all the same, so a
     * sequence no table holds stops it, whatever aggregate it is of ([TailBatch.through]).
     */
    fun readTail(
        connection: Connection,
        partition: Int,
        last: Long,
        aggregates: Set<String> = emptySet(),
    ): TailBatch {
        val known = catalog.known(connection)
        val whole = known.map { aggregates.isEmpty() || it.aggregate in aggregates }
        val entries = ArrayList<LogEntry>()
        var next = last + 1
        val head = connection.prepareStatement(sqlOf(known, whole)).use { query ->
            var index = 1
            query.setInt(index++, partition)
            known.forEach { _ ->
                query.setInt(index++, partition)
                query.setLong(index++, last)
                query.setInt(index++, tailBatch)
            }
            if (known.isNotEmpty()) {
                query.setInt(index, tailBatch)
            }
            query.executeQuery().use { rows ->
                var head: Long? = null
                while (rows.next()) {
                    head = rows.getLong("head")
                    val branch = rows.getInt("branch")
                    // No row past a gap continues the run, whatever it holds.
                    if (rows.wasNull() || rows.getLong("sequence") != next) break
                    if (whole[branch]) {
                        entries += logRows.entryOf(partition, known[branch].aggregate, rows)
                    }
                    next++
                }
                checkNotNull(head) { "The log of $context has no counter of partition $partition." }
            }
        }
        val through = next - 1
        val runSize = through - last
        val expected = minOf(head - last, tailBatch.toLong()).coerceAtLeast(0)
        val behind = runSize < expected
        val again = if (behind) {
            catalog.register(connection).map { it.base } != known.map { it.base }
        } else {
            runSize == tailBatch.toLong()
        }
        return TailBatch(entries, again, behind, head, through)
    }

    /** The tail of [known], those not [whole] read by position alone; [PostgresEventLogTables.tail] when all are. */
    private fun sqlOf(known: List<AggregateLogTable>, whole: List<Boolean>): String {
        if (whole.all { it }) return tables.tail(known)
        val shape = FilteredShape(known.map { it.base }, whole)
        filteredTails[shape]?.let { return it }
        val built = filteredTail(known, whole)
        return if (filteredTails.size < MAX_CACHED_SHAPES) filteredTails.putIfAbsent(shape, built) ?: built else built
    }

    /**
     * [PostgresEventLogTables.tail] with the same parameters and columns, the facts and the transport of each table
     * not [whole] typed `NULL`s ([POSITION_ONLY_FACTS]): its branch then needs nothing but the position key, whose
     * index answers it, and no payload is read or sent.
     */
    private fun filteredTail(known: List<AggregateLogTable>, whole: List<Boolean>): String {
        val branches = known.withIndex().joinToString(" UNION ALL ") { (index, table) ->
            val columns = if (whole[index]) {
                "${AggregateLogTable.FACTS}, transport"
            } else {
                "$POSITION_ONLY_FACTS, NULL::bytea AS transport"
            }
            "(SELECT $index AS branch, sequence, $columns FROM ${table.log} " +
                "WHERE partition = ? AND sequence > ? ORDER BY sequence LIMIT ?)"
        }
        return "SELECT counter.sequence AS head, entry.* FROM " +
            "(SELECT sequence FROM ${tables.partitions} WHERE partition = ?) AS counter " +
            "LEFT JOIN LATERAL (SELECT * FROM ($branches) AS merged ORDER BY sequence LIMIT ?) AS entry ON true " +
            "ORDER BY entry.sequence"
    }

    /** The tables of a filtered tail, by name in their order, and which of them it reads whole. */
    private data class FilteredShape(val tables: List<String>, val whole: List<Boolean>)

    /**
     * One read of a tail: its [entries], whether to read again at once, whether the counter is ahead of its run, the
     * counter, [head], as the read saw it, and the last sequence of its run ([through]): past the last entry when the
     * run ends with rows of aggregates not asked for, and the sequence it was read after when it found none.
     */
    class TailBatch(
        val entries: List<LogEntry>,
        val again: Boolean,
        val behind: Boolean,
        val head: Long,
        val through: Long = entries.lastOrNull()?.position?.sequence ?: 0L,
    )

    /**
     * The last sequence the counter of [partition] gave, null for a partition with none yet; a partition without its
     * counter row is refused: the store is damaged, and an empty head would be a wrong answer.
     */
    suspend fun head(partition: Int): Long? {
        require(partition in 0 until partitions) { "No partition $partition among $partitions." }
        return dispatcher.jdbc {
            dataSource.autoCommitted { connection ->
                connection.prepareStatement(tables.head).use { query ->
                    query.setInt(1, partition)
                    query.executeQuery().use { rows ->
                        check(rows.next()) { "The log of $context has no counter of partition $partition." }
                        rows.getLong(1).takeIf { it > 0 }
                    }
                }
            }
        }
    }

    /**
     * The last sequence the counter of each of [partitions] gave, null for one with none yet, in one statement; a
     * partition without its counter row is refused, as [head] refuses one.
     */
    suspend fun heads(partitions: Collection<Int>): Map<Int, Long?> {
        partitions.forEach { require(it in 0 until this.partitions) { "No partition $it among ${this.partitions}." } }
        if (partitions.isEmpty()) {
            return emptyMap()
        }
        val wanted = partitions.distinct()
        val heads = dispatcher.jdbc {
            dataSource.autoCommitted { connection ->
                connection.prepareStatement(tables.heads).use { query ->
                    query.setArray(1, connection.createArrayOf("integer", wanted.toTypedArray()))
                    query.executeQuery().use { rows ->
                        buildMap { while (rows.next()) put(rows.getInt(1), rows.getLong(2).takeIf { it > 0 }) }
                    }
                }
            }
        }
        val missing = wanted.filterNot(heads::containsKey)
        check(missing.isEmpty()) { "The log of $context has no counter of partition ${missing.min()}." }
        return wanted.associateWith { heads[it] }
    }

    private companion object {
        /** The most shapes of filtered tails whose SQL is kept; that of one past them is built at each read. */
        const val MAX_CACHED_SHAPES = 512

        /** The columns of [AggregateLogTable.FACTS] that are not `text`. */
        private val TYPES = mapOf(
            "version" to "integer",
            "commit_time" to "bigint",
            "events" to "jsonb",
            "operator_acted_elsewhere" to "boolean",
            "access" to "jsonb",
            "access_version" to "integer",
            "access_as_of_epoch" to "integer",
        )

        /** [AggregateLogTable.FACTS], column for column, each a `NULL` of its type: a row that is a position alone. */
        val POSITION_ONLY_FACTS: String = AggregateLogTable.FACTS.split(", ").joinToString(", ") { column ->
            "NULL::${TYPES[column] ?: "text"} AS $column"
        }
    }
}

/**
 * Whether one tail of [partition] in the log of [context] is stalled: moving no further while its partition's counter is
 * past what it read ([PostgresTailReads.TailBatch.behind]). A tail meets that only when no table it reads holds the next
 * entry: a commit's counter and entries are seen together, and a table another node registered since is read again at
 * once. So an entry's table that is not in the registry, or an entry deleted by hand; the tail never steps over it.
 * After [warnAfter] of it, it warns, naming the partition, the sequence it waits for and the counter, and again each
 * [warnAfter] the stall lasts. The log's own logger warns, so an operator finds it under the log's name.
 */
internal class TailStall(
    private val context: String,
    private val partition: Int,
    private val warnAfter: Duration,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    /** Since when the tail has not moved behind its counter, and when it last warned; null while it is not stalled. */
    private var stalledAt: TimeMark? = null
    private var warnedAt: TimeMark? = null

    /**
     * Takes [batch], read after [last]: a stall that lasts [warnAfter] since it began, or since its last warning, warns.
     * A run of aggregates a filtered tail passes over moves it, so it is no stall, though it holds no entry.
     */
    fun observe(batch: PostgresTailReads.TailBatch, last: Long) {
        if (!batch.behind || batch.through > last) {
            stalledAt = null
            warnedAt = null
            return
        }
        val began = stalledAt ?: timeSource.markNow().also { stalledAt = it }
        val due = (warnedAt ?: began).elapsedNow() >= warnAfter
        if (due) {
            logger.warn(
                "The tail of partition {} of the log of {} has waited {} for sequence {}: the partition's counter is " +
                    "at {}, but no log table that {} lists holds that entry, so its subscriptions read no further. " +
                    "Its table has no record there, or the entry was deleted.",
                partition,
                context,
                began.elapsedNow().inWholeSeconds.seconds,
                last + 1,
                batch.head,
                PostgresEventLogTables.REGISTRY,
            )
            warnedAt = timeSource.markNow()
        }
    }

    private companion object {
        val logger = LoggerFactory.getLogger(PostgresEventLog::class.java)
    }
}
