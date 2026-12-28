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
import me.ahoo.wow.postgres.PostgresBatches
import me.ahoo.wow.postgres.PostgresEnsuredTables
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
import me.ahoo.wow.spi.snapshot.PendingSnapshot
import me.ahoo.wow.spi.snapshot.PendingSnapshots
import me.ahoo.wow.spi.snapshot.SnapshotNewest
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.snapshot.SnapshotTag
import me.ahoo.wow.spi.store.StoreCallMarks
import org.slf4j.LoggerFactory
import tools.jackson.core.JacksonException
import tools.jackson.databind.exc.InvalidFormatException
import tools.jackson.databind.exc.InvalidTypeIdException
import tools.jackson.databind.json.JsonMapper
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource

/**
 * The [SnapshotStore] of one bounded context on PostgreSQL (documentation/designs/03-snapshots.md §3).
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

    private val created = PostgresEnsuredTables<String, PostgresSnapshotTables>()

    /** The aggregate types whose table was removed under its record: served no more ([SnapshotTable.removed]). */
    private val removed = PostgresRemovedTables(dataSource, context, ddl, store, ::tables)

    /** The part of the rebuild control plane with statements of its own: [retract], [committedAfter] and [outdated]. */
    private val control = PostgresSnapshotRebuilds(dataSource, context, dispatcher, removed)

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
     * however many first uses ask at once ([PostgresEnsuredTables]). Under `ddl: none` tables that do not exist yet are
     * not remembered, so their format is checked once they do.
     */
    private fun tables(connection: Connection, aggregateName: String): PostgresSnapshotTables =
        created.getIfPresent(aggregateName) {
            PostgresSnapshotTables(context, aggregateName)
                .takeIf { it.ensure(connection, ddl, store) { removed.found(aggregateName) } }
        } ?: PostgresSnapshotTables(context, aggregateName)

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

    override suspend fun save(snapshot: SnapshotRecord): SnapshotSaveOutcome = dispatcher.jdbc {
        require(snapshot.ref.type.context == context) { "${snapshot.ref} is not in context $context." }
        removed.unless(snapshot.ref.type.name, SnapshotSaveOutcome.Refused) { connection, tables ->
            saveIn(connection, tables, snapshot)
        }
    }

    /**
     * The version-guarded save of [snapshot] on [connection]: fast-path upsert first; when not returned, settles
     * lower-epoch writes (`WrittenPending`) and asymmetric stale marks (`RefusedPending`) under `FOR UPDATE`. Each is a
     * statement of its own, so a [retract] may delete the row between the two: the settle then finds none, and both run
     * again, the upsert to insert. A row that is there always answers, so [SnapshotSaveOutcome.Refused] never leaves
     * the aggregate without one.
     */
    private fun saveIn(
        connection: Connection,
        tables: PostgresSnapshotTables,
        snapshot: SnapshotRecord,
    ): SnapshotSaveOutcome {
        repeat(MAX_SAVE_ATTEMPTS) {
            upserted(connection, tables, snapshot)?.let { return it }
            settled(connection, tables, snapshot)?.let { return it }
        }
        throw StorageUnavailableException(
            "The snapshot save of ${snapshot.ref}@${snapshot.version} met a row that was gone again before it could " +
                "settle over $MAX_SAVE_ATTEMPTS attempts; retry later.",
        )
    }

    /** The fast-path upsert of [snapshot]; null when a row is stored and its guard refused it. */
    private fun upserted(
        connection: Connection,
        tables: PostgresSnapshotTables,
        snapshot: SnapshotRecord,
    ): SnapshotSaveOutcome? = connection.prepareStatement(tables.save).use { save ->
        PostgresSnapshotBindings.bind(save, 0, snapshot)
        save.executeQuery().use { rows ->
            if (rows.next()) {
                rows.getInt(1)
                if (rows.wasNull()) SnapshotSaveOutcome.Written else SnapshotSaveOutcome.WrittenPending
            } else {
                null
            }
        }
    }

    /** The settle of [snapshot] over the row [upserted] met; null when that row was deleted since. */
    private fun settled(
        connection: Connection,
        tables: PostgresSnapshotTables,
        snapshot: SnapshotRecord,
    ): SnapshotSaveOutcome? = connection.prepareStatement(tables.settleUnwritten).use { settle ->
        PostgresSnapshotBindings.bind(settle, 0, snapshot)
        settle.executeQuery().use { rows -> if (rows.next()) outcomeOf(rows.getInt(3)) else null }
    }

    override suspend fun rewrite(snapshot: SnapshotRecord, before: SnapshotTag): Boolean = dispatcher.jdbc {
        require(snapshot.ref.type.context == context) { "${snapshot.ref} is not in context $context." }
        if (snapshot.version < before.version || before.epoch > snapshot.epoch) return@jdbc false
        removed.unless(snapshot.ref.type.name, false) { connection, tables ->
            connection.prepareStatement(tables.rewrite).use { update ->
                PostgresSnapshotBindings.bindRewrite(update, snapshot, before)
                update.executeUpdate() == 1
            }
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
    private class WrittenRows(
        val matched: Int,
        val map: Map<Pair<String, String>, SnapshotSaveOutcome>?,
        val anyPending: Boolean,
    )

    private fun readWritten(rows: ResultSet, snapshots: List<SnapshotRecord>): WrittenRows {
        var matched = 0
        var map: HashMap<Pair<String, String>, SnapshotSaveOutcome>? = null
        var anyPending = false
        while (rows.next()) {
            val tenant = rows.getString(1)
            val id = rows.getString(2)
            rows.getInt(3)
            val outcome = if (rows.wasNull()) SnapshotSaveOutcome.Written else SnapshotSaveOutcome.WrittenPending
            if (outcome === SnapshotSaveOutcome.WrittenPending) anyPending = true
            if (map == null && !anyPending && matched < snapshots.size) {
                val expected = snapshots[matched].ref
                if (expected.tenantId == tenant && expected.id == id) {
                    matched++
                    continue
                }
            }
            if (map == null) {
                map = HashMap<Pair<String, String>, SnapshotSaveOutcome>(snapshots.size).apply {
                    for (i in 0 until matched) {
                        val ref = snapshots[i].ref
                        put(ref.tenantId to ref.id, SnapshotSaveOutcome.Written)
                    }
                }
            }
            map[tenant to id] = outcome
        }
        return WrittenRows(matched, map, anyPending)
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
                    PostgresSnapshotBindings.bindArrays(save, connection, snapshots)
                } else {
                    val width = PostgresSnapshotTables.ROW_PARAMETERS
                    for (row in snapshots.indices) {
                        PostgresSnapshotBindings.bind(save, row * width, snapshots[row])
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
        return finishSaveRows(connection, tables, snapshots, written, alone)
    }

    /**
     * The outcomes of [snapshots], those the upsert [written] left out settled with one statement. A row it met and the
     * settle no longer finds was deleted in between ([retract]), which only an upsert committed on its own allows
     * ([alone]): that snapshot is saved again alone. In the batch's transaction the upsert holds the lock of each row
     * it met, one its guard refused too, so none is gone by the settle.
     */
    private fun finishSaveRows(
        connection: Connection,
        tables: PostgresSnapshotTables,
        snapshots: List<SnapshotRecord>,
        written: WrittenRows,
        alone: Boolean,
    ): List<SnapshotSaveOutcome> {
        if (written.map == null && written.matched == snapshots.size) {
            return List(snapshots.size) { SnapshotSaveOutcome.Written }
        }
        val unwritten = if (written.map == null) {
            snapshots.subList(written.matched, snapshots.size)
        } else if (written.map.size == snapshots.size) {
            emptyList()
        } else {
            snapshots.filter { (it.ref.tenantId to it.ref.id) !in written.map }
        }
        val settled = settleUnwritten(connection, tables, unwritten)
        return List(snapshots.size) { index ->
            val snapshot = snapshots[index]
            val key = snapshot.ref.tenantId to snapshot.ref.id
            val fast = if (written.map == null) {
                if (index < written.matched) SnapshotSaveOutcome.Written else null
            } else {
                written.map[key]
            }
            fast ?: settled[key]
                ?: if (alone) savedAlone(connection, tables, snapshot) else SnapshotSaveOutcome.Refused
        }
    }

    private fun settleUnwritten(
        connection: Connection,
        tables: PostgresSnapshotTables,
        unwritten: List<SnapshotRecord>,
    ): Map<Pair<String, String>, SnapshotSaveOutcome> {
        if (unwritten.isEmpty()) return emptyMap()
        return connection.prepareStatement(tables.settleUnwrittenRows).use { settle ->
            PostgresSnapshotBindings.bindArrays(settle, connection, unwritten)
            settle.executeQuery().use { rows ->
                HashMap<Pair<String, String>, SnapshotSaveOutcome>(unwritten.size).apply {
                    while (rows.next()) {
                        put(rows.getString(1) to rows.getString(2), outcomeOf(rows.getInt(3)))
                    }
                }
            }
        }
    }

    /**
     * [snapshot] saved alone, after a statement of several was refused for a value or its row was deleted under one:
     * refused alone, it failed.
     */
    private fun savedAlone(
        connection: Connection,
        tables: PostgresSnapshotTables,
        snapshot: SnapshotRecord,
    ): SnapshotSaveOutcome = try {
        saveIn(connection, tables, snapshot)
    } catch (failure: SQLException) {
        SnapshotSaveOutcome.Failed(PostgresFailures.refusedOrThrow(failure))
    }

    private fun outcomeOf(code: Int): SnapshotSaveOutcome = when (code) {
        PostgresSnapshotTables.OUTCOME_WRITTEN -> SnapshotSaveOutcome.Written
        PostgresSnapshotTables.OUTCOME_WRITTEN_PENDING -> SnapshotSaveOutcome.WrittenPending
        PostgresSnapshotTables.OUTCOME_REFUSED_PENDING -> SnapshotSaveOutcome.RefusedPending
        PostgresSnapshotTables.OUTCOME_REFUSED -> SnapshotSaveOutcome.Refused
        else -> error("A settled snapshot has no outcome $code.")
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

    /** Each step a dispatcher call and a connection of its own, so a node that stops waits for one step only. */
    override suspend fun pending(
        type: AggregateType,
        epoch: Int,
        after: AggregateRef?,
        limit: Int,
    ): List<PendingSnapshot> = PendingSnapshots.scan(after, limit) { last, keys ->
        dispatcher.jdbc {
            require(type.context == context) { "$type is not in context $context." }
            removed.unless(type.name, null) { connection, tables ->
                tables.pendingStep(connection, type, epoch, last, keys)
            }
        }
    }

    override suspend fun prepare(type: AggregateType) {
        dispatcher.jdbc {
            require(type.context == context) { "$type is not in context $context." }
            dataSource.autoCommitted { connection ->
                val t = PostgresSnapshotTables(context, type.name)
                if (t.schema(connection, ddl)) {
                    created.getIfPresent(type.name) { t }
                }
            }
        }
    }

    override suspend fun table(type: AggregateType): SnapshotTable? = dispatcher.jdbc {
        require(type.context == context) { "$type is not in context $context." }
        dataSource.autoCommitted { connection ->
            val t = PostgresSnapshotTables(context, type.name)
            t.registry(connection, ddl)
            if (ddl.checks) {
                if (t.removedUnder(connection, store)) removed.found(type.name)
            } else if (!PostgresFormat.finds(connection, PostgresSnapshotTables.TABLES)) {
                return@autoCommitted null
            }
            t.recorded(connection)
        }?.also { table ->
            // A record says removed whatever is there now: a table put back is not served, one renewed is again.
            if (table.removed) removed.found(type.name) else removed.served(type.name)
        }
    }

    override suspend fun replace(type: AggregateType, before: SnapshotTable?, after: SnapshotTable): Boolean =
        dispatcher.jdbc {
            require(type.context == context) { "$type is not in context $context." }
            dataSource.autoCommitted { connection ->
                val t = PostgresSnapshotTables(context, type.name)
                t.registry(connection, ddl)
                t.replace(connection, before, after)
            }.also { replaced ->
                if (replaced) {
                    if (after.removed) removed.found(type.name) else removed.served(type.name)
                }
            }
        }

    override suspend fun newest(type: AggregateType): SnapshotNewest {
        require(type.context == context) { "$type is not in context $context." }
        return SnapshotNewest.Unsupported
    }

    override suspend fun retract(ref: AggregateRef, before: SnapshotTag, snapshot: SnapshotRecord?): Boolean =
        control.retract(ref, before, snapshot)

    override suspend fun outdated(type: AggregateType, fingerprint: String): Boolean =
        control.outdated(type, fingerprint)

    override suspend fun committedAfter(
        type: AggregateType,
        commitTime: Long,
        after: AggregateRef?,
        limit: Int,
    ): List<AggregateRef> = control.committedAfter(type, commitTime, after, limit)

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
            epoch = row.getInt(prefix + "claim_epoch"),
            staleVersion = row.getInt(prefix + "stale_version").takeUnless { row.wasNull() },
        )
    }

    internal companion object {
        /** How often a [save] starts over before it gives up: each time, another [retract] deleted the row it met. */
        const val MAX_SAVE_ATTEMPTS = 128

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
