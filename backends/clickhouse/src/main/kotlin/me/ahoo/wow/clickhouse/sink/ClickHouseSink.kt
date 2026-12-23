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
import me.ahoo.wow.api.aggregate.AggregateType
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
import java.util.concurrent.atomic.AtomicBoolean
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
 *   record larger than [maxBatchBytes] flushes any buffered rows first and inserts on its own), streams each
 *   `JSONEachRow` body directly into the HTTP request without materializing a full-batch buffer, runs one insert at a
 *   time per sink, and returns once ClickHouse has acknowledged its records.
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
 *   Before its first check, `auto` or `validate` warns once of the tables a release candidate left under the names it
 *   gave them ([FormerTables]), which the Sink no longer writes.
 * - **The flat view across versions**: during a rolling upgrade, writers of two state schemas run at
 *   once. The view's comment keeps the fingerprints of the definitions it was created with ([FlatLineage]): a writer
 *   replaces it only when its own definition is newer than every one before it, so an older instance that restarts
 *   leaves a newer one's view as it is, and validates it by existence only.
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
    /** Former names shared by several aggregates of the Manifest ([FormerTables.ambiguousOf]). */
    private val ambiguousFormer: Map<String, List<AggregateType>> = emptyMap(),
    /** One-shot advisory server version check run on first preparation. */
    private val checkServerVersion: suspend () -> Unit = {},
    /** Whether `remote_ip` and `user_agent` headers are written into the history table; false strips them. */
    private val includeClientFacts: Boolean = false,
    /** Whether the database's `wow_catalog` was guarded ([guardCatalog]): once a node. */
    private val catalogGuarded: AtomicBoolean = AtomicBoolean(false),
) : Sink, StateSink, AccessStamps, PreparableSink {
    private val preparation = Mutex()
    private val catalog by lazy(catalog)
    private val stampSeq = AtomicLong(0L)
    private val instanceId: String = UUID.randomUUID().toString().replace("-", "").take(INSTANCE_ID_LENGTH)

    /** When the tables were last created or validated, by [clock]; null before the first time. */
    @Volatile
    private var checkedAt: Long? = null

    /** Whether a newer writer's flat view was found at the last check: logged when it changes. */
    @Volatile
    private var superseded = false

    /** The `wow_catalog` rows appended last; null before the first ([describe]). */
    @Volatile
    private var described: String? = null

    /** With `ddl=none`, whether the `wow_catalog` rows were described without failing; a failure is tried again. */
    @Volatile
    private var catalogTried = false

    /** Whether the tables left under a release candidate's names were looked for ([FormerTables]): once a Sink. */
    @Volatile
    private var formerLooked = false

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

    override suspend fun write(records: List<StateEventRecord>) {
        if (records.isEmpty()) {
            return
        }
        HeldNumbers.require(records, schema.flatColumns)
        prepare()
        val table = schema.qualified(schema.target)
        val history = schema.aggregate.history
        inserting.withLock {
            forEachBatch(records, history) { chunk ->
                insertChecked(table, tokenOf(chunk)) { output ->
                    ClickHouseRows.writeBody(chunk, output, history, includeClientFacts)
                }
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
     * Splits [records] into non-empty batches bounded by both [batchSize] records and [maxBatchBytes] UTF-8 bytes of
     * `JSONEachRow` payload. A single record larger than [maxBatchBytes] flushes any already-buffered records first
     * and goes in a one-record batch of its own.
     */
    private suspend fun forEachBatch(
        records: List<StateEventRecord>,
        history: Boolean,
        action: suspend (List<StateEventRecord>) -> Unit,
    ) {
        if (records.size == 1) {
            action(records)
            return
        }
        if (batchSize == 1) {
            for (record in records) {
                action(listOf(record))
            }
            return
        }
        val limit = maxBatchBytes.toLong()
        var chunk = ArrayList<StateEventRecord>()
        var chunkBytes = 0L
        for (record in records) {
            val rowBytes = ClickHouseRows.rowBytes(record, history, includeClientFacts)
            if (chunk.isNotEmpty() && (chunk.size >= batchSize || chunkBytes + rowBytes > limit)) {
                action(chunk)
                chunk = ArrayList()
                chunkBytes = 0L
            }
            chunk.add(record)
            chunkBytes += rowBytes
        }
        if (chunk.isNotEmpty()) {
            action(chunk)
        }
    }

    /**
     * Creates or validates the tables as [ddl] says, before the first write and again once [recheckEvery] has passed
     * since the last time.
     */
    override suspend fun prepare() {
        checkServerVersion()
        if (!ddl.checks && !catalogTried) {
            preparation.withLock {
                if (!catalogTried && describe()) {
                    catalogTried = true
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
            if (!formerLooked) {
                warnOfFormer()
            }
            val lineage = if (ddl.creates) create() else lineage()
            validate(lineage)
            describe()
            guardCatalog()
            checkedAt = clock()
        }
    }

    /**
     * Warns of the tables and views left under a release candidate's names ([FormerTables]), once: a failure to look
     * is only logged, and looked again at the next check, never failing the write.
     */
    private suspend fun warnOfFormer() {
        try {
            FormerTables.warningOf(schema, statements, ambiguousFormer)?.let { logger.warn { it } }
            formerLooked = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // Looking for the old tables never fails the Sink's writes.
            failure: Exception,
        ) {
            logger.debug(failure) { "The tables of ${schema.type} under their former names were not looked for." }
        }
    }

    /**
     * Looks once at who may write what into the Sink's `wow_catalog` ([ClickHouseCatalog.isCatalog]): `auto` adds the
     * constraint that a row says its own account as its writer to a table without it, and a key without the writer is
     * warned of ([ClickHouseCatalog.keyWarningOf]). A look that fails, or no table yet, is taken again at the next check;
     * a constraint the account may not add is warned of with its statement. Neither fails the write.
     */
    private suspend fun guardCatalog() {
        if (catalogGuarded.get()) {
            return
        }
        val database = schema.database
        val table = ClickHouseCatalog.TABLE
        var taken = false
        try {
            val definition = statements.definition(database, table) ?: return
            val engine = statements.engine(database, table) ?: return
            taken = catalogGuarded.compareAndSet(false, true)
            if (!taken || !ClickHouseCatalog.isCatalog(definition)) {
                return
            }
            if (!ClickHouseCatalog.checksWriter(definition)) {
                constrainWriter(ClickHouseCatalog.addWriterConstraint(database, engine))
            }
            ClickHouseCatalog.keyWarningOf(database, engine)?.let { logger.warn { it } }
        } catch (cancelled: CancellationException) {
            if (taken) catalogGuarded.set(false)
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // Looking at the catalog never fails the Sink's writes.
            failure: Exception,
        ) {
            if (taken) catalogGuarded.set(false)
            logger.debug(failure) { "Who may write what into $database.$table was not looked at." }
        }
    }

    /** Runs [sql], which adds the constraint on a row's writer, as [ddl] lets it, or says to run it. */
    private suspend fun constrainWriter(sql: String) {
        var refused: Exception? = null
        if (ddl.creates) {
            try {
                statements.execute(sql)
                return
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (unavailable: StorageUnavailableException) {
                throw unavailable
            } catch (
                @Suppress("TooGenericExceptionCaught") // The account may not: said, with what to run.
                failure: Exception,
            ) {
                refused = failure
            }
        }
        logger.warn(refused) {
            "${schema.database}.${ClickHouseCatalog.TABLE} does not check that a row's writer is the account that " +
                "inserts it. Run: $sql"
        }
    }

    /**
     * Appends the [catalog] entries of the tables, with their uuids, when they differ from the ones appended last (a
     * view replaced has another uuid); a failure is only logged, and tried again at the next check. Returns `true`
     * once the attempt completed without failing (or had no entries to describe), `false` when it failed.
     */
    private suspend fun describe(): Boolean {
        if (catalog.isEmpty()) {
            return true
        }
        return try {
            val rows = catalog.mapNotNull { entry ->
                val uuid = statements.uuid(schema.database, entry.table)
                if (uuid == null) {
                    logger.warn { "No uuid of ${schema.database}.${entry.table} is readable: wow_catalog gets no row of it." }
                }
                uuid?.let { ClickHouseCatalog.rowOf(schema.database, entry, it) }
            }
            val text = rows.joinToString(separator = "\n", postfix = "\n")
            if (rows.isNotEmpty() && text != described) {
                statements.insert(
                    schema.qualified(ClickHouseCatalog.TABLE),
                    text.toByteArray(Charsets.UTF_8),
                    // Of this instance: a replicated table drops a repeated token's rows whichever account sends them.
                    "catalog:$instanceId:" + ClickHouseCatalog.sha256(text),
                )
                described = text
            }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // The catalog never fails the Sink's writes.
            failure: Exception,
        ) {
            logger.warn(failure) { "The wow_catalog rows of ${schema.type} in ${schema.database} were not written." }
            false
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
        addCatalogColumns()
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
     * Adds additive columns introduced within `wow_catalog` format 1 that an existing catalog table lacks, leaving
     * existing and operator-defined columns untouched; a failure is logged and never fails the Sink's writes.
     */
    private suspend fun addCatalogColumns() {
        val actual = statements.columns(schema.database, ClickHouseCatalog.TABLE)
        if (actual.none { it.name == "format" } || actual.none { it.name == "fingerprint" }) {
            return
        }
        val lacking = ClickHouseCatalog.lacking(actual)
        if (lacking.isEmpty()) {
            return
        }
        val engine = statements.engine(schema.database, ClickHouseCatalog.TABLE)
        ClickHouseCatalog.addColumns(schema.database, lacking, engine).forEach { sql ->
            try {
                statements.execute(sql)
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
        if (newer != superseded) {
            superseded = newer
            if (newer) {
                logger.warn {
                    "The flat view ${schema.database}.${schema.stateFlat} is a newer writer's (definitions " +
                        "${lineage.fingerprints}, this one's ${schema.flatFingerprint}): left as it is."
                }
            }
        }
        val problems = schema.expected.mapNotNull { expected -> problemOf(expected, newer) }
        if (problems.isNotEmpty()) {
            throw refusal(problems)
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
