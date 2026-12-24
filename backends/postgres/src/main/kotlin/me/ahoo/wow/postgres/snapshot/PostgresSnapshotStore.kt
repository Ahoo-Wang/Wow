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

package me.ahoo.wow.postgres.snapshot

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.postgres.PostgresBatches
import me.ahoo.wow.postgres.PostgresFailures
import me.ahoo.wow.postgres.PostgresFormat
import me.ahoo.wow.postgres.PostgresLogCatalog.Companion.UNDEFINED_TABLE
import me.ahoo.wow.postgres.PostgresStoreProvider
import me.ahoo.wow.postgres.UnknownStoredValues
import me.ahoo.wow.postgres.autoCommitted
import me.ahoo.wow.postgres.inTransaction
import me.ahoo.wow.postgres.jdbc
import me.ahoo.wow.postgres.jdbcRead
import me.ahoo.wow.postgres.query.maximumPoolSize
import me.ahoo.wow.query.backend.compareCodePoints
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.schema.EnsuredOnce
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.store.StoreCallMarks
import org.slf4j.LoggerFactory
import tools.jackson.core.JacksonException
import tools.jackson.databind.exc.InvalidFormatException
import tools.jackson.databind.exc.InvalidTypeIdException
import tools.jackson.databind.json.JsonMapper
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Types
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource

/**
 * The [SnapshotStore] of one bounded context on PostgreSQL (documentation/designs/03-log-and-snapshot.md §3).
 *
 * Each aggregate type has a table of its own ([PostgresSnapshotTables]), created on its first save or
 * load, which claims its format version first ([PostgresFormat]). One table holds one row per aggregate. The state and
 * the access attributes are `jsonb`, so the snapshot can be queried in place
 * as the default read model. A save is one autocommitted statement that carries its own version and state revision
 * guard (see [PostgresSnapshotTables.save]); a save refused for a higher state revision then marks the row stale. The
 * claimed state revision of each table is a row of [PostgresSnapshotTables.TABLES], claimed with one
 * statement.
 *
 * JDBC calls run on [dispatcher], virtual threads by default (JDK 21). A failure of the database is a
 * defect and is thrown: a snapshot is a cache, so the caller may drop it and rebuild later.
 */
