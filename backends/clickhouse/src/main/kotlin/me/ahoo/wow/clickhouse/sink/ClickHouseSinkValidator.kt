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

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.spi.sink.SinkCheckpoints
import me.ahoo.wow.spi.sink.SinkDestinationRemovedException

/**
 * Validates a [ClickHouseSink]'s tables, views, formats, engines, TTLs and flat-view lineage against [schema].
 */
internal class ClickHouseSinkValidator(
    private val schema: ClickHouseSinkSchema,
    private val statements: ClickHouseStatements,
) {
    /** Whether the flat view was seen as a newer writer's already, so the benign warning logs once. */
    @Volatile
    private var superseded = false

    /** Last logged missing-column repair `(missingColumns, repairSql)` for a superseded flat view. */
    @Volatile
    private var lastSupersededRepair: Pair<List<String>, String>? = null

    /** Health details for a superseded flat view lacking expected columns; null when none are missing. */
    @Volatile
    private var flatViewIssue: Map<String, Any?>? = null

    fun healthIssues(): Map<String, Any?> = flatViewIssue?.let { mapOf(ClickHouseSink.FLAT_VIEW_ISSUE to it) } ?: emptyMap()

    /**
     * Refuses preparation when any table or materialized view holding log rows (everything in
     * [ClickHouseSinkSchema.expected] except `_state_flat`, which holds no rows of its own) is missing while a
     * checkpoint of this sink generation ([processor]) has already advanced past `0`: the destination was removed under
     * the sink and must not be recreated empty.
     */
    suspend fun checkNotRemoved(
        processor: String,
        sinkCheckpoints: SinkCheckpoints?,
        cause: Throwable? = null,
    ) {
        if (sinkCheckpoints == null) return
        val missing = schema.expected
            .filter { it.name != schema.stateFlat }
            .map { it.name }
            .filter { statements.comment(schema.database, it) == null }
        if (missing.isEmpty()) return
        if (sinkCheckpoints.hasAdvanced(schema.type, processor)) {
            throw SinkDestinationRemovedException(
                "The ClickHouse sink destination(s) of ${schema.type} in ${schema.database} were removed " +
                    "(${missing.joinToString(", ")}) after checkpoints of $processor advanced past 0, and are not " +
                    "recreated empty. Raise the sink generation (wow.clickhouse.sink.generation) and restart the " +
                    "nodes to fill the warehouse again from the log.",
                cause,
            )
        }
    }

    /** Refuses any expected table or view whose comment declares a format other than [ClickHouseSinkSchema.FORMAT]. */
    suspend fun checkFormats() {
        val expected = ClickHouseSinkSchema.FORMAT.toString()
        val other = schema.expected.mapNotNull { obj ->
            val found = ClickHouseSinkSchema.formatOf(statements.comment(schema.database, obj.name))
            if (found != null && found != expected) "${obj.name} (format $found)" else null
        }
        if (other.isNotEmpty()) {
            throw IllegalStateException(
                "The ClickHouse tables of ${schema.type} in ${schema.database} are of another format " +
                    "(${other.joinToString(", ")}), where this version writes format $expected. " +
                    "Use the version of Wow that created them.",
            )
        }
    }

    suspend fun validate(lineage: FlatLineage) {
        val newer = lineage.supersedes(schema.flatFingerprint)
        val problems = schema.expected.mapNotNull { expected -> problemOf(expected, newer) }
        if (problems.isNotEmpty()) {
            throw refusal(problems)
        }
        checkSupersededFlatView(lineage, newer)
    }

    /** The statement that gives the table [expected] its TTL, or null when it has it or does not exist. */
    suspend fun ttlStatementOf(expected: ClickHouseObject): String? {
        val engine = expected.engine ?: return null
        val actual = statements.engine(schema.database, expected.name) ?: return null
        return schema.ttlStatement(expected.name, engine, actual).takeIf { engine.ttlDiffers(actual) }
    }

    /**
     * Why the table or view [expected], which exists, is of another format or layout ([ClickHouseObject.mismatch]),
     * keeps its rows by another engine, order or partition ([ClickHouseEngine.mismatch]), or is a materialized view of
     * another engine, target or query ([ClickHouseMaterializedView.mismatch]), or null when it does not exist or is the
     * Sink's, what it lacks of the format and its TTL being `auto`'s to add and change.
     */
    suspend fun foreignProblemOf(expected: ClickHouseObject): String? {
        val comment = statements.comment(schema.database, expected.name) ?: return null
        if (!ClickHouseSinkSchema.hasFormat(comment)) {
            return "${expected.name} is not of format ${ClickHouseSinkSchema.FORMAT}"
        }
        expected.columns?.let { expected.mismatch(statements.columns(schema.database, expected.name)) }
            ?.let { return it }
        engineProblemOf(expected)?.let { return it }
        return viewProblemOf(expected)
    }

    /** The refusal of the tables for [problems], which names the remedy. */
    fun refusal(problems: List<String>): IllegalStateException = IllegalStateException(
        "The ClickHouse tables of ${schema.type} in ${schema.database} are not the Sink's: " +
            "${problems.joinToString("; ")}. They hold nothing the log does not: drop them, and raise the Sink's " +
            "generation (wow.clickhouse.sink.generation, or its store's sink.generation), whose new subscriptions " +
            "fill them again from the log.",
    )

    /** Why the table [expected] keeps its rows otherwise than the Sink's ([ClickHouseEngine.mismatch]), its TTL aside. */
    private suspend fun engineProblemOf(expected: ClickHouseObject): String? {
        val engine = expected.engine ?: return null
        val actual = statements.engine(schema.database, expected.name) ?: return null
        return engine.mismatch(actual)?.let { "${expected.name} $it" }
    }

    /**
     * Why the materialized view [expected] differs from the Sink's ([ClickHouseMaterializedView.mismatch]), resolving
     * its source and target tables through any `Distributed` tables in front of local ones.
     */
    private suspend fun viewProblemOf(expected: ClickHouseObject): String? {
        if (expected.view == null) return null
        val actual = statements.view(schema.database, expected.name) ?: return "${expected.name} does not exist"
        val source = resolvedTable(schema.stateEvents)
        val target = resolvedTable(if (expected.name == schema.stateView) schema.state else schema.events)
        val expectedView = checkNotNull(schema.expectedView(expected.name, source, target))
        return expectedView.mismatch(actual)?.let { "${expected.name} $it" }
    }

    /** The physical table behind [name]: its local table when [name] is `Distributed`, else [name] in this database. */
    private suspend fun resolvedTable(name: String): String =
        statements.engine(schema.database, name)?.table ?: schema.qualified(name)

    private suspend fun checkSupersededFlatView(lineage: FlatLineage, newer: Boolean) {
        if (!newer) {
            superseded = false
            lastSupersededRepair = null
            flatViewIssue = null
            return
        }
        val flat = schema.expected.single { it.name == schema.stateFlat }
        val present = statements.columns(schema.database, schema.stateFlat).mapTo(HashSet()) { it.name }
        val missing = flat.columns.orEmpty().map { it.name }.filter { it !in present }
        if (missing.isEmpty()) {
            flatViewIssue = null
            lastSupersededRepair = null
            if (!superseded) {
                superseded = true
                logger.warn {
                    "The flat view ${schema.database}.${schema.stateFlat} is a newer writer's (definitions " +
                        "${lineage.fingerprints}, this one's ${schema.flatFingerprint}): left as it is."
                }
            }
            return
        }
        superseded = true
        flatViewIssue = linkedMapOf(
            "view" to "${schema.database}.${schema.stateFlat}",
            "missingColumns" to missing,
        )
        val repair = schema.flatView(lineage.then(schema.flatFingerprint))
        val key = missing to repair
        if (key != lastSupersededRepair) {
            lastSupersededRepair = key
            logger.warn {
                "The flat view ${schema.database}.${schema.stateFlat} is a newer writer's (definitions " +
                    "${lineage.fingerprints}, this one's ${schema.flatFingerprint}) and lacks " +
                    "${missing.joinToString()}: left as it is. Once no node of the other version runs, run:\n$repair"
            }
        }
    }

    /**
     * Why the table or view [expected] is not the Sink's, or null when it is: it does not exist, its comment does not
     * say the Sink's format, it is a materialized view of another engine, target or query
     * ([ClickHouseMaterializedView.mismatch]), it keeps its rows by another engine, order or partition
     * ([ClickHouseEngine.mismatch]) or for another time than `history.ttl` says, which `auto` changes and `validate`
     * names with the statement that changes it, its columns are not the Sink's ([ClickHouseObject.mismatch]), or it
     * lacks a stored column Wow added within the format or a computed column, which `auto` adds and `validate` names
     * with the statement that adds it. A flat view a [newer] writer replaced is checked by its comment alone.
     */
    private suspend fun problemOf(expected: ClickHouseObject, newer: Boolean): String? {
        val name = expected.name
        val comment = statements.comment(schema.database, name) ?: return "$name does not exist"
        if (!ClickHouseSinkSchema.hasFormat(comment)) {
            return "$name is not of format ${ClickHouseSinkSchema.FORMAT}"
        }
        viewProblemOf(expected)?.let { return it }
        if (expected.columns == null || newer && name == schema.stateFlat) {
            return null
        }
        val actual = statements.columns(schema.database, name)
        expected.mismatch(actual)?.let { return it }
        engineProblemOf(expected)?.let { return it }
        ttlStatementOf(expected)?.let { statement ->
            return "$name keeps its rows for another time than history.ttl says, which a Sink with ddl=auto " +
                "changes: $statement"
        }
        val lacking = expected.lacking(actual)
        val missing = expected.missing(actual)
        if (lacking.isEmpty() && missing.isEmpty()) {
            return null
        }
        val adding = schema.addStoredColumns(name, lacking) + schema.addColumns(missing)
        return "$name lacks ${(lacking.map { it.name } + missing.map { it.name }).joinToString()}, which a Sink " +
            "with ddl=auto adds: ${adding.joinToString("; ")}"
    }

    private companion object {
        private val logger = KotlinLogging.logger {}
    }
}
