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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.PostgresLogAccess.Companion.INSUFFICIENT_PRIVILEGE
import me.ahoo.wow.postgres.PostgresLogCatalog.Companion.UNDEFINED_TABLE
import me.ahoo.wow.postgres.PostgresLogCatalog.Companion.UNIQUE_VIOLATION
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.notAppendedAfter
import me.ahoo.wow.spi.store.StoreCallMarks
import org.postgresql.util.PSQLException
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource

/**
 * The group appends of a [PostgresEventLog] ([appendAll]), each stream appended again alone through [single].
 */
internal class PostgresLogGroupAppender(
    private val single: PostgresLogAppender,
    private val dataSource: DataSource,
    private val tables: PostgresEventLogTables,
    private val logRows: PostgresLogRows,
    private val catalog: PostgresLogCatalog,
    private val typeRefusals: PostgresTypeRefusals,
    /** The rows above which a group binds as arrays ([PostgresBatches.ARRAYS_ABOVE]). */
    private val arraysAbove: Int = PostgresBatches.ARRAYS_ABOVE,
) {
    private val failedBinds = AtomicLong()

    /**
     * The array statements whose parameters did not bind ([PostgresBatches.INVALID_PARAMETER_VALUE]): a defect, each
     * logged and its group failed, never taken for refused streams and appended again a partition at a time.
     */
    val bindFailures: Long get() = failedBinds.get()

    /**
     * Group commit: the streams of one partition in one autocommitted statement
     * ([PostgresEventLogTables.appendGroup]), so a group costs one round trip, as one [PostgresLogAppender.append]
     * does.
     *
     * **Version checks.** Each stream keeps its own check: the statement reads every aggregate's version and takes a
     * sequence only for the streams exactly one version ahead of theirs, bumping the partition's
     * counter once by their count `k` and writing them at the `k` sequences after it, in the group's order. A stream
     * that does not fit gets its conflict, or its duplicate when its request is committed, as
     * [PostgresLogAppender.append] answers it; the others commit.
     *
     * **No gaps**. The bump and the inserts are one statement: they commit together or not at
     * all, and the counter row stays locked until then, so the order in which commits become visible is the sequence
     * order, whichever node appends to the partition. Another node may append to the partition at once (Local mode
     * during a handover): its statement queues on the counter row. When it commits a version a stream of
     * the group needs after this statement read the versions, the group's insert hits the unique version key; a stream
     * repeating a committed request hits the request key; a value PostgreSQL refuses fails the statement too, and so
     * does PostgreSQL ending a deadlock with it (`40P01`; the group takes its locks in one order, so none is expected).
     * Each rolls the whole statement back, the bump included, and is a definite abort: the streams are then appended
     * one by one, each getting the outcome [PostgresLogAppender.append] gives it, and the rest commit (as MongoDB's
     * group commit does).
     *
     * **Unknown.** Any other failure, a connection lost while the statement runs included, leaves the group's commit
     * unknown: every stream of it is [AppendOutcome.Unknown], never appended again one by one.
     *
     * **Several partitions**. A group may hold the streams of several
     * partitions, which the append queue's mergers gather into one call: one statement then bumps each partition's
     * counter by its streams that fit, in partition order ([PostgresEventLogTables.appendGroupAcross]), so the group
     * costs one round trip and one commit. A definite abort of it is retried a partition at a time, each as a group of
     * one partition: a stream's conflict or duplicate decides its own partition's group only.
     *
     * A group of more than [MAX_GROUP] streams is committed about [MAX_GROUP] at a time, keeping an aggregate's
     * streams together up to [MAX_STATEMENT_STREAMS] so every statement's parameters stay within the wire protocol's
     * 65,535 limit (#7916). A chunk whose statement was not sent answers each of its streams
     * [AppendOutcome.Unwritable] with what failed before it ([PostgresLogAppender.unsentOrOutcome]). When that is the
     * store out of reach, a connection the pool did not lend or a [StorageUnavailableException], it ends the call: the
     * chunks after it are not tried and answer the same, so a group waits for such a store once. Any other failure is
     * the chunk's own, a type's perhaps, and behind it, as behind a chunk that was sent, the later ones go on. What the
     * chunks before it answered stands.
     *
     * **Unwritable**. A stream whose aggregate's table the store, as it now stands, cannot make sure of (the
     * [IllegalStateException] of [PostgresLogCatalog.tableOf] or [PostgresLogCatalog.requireKeys]: missing under
     * `ddl: validate`, missing its unique keys under `ddl: none`, or a format or registry record it cannot take) is
     * [AppendOutcome.Unwritable] with it, and its chunk goes on with the other types; a chunk of such streams alone
     * sends nothing. A table gone under the statement (`42P01`) that the store
     * then cannot make sure of again, or that still does not exist (`ddl: none`), is answered so too, the chunk's other
     * types appended again without it; so is a table the store's account may not insert into or read, read after
     * PostgreSQL refused the statement for a privilege (`42501`), which ran nothing ([appendRefusing]); not for a grant
     * or a missing table once a statement of the chunk may have committed ([appendByPartition]), though the re-check
     * after a `42P01` ([PostgresTypeRefusals.refuseIn]) runs as before, a privilege it lacks thrown as before. A
     * statement that fails keeps each refused stream's answer.
     *
     * [marks], when the call is clocked: its first connection acquired, its first statement sent and its last
     * statement's result read, a definite abort's appends again among them.
     */
    fun appendAll(
        parts: IntArray,
        streams: List<Append>,
        marks: StoreCallMarks?,
        deadline: PostgresAppendDeadline,
    ): List<AppendOutcome> {
        if (streams.size <= MAX_GROUP) {
            return appendChunk(parts, streams, marks, deadline).outcomes
        }
        return appendChunked(parts, streams, marks, deadline)
    }

    private fun appendChunked(
        parts: IntArray,
        streams: List<Append>,
        marks: StoreCallMarks?,
        deadline: PostgresAppendDeadline,
    ): List<AppendOutcome> {
        val outcomes = arrayOfNulls<AppendOutcome>(streams.size)
        val failed = HashMap<AggregateRef, AppendOutcome>()
        // The store out of reach: the later chunks are not tried.
        var outage: AppendOutcome.Unwritable? = null
        chunksOf(streams, MAX_GROUP, MAX_STATEMENT_STREAMS).forEach { chunk ->
            val active = ArrayList<IndexedValue<Append>>(chunk.size)
            chunk.forEach { entry ->
                val prior = failed[entry.value.stream.ref]
                if (prior != null) outcomes[entry.index] = prior else active += entry
            }
            if (active.isEmpty()) return@forEach
            val group = ArrayList<Append>(active.size).apply {
                for (i in active.indices) add(active[i].value)
            }
            val chunkOutcomes = outage?.let { untried -> group.map { untried } } ?: run {
                val chunkParts = IntArray(active.size) { parts[active[it].index] }
                appendChunk(chunkParts, group, marks, deadline).also { outage = it.outage }.outcomes
            }
            recordChunkOutcomes(active, chunkOutcomes, outcomes, failed)
        }
        return List(outcomes.size) { checkNotNull(outcomes[it]) }
    }

    private fun recordChunkOutcomes(
        active: List<IndexedValue<Append>>,
        chunkOutcomes: List<AppendOutcome>,
        outcomes: Array<AppendOutcome?>,
        failed: MutableMap<AggregateRef, AppendOutcome>,
    ) {
        chunkOutcomes.forEachIndexed { at, outcome ->
            val entry = active[at]
            outcomes[entry.index] = outcome
            if (outcome !is AppendOutcome.Committed) {
                val stream = entry.value.stream
                failed.putIfAbsent(stream.ref, behind(stream, outcome))
            }
        }
    }

    /** What a later stream of [stream]'s aggregate is once [stream] did not commit, by its [outcome]. */
    private fun behind(stream: EventStreamRecord, outcome: AppendOutcome): AppendOutcome =
        outcome as? AppendOutcome.Unwritable ?: notAppendedAfter(stream, outcome)

    /** What [appendChunk] answers: its streams' [outcomes], and the [outage] that kept its statement from being sent. */
    private class Chunk(val outcomes: List<AppendOutcome>, val outage: AppendOutcome.Unwritable? = null)

    /**
     * One statement's [group], each stream of the partition in [parts] beside it: their outcomes, every one the same
     * when the statement's outcome is a failure, but for the streams of a type whose table is refused, each
     * [AppendOutcome.Unwritable] with its refusal, which the statement does not hold.
     */
    private fun appendChunk(
        parts: IntArray,
        group: List<Append>,
        marks: StoreCallMarks?,
        deadline: PostgresAppendDeadline,
    ): Chunk {
        var lent = false
        var sent = false
        // Outside the connection's block, so that a statement that fails keeps each refused stream's own answer.
        val refusals = HashMap<AggregateType, IllegalStateException>()
        val outcome = try {
            return Chunk(
                dataSource.autoCommitted { connection ->
                    lent = true
                    marks?.acquired()
                    deadline.within(connection) {
                        typeRefusals.refuseIn(connection, group, refusals)
                        appendRefusing(connection, parts, group, refusals, marks, deadline) { sent = it }
                    }
                },
            )
        } catch (failure: SQLException) {
            // Cancelled at the bound, it rolled back: as surely not appended as one that was not sent.
            val cancelled = deadline.cancelledFirst(failure)
            single.unsentOrOutcome(if (cancelled) deadline.expired(failure) else failure, sent && !cancelled)
        } catch (
            @Suppress("TooGenericExceptionCaught") // Once sent, whatever failed, the statement may have committed.
            failure: Exception,
        ) {
            if (sent) AppendOutcome.Unknown(failure) else AppendOutcome.Unwritable(failure)
        }
        val outage = (outcome as? AppendOutcome.Unwritable)?.takeIf { !lent || it.cause is StorageUnavailableException }
        return Chunk(group.map { unwritableOf(it, refusals) ?: outcome }, outage)
    }

    /**
     * [appendTaken], sent again after a statement that ran nothing for a type the store cannot take as it stands.
     * - A table gone (`42P01`, [withTable]): the chunk's tables are made sure of again, once, each type whose table
     *   still does not exist is refused ([PostgresTypeRefusals.missingRefusal]: `ddl: none` makes none), and the
     *   others are sent again.
     *   After a partition at a time committed some, those are appended again and answered AlreadyCommitted, unless
     *   the re-check ([PostgresTypeRefusals.refuseIn]) refuses their type, as before.
     * - A privilege refused (`42501`): each type whose table the account may not insert into or read is refused
     *   ([PostgresTypeRefusals.ungrantedRefusal]), and the others are sent again.
     *
     * Every round after the first `42P01`'s sends again only when it refused one more type, so the call ends within
     * the chunk's types. A round that refuses none throws the failure, which the chunk answers as before. Once a
     * partition's statement ran after a definite abort ([AfterCommits]), it may have committed streams of any type:
     * no type is refused by [PostgresTypeRefusals.missingRefusal] or [PostgresTypeRefusals.ungrantedRefusal] after it,
     * and a `42P01` makes the tables sure of again, once, with the re-check ([PostgresTypeRefusals.refuseIn]), as
     * before: a privilege the re-check lacks is thrown, not read as a refusal.
     *
     * [sending] is told whether a statement that may have committed was sent: not while a round before any partition
     * ran makes sure of the tables again, so a store that fails there answers the chunk as one never sent.
     */
    private fun appendRefusing(
        connection: Connection,
        parts: IntArray,
        group: List<Append>,
        refusals: MutableMap<AggregateType, IllegalStateException>,
        marks: StoreCallMarks?,
        deadline: PostgresAppendDeadline,
        sending: (Boolean) -> Unit,
    ): List<AppendOutcome> {
        val rounds = PostgresTypeRefusals.Rounds()
        var sent = false
        while (true) {
            try {
                // Once a partition ran, a stream sent again may be one it committed: no privilege is read as refused.
                return appendTaken(connection, parts, group, refusals, marks, deadline, grants = !rounds.ran) {
                    sent = true
                    sending(true)
                }
            } catch (failure: AfterCommits) {
                rounds.ran = true
                rounds.ranTypes += failure.ranTypes
                if (!typeRefusals.refusedAgain(connection, group, refusals, failure.refused, rounds)) throw failure
            } catch (failure: PSQLException) {
                if (!rounds.ran && single.isRefusedUnrun(failure)) sending(false)
                if (!typeRefusals.refusedAgain(connection, group, refusals, failure, rounds)) {
                    sending(sent)
                    throw failure
                }
            }
        }
    }

    /**
     * The outcomes of [group]'s streams: those whose type is not in [refusals] run in one statement ([appendGroupsIn]),
     * [sending] told as it is sent, and refused streams are answered [AppendOutcome.Unwritable]; no statement runs when
     * every stream is refused. [grants]: whether a stream appended alone may be refused for a privilege ([appendAlone]).
     */
    private fun appendTaken(
        connection: Connection,
        parts: IntArray,
        group: List<Append>,
        refusals: Map<AggregateType, IllegalStateException>,
        marks: StoreCallMarks?,
        deadline: PostgresAppendDeadline,
        grants: Boolean,
        sending: () -> Unit,
    ): List<AppendOutcome> {
        if (refusals.isEmpty()) {
            return appendGroupsIn(connection, parts, group, marks, deadline, grants, sending)
        }
        val outcomes = arrayOfNulls<AppendOutcome>(group.size)
        val takenIndices = IntArray(group.size)
        var takenCount = 0
        for (i in group.indices) {
            val refusal = refusals[group[i].stream.ref.type]
            if (refusal != null) {
                outcomes[i] = AppendOutcome.Unwritable(refusal)
            } else {
                takenIndices[takenCount++] = i
            }
        }
        if (takenCount > 0) {
            val takenParts = IntArray(takenCount) { parts[takenIndices[it]] }
            val takenGroup = ArrayList<Append>(takenCount).apply {
                for (i in 0 until takenCount) add(group[takenIndices[i]])
            }
            val results = appendGroupsIn(connection, takenParts, takenGroup, marks, deadline, grants, sending)
            for (i in 0 until takenCount) {
                outcomes[takenIndices[i]] = results[i]
            }
        }
        return List(group.size) { checkNotNull(outcomes[it]) }
    }

    private fun unwritableOf(entry: Append, refusals: Map<AggregateType, IllegalStateException>): AppendOutcome? =
        refusals[entry.stream.ref.type]?.let { AppendOutcome.Unwritable(it) }

    /**
     * [group] in one statement, each stream of the partition in [parts] beside it: the single-partition statement
     * ([PostgresEventLogTables.appendGroup]) when they are of one, the cross-partition one
     * ([PostgresEventLogTables.appendGroupAcross]) otherwise. A definite abort appends them again: one
     * by one in one partition, a partition at a time across several; [grants] as [appendAlone] takes it.
     */
    private class GroupShape(
        val singleTable: AggregateLogTable?,
        val tablesOf: List<AggregateLogTable>?,
        val tables: List<AggregateLogTable>,
        val branches: IntArray?,
    ) {
        fun tableAt(index: Int): AggregateLogTable = singleTable ?: tablesOf!![index]
    }

    private fun resolveGroupShape(connection: Connection, group: List<Append>): GroupShape {
        val firstType = group[0].stream.ref.type
        var singleType = true
        for (i in 1 until group.size) {
            if (group[i].stream.ref.type != firstType) {
                singleType = false
                break
            }
        }
        if (singleType) {
            val singleTable = catalog.tableOf(connection, firstType)
            return GroupShape(singleTable, null, listOf(singleTable), null)
        }
        val byType = HashMap<AggregateType, AggregateLogTable>(4)
        val tablesOf = ArrayList<AggregateLogTable>(group.size).apply {
            for (i in group.indices) {
                val type = group[i].stream.ref.type
                add(byType.computeIfAbsent(type) { catalog.tableOf(connection, it) })
            }
        }
        // Sorted: every group takes its tables' request keys in one order ([PostgresEventLogTables.appendGroup]).
        val tables = byType.values.distinctBy { it.base }.sortedBy { it.base }
        val branches = IntArray(group.size) { tables.indexOf(tablesOf[it]) }
        return GroupShape(null, tablesOf, tables, branches)
    }

    private fun appendGroupsIn(
        connection: Connection,
        parts: IntArray,
        group: List<Append>,
        marks: StoreCallMarks?,
        deadline: PostgresAppendDeadline,
        grants: Boolean,
        sending: () -> Unit,
    ): List<AppendOutcome> {
        val across = hasMultiplePartitions(parts)
        val shape = resolveGroupShape(connection, group)
        val arrays = group.size > arraysAbove
        val rows = try {
            executeGroup(connection, shape, across, arrays, parts, group, marks, deadline, sending)
        } catch (failure: PSQLException) {
            if (arrays) unbound(failure, group.size)
            // PostgreSQL rolls back the statement it picks to end a deadlock: that is a definite abort too.
            val definite = PostgresFailures.isRefused(failure) || failure.sqlState == DEADLOCK_DETECTED ||
                isLogUniqueKeyViolation(connection, shape.tables, failure)
            if (!definite) throw failure
            // Its streams are appended again by statements of their own, sent at once.
            sending()
            return if (across) {
                appendByPartition(connection, parts, group, marks, deadline, grants)
            } else {
                appendAlone(connection, parts[0], group, shape, marks, deadline, grants)
            }
        }
        return buildGroupOutcomes(connection, shape, parts, group, rows)
    }

    @Suppress("LongParameterList")
    private fun executeGroup(
        connection: Connection,
        shape: GroupShape,
        across: Boolean,
        arrays: Boolean,
        parts: IntArray,
        group: List<Append>,
        marks: StoreCallMarks?,
        deadline: PostgresAppendDeadline,
        sending: () -> Unit,
    ): GroupRows {
        if (arrays) {
            val sql = if (across) {
                this.tables.appendGroupAcrossArrays(shape.tables)
            } else {
                this.tables.appendGroupArrays(shape.tables)
            }
            return runGroupArrays(
                connection,
                deadline,
                sql,
                across,
                shape.branches,
                parts,
                group,
                marks,
                sending,
            )
        }
        val sql = when {
            shape.singleTable != null && across -> this.tables.appendGroupAcross(shape.singleTable, group.size)
            shape.singleTable != null -> this.tables.appendGroup(parts[0], shape.singleTable, group.size)
            across -> this.tables.appendGroupAcross(shape.tables, shape.branches!!)
            else -> this.tables.appendGroup(parts[0], shape.tables, shape.branches!!)
        }
        return runGroup(connection, deadline, sql, across, parts, group, marks, sending)
    }

    private fun buildGroupOutcomes(
        connection: Connection,
        shape: GroupShape,
        parts: IntArray,
        group: List<Append>,
        rows: GroupRows,
    ): List<AppendOutcome> {
        var failed: HashMap<AggregateRef, AppendOutcome>? = null
        val outcomes = ArrayList<AppendOutcome>(group.size)
        for (index in group.indices) {
            val stream = group[index].stream
            val prior = failed?.get(stream.ref)
            if (prior != null) {
                outcomes.add(prior)
            } else if (rows.committed[index]) {
                outcomes.add(AppendOutcome.Committed(LogPosition(parts[index], rows.sequences[index])))
            } else {
                val outcome = refusedOutcome(connection, shape.tableAt(index), stream, rows.versions[index])
                (failed ?: HashMap<AggregateRef, AppendOutcome>().also { failed = it })[stream.ref] =
                    notAppendedAfter(stream, outcome)
                outcomes.add(outcome)
            }
        }
        return outcomes
    }

    private fun hasMultiplePartitions(parts: IntArray): Boolean {
        val first = parts[0]
        for (i in 1 until parts.size) {
            if (parts[i] != first) return true
        }
        return false
    }

    private fun isLogUniqueKeyViolation(
        connection: Connection,
        tables: List<AggregateLogTable>,
        failure: PSQLException,
    ): Boolean {
        if (failure.sqlState != UNIQUE_VIOLATION) return false
        val error = failure.serverErrorMessage ?: return false
        val constraint = error.constraint ?: return false
        val violatedTable: String? = error.table
        val candidates = if (violatedTable != null) tables.filter { it.base == violatedTable } else tables
        return try {
            candidates.any { catalog.uniqueKeyOf(connection, it, constraint) != LogUniqueKey.OTHER }
        } catch (_: SQLException) {
            false
        }
    }

    /**
     * The outcome of [stream], which its group's statement did not append, its aggregate at [version]. A lookup of its
     * request that fails leaves it unknown: the statement committed the group's other streams, whose outcomes a throw
     * would lose ([EventLog.appendAll]).
     */
    private fun refusedOutcome(
        connection: Connection,
        table: AggregateLogTable,
        stream: EventStreamRecord,
        version: Int,
    ): AppendOutcome = try {
        single.duplicateOr(connection, table, stream) { AppendOutcome.Conflict(version) }
    } catch (failure: SQLException) {
        AppendOutcome.Unknown(failure)
    }

    /** Primitive-backed result of a group append statement: each row's version, sequence, and whether it committed. */
    private class GroupRows(val versions: IntArray, val sequences: LongArray, val committed: BooleanArray)

    private fun readGroupRows(rows: java.sql.ResultSet, size: Int): GroupRows {
        val versions = IntArray(size)
        val sequences = LongArray(size)
        val committed = BooleanArray(size)
        var i = 0
        while (rows.next()) {
            versions[i] = rows.getInt("version")
            val seq = rows.getLong("sequence")
            if (!rows.wasNull()) {
                sequences[i] = seq
                committed[i] = true
            }
            i++
        }
        return GroupRows(versions, sequences, committed)
    }

    /** [group]'s statement [sql], its streams bound, run: each stream's version, and its sequence when appended. */
    @Suppress("LongParameterList")
    private fun runGroup(
        connection: Connection,
        deadline: PostgresAppendDeadline,
        sql: String,
        across: Boolean,
        parts: IntArray,
        group: List<Append>,
        marks: StoreCallMarks?,
        sending: () -> Unit,
    ): GroupRows = connection.prepareStatement(deadline.prefixed(sql)).use { statement ->
        for (index in group.indices) {
            val entry = group[index]
            if (across) {
                val first = index * PostgresEventLogTables.ACROSS_STREAM_PARAMETERS + 1
                statement.setInt(first, parts[index])
                logRows.bindStream(statement, first + 1, entry.stream, entry.transport)
            } else {
                logRows.bindStream(
                    statement,
                    index * AggregateLogTable.STREAM_PARAMETERS + 1,
                    entry.stream,
                    entry.transport,
                )
            }
        }
        sending()
        marks?.sent()
        deadline.query(statement).use { rows -> readGroupRows(rows, group.size) }.also { marks?.read() }
    }

    /**
     * Throws an [IllegalStateException] wrapping [failure] of an array append of [streams] when its statement did not
     * bind ([PostgresBatches.INVALID_PARAMETER_VALUE]), logged and counted: never a refusal to append again a partition
     * at a time, and never answered [AppendOutcome.Rejected] (which would misreport already-committed streams after a
     * retry round, #8202). Returns otherwise.
     */
    private fun unbound(failure: PSQLException, streams: Int) {
        if (failure.sqlState != PostgresBatches.INVALID_PARAMETER_VALUE) return
        failedBinds.incrementAndGet()
        logger.error("An append of {} streams as arrays did not bind; it is failed whole.", streams, failure)
        throw IllegalStateException("An append of $streams streams as arrays did not bind.", failure)
    }

    /**
     * [runGroup] of [PostgresEventLogTables.appendGroupAcrossArrays] or [PostgresEventLogTables.appendGroupArrays]:
     * each column of the group as one array.
     */
    @Suppress("LongParameterList")
    private fun runGroupArrays(
        connection: Connection,
        deadline: PostgresAppendDeadline,
        sql: String,
        across: Boolean,
        branches: IntArray?,
        parts: IntArray,
        group: List<Append>,
        marks: StoreCallMarks?,
        sending: () -> Unit,
    ): GroupRows = connection.prepareStatement(deadline.prefixed(sql)).use { statement ->
        val size = group.size
        val branchArray = if (branches == null) Array(size) { 0 } else Array(size) { branches[it] }
        statement.setArray(1, connection.createArrayOf("int4", branchArray))
        if (across) {
            val partArray = Array(size) { parts[it] }
            statement.setArray(2, connection.createArrayOf("int4", partArray))
            logRows.bindStreamArrays(statement, connection, 3, group)
        } else {
            logRows.bindStreamArrays(statement, connection, 2, group)
            statement.setInt(PostgresEventLogTables.GROUP_ARRAYS, parts[0])
        }
        sending()
        marks?.sent()
        deadline.query(statement).use { rows -> readGroupRows(rows, size) }.also { marks?.read() }
    }

    /**
     * [group] a partition at a time, each its own group, whose conflicts and duplicates are its own. A partition's
     * statement refused for a privilege (`42501`) or for a table gone (`42P01`) after an earlier partition's ran is
     * thrown as [AfterCommits]: the earlier one may have committed streams of the type the refusal names, which
     * [appendRefusing] would otherwise answer [AppendOutcome.Unwritable].
     */
    private fun appendByPartition(
        connection: Connection,
        parts: IntArray,
        group: List<Append>,
        marks: StoreCallMarks?,
        deadline: PostgresAppendDeadline,
        grants: Boolean,
    ): List<AppendOutcome> {
        val outcomes = arrayOfNulls<AppendOutcome>(group.size)
        val ranTypes = HashSet<AggregateType>()
        group.indices.groupBy { parts[it] }.values.forEach { indexes ->
            val partition = indexes.map { group[it] }
            val partitionParts = IntArray(indexes.size) { parts[indexes[it]] }
            // Told sent already, before the group's statements a partition at a time.
            val appended = try {
                appendGroupsIn(connection, partitionParts, partition, marks, deadline, grants) {}
            } catch (failure: PSQLException) {
                val refusal = failure.sqlState == INSUFFICIENT_PRIVILEGE || failure.sqlState == UNDEFINED_TABLE
                if (ranTypes.isNotEmpty() && refusal) throw AfterCommits(failure, ranTypes)
                throw failure
            }
            partition.forEach { ranTypes += it.stream.ref.type }
            appended.forEachIndexed { at, outcome -> outcomes[indexes[at]] = outcome }
        }
        return List(outcomes.size) { checkNotNull(outcomes[it]) }
    }

    /**
     * [refused], a partition's statement refused for a privilege or a table gone after an earlier partition's statement
     * of its chunk ran ([appendByPartition]), with [ranTypes] that ran in earlier partitions. It carries no SQLSTATE of
     * its own, so that only [appendRefusing], which knows it, reads [refused]'s; anything else answers it unknown.
     */
    private class AfterCommits(
        val refused: PSQLException,
        val ranTypes: Set<AggregateType>,
    ) : SQLException(refused.message, null, refused)

    /**
     * [group] appended one by one, after its statement aborted for one of them: an aggregate's later streams are not
     * appended once one did not commit ([EventLog.appendAll]). With [grants], a stream refused for a privilege refuses
     * its type ([PostgresTypeRefusals.ungrantedRefusal]), and one whose statement was never sent is
     * [AppendOutcome.Unwritable] with what failed before it ([PostgresLogAppender.unsentOrOutcome]); without, when a
     * statement of the chunk may have committed it already ([appendRefusing]), either is unknown.
     */
    private fun appendAlone(
        connection: Connection,
        partition: Int,
        group: List<Append>,
        shape: GroupShape,
        marks: StoreCallMarks?,
        deadline: PostgresAppendDeadline,
        grants: Boolean,
    ): List<AppendOutcome> {
        val failed = HashMap<AggregateRef, AppendOutcome>()
        // A type refused for a privilege: each of its streams answered by it, as the group's check answers one.
        val refused = HashMap<AggregateType, AppendOutcome.Unwritable>()
        return group.mapIndexed { index, entry ->
            val stream = entry.stream
            val transport = entry.transport
            var sent = !grants
            refused[stream.ref.type] ?: failed[stream.ref] ?: try {
                single.appendIn(
                    connection,
                    shape.tableAt(index),
                    partition,
                    stream,
                    transport,
                    marks,
                    deadline,
                ) { sent = true }
            } catch (alone: SQLException) {
                val refusal = if (grants && alone.sqlState == INSUFFICIENT_PRIVILEGE) {
                    typeRefusals.ungrantedRefusal(connection, stream.ref.type)
                } else {
                    null
                }
                refusal?.let { AppendOutcome.Unwritable(it).also { refused[stream.ref.type] = it } }
                    ?: single.unsentOrOutcome(alone, sent)
            }.also { if (it !is AppendOutcome.Committed) failed[stream.ref] = behind(stream, it) }
        }
    }

    internal companion object {
        /**
         * The target streams of one group commit statement: [AggregateLogTable.STREAM_PARAMETERS] parameters each in one
         * partition or [PostgresEventLogTables.ACROSS_STREAM_PARAMETERS] across partitions, well within the wire
         * protocol's 65,535.
         */
        const val MAX_GROUP = 1000

        /** The wire protocol's parameter limit: PostgreSQL's Bind message counts parameters in 16 bits. */
        private const val PROTOCOL_MAX_PARAMETERS = 65_535

        /**
         * The most streams one group commit statement ever holds: keeps parameters within [PROTOCOL_MAX_PARAMETERS]
         * at [PostgresEventLogTables.ACROSS_STREAM_PARAMETERS] a stream, and so at the fewer it has in one partition
         * (#7916).
         */
        const val MAX_STATEMENT_STREAMS = PROTOCOL_MAX_PARAMETERS / PostgresEventLogTables.ACROSS_STREAM_PARAMETERS

        /** SQLSTATE `40P01`: the statement was rolled back to end a deadlock. */
        const val DEADLOCK_DETECTED = "40P01"
    }
}

