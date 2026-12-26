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

package me.ahoo.wow.example.eshop.e2e.soak

import me.ahoo.wow.example.eshop.e2e.json
import tools.jackson.databind.JsonNode
import java.sql.Connection
import java.sql.ResultSet

/**
 * What the soak reads from a context's PostgreSQL database, in the PostgreSQL backend's layout (format 1): the log
 * tables `wow_log__<context>__<aggregate>` the registry `wow_log_aggregate` lists, the partition counters
 * `wow_log_partition__<context>`, the snapshots `wow_snapshot__<context>__<aggregate>`, the checkpoints
 * `wow_checkpoint` and the failure ledger `wow_failure_ledger`. A table not created yet reads as empty.
 */
class SoakDatabase(private val connection: Connection, val context: String) {
    private val contextPart = "eshop_$context"

    /** The log table of each aggregate type of the context. */
    fun logTables(): Map<String, String> = query(
        "SELECT aggregate, log_table FROM wow_log_aggregate WHERE context = ?",
        "eshop-$context",
    ) { it.getString(1) to it.getString(2) }.toMap()

    /** The checkpoints: `service|group|incarnation|subscription|partition` to position. */
    fun checkpoints(): Map<String, Long> = query(
        "SELECT service, lease_group, incarnation, subscription, partition, position FROM wow_checkpoint",
    ) {
        "${it.getString(1)}|${it.getString(2)}|${it.getString(3)}|${it.getString(4)}|${it.getInt(5)}" to it.getLong(6)
    }.toMap()

    /**
     * The leases (`wow_lease`): `service|group|partition` to its owner and when it expires (epoch milliseconds, 0
     * released).
     */
    fun leases(): Map<String, Pair<String, Long>> = query(
        "SELECT service, lease_group, partition, owner, expires_at FROM wow_lease",
    ) { "${it.getString(1)}|${it.getString(2)}|${it.getInt(3)}" to (it.getString(4) to it.getLong(5)) }.toMap()

    /** The aggregate types of the context whose access walk (the registry's `access_walk`) is not completed. */
    fun walksDue(): Set<String> = query(
        "SELECT aggregate FROM wow_log_aggregate WHERE context = ? AND access_walk IS NOT NULL " +
            "AND NOT coalesce((access_walk ->> 'completed')::boolean, false)",
        "eshop-$context",
    ) { it.getString(1) }.toSet()

    /** The lease group of the access walk of [aggregate], one partition, as [leases] keys it: `service|group`. */
    fun walkLeaseGroup(aggregate: String): String = "eshop-$context-service|eshop-$context#access-walk/$aggregate"

    /**
     * The parked entries, keyed by subscription and aggregate: not those that park nothing any more and only keep what
     * an operator skipped, until the checkpoint is past it.
     */
    fun parked(): Map<String, Map<String, Any?>> = query(
        "SELECT subscription, context, aggregate, tenant_id, aggregate_id, from_version, reason, failed_at " +
            "FROM wow_failure_ledger WHERE parked",
    ) { row ->
        val key = "${row.getString(1)}|${row.getString(2)}.${row.getString(3)}|${row.getString(5)}"
        key to linkedMapOf<String, Any?>(
            "database" to context,
            "subscription" to row.getString(1),
            "aggregate" to "${row.getString(2)}.${row.getString(3)}",
            "aggregateId" to row.getString(5),
            "fromVersion" to row.getInt(6),
            "reason" to row.getString(7).take(REASON),
            "failedAt" to row.getLong(8),
        )
    }.toMap()

    /**
     * Each partition's head and what the log tables hold of it, in one statement and so one snapshot: a partition
     * whose entries are not exactly the sequences 1..head once each.
     */
    fun partitionGaps(tables: Collection<String>): List<Map<String, Any?>> {
        if (tables.isEmpty()) return emptyList()
        val union = tables.joinToString(" UNION ALL ") { "SELECT partition, sequence FROM \"$it\"" }
        val sql = "SELECT p.partition, p.sequence, coalesce(e.n, 0), coalesce(e.d, 0), coalesce(e.mn, 0), " +
            "coalesce(e.mx, 0) FROM \"wow_log_partition__${contextPart}\" p LEFT JOIN (SELECT partition, count(*) n, " +
            "count(DISTINCT sequence) d, min(sequence) mn, max(sequence) mx FROM ($union) u GROUP BY partition) e " +
            "ON e.partition = p.partition"
        return query(sql) { row ->
            val head = row.getLong(2)
            val count = row.getLong(3)
            val distinct = row.getLong(4)
            val min = row.getLong(5)
            val max = row.getLong(6)
            val contiguous = count == head && distinct == count && (count == 0L || (min == 1L && max == head))
            if (contiguous) {
                null
            } else {
                linkedMapOf<String, Any?>(
                    "context" to context,
                    "partition" to row.getInt(1),
                    "head" to head,
                    "entries" to count,
                    "distinct" to distinct,
                    "min" to min,
                    "max" to max,
                )
            }
        }.filterNotNull()
    }

