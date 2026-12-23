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
import kotlinx.coroutines.CancellationException

/** A schema or format refusal from [ClickHouseSink.prepare], kept as an [IllegalStateException] and cached across retries. */
internal class SchemaRefusalException(message: String) : IllegalStateException(message)

/**
 * DDL creation, additive schema migration, TTL synchronization, and schema validation for [ClickHouseSink].
 */
internal class ClickHouseSinkTables(private val schema: ClickHouseSinkSchema) {
    /** Whether a newer writer's flat view was found at the last check: logged when it changes. */
    @Volatile
    private var superseded = false

    /** The lineage of the flat view as its comment keeps it; empty when there is no view. */
    suspend fun lineage(active: ClickHouseStatements): FlatLineage =
        FlatLineage.of(active.comment(schema.database, schema.stateFlat))

    /**
     * Checks whether all Sink objects and `wow_catalog` already exist and validate cleanly in [active], allowing
     * `ddl=auto` to skip redundant `CREATE ... IF NOT EXISTS` DDL statements during steady-state rechecks and restarts.
     * Returns the flat view's lineage when everything is already valid, or null when DDL creation/migration is needed.
     */
    suspend fun alreadyValidLineage(active: ClickHouseStatements): FlatLineage? {
        if (active.comment(schema.database, ClickHouseCatalog.TABLE) == null) {
            return null
        }
        val catalogCols = active.columns(schema.database, ClickHouseCatalog.TABLE)
        val isSinkCatalog = catalogCols.any { it.name == "format" } && catalogCols.any { it.name == "fingerprint" }
        if (isSinkCatalog && ClickHouseCatalog.lacking(catalogCols).isNotEmpty()) {
            return null
        }
        val lineage = lineage(active)
        val fingerprint = schema.flatFingerprint
        if (lineage.current != fingerprint && !lineage.supersedes(fingerprint)) {
            return null
        }
        val newer = lineage.supersedes(fingerprint)
        for (expected in schema.expected) {
            if (expected.engine != null && active.engine(schema.database, expected.name) == null) {
                return null
            }
            if (problemOf(expected, newer, active) != null) {
                return null
            }
        }
        return lineage
    }

    /**
     * Creates what is missing, and the flat view unless its lineage has this writer's definition already or a newer
     * one ([FlatLineage.supersedes]). Returns the flat view's lineage.
     */
    suspend fun create(active: ClickHouseStatements): FlatLineage {
        // A table or view of the Sink's names that is not the Sink's is refused before anything is created: a view's
        // statement over it would fail ClickHouse's own analysis first, which names neither it nor the remedy.
        val foreign = schema.expected.filter { it.name != schema.stateFlat }.mapNotNull { foreignProblemOf(it, active) }
        if (foreign.isNotEmpty()) {
            throw refusal(foreign)
        }
        active.execute(ClickHouseCatalog.ddl(schema.database))
        addCatalogColumns(active)
        // Before the views are created: a view selects the columns a table made before them lacks.
        addStored(active)
        schema.ddl.forEach { active.execute(it) }
        addComputed(active)
        changeTtl(active)
        val lineage = lineage(active)
        val fingerprint = schema.flatFingerprint
        if (lineage.current == fingerprint || lineage.supersedes(fingerprint)) {
            return lineage
        }
        return lineage.then(fingerprint).also { active.execute(schema.flatView(it)) }
    }

    fun recordSuperseded(lineage: FlatLineage): Boolean {
        val newer = lineage.supersedes(schema.flatFingerprint)
        if (newer != superseded) {
            superseded = newer
            if (newer) {
                logger.warn {
                    "The flat view ${schema.database}.${schema.stateFlat} is a newer writer's (definitions " +
                        "${lineage.fingerprints}, this one's ${schema.flatFingerprint}): left as it is."
                }
            }
        }
        return newer
    }

    suspend fun validate(lineage: FlatLineage, active: ClickHouseStatements) {
        val newer = recordSuperseded(lineage)
        val problems = schema.expected.mapNotNull { expected -> problemOf(expected, newer, active) }
        if (problems.isNotEmpty()) {
            throw refusal(problems)
        }
    }