/**
 * [streams] cut into groups of about [size] each, with their places in [streams]: an aggregate's streams go into the
 * group of its first one, whose statement checks each against its predecessor ([PostgresEventLogTables.appendGroup]),
 * up to [cap] streams so every statement's parameters stay within PostgreSQL's wire protocol limit (#7916); past [cap]
 * the chain continues in the next group, which checks against what the previous group committed.
 */
internal fun chunksOf(
    streams: List<Append>,
    size: Int,
    cap: Int = PostgresLogGroupAppender.MAX_STATEMENT_STREAMS,
): List<List<IndexedValue<Append>>> {
    val chunks = ArrayList<ArrayList<IndexedValue<Append>>>()
    val chunkOf = HashMap<AggregateRef, ArrayList<IndexedValue<Append>>>()
    streams.withIndex().forEach { entry ->
        val ref = entry.value.stream.ref
        val chunk = chunkOf[ref]?.takeIf { it.size < cap }
            ?: chunks.lastOrNull()?.takeIf { it.size < size }
            ?: ArrayList<IndexedValue<Append>>().also { chunks += it }
        chunk += entry
        chunkOf[ref] = chunk
    }
    return chunks
}

// The single appender's category, which the moved array-bind log line keeps.
private val logger = LoggerFactory.getLogger(PostgresLogAppender::class.java)
