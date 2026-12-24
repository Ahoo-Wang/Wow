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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.clickhouse.ClickHouseClients
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessStamps
import me.ahoo.wow.spi.sink.PreparableSink
import me.ahoo.wow.spi.sink.Sink
import me.ahoo.wow.spi.sink.StateSink
import me.ahoo.wow.spi.state.StateEventRecord
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * The [Sink] of one aggregate type into ClickHouse: each record, its state included ([StateSink]), one row of the
 * [schema]'s target table ([ClickHouseSinkSchema.target], [ClickHouseRows]), whose views fill the state and the events.
 *
 * - **Batches**: the sink subscription hands [write] the records of every aggregate's commits waiting together, at
 *   most [maxBatch] ([batchSize]): their runs, each aggregate's in version order ([Sink.maxBatch]). A write splits
 *   those records into `INSERT`s bounded by both [batchSize] rows and [maxBatchBytes] UTF-8 payload bytes (a single
 *   record larger than [maxBatchBytes] flushes any buffered rows first and inserts on its own). Single-record writes
 *   stream directly into the HTTP request; multi-record batches encode each row once into a chunk buffer bounded by
 *   [maxBatchBytes] per aggregate type, run one insert at a time per sink, and return once ClickHouse has acknowledged
 *   their records.
 * - **Paced** ([minWriteInterval], [insertInterval]): an insert starts no sooner than [insertInterval] after the
 *   previous one started, unless [batchSize] records are waiting, and the commits arriving meanwhile join it. Each
 *   insert makes a part in each table it reaches (the base table and the two views' tables, per month touched), so
 *   one insert per commit or per few would have ClickHouse make and merge thousands of parts a minute: unpaced, the
 *   inserts took 7 ms under the rc drill's load, 3,250 a minute of a few rows each, which a 2Gi ClickHouse refused
 *   (#6494). Paced, a node inserts at most once per interval per aggregate type under load; an idle sink inserts at
 *   once, and a backlog, in full batches, at full speed.
 * - **Idempotent by `ref@version`**: each insert carries a deduplication token, the record's id for a
 *   batch of one, else a digest of the batch's ids, so a retry of the same batch within the tables' deduplication
 *   window is dropped at once, the views' included. Paced, that window of 1,000 inserts covers about five minutes of
 *   them at one a second per node and type, where unpaced it covered some 18 s. Beyond it, and for a batch made up
 *   differently (a retry that other commits joined), the history tables are `ReplacingMergeTree`s keyed by
 *   `ref@version` ([ClickHouseSinkSchema]): a replayed record is merged away, and a read with `FINAL` sees it once.
 * - **DDL**: before its first write, and again once [recheckEvery] has passed since, the Sink creates
 *   or validates its tables as [ddl] says; a failure fails the write, which the subscription retries. The check
 *   repeated finds what changed since: a table dropped or altered fails the writes until it is as the Sink expects.
 *   A table or view is the Sink's when it has at least the columns the Sink expects, each of its type, and its
 *   comment says the Sink's format ([ClickHouseSinkSchema.FORMAT_COMMENT]); other columns, an operator's own or a later
 *   version's within the format, are no reason. `auto` creates what is missing with it, adds to an existing table only
 *   the columns Wow added within the format ([ClickHouseColumn.added]) and the computed ones, and leaves it otherwise
 *   as it is, so one of another format, or of another column's type or a column of the format missing, is refused.
 * - **The flat view across versions**: during a rolling upgrade, writers of two state schemas run at
 *   once. The view's comment keeps the fingerprints of the definitions it was created with ([FlatLineage]): a writer
 *   replaces it only when its own definition is newer than every one before it, so an older instance that restarts
 *   leaves a newer one's view as it is, reporting missing expected columns via [healthIssues] and logging a
 *   `CREATE OR REPLACE VIEW` repair statement rather than refusing writes.
 * - **Catalog**: once its tables are created or validated (at once with `ddl=none`), the Sink
 *   appends the [catalog] entries of its tables to the database's `wow_catalog` ([ClickHouseCatalog]), each with the
 *   table's current uuid; `auto` creates `wow_catalog` when it is missing. A table whose uuid the account cannot read
 *   gets no row, and a failed write is logged and never fails the Sink's write.
 */
@InternalWowApi
class ClickHouseSink internal constructor(
    val schema: ClickHouseSinkSchema,
    private val statements: ClickHouseStatements,
    private val ddl: Ddl = Ddl.AUTO,
    private val batchSize: Int = ClickHouseSinkOptions.DEFAULT_BATCH_SIZE,
    private val insertInterval: Duration = ClickHouseSinkOptions.DEFAULT_INSERT_INTERVAL,
    /** The `wow_catalog` entries of the tables, asked for when the Sink first describes them. */
    catalog: () -> List<CatalogEntry> = { emptyList() },
    private val recheckEvery: Duration = DEFAULT_RECHECK,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxBatchBytes: Int = ClickHouseSinkOptions.DEFAULT_MAX_BATCH_BYTES,
    /** One-shot advisory server version check run on first preparation. */
    private val checkServerVersion: suspend () -> Unit = {},
    /** Whether `remote_ip` and `user_agent` headers are written into the history table; false strips them. */
    private val includeClientFacts: Boolean = false,
) : Sink, StateSink, AccessStamps, PreparableSink {
    private val preparation = Mutex()
    private val stampSeq = AtomicLong(0L)
    private val instanceId: String = UUID.randomUUID().toString().replace("-", "").take(INSTANCE_ID_LENGTH)
    private val catalogWriter = ClickHouseCatalogWriter(schema, statements, catalog, instanceId)

    /** When the tables were last created or validated, by [clock]; null before the first time. */
    @Volatile
    private var checkedAt: Long? = null

    /** Whether a newer writer's flat view was found at the last check: logged when it changes. */
    @Volatile
    private var superseded = false

    /** Last logged missing-column repair `(missingColumns, repairSql)` for a superseded flat view. */
    @Volatile
    private var lastSupersededRepair: Pair<List<String>, String>? = null

    /** Health details for a superseded flat view lacking expected columns; null when none are missing. */
    @Volatile
    private var flatViewIssue: Map<String, Any?>? = null

    /** With `ddl=none`, whether the `wow_catalog` rows were described without failing; a failure is tried again. */
    @Volatile
    private var catalogTried = false

    init {
        require(batchSize >= 1) { "A batch holds at least one record." }
        require(maxBatchBytes >= 1) { "A batch allows at least one byte." }
        require(recheckEvery.isPositive()) { "The tables are checked again after a positive interval." }
        require(!insertInterval.isNegative()) { "The interval between two inserts is never negative." }
    }

    /** Held by the write that inserts: one insert at a time per sink. */
    private val inserting = Mutex()

    /** The most records a write takes: [batchSize], one `INSERT`. */
    override val maxBatch: Int get() = batchSize

    /** The least time between the starts of two inserts: [insertInterval]. */
    override val minWriteInterval: Duration get() = insertInterval

    /** Stamps only `<ctx>__<agg>__state` current state, not event history tables (`__state_events` / `__events`). */
    override val stampsHistory: Boolean get() = false

    override val prepared: Boolean
        get() = catalogWriter.issue == null && (if (ddl.checks) checkedAt != null else catalogTried)

    override fun preparationIssues(): Map<String, Any?> = catalogWriter.issues()

    override fun healthIssues(): Map<String, Any?> = flatViewIssue?.let { mapOf(FLAT_VIEW_ISSUE to it) } ?: emptyMap()

    override suspend fun write(records: List<StateEventRecord>) {
        if (records.isEmpty()) {
            return
        }
        HeldNumbers.require(records, schema.flatColumns)
        prepare()
        val table = schema.qualified(schema.target)
        val history = schema.aggregate.history
        inserting.withLock {
            ClickHouseRows.forEachBatch(
                records = records,
                batchSize = batchSize,
                maxBatchBytes = maxBatchBytes,
                history = history,
                includeClientFacts = includeClientFacts,
            ) { chunk, write ->
                insertChecked(table, tokenOf(chunk), write)
            }
        }
    }

    override suspend fun stamp(ref: AggregateRef, access: Map<String, Any?>, asOf: Int, from: Int, until: Int): Int =
        stampAll(listOf(AccessStamp(ref, access, asOf, from, until)))

    override suspend fun stampAll(stamps: List<AccessStamp>): Int {
        if (stamps.isEmpty()) {
            return 0
        }
        ClickHouseAccessStamps.validate(schema.type, stamps)
        val active = stamps.filter { it.from < it.until }
        if (active.isEmpty()) {
            return 0
        }
        prepare()
        val table = schema.qualified(schema.state)
        val refs = active.mapTo(LinkedHashSet(active.size)) { it.ref }
        return inserting.withLock {
            val current = statements.stateRows(schema.database, schema.state, refs)
            val updates = ClickHouseAccessStamps.prepareUpdates(schema.type, current, active)
            if (updates.isEmpty()) {
                return@withLock 0
            }
            ClickHouseAccessStamps.forEachBatch(updates, batchSize, maxBatchBytes) { chunk ->
                val token = ClickHouseAccessStamps.tokenOf(chunk, clock(), stampSeq.incrementAndGet(), instanceId)
                insertChecked(table, token) { output ->
                    chunk.forEach { output.write(it.bytes) }
                }
            }
            updates.size
        }
    }

    private suspend fun insertChecked(table: String, token: String, write: (OutputStream) -> Unit) {
        val failure = try {
            statements.insert(table, token, write)
            return
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (unavailable: StorageUnavailableException) {
            unavailable
        } catch (
            @Suppress("TooGenericExceptionCaught") // Non-transient insert errors trigger immediate DDL recheck.
            other: Exception,
        ) {
            if (ddl.checks && !ClickHouseFailures.isUnavailable(other)) {
                checkedAt = null
            }
            other
        }
        throw failure
    }

    /**
     * Creates or validates the tables as [ddl] says, before the first write and again once [recheckEvery] has passed
     * since the last time.
     */
    override suspend fun prepare() {
        checkServerVersion()
        if (!ddl.checks && !catalogTried) {
            preparation.withLock {
                if (!catalogTried) {
                    val described = catalogWriter.describe()
                    if (described || catalogWriter.issue?.reason == ClickHouseCatalogWriter.UUID_UNREADABLE) {
                        catalogTried = true
                    }
                }
            }
        }
        if (!due()) {
            return
        }
        preparation.withLock {
            if (!due()) {
                return
            }
            val lineage = if (ddl.creates) create() else lineage()
            validate(lineage)
            catalogWriter.describe()
            checkedAt = clock()
        }
    }

    override suspend fun retryPreparation() {
        if (!ddl.checks) {
            if (!catalogTried) {
                prepare()
                return
            }
            if (!prepared) {
                preparation.withLock {
                    if (!prepared) {
                        catalogWriter.describe()
                    }
                }
            }
            return
        }
        if (checkedAt == null || due()) {
            prepare()
            return
        }
        if (prepared) {
            return
        }
        preparation.withLock {
            if (!prepared) {
                if (ddl.creates) {
                    statements.execute(ClickHouseCatalog.ddl(schema.database))
                    catalogWriter.addMissingColumns()
                }
                catalogWriter.describe()
            }
        }
    }

    private fun due(): Boolean {
        if (!ddl.checks) {
            return false
        }
        val last = checkedAt ?: return true
        return clock() - last >= recheckEvery.inWholeMilliseconds
    }

    /** The lineage of the flat view as its comment keeps it; empty when there is no view. */
    private suspend fun lineage(): FlatLineage = FlatLineage.of(statements.comment(schema.database, schema.stateFlat))

    /**
     * Creates what is missing, and the flat view unless its lineage has this writer's definition already or a newer
     * one ([FlatLineage.supersedes]). Returns the flat view's lineage.
     */
    private suspend fun create(): FlatLineage {
        // A table or view of the Sink's names that is not the Sink's is refused before anything is created: a view's
        // statement over it would fail ClickHouse's own analysis first, which names neither it nor the remedy.
        val foreign = schema.expected.filter { it.name != schema.stateFlat }.mapNotNull { foreignProblemOf(it) }
        if (foreign.isNotEmpty()) {
            throw refusal(foreign)
        }
        statements.execute(ClickHouseCatalog.ddl(schema.database))
        catalogWriter.addMissingColumns()
        // Before the views are created: a view selects the columns a table made before them lacks.
        addStored()
        schema.ddl.forEach { statements.execute(it) }
        addComputed()
        changeTtl()
        val lineage = lineage()
        val fingerprint = schema.flatFingerprint
        if (lineage.current == fingerprint || lineage.supersedes(fingerprint)) {
            return lineage
        }
        return lineage.then(fingerprint).also { statements.execute(schema.flatView(it)) }
    }

    /**
     * Adds the stored columns Wow added within the format ([ClickHouseColumn.added]) that a table lacks, each with its
     * default; only to a table that is the Sink's, of its format and no other mismatch ([ClickHouseObject.mismatch]).
     * Any other is left as it is, and [validate] refuses it.
     */
    private suspend fun addStored() {
        schema.expected.filter { it.columns != null }.forEach { expected ->
            if (!ClickHouseSinkSchema.hasFormat(statements.comment(schema.database, expected.name))) {
                return@forEach
            }
            val actual = statements.columns(schema.database, expected.name)
            if (expected.mismatch(actual) == null) {
                schema.addStoredColumns(expected.name, expected.lacking(actual)).forEach { statements.execute(it) }
            }
        }
    }

    /**
     * Adds the computed columns `_state` lacks (a property, or an access attribute, declared since it was created),
     * before the flat view selects them; only to a `_state` that is the Sink's, of its format, its stored columns and
     * no computed column of another definition. Any other is left as it is, and [validate] refuses it.
     */
    private suspend fun addComputed() {
        val expected = schema.expected.first { it.name == schema.state }
        if (!ClickHouseSinkSchema.hasFormat(statements.comment(schema.database, schema.state))) {
            return
        }
        val actual = statements.columns(schema.database, schema.state)
        if (expected.mismatch(actual) == null) {
            schema.addColumns(expected.missing(actual)).forEach { statements.execute(it) }
        }
    }

    /**
     * Gives each history table the TTL `history.ttl` says, when it keeps its rows for another time
     * ([ClickHouseSinkSchema.ttlStatement]); only to a table that is the Sink's, of its format, its columns and its
     * engine. Any other is left as it is, and [validate] refuses it.
     */
    private suspend fun changeTtl() {
        schema.expected.filter { it.engine != null }.forEach { expected ->
            val ttl = ttlStatementOf(expected) ?: return@forEach
            if (foreignProblemOf(expected) == null) {
                statements.execute(ttl)
            }
        }
    }

    /** The statement that gives the table [expected] its TTL, or null when it has it or does not exist. */
    private suspend fun ttlStatementOf(expected: ClickHouseObject): String? {
        val engine = expected.engine ?: return null
        val actual = statements.engine(schema.database, expected.name) ?: return null
        return schema.ttlStatement(expected.name, engine, actual).takeIf { engine.ttlDiffers(actual) }
    }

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

    private suspend fun validate(lineage: FlatLineage) {
        val newer = lineage.supersedes(schema.flatFingerprint)
        val problems = schema.expected.mapNotNull { expected -> problemOf(expected, newer) }
        if (problems.isNotEmpty()) {
            throw refusal(problems)
        }
        checkSupersededFlatView(lineage, newer)
    }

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

    /** The refusal of the tables for [problems], which names the remedy. */
    private fun refusal(problems: List<String>): IllegalStateException = IllegalStateException(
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
    private suspend fun foreignProblemOf(expected: ClickHouseObject): String? {
        val comment = statements.comment(schema.database, expected.name) ?: return null
        if (!ClickHouseSinkSchema.hasFormat(comment)) {
            return "${expected.name} is not of format ${ClickHouseSinkSchema.FORMAT}"
        }
        expected.columns?.let { expected.mismatch(statements.columns(schema.database, expected.name)) }
            ?.let { return it }
        engineProblemOf(expected)?.let { return it }
        return viewProblemOf(expected)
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

    override fun toString(): String =
        "ClickHouseSink(${schema.database}.${schema.target}, $INTERVAL_SETTING=$insertInterval)"

    @InternalWowApi
    companion object {
        /** The setting of [insertInterval], which a refusal of it names. */
        private val INTERVAL_SETTING = "${ClickHouseClients.PREFIX}.${ClickHouseSinkProvider.INSERT_INTERVAL.key}"

        /** How long the Sink writes before it checks its tables again. */
        val DEFAULT_RECHECK: Duration = 15.minutes

        internal const val FLAT_VIEW_ISSUE: String = "flatView"

        private const val INSTANCE_ID_LENGTH = 8

        private val logger = KotlinLogging.logger {}

        /** The deduplication token of [batch]: its record's `ref@version`, or a digest of its records' ids. */
        fun tokenOf(batch: List<StateEventRecord>): String {
            batch.singleOrNull()?.let { return it.id }
            val digest = MessageDigest.getInstance("SHA-256")
            batch.forEach { digest.update((it.id + "\n").toByteArray(Charsets.UTF_8)) }
            return "batch:" + digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