    /**
     * Adds additive columns introduced within `wow_catalog` format 1 that an existing catalog table lacks, leaving
     * existing and operator-defined columns untouched; a failure is logged and never fails the Sink's writes.
     */
    private suspend fun addCatalogColumns(active: ClickHouseStatements) {
        val actual = active.columns(schema.database, ClickHouseCatalog.TABLE)
        if (actual.none { it.name == "format" } || actual.none { it.name == "fingerprint" }) {
            return
        }
        val lacking = ClickHouseCatalog.lacking(actual)
        if (lacking.isEmpty()) {
            return
        }
        val engine = active.engine(schema.database, ClickHouseCatalog.TABLE)
        ClickHouseCatalog.addColumns(schema.database, lacking, engine).forEach { sql ->
            try {
                active.execute(sql)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (
                @Suppress("TooGenericExceptionCaught") // Migrating wow_catalog never fails the Sink's writes.
                failure: Exception,
            ) {
                logger.warn(failure) { "Failed to migrate ${schema.database}.${ClickHouseCatalog.TABLE}: $sql" }
            }
        }
    }

    /**
     * Adds the stored columns Wow added within the format ([ClickHouseColumn.added]) that a table lacks, each with its
     * default; only to a table that is the Sink's, of its format and no other mismatch ([ClickHouseObject.mismatch]).
     * Any other is left as it is, and [validate] refuses it.
     */
    private suspend fun addStored(active: ClickHouseStatements) {
        schema.expected.filter { it.columns != null }.forEach { expected ->
            if (!ClickHouseSinkSchema.hasFormat(active.comment(schema.database, expected.name))) {
                return@forEach
            }
            val actual = active.columns(schema.database, expected.name)
            if (expected.mismatch(actual) == null) {
                schema.addStoredColumns(expected.name, expected.lacking(actual)).forEach { active.execute(it) }
            }
        }
    }

    /**
     * Adds the computed columns `_state` lacks (a property, or an access attribute, declared since it was created),
     * before the flat view selects them; only to a `_state` that is the Sink's, of its format, its stored columns and
     * no computed column of another definition. Any other is left as it is, and [validate] refuses it.
     */
    private suspend fun addComputed(active: ClickHouseStatements) {
        val expected = schema.expected.first { it.name == schema.state }
        if (!ClickHouseSinkSchema.hasFormat(active.comment(schema.database, schema.state))) {
            return
        }
        val actual = active.columns(schema.database, schema.state)
        if (expected.mismatch(actual) == null) {
            schema.addColumns(expected.missing(actual)).forEach { active.execute(it) }
        }
    }

    /**
     * Gives each history table the TTL `history.ttl` says, when it keeps its rows for another time
     * ([ClickHouseSinkSchema.ttlStatement]); only to a table that is the Sink's, of its format, its columns and its
     * engine. Any other is left as it is, and [validate] refuses it.
     */
    private suspend fun changeTtl(active: ClickHouseStatements) {
        schema.expected.filter { it.engine != null }.forEach { expected ->
            val ttl = ttlStatementOf(expected, active) ?: return@forEach
            if (foreignProblemOf(expected, active) == null) {
                active.execute(ttl)
            }
        }
    }

    /** The statement that gives the table [expected] its TTL, or null when it has it or does not exist. */
    private suspend fun ttlStatementOf(expected: ClickHouseObject, active: ClickHouseStatements): String? {
        val engine = expected.engine ?: return null
        val actual = active.engine(schema.database, expected.name) ?: return null
        return schema.ttlStatement(expected.name, engine, actual).takeIf { engine.ttlDiffers(actual) }
    }

    /** Why the table [expected] keeps its rows otherwise than the Sink's ([ClickHouseEngine.mismatch]), its TTL aside. */
    private suspend fun engineProblemOf(expected: ClickHouseObject, active: ClickHouseStatements): String? {
        val engine = expected.engine ?: return null
        val actual = active.engine(schema.database, expected.name) ?: return null
        return engine.mismatch(actual)?.let { "${expected.name} $it" }
    }

    /**
     * Why the materialized view [expected] differs from the Sink's ([ClickHouseMaterializedView.mismatch]), resolving
     * its source and target tables through any `Distributed` tables in front of local ones.
     */
    private suspend fun viewProblemOf(expected: ClickHouseObject, active: ClickHouseStatements): String? {
        if (expected.view == null) return null
        val actual = active.view(schema.database, expected.name) ?: return "${expected.name} does not exist"
        val source = resolvedTable(schema.stateEvents, active)
        val target = resolvedTable(if (expected.name == schema.stateView) schema.state else schema.events, active)
        val expectedView = checkNotNull(schema.expectedView(expected.name, source, target))
        return expectedView.mismatch(actual)?.let { "${expected.name} $it" }
    }

    /** The physical table behind [name]: its local table when [name] is `Distributed`, else [name] in this database. */
    private suspend fun resolvedTable(name: String, active: ClickHouseStatements): String =
        active.engine(schema.database, name)?.table ?: schema.qualified(name)

    /** The refusal of the tables for [problems], which names the remedy. */
    private fun refusal(problems: List<String>): SchemaRefusalException = SchemaRefusalException(
        "The ClickHouse tables of ${schema.type} in ${schema.database} are not the Sink's: " +
            "${problems.joinToString("; ")}. They hold nothing the log does not: drop them, and raise the Sink's " +
            "generation (wow.clickhouse.sink.generation, or its store's sink.generation), whose new subscriptions " +
            "fill them again from the log.",
    )

    /**
     * Why the table or view [expected], which exists, is of another format or layout ([ClickHouseObject.mismatch]),
     * keeps its rows by another engine, order or partition ([ClickHouseEngine.mismatch]), or is a materialized view of
     * another engine, target or query ([ClickHouseMaterializedView.mismatch]), or null when it does not exist or is the
     * Sink's, what it lacks of the format and its TTL being `auto`'s to add and change.
     */
    private suspend fun foreignProblemOf(expected: ClickHouseObject, active: ClickHouseStatements): String? {
        val comment = active.comment(schema.database, expected.name) ?: return null
        if (!ClickHouseSinkSchema.hasFormat(comment)) {
            return "${expected.name} is not of format ${ClickHouseSinkSchema.FORMAT}"
        }
        expected.columns?.let { expected.mismatch(active.columns(schema.database, expected.name)) }
            ?.let { return it }
        engineProblemOf(expected, active)?.let { return it }
        return viewProblemOf(expected, active)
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
    private suspend fun problemOf(
        expected: ClickHouseObject,
        newer: Boolean,
        active: ClickHouseStatements,
    ): String? {
        val name = expected.name
        val comment = active.comment(schema.database, name) ?: return "$name does not exist"
        if (!ClickHouseSinkSchema.hasFormat(comment)) {
            return "$name is not of format ${ClickHouseSinkSchema.FORMAT}"
        }
        viewProblemOf(expected, active)?.let { return it }
        if (expected.columns == null || newer && name == schema.stateFlat) {
            return null
        }
        val actual = active.columns(schema.database, name)
        expected.mismatch(actual)?.let { return it }
        engineProblemOf(expected, active)?.let { return it }
        ttlStatementOf(expected, active)?.let { statement ->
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
        val logger = KotlinLogging.logger {}
    }
}
