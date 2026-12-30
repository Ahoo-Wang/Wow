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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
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
import me.ahoo.wow.spi.sink.SinkCheckpoints
import me.ahoo.wow.spi.sink.SinkDestinationRemovedException
import me.ahoo.wow.spi.sink.SinkRefusedException
import me.ahoo.wow.spi.sink.StateSink
import me.ahoo.wow.spi.state.StateEventRecord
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
 *   previous one started, unless [batchSize] records are waiting, or those built leave no room for another in the
 *   memory the Sink's records may take ([Sink.minWriteInterval]), and the commits arriving meanwhile join it. Each
 *   insert makes a part in each table it reaches (the base table and the two views' tables, per month touched), so
 *   one insert per commit or per few would have ClickHouse make and merge thousands of parts a minute: unpaced, the
 *   inserts took 7 ms under the rc drill's load, 3,250 a minute of a few rows each, which a 2Gi ClickHouse refused
 *   (#6494). Paced, a node inserts at most once per interval per aggregate type under load, as long as an interval's
 *   commits fit that memory; an idle sink inserts at once, and a backlog, in batches that are full or fill it, at
 *   full speed. What bounds the backlogs of a node's aggregate types together is the permits its Sinks share
 *   ([ClickHouseSinkOptions.maxConcurrentInserts]): each insert of records, a stamp's too, holds one while it runs.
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
 * - **The views that fill the tables**: an insert into the base table succeeds without them, so a write looks for them
 *   once its records are in, and fails when one is gone. `none` refuses to write at all without them.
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
    /** How long a running Sink waits before refreshing its unchanged `wow_catalog` rows so `written_at` stays current. */
    private val catalogRefreshEvery: Duration = DEFAULT_CATALOG_REFRESH,
    /** The subscription processor name of this sink's generation, used to check saved checkpoints. */
    private val processor: String = ClickHouseSinks.processorOf(ClickHouseSinkProvider.DEFAULT_GENERATION),
    /** Host checkpoint lookup, used to refuse recreating tables or views removed under an advanced checkpoint. */
    private val sinkCheckpoints: SinkCheckpoints? = null,
    /** Held for each insert of records, shared by the node's Sinks of every aggregate type; null for no bound. */
    private val insertPermits: Semaphore? = null,
) : Sink, StateSink, AccessStamps, PreparableSink {
    private val preparation = Mutex()
    private val validator = ClickHouseSinkValidator(schema, statements, ClickHouseCatalog.ADDITIVE_COLUMNS)
    private val startupCheck = ClickHouseSinkStartupCheck(schema, statements, validator)
    private val restoreCheck = ClickHouseSinkRestoreCheck(schema, statements, ddl, sinkCheckpoints, clock)
    private val refusalBackoff = RefusalBackoff()
    private val stampSeq = AtomicLong(0L)
    private val instanceId: String = UUID.randomUUID().toString().replace("-", "").take(INSTANCE_ID_LENGTH)
    private val catalogWriter = ClickHouseCatalogWriter(
        schema,
        statements,
        catalog,
        instanceId,
        clock,
        catalogRefreshEvery,
        ClickHouseCatalog.ADDITIVE_COLUMNS,
    )

    /** When the tables were last created or validated, by [clock]; null before the first time. */
    @Volatile
    private var checkedAt: Long? = null

    /** With `ddl=none`, whether the tables were checked without finding another format or a view missing. */
    @Volatile
    private var formatChecked = false

    /** With `ddl=none`, whether the `wow_catalog` rows were described without failing; a failure is tried again. */
    @Volatile
    private var catalogTried = false

    /**
     * With `ddl=none`, set when a table operation fails with `UNKNOWN_TABLE` (60) or `UNKNOWN_DATABASE` (81) so format
     * comments and `wow_catalog` UUIDs are re-checked on subsequent writes until an insert succeeds.
     */
    @Volatile
    private var recheckOnWrite = false

    /**
     * The materialized views the last preparation saw on this node, with their uuids, looked for after each write: an
     * insert into `_state_events` succeeds without them, and then its records never reach `_state` or `_events`. Empty
     * before the first preparation, without the history, on a coordinator of a cluster, and for views the account may
     * not see.
     */
    @Volatile
    private var watchedViews: Map<String, String?> = emptyMap()

    /** Why the last periodic refresh could not prepare the tables; null once a preparation succeeds. */
    @Volatile
    private var refreshIssue: Map<String, Any?>? = null

    init {
        require(batchSize >= 1) { "A batch holds at least one record." }
        require(maxBatchBytes >= 1) { "A batch allows at least one byte." }
        require(recheckEvery.isPositive()) { "The tables are checked again after a positive interval." }
        require(catalogRefreshEvery.isPositive()) { "The catalog rows are refreshed after a positive interval." }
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
        get() = catalogWriter.issue == null && catalogWriter.migrationIssue == null &&
            (if (ddl.checks) checkedAt != null else catalogTried && !recheckOnWrite)

    override fun preparationIssues(): Map<String, Any?> = catalogWriter.issues()

    override fun healthIssues(): Map<String, Any?> = validator.healthIssues() + restoreCheck.healthIssues() +
        refreshIssue?.let { mapOf(CATALOG_REFRESH_ISSUE to it) }.orEmpty()

    /**
     * Records that a periodic refresh could not prepare the tables: [failure]'s class, never its message. Of a refusal
     * that wraps what the preparation failed with, it is that failure's.
     */
    internal fun recordRefreshFailure(failure: Exception) {
        val reason = failure.takeIf { it is SinkRefusedException }?.cause ?: failure
        refreshIssue = linkedMapOf("database" to schema.database, "error" to reason.javaClass.name)
    }

    internal fun clearRefreshFailure() {
        refreshIssue = null
    }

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
                onTables { withInsertPermit { statements.insert(table, tokenOf(chunk), write) } }
            }
            requireViewsHeld()
            if (recheckOnWrite) {
                recheckOnWrite = false
            }
        }
    }

    /**
     * Fails the write when one of the [watchedViews] is gone once its inserts are in: it may have been gone before
     * them. The next write prepares again, where `auto` creates the view, and the records inserted again reach it: their
     * deduplication token drops them from the tables that have them, and not from the one the view fills. Under an
     * advanced checkpoint a view still gone stops the Sink instead ([ClickHouseSinkValidator.checkNotRemoved]).
     */
    private suspend fun requireViewsHeld() {
        val watched = watchedViews
        val absent = validator.absentOf(watched.keys)
        if (absent.isEmpty()) return
        val snapshot = statements.snapshot(schema.database, schema.expected.map { it.name })
        val lost = validator.lostOf(absent, watched, snapshot)
        if (lost.isEmpty()) return
        checkedAt = null
        recheckOnWrite = true
        validator.checkNotRemoved(processor, sinkCheckpoints, snapshot = snapshot)
        throw validator.lostViewsRefusal(lost)
    }

    override suspend fun stamp(stamp: AccessStamp): Int = stampAll(listOf(stamp))

    /**
     * Stamps the rows of [stamps] one group at a time ([stampSome]), so the heap holds [maxBatchBytes] and one row of
     * them whatever their states weigh, and a write waiting to insert goes between two groups. A group that fails ends
     * the call: the rows of the groups before it stay stamped, and a retry passes over them.
     */
    override suspend fun stampAll(stamps: List<AccessStamp>): Int {
        if (stamps.isEmpty()) {
            return 0
        }
        ClickHouseAccessStamps.validate(schema.type, stamps)
        val byRef = stamps.filter { it.from < it.until }.groupBy { it.ref }
        if (byRef.isEmpty()) {
            return 0
        }
        prepare()
        val pending = LinkedHashSet(byRef.keys)
        var written = 0
        var ask = minOf(pending.size, batchSize)
        while (pending.isNotEmpty()) {
            val step = inserting.withLock { stampSome(pending, byRef, ask) }
            written += step.written
            ask = when {
                !step.tookAll -> maxOf(1, step.written)
                step.written == 0 || step.bytes <= maxBatchBytes / 2L -> minOf(batchSize, ask * 2)
                else -> ask
            }
        }
        return written
    }

    private class StampStep(val written: Int, val bytes: Long, val tookAll: Boolean)

    /**
     * Stamps one group: up to [ask] of [pending], as many as [maxBatchBytes] hold, by their stamps in [byRef]. Removes
     * from [pending] those it is done with and returns what it wrote so [stampAll] can adapt the next ask size (closing
     * a cut-short HTTP read still drains the rest of that statement's response, so shrinking [ask] after a cut avoids
     * repeated full drains on wide states).
     *
     * Relies on the documented sharding rule (`sipHash64(tenant_id, aggregate_id)`): `_state` holds at most one `FINAL`
     * row per aggregate, so an accepted row completes that aggregate. A read that took every row is done with all it
     * asked for, aggregates without a row included; one cut short is done only with the aggregates accepted into the
     * group (at least one, since an empty group always accepts its first row). The rows are inserted after the read is
     * closed, so a stamp holds one connection at a time.
     */
    private suspend fun stampSome(
        pending: MutableSet<AggregateRef>,
        byRef: Map<AggregateRef, List<AccessStamp>>,
        ask: Int,
    ): StampStep {
        val asked = pending.take(ask)
        val group = ClickHouseAccessStamps.StampGroup(schema.type, byRef, maxBatchBytes)
        val tookAll = onTables { statements.stateRows(schema.database, schema.state, asked, group::take) }
        val table = schema.qualified(schema.state)
        ClickHouseRows.forEachBatch(group.rows, batchSize, maxBatchBytes, { it.bytes.size.toLong() }) { chunk ->
            val token = ClickHouseAccessStamps.tokenOf(chunk, clock(), stampSeq.incrementAndGet(), instanceId)
            onTables {
                withInsertPermit {
                    statements.insert(table, token) { output ->
                        chunk.forEach { output.write(it.bytes) }
                    }
                }
            }
        }
        pending -= if (tookAll) asked.toSet() else group.read
        return StampStep(group.rows.size, group.bytes, tookAll)
    }

    /** Runs [insert] once one of the node's [insertPermits] is free, given back however it ends. */
    private suspend fun withInsertPermit(insert: suspend () -> Unit) {
        if (insertPermits == null) insert() else insertPermits.withPermit { insert() }
    }

    private suspend fun <T> onTables(statement: suspend () -> T): T = try {
        statement()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (unavailable: StorageUnavailableException) {
        if (ClickHouseMissingObjects.isAllRemoteMissingTable(unavailable)) {
            checkedAt = null
            recheckOnWrite = true
            validator.checkNotRemoved(processor, sinkCheckpoints, cause = unavailable)
        }
        throw unavailable
    } catch (
        // Non-transient table errors trigger immediate recheck and removal check.
        @Suppress("TooGenericExceptionCaught")
        other: Exception,
    ) {
        if (!ClickHouseFailures.isUnavailable(other)) {
            checkedAt = null
            if (ClickHouseFailures.isMissingObject(other)) {
                recheckOnWrite = true
                validator.checkNotRemoved(processor, sinkCheckpoints, cause = other)
            }
        }
        throw other
    }

    /**
     * Tables that are missing under `validate`, incompatible under `auto` or `validate`, of another format under any
     * mode, or ahead of a restored event log (#10436, #10329), and under `none` a view missing beside its base table.
     */
    override suspend fun startupRefusal(): String? = when (
        val inspected = startupCheck.inspect(ddl, processor, sinkCheckpoints)
    ) {
        is ClickHouseSinkStartupCheck.Result.Refused -> inspected.reason
        is ClickHouseSinkStartupCheck.Result.Ready -> restoreCheck.refusal(snapshot = inspected.snapshot)
        is ClickHouseSinkStartupCheck.Result.Hidden ->
            restoreCheck.refusal(snapshot = inspected.snapshot) ?: throw IllegalStateException(inspected.reason)
    }

    /**
     * Creates or validates the tables as [ddl] says, before the first write and again once [recheckEvery] has passed
     * since the last time.
     */
    override suspend fun prepare() = prepare(awaitBackoff = true)

    /**
     * Prepares as [prepare] does, and asks ClickHouse even while a refusal backs the writes off: the periodic refresh
     * has a pace of its own, far slower than that backoff, and says whether the tables can be prepared now.
     */
    internal suspend fun refresh() = prepare(awaitBackoff = false)

    private suspend fun prepare(awaitBackoff: Boolean) {
        checkServerVersion()
        if (ddl.checks) prepareChecked(awaitBackoff) else prepareUnchecked()
        clearRefreshFailure()
    }

    private suspend fun prepareChecked(awaitBackoff: Boolean) {
        if (due()) {
            preparation.withLock {
                if (due()) {
                    if (awaitBackoff) refusalBackoff.activeAt(clock())?.let { throw it }
                    val finalSnapshot = prepareTables()
                    watchedViews = validator.visibleViews(finalSnapshot)
                    refusalBackoff.clear()
                    catalogWriter.describe(snapshot = finalSnapshot)
                    checkedAt = clock()
                }
            }
        } else if (catalogWriter.refreshDue()) {
            preparation.withLock {
                if (catalogWriter.refreshDue()) {
                    catalogWriter.describe()
                }
            }
        }
    }

    private fun uncheckedPrepareDue(): Boolean =
        !formatChecked || !catalogTried || recheckOnWrite || restoreCheck.isDue(recheckEvery)

    private suspend fun prepareUnchecked() {
        if (uncheckedPrepareDue() || catalogWriter.refreshDue()) {
            preparation.withLock {
                val force = recheckOnWrite
                val formatSnapshot = if (!formatChecked || force) checkUnchecked() else null
                if (restoreCheck.isDue(recheckEvery, force = force)) {
                    requireRestoreAligned(snapshot = formatSnapshot)
                }
                if (!catalogTried || force || catalogWriter.refreshDue()) {
                    val described = catalogWriter.describe(snapshot = formatSnapshot)
                    if (described || catalogWriter.issue?.reason == ClickHouseCatalogWriter.UUID_UNREADABLE) {
                        catalogTried = true
                    }
                }
            }
        }
    }

    /** What `ddl=none` still checks of the tables an operator made: their formats, and that the views are there. */
    private suspend fun checkUnchecked(): TableMetadataSnapshot {
        val snapshot = validator.checkFormats()
        val missing = validator.missingViews(snapshot)
        if (missing.isNotEmpty()) {
            validator.checkNotRemoved(processor, sinkCheckpoints, snapshot = snapshot)
            throw SinkRefusedException(validator.missingViewsMessage(missing))
        }
        watchedViews = validator.visibleViews(snapshot)
        formatChecked = true
        return snapshot
    }

    override suspend fun retryPreparation() {
        if (!ddl.checks) {
            if (uncheckedPrepareDue()) {
                prepare()
                return
            }
            if (!prepared) {
                preparation.withLock {
                    if (!prepared) {
                        catalogWriter.describe(retryRefresh = true)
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
                catalogWriter.describe(retryRefresh = true)
            }
        }
    }

    private suspend fun prepareTables(): TableMetadataSnapshot {
        val names = inspectedNames()
        val initial = withRefusalBackoff {
            statements.snapshot(schema.database, names).also {
                validator.checkNotRemoved(processor, sinkCheckpoints, snapshot = it)
            }
        }
        return if (ddl.creates) {
            val eligible = restoreCheck.probeTables.filterTo(LinkedHashSet()) { name ->
                initial.comment(name) != null &&
                    validator.foreignProblemOf(schema.expected.first { it.name == name }, initial) == null
            }
            if (eligible.isNotEmpty()) {
                requireRestoreAligned(snapshot = initial, onlyTables = eligible)
            }
            val after = withRefusalBackoff { prepareAuto(initial, names) }
            if (!restoreCheck.isSettled) {
                requireRestoreAligned(snapshot = after)
            }
            after
        } else {
            withRefusalBackoff { validator.validate(validator.lineage(initial), initial) }
            requireRestoreAligned(snapshot = initial)
            initial
        }
    }

    private suspend fun requireRestoreAligned(
        snapshot: TableMetadataSnapshot? = null,
        onlyTables: Set<String>? = null,
    ) {
        try {
            restoreCheck.requireAligned(snapshot = snapshot, onlyTables = onlyTables)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // Missing-object errors check destination removal before rethrowing.
            failure: Exception,
        ) {
            val missingRemoteOrLocal = ClickHouseMissingObjects.isAllRemoteMissingTable(failure) ||
                (!ClickHouseFailures.isUnavailable(failure) && ClickHouseFailures.isMissingObject(failure))
            if (missingRemoteOrLocal) {
                checkedAt = null
                recheckOnWrite = true
                validator.checkNotRemoved(processor, sinkCheckpoints, cause = failure, snapshot = snapshot)
            }
            throw failure
        }
    }

    private suspend inline fun <T> withRefusalBackoff(block: () -> T): T = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (unavailable: StorageUnavailableException) {
        refusalBackoff.clear()
        throw unavailable
    } catch (removed: SinkDestinationRemovedException) {
        refusalBackoff.clear()
        throw removed
    } catch (refused: SinkRefusedException) {
        throw refusalBackoff.record(clock(), refused)
    } catch (
        // Non-transient prepare errors (e.g. missing grants) back off as refusals.
        @Suppress("TooGenericExceptionCaught")
        other: Exception,
    ) {
        if (ClickHouseFailures.isUnavailable(other)) {
            refusalBackoff.clear()
            throw other
        }
        val message = other.message ?: "Failed to prepare ClickHouse tables of ${schema.type} in ${schema.database}."
        throw refusalBackoff.record(clock(), SinkRefusedException(message, other))
    }

    private fun inspectedNames(): List<String> = schema.expected.map { it.name } + ClickHouseCatalog.TABLE

    private suspend fun prepareAuto(initial: TableMetadataSnapshot, names: List<String>): TableMetadataSnapshot {
        val initialLineage = validator.lineage(initial)
        if (validator.isSteadyState(initial, initialLineage)) {
            catalogWriter.settleMigration(initial)
            validator.checkSupersededFlatView(
                initialLineage,
                initialLineage.supersedes(schema.flatFingerprint),
                initial,
            )
            return initial
        }
        val lineage = createSinkObjects(schema, validator, statements, catalogWriter, initial)
        val after = statements.snapshot(schema.database, names)
        validator.validate(lineage, after)
        return after
    }

    private fun due(): Boolean {
        if (!ddl.checks) {
            return false
        }
        val last = checkedAt ?: return true
        return clock() - last >= recheckEvery.inWholeMilliseconds
    }

    override fun toString(): String =
        "ClickHouseSink(${schema.database}.${schema.target}, $INTERVAL_SETTING=$insertInterval)"

    @InternalWowApi
    companion object {
        /** The setting of [insertInterval], which a refusal of it names. */
        private val INTERVAL_SETTING = "${ClickHouseClients.PREFIX}.${ClickHouseSinkProvider.INSERT_INTERVAL.key}"

        /** How long the Sink writes before it checks its tables again. */
        val DEFAULT_RECHECK: Duration = 15.minutes

        /** How long a running Sink waits before refreshing its unchanged `wow_catalog` rows. */
        val DEFAULT_CATALOG_REFRESH: Duration = 15.minutes

        internal const val FLAT_VIEW_ISSUE: String = "flatView"

        /** The health issue of a periodic refresh that could not prepare the tables. */
        internal const val CATALOG_REFRESH_ISSUE: String = "catalogRefresh"

        private const val INSTANCE_ID_LENGTH = 8

        /** The deduplication token of [batch]: its record's `ref@version`, or a digest of its records' ids. */
        fun tokenOf(batch: List<StateEventRecord>): String {
            batch.singleOrNull()?.let { return it.id }
            val digest = MessageDigest.getInstance("SHA-256")
            batch.forEach { digest.update((it.id + "\n").toByteArray(Charsets.UTF_8)) }
            return "batch:" + digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