@InternalWowApi
class PostgresSnapshotStore(
    private val dataSource: DataSource,
    private val context: String,
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
    /** How the store's tables are managed: created when missing by default. */
    private val ddl: Ddl = Ddl.AUTO,
    /**
     * The snapshots above which a batch of saves binds each column as one array, one statement text whatever its size
     * ([me.ahoo.wow.postgres.PostgresBatches.ARRAYS_ABOVE]); 0 binds every batch so.
     */
    private val arraysAbove: Int = PostgresBatches.ARRAYS_ABOVE,
    /** The store's configured name, which its warnings name. */
    private val store: String = PostgresStoreProvider.TYPE,
) : SnapshotStore, SnapshotRebuildStore {
    private val failedBinds = AtomicLong()

    /** The array saves whose parameters did not bind: a defect, each logged and its batch failed. */
    internal val bindFailures: Long get() = failedBinds.get()

    /**
     * Whether the node covered this context's snapshot writes ([me.ahoo.wow.spi.store.CoveredSnapshots]): its log, the
     * checkpoints of its snapshot subscription and all its snapshots on this store's database, so [saveAll] commits
     * without waiting for its flush. Not by default: a store opened on its own writes every snapshot durably.
     */
    @Volatile
    internal var covered: Boolean = false

    /** This store rewrites its snapshots in place: it is its own rebuild control plane. */
    override val rebuilds: SnapshotRebuildStore get() = this

    /**
     * The writes while the subscription is behind: a quarter of the connection pool, capped at
     * [CATCH_UP_WRITES_IN_FLIGHT] (8) and never below [writesInFlight] (2). Staying at [writesInFlight] when the pool
     * size is small (<= 11) or unknown prevents snapshot catch-up from starving log appends on a small pool while
     * letting production pools (e.g. 32 connections) drain snapshot backlogs up to 4x faster.
     */
    override val catchUpWritesInFlight: Int get() = catchUpOf(dataSource.maximumPoolSize(), writesInFlight)

    private val created = EnsuredOnce<String, PostgresSnapshotTables>()

    /** The aggregate types whose table was removed under its record: served no more ([SnapshotTable.removed]). */
    private val removed = PostgresRemovedTables(dataSource, context, ddl, store, ::tables)

    /**
     * Nothing to create up front: each aggregate type's table is created on its first use ([createTable]), since the
     * store does not know the context's aggregate types. Kept for the host, which calls it at startup.
     */
    fun createSchema() = Unit

    /**
     * Creates the table of [aggregateName] when missing, once per store; refuses snapshots recorded in another format
     * version ([PostgresFormat]).
     */
    fun createTable(aggregateName: String) {
        dataSource.autoCommitted { tables(it, aggregateName) }
    }

    /**
     * The tables of [aggregateName], created on [connection] when this store has not yet made sure they are: once,
     * however many first uses ask at once ([EnsuredOnce]).
     */
    private fun tables(connection: Connection, aggregateName: String): PostgresSnapshotTables =
        created.get(aggregateName) {
            PostgresSnapshotTables(context, aggregateName).also { tables ->
                // The registry first, with its columns: the check below reads them.
                tables.registry(connection, ddl)
                // A table missing under its record was removed, and is not created again.
                if (ddl.checks && tables.removedUnder(connection, store)) {
                    removed.found(aggregateName)
                    return@also
                }
                tables.schema(connection, ddl)
            }
        }

    /**
     * [failure], making sure of one aggregate type's tables in a batch ([saveAll]), translated ([PostgresFailures]), as
     * that type's own: a schema the store refuses (a missing table under `ddl: validate`, a format it does not hold)
     * fails the type's snapshots, as each one's [save] would. PostgreSQL unavailable fails the whole call instead.
     */
    private fun typeOwn(failure: Exception): Exception {
        if (failure is CancellationException || failure is StorageUnavailableException) throw failure
        return failure
    }

    /** Whether [aggregateName]'s table was removed under its record ([SnapshotTable.removed]): it is not indexed. */
    internal fun removed(aggregateName: String, connection: Connection? = null): Boolean {
        connection?.let { tables(it, aggregateName) } ?: dataSource.autoCommitted { tables(it, aggregateName) }
        return aggregateName in removed
    }

    /**
     * Whether [aggregateName]'s table, which a query or a read with its tail missed, was removed under its record
     * ([PostgresRemovedTables.missed]), asked on [connection] when the read holds one; it creates nothing.
     */
    internal fun missed(aggregateName: String, connection: Connection? = null): Boolean =
        if (connection == null) removed.missed(aggregateName) else removed.missed(connection, aggregateName)

    override suspend fun save(snapshot: SnapshotRecord): Boolean = dispatcher.jdbc {
        require(snapshot.ref.type.context == context) { "${snapshot.ref} is not in context $context." }
        removed.unless(snapshot.ref.type.name, false) { connection, tables -> saveIn(connection, tables, snapshot) }
    }

    /** The version-guarded save of [snapshot] on [connection]; a refused one marks a higher state revision stale. */
    private fun saveIn(connection: Connection, tables: PostgresSnapshotTables, snapshot: SnapshotRecord): Boolean =
        upsert(connection, tables.save, snapshot).also { written ->
            if (!written) {
                connection.prepareStatement(tables.markRefused).use { mark ->
                    mark.setInt(1, snapshot.version)
                    mark.setString(2, snapshot.ref.tenantId)
                    mark.setString(3, snapshot.ref.id)
                    mark.setInt(4, snapshot.version)
                    mark.setInt(5, snapshot.stateRevision)
                    mark.executeUpdate()
                }
            }
        }

    override suspend fun rewrite(snapshot: SnapshotRecord): Boolean = dispatcher.jdbc {
        require(snapshot.ref.type.context == context) { "${snapshot.ref} is not in context $context." }
        removed.unless(snapshot.ref.type.name, false) { connection, tables ->
            upsert(connection, tables.rewrite, snapshot)
        }
    }

    /**
     * Saves [snapshots]: in the rounds [SnapshotSaveOutcome.rounds] gives, each round's snapshots of
     * one aggregate type with one statement ([PostgresSnapshotTables.saveRows], at most
     * [PostgresSnapshotTables.MAX_ROWS] a statement), then, only when some were refused, one statement marking those of
     * a higher state revision stale. So a batch of one aggregate type that all lands is one round trip, as one save is.
     *
     * All of it is one transaction and one commit, the aggregate types in name order and each statement's rows in key
     * order, so concurrent batches lock their common rows in the same order.
     *
     * When the store is [covered], the commit does not wait for its WAL flush (`synchronous_commit = off`). Covered
     * means the node found the context's log, the checkpoints its snapshot subscription saves and every store its
     * snapshots go to all on this one store ([me.ahoo.wow.spi.store.CoveredSnapshots]). Then the snapshots are its log
     * folded, and the subscription saves the checkpoint covering them, which waits for its own flush, only after they
     * are written. The WAL being written in order, that flush carries them, as any append's does, or the WAL writer's
     * after `wal_writer_delay`. Waiting for the flush there too doubled a command's WAL flushes, its append's and its
     * snapshot's. PostgreSQL flushes one at a time, so on a disk whose flushes take half a millisecond a node at a
     * thousand commands a second spent more than a second of flushing a second, and its commits queued. A crash loses
     * at most the snapshots past the last durable checkpoint; the subscription writes them again, on a node that lives
     * on too ([me.ahoo.wow.postgres.subscription.PostgresDatabaseLife]). Meanwhile a load replays more of the log.
     *
     * A store not covered commits as any write, waiting for its flush. A checkpoint durable elsewhere, in another
     * database or backend, would otherwise cover snapshots this one could lose with nothing to write them again, and
     * an idle aggregate's snapshot would stay at the state before until its next command.
     *
     * A statement PostgreSQL refuses for a value ([PostgresFailures.isRefused]) aborts the transaction, which then wrote
     * nothing: the rounds run again statement by statement in autocommit, where such a statement's snapshots are saved
     * one by one, so the one refused is [SnapshotSaveOutcome.Failed] alone. Any other failure is thrown, and nothing of
     * the batch was written.
     *
     * A type whose tables cannot be made sure of (missing under `ddl: validate`, a format the store does not hold)
     * fails its own snapshots, each as its [save] would, before any write; the batch's other types are written, and an
     * empty batch takes no connection. PostgreSQL unavailable is thrown for the whole call.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever making sure of one type's schema throws is that type's (typeOwn).
    override suspend fun saveAll(snapshots: List<SnapshotRecord>): List<SnapshotSaveOutcome> {
        // A write the snapshot subscription clocks: marked from its entry to its connection given back, the commit's
        // round trip and a refusal's mark among the release.
        val marks = currentCoroutineContext()[StoreCallMarks]?.apply { entered() }
        return dispatcher.jdbc {
            marks?.onThread()
            snapshots.forEach { require(it.ref.type.context == context) { "${it.ref} is not in context $context." } }
            if (snapshots.isEmpty()) return@jdbc emptyList()
            dataSource.autoCommitted { connection ->
                marks?.acquired()
                val tablesOf = HashMap<String, PostgresSnapshotTables>()
                val refused = HashMap<String, Exception>()
                resolveSaveTables(connection, snapshots, tablesOf, refused)
                if (tablesOf.isEmpty()) {
                    snapshots.map { SnapshotSaveOutcome.Failed(refused.getValue(it.ref.type.name)) }
                } else {
                    try {
                        inTransaction(connection, asynchronous = covered) { bound ->
                            saveRounds(bound, tablesOf, refused, snapshots, alone = false, marks)
                        }
                    } catch (failure: SQLException) {
                        // A table dropped under a running node, its record kept, was removed: the rounds run again,
                        // which write nothing to it. Any failure but that and a refused value is thrown.
                        val missed = failure.sqlState == UNDEFINED_TABLE &&
                            tablesOf.keys.count { removed.missed(connection, it) } > 0
                        if (!missed) PostgresFailures.refusedOrThrow(failure)
                        saveRounds(connection, tablesOf, refused, snapshots, alone = true, marks)
                    }
                }
            }.also { marks?.released() }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun resolveSaveTables(
        connection: Connection,
        snapshots: List<SnapshotRecord>,
        tablesOf: MutableMap<String, PostgresSnapshotTables>,
        refused: MutableMap<String, Exception>,
    ) {
        var firstAggregate: String? = null
        var seenAggregates: HashSet<String>? = null
        for (i in snapshots.indices) {
            val aggregate = snapshots[i].ref.type.name
            if (aggregate == firstAggregate) continue
            if (firstAggregate == null) {
                firstAggregate = aggregate
            } else {
                val seen = seenAggregates ?: HashSet<String>(4).also {
                    it.add(firstAggregate)
                    seenAggregates = it
                }
                if (!seen.add(aggregate)) continue
            }
            // A type whose tables this call could not make sure of fails alone, as its save would.
            try {
                tablesOf[aggregate] = tables(connection, aggregate)
            } catch (failure: SQLException) {
                refused[aggregate] = typeOwn(PostgresFailures.translate(failure))
            } catch (failure: RuntimeException) {
                refused[aggregate] = typeOwn(failure)
            }
        }
    }

    /**
     * Saves [snapshots] round by round on [connection]; their outcomes in order. With [alone], a statement refused for
     * a value has its snapshots saved one by one; without, the refusal is thrown (it aborted the transaction).
     */
    private fun saveRounds(
        connection: Connection,
        tablesOf: Map<String, PostgresSnapshotTables>,
        refused: Map<String, Exception>,
        snapshots: List<SnapshotRecord>,
        alone: Boolean,
        marks: StoreCallMarks?,
    ): List<SnapshotSaveOutcome> {
        val outcomes = arrayOfNulls<SnapshotSaveOutcome>(snapshots.size)
        val singleAggregate = if (tablesOf.size == 1 && refused.isEmpty()) tablesOf.keys.first() else null
        SnapshotSaveOutcome.rounds(snapshots).forEach { round ->
            if (singleAggregate != null) {
                saveRoundGroup(connection, singleAggregate, round, tablesOf, refused, snapshots, alone, marks, outcomes)
            } else {
                round.groupBy { snapshots[it].ref.type.name }.toSortedMap().forEach { (aggregate, indexes) ->
                    saveRoundGroup(connection, aggregate, indexes, tablesOf, refused, snapshots, alone, marks, outcomes)
                }
            }
        }
        return List(outcomes.size) { checkNotNull(outcomes[it]) }
    }

    private fun saveRoundGroup(
        connection: Connection,
        aggregate: String,
        indexes: List<Int>,
        tablesOf: Map<String, PostgresSnapshotTables>,
        refused: Map<String, Exception>,
        snapshots: List<SnapshotRecord>,
        alone: Boolean,
        marks: StoreCallMarks?,
        outcomes: Array<SnapshotSaveOutcome?>,
    ) {
        refused[aggregate]?.let { failure ->
            indexes.forEach { outcomes[it] = SnapshotSaveOutcome.Failed(failure) }
            return
        }
        if (aggregate in removed) {
            indexes.forEach { outcomes[it] = SnapshotSaveOutcome.of(false) }
            return
        }
        // In key order, so concurrent statements lock their common rows in the same order.
        val ordered = indexes.sortedWith(compareBy(KEY_ORDER) { snapshots[it] })
        val table = tablesOf.getValue(aggregate)
        var start = 0
        while (start < ordered.size) {
            val end = minOf(start + PostgresSnapshotTables.MAX_ROWS, ordered.size)
            val rows = ArrayList<SnapshotRecord>(end - start).apply {
                for (i in start until end) add(snapshots[ordered[i]])
            }
            val saved = saveRows(connection, table, rows, alone, marks)
            for (at in saved.indices) {
                outcomes[ordered[start + at]] = saved[at]
            }
            start = end
        }
    }

    /**
     * Saves [snapshots], of distinct refs of one aggregate type, in key order; their outcomes in order. Both
     * statements lock their rows in key order, as every concurrent batch does, so batches never deadlock.
     */
    private class WrittenRows(val matched: Int, val set: Set<Pair<String, String>>?)

    private fun readWritten(rows: ResultSet, snapshots: List<SnapshotRecord>): WrittenRows {
        var matched = 0
        var set: HashSet<Pair<String, String>>? = null
        while (rows.next()) {
            val tenant = rows.getString(1)
            val id = rows.getString(2)
            if (set == null && matched < snapshots.size) {
                val expected = snapshots[matched].ref
                if (expected.tenantId == tenant && expected.id == id) {
                    matched++
                    continue
                }
                set = HashSet<Pair<String, String>>(snapshots.size).apply {
                    for (i in 0 until matched) {
                        val ref = snapshots[i].ref
                        add(ref.tenantId to ref.id)
                    }
                }
            }
            set!!.add(tenant to id)
        }
        return WrittenRows(matched, set)
    }

    private fun saveRows(
        connection: Connection,
        tables: PostgresSnapshotTables,
        snapshots: List<SnapshotRecord>,
        alone: Boolean,
        marks: StoreCallMarks?,
    ): List<SnapshotSaveOutcome> {
        val arrays = snapshots.size > arraysAbove
        val statement = if (arrays) tables.saveRowsArrays else tables.saveRows(snapshots.size)
        val written = try {
            connection.prepareStatement(statement).use { save ->
                if (arrays) {
                    bindArrays(save, connection, snapshots)
                } else {
                    val width = PostgresSnapshotTables.ROW_PARAMETERS
                    for (row in snapshots.indices) {
                        bind(save, row * width, snapshots[row])
                    }
                }
                marks?.sent()
                save.executeQuery().use { rows -> readWritten(rows, snapshots) }.also { marks?.read() }
            }
        } catch (failure: SQLException) {
            if (arrays && failure.sqlState == PostgresBatches.INVALID_PARAMETER_VALUE) {
                // A defect of the statement, not a refused snapshot: thrown as no SQL failure, so that no save takes
                // it for refused rows and saves them again alone.
                failedBinds.incrementAndGet()
                val size = snapshots.size
                logger.error("A save of {} snapshots as arrays did not bind; it is failed whole.", size, failure)
                throw IllegalStateException("A save of $size snapshots as arrays did not bind.", failure)
            }
            // Refused for a value, the statement wrote nothing; any other failure is thrown, and so is a refusal in the
            // batch's transaction, which it aborted.
            if (!alone) throw failure
            PostgresFailures.refusedOrThrow(failure)
            return snapshots.map { savedAlone(connection, tables, it) }
        }
        return finishSaveRows(connection, tables, snapshots, written)
    }

    private fun finishSaveRows(
        connection: Connection,
        tables: PostgresSnapshotTables,
        snapshots: List<SnapshotRecord>,
        written: WrittenRows,
    ): List<SnapshotSaveOutcome> {
        if (written.set == null && written.matched == snapshots.size) {
            return List(snapshots.size) { SnapshotSaveOutcome.of(true) }
        }
        val refused = if (written.set == null) {
            snapshots.subList(written.matched, snapshots.size)
        } else {
            snapshots.filter { (it.ref.tenantId to it.ref.id) !in written.set }
        }
        if (refused.isNotEmpty()) {
            connection.prepareStatement(tables.markRefusedRows(refused.size)).use { mark ->
                for (row in refused.indices) {
                    val snapshot = refused[row]
                    val at = row * MARK_PARAMETERS
                    mark.setString(at + 1, snapshot.ref.tenantId)
                    mark.setString(at + 2, snapshot.ref.id)
                    mark.setInt(at + 3, snapshot.version)
                    mark.setInt(at + 4, snapshot.stateRevision)
                }
                mark.executeUpdate()
            }
        }
        return if (written.set == null) {
            List(snapshots.size) { SnapshotSaveOutcome.of(it < written.matched) }
        } else {
            List(snapshots.size) {
                val ref = snapshots[it].ref
                SnapshotSaveOutcome.of((ref.tenantId to ref.id) in written.set)
            }
        }
    }

    /** [snapshot] saved alone, after a statement of several was refused for a value: refused alone, it failed. */
    private fun savedAlone(
        connection: Connection,
        tables: PostgresSnapshotTables,
        snapshot: SnapshotRecord,
    ): SnapshotSaveOutcome = try {
        SnapshotSaveOutcome.of(saveIn(connection, tables, snapshot))
    } catch (failure: SQLException) {
        SnapshotSaveOutcome.Failed(PostgresFailures.refusedOrThrow(failure))
    }

    /** Runs the upsert [statement] of [snapshot]; whether it wrote the row. */
    private fun upsert(connection: Connection, statement: String, snapshot: SnapshotRecord): Boolean =
        connection.prepareStatement(statement).use { save ->
            bind(save, 0, snapshot)
            save.executeQuery().use { rows -> rows.next() }
        }

    /** Sets the parameters of [snapshot]'s row, the [PostgresSnapshotTables.ROW_PARAMETERS] after [offset]. */
    private fun bind(save: PreparedStatement, offset: Int, snapshot: SnapshotRecord) {
        save.setString(offset + 1, snapshot.ref.tenantId)
        save.setString(offset + 2, snapshot.ref.id)
        save.setInt(offset + 3, snapshot.version)
        save.setString(offset + 4, snapshot.schemaFingerprint)
        save.setString(offset + 5, snapshot.state)
        save.setNullableString(offset + 6, snapshot.scope.ownerId)
        save.setNullableString(offset + 7, snapshot.scope.spaceId)
        save.setBoolean(offset + 8, snapshot.deleted)
        save.setLong(offset + 9, snapshot.firstEventTime)
        save.setLong(offset + 10, snapshot.lastEventTime)
        save.setString(offset + 11, AccessValues.text(snapshot.access))
        save.setNullableString(offset + 12, snapshot.operator?.let(PostgresOperators::encode))
        save.setNullableString(offset + 13, snapshot.firstOperator?.let(PostgresOperators::encode))
        save.setNullableString(offset + 14, snapshot.schedules.takeIf { it.isNotEmpty() }?.let(::encodeSchedules))
        save.setInt(offset + 15, snapshot.stateRevision)
    }

    /** [snapshots] as one array per column, in their order ([PostgresSnapshotTables.saveRowsArrays]). */
    private fun bindArrays(save: PreparedStatement, connection: Connection, snapshots: List<SnapshotRecord>) {
        val size = snapshots.size
        val tenantIds = arrayOfNulls<String>(size)
        val aggregateIds = arrayOfNulls<String>(size)
        val versions = arrayOfNulls<Int>(size)
        val fingerprints = arrayOfNulls<String>(size)
        val states = arrayOfNulls<String>(size)
        val ownerIds = arrayOfNulls<String>(size)
        val spaceIds = arrayOfNulls<String>(size)
        val deleted = arrayOfNulls<Boolean>(size)
        val firstEventTimes = arrayOfNulls<Long>(size)
        val lastEventTimes = arrayOfNulls<Long>(size)
        val accesses = arrayOfNulls<String>(size)
        val operators = arrayOfNulls<String>(size)
        val firstOperators = arrayOfNulls<String>(size)
        val schedules = arrayOfNulls<String>(size)
        val stateRevisions = arrayOfNulls<Int>(size)
        for (i in 0 until size) {
            val snapshot = snapshots[i]
            val ref = snapshot.ref
            tenantIds[i] = ref.tenantId
            aggregateIds[i] = ref.id
            versions[i] = snapshot.version
            fingerprints[i] = snapshot.schemaFingerprint
            states[i] = snapshot.state
            ownerIds[i] = snapshot.scope.ownerId
            spaceIds[i] = snapshot.scope.spaceId
            deleted[i] = snapshot.deleted
            firstEventTimes[i] = snapshot.firstEventTime
            lastEventTimes[i] = snapshot.lastEventTime
            accesses[i] = AccessValues.text(snapshot.access)
            operators[i] = snapshot.operator?.let(PostgresOperators::encode)
            firstOperators[i] = snapshot.firstOperator?.let(PostgresOperators::encode)
            schedules[i] = snapshot.schedules.takeIf { it.isNotEmpty() }?.let(::encodeSchedules)
            stateRevisions[i] = snapshot.stateRevision
        }
        save.setArray(1, connection.createArrayOf("text", tenantIds))
        save.setArray(2, connection.createArrayOf("text", aggregateIds))
        save.setArray(3, connection.createArrayOf("int4", versions))
        save.setArray(4, connection.createArrayOf("text", fingerprints))
        save.setArray(5, connection.createArrayOf("text", states))
        save.setArray(6, connection.createArrayOf("text", ownerIds))
        save.setArray(7, connection.createArrayOf("text", spaceIds))
        save.setArray(8, connection.createArrayOf("bool", deleted))
        save.setArray(9, connection.createArrayOf("int8", firstEventTimes))
        save.setArray(10, connection.createArrayOf("int8", lastEventTimes))
        save.setArray(11, connection.createArrayOf("text", accesses))
        save.setArray(12, connection.createArrayOf("text", operators))
        save.setArray(13, connection.createArrayOf("text", firstOperators))
        save.setArray(14, connection.createArrayOf("text", schedules))
        save.setArray(15, connection.createArrayOf("int4", stateRevisions))
    }

    override suspend fun markStale(ref: AggregateRef): Boolean = dispatcher.jdbc {
        require(ref.type.context == context) { "$ref is not in context $context." }
        removed.unless(ref.type.name, false) { connection, tables ->
            connection.prepareStatement(tables.markStale).use { mark ->
                mark.setString(1, ref.tenantId)
                mark.setString(2, ref.id)
                mark.executeUpdate() > 0
            }
        }
    }

    override suspend fun pending(
        type: AggregateType,
        revision: Int,
        after: AggregateRef?,
        limit: Int,
    ): List<AggregateRef> = dispatcher.jdbc {
        require(type.context == context) { "$type is not in context $context." }
        require(limit >= 1) { "A page holds at least one ref." }
        removed.unless(type.name, emptyList()) { connection, tables ->
            pendingIn(connection, tables, type, revision, after, limit)
        }
    }

    private fun pendingIn(
        connection: Connection,
        tables: PostgresSnapshotTables,
        type: AggregateType,
        revision: Int,
        after: AggregateRef?,
        limit: Int,
    ): List<AggregateRef> =
        connection.prepareStatement(if (after == null) tables.pendingFirst else tables.pendingAfter).use { query ->
            query.setInt(1, revision)
            if (after == null) {
                query.setInt(2, limit)
            } else {
                query.setString(2, after.tenantId)
                query.setString(3, after.id)
                query.setInt(4, limit)
            }
            query.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        add(type.ref(rows.getString(1), rows.getString(2)))
                    }
                }
            }
        }

    override suspend fun table(type: AggregateType): SnapshotTable? = dispatcher.jdbc {
        require(type.context == context) { "$type is not in context $context." }
        dataSource.autoCommitted { connection -> tables(connection, type.name).recorded(connection) }?.also { table ->
            // A record says removed whatever is there now: a table put back is not served, one renewed is again.
            if (table.removed) removed.found(type.name) else removed.served(type.name)
        }
    }

    override suspend fun claim(
        type: AggregateType,
        revision: Int,
        fill: SnapshotFill,
        lower: Boolean,
    ): SnapshotTable = dispatcher.jdbc {
        require(type.context == context) { "$type is not in context $context." }
        require(revision >= 1) { "A state revision starts at 1." }
        dataSource.autoCommitted { connection ->
            val tables = tables(connection, type.name)
            connection.prepareStatement(tables.claim).use { claim ->
                claim.setString(1, tables.base)
                claim.setInt(2, revision)
                claim.setBoolean(3, revision != 1)
                claim.setString(4, WireNames.of(fill))
                claim.setBoolean(5, lower)
                claim.executeQuery().use { rows -> if (rows.next()) PostgresSnapshotTables.tableOf(rows) else null }
            } ?: checkNotNull(tables.recorded(connection))
        }
    }

    /**
     * Makes [type]'s table when it is missing, as at a first use, then resets its record while its generation is
     * below [generation] (`SnapshotRebuildStore.renew`), on one connection; the record after, or null when it has none.
     */
    override suspend fun renew(type: AggregateType, generation: Int): SnapshotTable? = dispatcher.jdbc {
        require(type.context == context) { "$type is not in context $context." }
        dataSource.autoCommitted { connection ->
            val tables = tables(connection, type.name)
            val recorded = tables.recorded(connection) ?: return@autoCommitted null
            if (recorded.generation >= generation) return@autoCommitted recorded
            // The table before the record: a reset record never stands over a missing table.
            tables.schema(connection, ddl)
            tables.renewed(connection, generation) ?: tables.recorded(connection)
        }?.also { table -> if (!table.removed) removed.served(type.name) }
    }

    override suspend fun markBackfilled(type: AggregateType, revision: Int, generation: Int): SnapshotTable? =
        dispatcher.jdbc {
            require(type.context == context) { "$type is not in context $context." }
            dataSource.autoCommitted { tables(it, type.name).markBackfilled(it, revision, generation) }
        }

    override suspend fun mark(
        type: AggregateType,
        revision: Int,
        rebuilding: Boolean?,
        backfilled: Boolean?,
    ): SnapshotTable? = dispatcher.jdbc {
        require(type.context == context) { "$type is not in context $context." }
        dataSource.autoCommitted { connection ->
            val tables = tables(connection, type.name)
            connection.prepareStatement(tables.mark).use { mark ->
                mark.setNullableBoolean(1, rebuilding)
                mark.setNullableBoolean(2, backfilled)
                mark.setString(3, tables.base)
                mark.setInt(4, revision)
                mark.executeQuery().use { rows -> if (rows.next()) PostgresSnapshotTables.tableOf(rows) else null }
            }
        }
    }

    // Interruptible: the kernel gives up on a load past its timeout, and the read ends with it.
    override suspend fun load(ref: AggregateRef): SnapshotRecord? = dispatcher.jdbcRead {
        require(ref.type.context == context) { "$ref is not in context $context." }
        removed.unless(ref.type.name, null) { connection, tables ->
            connection.prepareStatement(tables.load).use { query ->
                query.setString(1, ref.tenantId)
                query.setString(2, ref.id)
                query.executeQuery().use { rows -> if (rows.next()) snapshotOf(ref.type, rows) else null }
            }
        }
    }

    /** The snapshots of [refs] with one statement a type: its keys joined as two arrays on both key columns. */
    override suspend fun loadAll(refs: Collection<AggregateRef>): Map<AggregateRef, SnapshotRecord> =
        dispatcher.jdbcRead {
            val found = LinkedHashMap<AggregateRef, SnapshotRecord>()
            LinkedHashSet(refs).groupBy { it.type }.forEach { (type, theirs) ->
                require(type.context == context) { "$type is not in context $context." }
                removed.unless(type.name, Unit) { connection, tables ->
                    connection.prepareStatement(tables.loadAll).use { query ->
                        query.setArray(1, connection.createArrayOf("text", theirs.map { it.tenantId }.toTypedArray()))
                        query.setArray(2, connection.createArrayOf("text", theirs.map { it.id }.toTypedArray()))
                        query.executeQuery().use { rows ->
                            while (rows.next()) snapshotOf(type, rows)?.let { found[it.ref] = it }
                        }
                    }
                }
            }
            found
        }

    /**
     * The table of [aggregateName]'s snapshots, made sure of on [connection], when this store keeps [context]'s
     * snapshots in [dataSource]: the log of that context in that database reads a snapshot with its tail in one
     * statement. Null when the store is another context's or in another database.
     */
    internal fun sharedTable(connection: Connection, dataSource: DataSource, context: String, aggregateName: String) =
        if (dataSource === this.dataSource && context == this.context) {
            tables(connection, aggregateName).snapshot
        } else {
            null
        }

    /**
     * The snapshot of [row], its columns named with [prefix] ([PostgresSnapshotTables.READ_COLUMNS]), or null when its
     * schedules hold a rule or misfire this version of Wow cannot read (a later version's): warned of once per value
     * and skipped whole so the caller replays from the log instead of poisoning a batch or overwriting the schedule.
     */
    internal fun snapshotOf(type: AggregateType, row: ResultSet, prefix: String = ""): SnapshotRecord? {
        val schedules = row.getString(prefix + "schedules")?.let { text ->
            try {
                decodeSchedules(text)
            } catch (failure: JacksonException) {
                val (field, value) = unreadableSchedule(failure)
                unknown.warn(field, value)
                return null
            }
        }.orEmpty()
        return SnapshotRecord(
            ref = type.ref(row.getString(prefix + "tenant_id"), row.getString(prefix + "aggregate_id")),
            version = row.getInt(prefix + "version"),
            schemaFingerprint = row.getString(prefix + "schema_fingerprint"),
            state = row.getString(prefix + "state"),
            scope = Scope(row.getString(prefix + "owner_id"), row.getString(prefix + "space_id")),
            deleted = row.getBoolean(prefix + "deleted"),
            firstEventTime = row.getLong(prefix + "first_event_time"),
            lastEventTime = row.getLong(prefix + "last_event_time"),
            access = AccessValues.parse(row.getString(prefix + "access")).orEmpty(),
            operator = row.getString(prefix + "operator")?.let(PostgresOperators::decode),
            firstOperator = row.getString(prefix + "first_operator")?.let(PostgresOperators::decode),
            schedules = schedules,
            stateRevision = row.getInt(prefix + "state_revision"),
        )
    }

    private fun PreparedStatement.setNullableString(index: Int, value: String?) {
        if (value == null) setNull(index, Types.VARCHAR) else setString(index, value)
    }

    private fun PreparedStatement.setNullableBoolean(index: Int, value: Boolean?) {
        if (value == null) setNull(index, Types.BOOLEAN) else setBoolean(index, value)
    }

    internal companion object {
        /** The parameters of one refused snapshot's row of [PostgresSnapshotTables.markRefusedRows]. */
        const val MARK_PARAMETERS = 4

        /** [catchUpWritesInFlight] with a pool of 32 connections or more. */
        const val CATCH_UP_WRITES_IN_FLIGHT = 8

        /** The share of the pool the writes may hold while the subscription is behind: one in four. */
        const val POOL_SHARE = 4

        /**
         * The writes while the subscription is behind, for a pool of [maxConnections] (null: unknown): a quarter of it,
         * at most [CATCH_UP_WRITES_IN_FLIGHT] and never under the [steady] count; when the pool's size is unknown,
         * stays at [steady] so a small pool is not starved.
         */
        fun catchUpOf(maxConnections: Int?, steady: Int): Int =
            maxConnections?.let { maxOf(steady, minOf(CATCH_UP_WRITES_IN_FLIGHT, it / POOL_SHARE)) }
                ?: steady

        /** The order of the snapshot tables' keys, the `C` collation's: tenant, then aggregate id, by code point. */
        val KEY_ORDER: Comparator<SnapshotRecord> = Comparator { left, right ->
            compareCodePoints(left.ref.tenantId, right.ref.tenantId).takeIf { it != 0 }
                ?: compareCodePoints(left.ref.id, right.ref.id)
        }

        val json: JsonMapper = WowJson.mapper

        val reader: JsonMapper = WowJson.readerBuilder().build()

        /** The schedule values of a later version this JVM's snapshot stores read, each warned of once. */
        internal val unknown = UnknownStoredValues("the snapshots")

        /**
         * The field and value of a stored snapshot's schedules that [failure] says this version cannot read, without
         * quoting raw rule text: a later version's rule type (`schedules.type`), an unknown enumeration value
         * (`schedules.misfire`), or the exception's simple name.
         */
        fun unreadableSchedule(failure: JacksonException): Pair<String, String> = when (failure) {
            is InvalidTypeIdException -> "schedules.type" to failure.typeId.toString()
            is InvalidFormatException -> {
                val path = failure.path.joinToString(".") { it.propertyName ?: "${it.index}" }
                val field = if (path.isEmpty()) "schedules" else "schedules.$path"
                val value = if (failure.targetType?.isEnum == true) "${failure.value}" else failure.javaClass.simpleName
                field to value
            }
            else -> "schedules" to failure.javaClass.simpleName
        }

        fun encodeOperator(operator: Operator): String = PostgresOperators.encode(operator)

        fun decodeOperator(text: String): Operator = PostgresOperators.decode(text)

        /** Each rule by its key, each written as its own value so it carries its `type`. */
        fun encodeSchedules(schedules: Map<String, ScheduleRule>): String {
            val node = json.createObjectNode()
            schedules.forEach { (key, rule) -> node.set(key, json.readTree(json.writeValueAsString(rule))) }
            return json.writeValueAsString(node)
        }

        fun decodeSchedules(text: String): Map<String, ScheduleRule> = buildMap {
            for ((key, rule) in reader.readTree(text).properties()) {
                put(key, reader.treeToValue(rule, ScheduleRule::class.java))
            }
        }
    }
}

private val logger = LoggerFactory.getLogger(PostgresSnapshotStore::class.java)