    /** The aggregates of [table] whose versions are not exactly 1..max once each. */
    fun versionGaps(table: String): List<Map<String, Any?>> = query(
        "SELECT tenant_id, aggregate_id, count(*), min(version), max(version) FROM \"$table\" WHERE $STREAMS " +
            "GROUP BY 1, 2 " +
            "HAVING count(*) <> max(version) OR min(version) <> 1 OR count(DISTINCT version) <> count(*)",
    ) { row ->
        linkedMapOf<String, Any?>(
            "table" to table,
            "aggregateId" to row.getString(2),
            "versions" to row.getLong(3),
            "min" to row.getInt(4),
            "max" to row.getInt(5),
        )
    }

    /** The ids of the aggregates [table] holds. */
    fun aggregateIds(table: String): Set<String> =
        query("SELECT DISTINCT aggregate_id FROM \"$table\" WHERE $STREAMS") { it.getString(1) }.toSet()

    /** The tenant, id and version of each commit of [commandType] [table] holds. */
    fun commitsOf(table: String, commandType: String): List<Triple<String, String, Int>> = query(
        "SELECT tenant_id, aggregate_id, version FROM \"$table\" WHERE command_type = ?",
        commandType,
    ) { Triple(it.getString(1), it.getString(2), it.getInt(3)) }

    /** The causation ids of the first commits [table] holds. */
    fun firstCauses(table: String): Set<String> =
        query("SELECT causation_id FROM \"$table\" WHERE version = 1 AND causation_id IS NOT NULL") {
            it.getString(1)
        }.toSet()

    /** How many aggregates [table] holds. */
    fun aggregateCount(table: String): Long =
        query("SELECT count(DISTINCT (tenant_id, aggregate_id)) FROM \"$table\" WHERE $STREAMS") { it.getLong(1) }
            .single()

    /** The aggregates of the log [table] whose snapshot is missing or not at their last version. */
    fun snapshotsBehind(table: String): List<Map<String, Any?>> {
        val snapshots = table.replaceFirst("wow_log__", "wow_snapshot__")
        return query(
            "SELECT l.aggregate_id, l.v, s.version FROM (SELECT tenant_id, aggregate_id, max(version) v FROM \"$table\" " +
                "WHERE $STREAMS GROUP BY 1, 2) l LEFT JOIN \"$snapshots\" s ON s.tenant_id = l.tenant_id AND " +
                "s.aggregate_id = l.aggregate_id WHERE s.version IS DISTINCT FROM l.v",
        ) { row ->
            linkedMapOf<String, Any?>(
                "table" to snapshots,
                "aggregateId" to row.getString(1),
                "logVersion" to row.getInt(2),
                "snapshotVersion" to row.getObject(3),
            )
        }
    }

    /** The snapshot states of [table]'s aggregate type: aggregate id to its state. */
    fun snapshotStates(table: String): Map<String, JsonNode> =
        query("SELECT aggregate_id, state FROM \"${snapshotTable(table)}\"") { row ->
            row.getString(1) to json.readTree(row.getString(2))
        }.toMap()

    /** The snapshot `status` field of each aggregate of [table], without parsing full snapshot trees. */
    fun snapshotStatuses(table: String): Map<String, String?> =
        query("SELECT aggregate_id, state ->> 'status' FROM \"${snapshotTable(table)}\"") { row ->
            row.getString(1) to row.getString(2)
        }.toMap()

    /** The aggregate ids of [table]'s snapshots, in sorted order. */
    fun snapshotIds(table: String): List<String> =
        query("SELECT aggregate_id FROM \"${snapshotTable(table)}\" ORDER BY aggregate_id") { it.getString(1) }

    /** The snapshot state of a single aggregate [aggregateId] of [table], or null if absent. */
    fun snapshotState(table: String, aggregateId: String): JsonNode? =
        query("SELECT state FROM \"${snapshotTable(table)}\" WHERE aggregate_id = ?", aggregateId) { row ->
            json.readTree(row.getString(1))
        }.singleOrNull()

    /** The owner (`owner_id`) of each aggregate of [table]'s snapshots, by id: an order's buyer. */
    fun snapshotOwners(table: String): Map<String, String?> =
        query("SELECT aggregate_id, owner_id FROM \"${snapshotTable(table)}\"") { row ->
            row.getString(1) to row.getString(2)
        }.toMap()

    /** Every commit of [table], by aggregate in version order. */
    fun commits(table: String): Map<String, List<Commit>> {
        val grouped = LinkedHashMap<String, List<Commit>>()
        forEachAggregateCommits(table) { id, commits -> grouped[id] = commits.toList() }
        return grouped
    }

    /**
     * Streams every commit of [table] in `(aggregate_id, version)` order through a server-side JDBC cursor
     * (`autoCommit = false` + `fetchSize`) so long runs do not buffer the whole log in the test JVM (#7188).
     */
    fun forEachCommit(table: String, onCommit: (Commit) -> Unit) {
        stream(
            "SELECT aggregate_id, version, request_id, events FROM \"$table\" WHERE $STREAMS " +
                "ORDER BY aggregate_id, version",
        ) { row ->
            onCommit(readCommit(row))
        }
    }

    /**
     * Streams [table] one aggregate at a time in version order, invoking [onAggregate] with each aggregate's commits
     * before advancing to the next aggregate so only one aggregate's commits are held in memory at a time (#7188).
     */
    fun forEachAggregateCommits(table: String, onAggregate: (String, List<Commit>) -> Unit) {
        var currentId: String? = null
        val group = ArrayList<Commit>()
        forEachCommit(table) { commit ->
            val previous = currentId
            if (previous != null && commit.aggregateId != previous) {
                onAggregate(previous, group)
                group.clear()
            }
            currentId = commit.aggregateId
            group.add(commit)
        }
        currentId?.let { onAggregate(it, group) }
    }

    /** Every commit of a single aggregate [aggregateId] in [table], in version order. */
    fun commitsOfAggregate(table: String, aggregateId: String): List<Commit> = query(
        "SELECT aggregate_id, version, request_id, events FROM \"$table\" WHERE aggregate_id = ? ORDER BY version",
        aggregateId,
    ) { readCommit(it) }

    /** Every request id of [table] with how many times it was committed, aggregated in SQL. */
    fun requestCounts(table: String): Map<String, Int> = query(
        "SELECT request_id, count(*) FROM \"$table\" WHERE $STREAMS GROUP BY request_id",
    ) { it.getString(1) to it.getInt(2) }.toMap()

    /** The request ids of [table] that match [pattern] (`LIKE`), with how many times each is there. */
    fun requestIds(table: String, pattern: String): Map<String, Int> = query(
        "SELECT request_id, count(*) FROM \"$table\" WHERE $STREAMS AND request_id LIKE ? GROUP BY request_id",
        pattern,
    ) { it.getString(1) to it.getInt(2) }.toMap()

    private fun snapshotTable(logTable: String): String = logTable.replaceFirst("wow_log__", "wow_snapshot__")

    private fun readCommit(row: ResultSet): Commit {
        val events = json.readTree(row.getString(4)).values().map { event ->
            val name = event["name"].asString()
            Event(name.substringAfterLast('.'), event["body"], system = name.startsWith(SYSTEM_PREFIX))
        }
        return Commit(row.getString(1), row.getInt(2), row.getString(3), events)
    }

    private fun <T> query(sql: String, vararg parameters: Any, row: (ResultSet) -> T): List<T> {
        if (!tablesExist(sql)) return emptyList()
        return connection.prepareStatement(sql).use { statement ->
            parameters.forEachIndexed { index, parameter -> statement.setObject(index + 1, parameter) }
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(row(rows)) }
            }
        }
    }

    /**
     * Streams [sql] using a forward-only cursor with [FETCH_SIZE] rows per round-trip. PostgreSQL JDBC honors
     * `fetchSize` only inside a transaction (`autoCommit = false`), so auto-commit is temporarily disabled when set
     * and restored afterwards.
     */
    private fun stream(sql: String, vararg parameters: Any, onRow: (ResultSet) -> Unit) {
        if (!tablesExist(sql)) return
        val restoreAutoCommit = connection.autoCommit
        if (restoreAutoCommit) {
            connection.autoCommit = false
        }
        try {
            connection.prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY).use { statement ->
                statement.fetchSize = FETCH_SIZE
                parameters.forEachIndexed { index, parameter -> statement.setObject(index + 1, parameter) }
                statement.executeQuery().use { rows ->
                    while (rows.next()) onRow(rows)
                }
            }
        } finally {
            if (restoreAutoCommit) {
                runCatching { connection.commit() }
                connection.autoCommit = true
            }
        }
    }

    /** Whether the tables [sql] reads from exist: a context's tables appear as its nodes first use them. */
    private fun tablesExist(sql: String): Boolean = TABLE.findAll(sql).map { it.groupValues[1] + it.groupValues[2] }
        .filter { it.startsWith("wow_") }
        .distinct()
        .all { table ->
            connection.prepareStatement("SELECT to_regclass(?) IS NOT NULL").use { statement ->
                statement.setString(1, "\"$table\"")
                statement.executeQuery().use { rows -> rows.next() && rows.getBoolean(1) }
            }
        }

    /** A commit of an aggregate: its version, its request id and its events. */
    data class Commit(val aggregateId: String, val version: Int, val requestId: String, val events: List<Event>)

    /** An event: its simple name, its payload, and whether it is a system event (`wow.schedule.ScheduleSet`, ...). */
    data class Event(val name: String, val payload: JsonNode, val system: Boolean = false)

    private companion object {
        const val REASON = 500
        const val FETCH_SIZE = 500

        /** The streams of a log table, not the voids of requests (#8491), which have no version. */
        const val STREAMS = "version IS NOT NULL"

        /** The prefix of the system events the kernel commits beside the domain's (decision D198). */
        const val SYSTEM_PREFIX = "wow."
        val TABLE = Regex("""(?:FROM|JOIN)\s+(?:"([a-z0-9_]+)"|([a-z0-9_]+))""")
    }
}
