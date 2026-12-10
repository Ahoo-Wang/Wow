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
    /** The rows above which a group across partitions binds as arrays ([PostgresBatches.ARRAYS_ABOVE]). */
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
     * 65,535 limit (#7916). A chunk that fails, whatever it throws, throws ([PostgresLogAppender.unsentOrOutcome])
     * only while no chunk of the call was sent: once one was, the call returns, and in that chunk and any later
     * untried chunk each aggregate's first untried stream is [AppendOutcome.Unknown] and any later stream of the same
     * aggregate is the [AppendOutcome.Conflict] behind it ([notAppendedAfter], [EventLog.appendAll]).
     *
     * **Unwritable**. A stream whose aggregate's table the store, as it now stands, cannot make sure of (the
     * [IllegalStateException] of [PostgresLogCatalog.tableOf]: a table missing under `ddl: validate`, a format or a
     * registry record it cannot take) is [AppendOutcome.Unwritable] with it, and its chunk goes on with the other
     * types; a chunk of such streams alone sends nothing. A table gone under the statement (`42P01`) that the store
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
        parts: List<Int>,
        streams: List<Append>,
        marks: StoreCallMarks?,
        deadline: PostgresAppendDeadline,
    ): List<AppendOutcome> {
        val outcomes = arrayOfNulls<AppendOutcome>(streams.size)
        val failed = HashMap<AggregateRef, AppendOutcome>()
        var sent = false
        var stopped: Exception? = null
        chunksOf(streams, MAX_GROUP, MAX_STATEMENT_STREAMS).forEach { chunk ->
            val active = ArrayList<IndexedValue<Append>>(chunk.size)
            chunk.forEach { entry ->
                val prior = failed[entry.value.stream.ref]
                if (prior != null) {
                    outcomes[entry.index] = prior
                } else {
                    active += entry
                }
            }
            if (active.isEmpty()) return@forEach
            val group = active.map { it.value }
            val chunkOutcomes = stopped?.let { failure -> untriedOutcomes(group, failure) } ?: try {
                appendChunk(active.map { parts[it.index] }, group, marks, deadline)
                    .also { chunkResults -> sent = sent || chunkResults.any { it !is AppendOutcome.Unwritable } }
            } catch (
                @Suppress("TooGenericExceptionCaught") // Whatever a later chunk threw, what the earlier committed stands.
                failure: Exception,
            ) {
                if (!sent) throw failure
                stopped = failure
                untriedOutcomes(group, failure)
            }
            chunkOutcomes.forEachIndexed { at, outcome ->
                val entry = active[at]
                outcomes[entry.index] = outcome
                if (outcome !is AppendOutcome.Committed) {
                    val stream = entry.value.stream
                    failed.putIfAbsent(
                        stream.ref,
                        if (outcome is AppendOutcome.Unwritable) outcome else notAppendedAfter(stream, outcome),
                    )
                }
            }
        }
        return outcomes.map { checkNotNull(it) }
    }

    /**
     * Untried outcomes for [group] after [failure]: each aggregate's first untried stream is [AppendOutcome.Unknown],
     * and any later stream of the same aggregate is the [AppendOutcome.Conflict] behind it ([notAppendedAfter], #8112).
     */
    private fun untriedOutcomes(group: List<Append>, failure: Exception): List<AppendOutcome> {
        val seen = HashMap<AggregateRef, AppendOutcome.Conflict>()
        return group.map { append ->
            val stream = append.stream
            seen[stream.ref] ?: AppendOutcome.Unknown(failure).also {
                seen[stream.ref] = notAppendedAfter(stream, it)
            }
        }
    }

    /**
     * One statement's [group], each stream of the partition in [parts] beside it: their outcomes, every one the same
     * when the statement's outcome is a failure, but for the streams of a type whose table is refused, each
     * [AppendOutcome.Unwritable], which the statement does not hold.
     */
    private fun appendChunk(
        parts: List<Int>,
        group: List<Append>,
        marks: StoreCallMarks?,
        deadline: PostgresAppendDeadline,
    ): List<AppendOutcome> {
        var sent = false
        // Outside the connection's block, so that a statement that fails keeps each refused stream's own answer.
        val refusals = HashMap<AggregateType, IllegalStateException>()
        return try {
            dataSource.autoCommitted { connection ->
                marks?.acquired()
                deadline.within(connection) {
                    typeRefusals.refuseIn(connection, group, refusals)
                    val appended = appendRefusing(connection, parts, group, refusals, marks, deadline) { sent = true }
                    group.mapIndexed { at, entry -> unwritableOf(entry, refusals) ?: checkNotNull(appended[at]) }
                }
            }
        } catch (failure: SQLException) {
            // Cancelled at the bound, nothing appended: thrown, unless a refused type's answer is to be kept (unknown).
            if (refusals.isEmpty() && deadline.cancelledFirst(failure)) throw deadline.expired(failure)
            val outcome = single.unsentOrOutcome(failure, sent)
            group.map { unwritableOf(it, refusals) ?: outcome }
        } catch (
            @Suppress("TooGenericExceptionCaught") // Once sent, whatever failed, the statement may have committed.
            failure: Exception,
        ) {
            val outcome = unknownIfSent(failure, sent)
            group.map { unwritableOf(it, refusals) ?: outcome }
        }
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
     */
    private fun appendRefusing(
        connection: Connection,
        parts: List<Int>,
        group: List<Append>,
        refusals: MutableMap<AggregateType, IllegalStateException>,
        marks: StoreCallMarks?,
        deadline: PostgresAppendDeadline,
        sending: () -> Unit,
    ): List<AppendOutcome?> {
        val rounds = PostgresTypeRefusals.Rounds()
        while (true) {
            try {
                // Once a partition ran, a stream sent again may be one it committed: no privilege is read as refused.
                return appendTaken(connection, parts, group, refusals, marks, deadline, grants = !rounds.ran, sending)
            } catch (failure: AfterCommits) {
                rounds.ran = true
                rounds.ranTypes += failure.ranTypes
                if (!typeRefusals.refusedAgain(connection, group, refusals, failure.refused, rounds)) throw failure
            } catch (failure: PSQLException) {
                if (!typeRefusals.refusedAgain(connection, group, refusals, failure, rounds)) throw failure
            }
        }
    }

    /**
     * The outcomes of [group]'s streams whose type is not in [refusals], in one statement ([appendGroupsIn]), [sending]
     * told as it is sent; null for the refused streams, and no statement when every stream is. [grants]: whether a
     * stream appended alone may be refused for a privilege ([appendAlone]).
     */
    private fun appendTaken(
        connection: Connection,
        parts: List<Int>,
        group: List<Append>,
        refusals: Map<AggregateType, IllegalStateException>,
        marks: StoreCallMarks?,
        deadline: PostgresAppendDeadline,
        grants: Boolean,
        sending: () -> Unit,
    ): List<AppendOutcome?> {
        val outcomes = arrayOfNulls<AppendOutcome>(group.size)
        val taken = group.indices.filter { group[it].stream.ref.type !in refusals }
        if (taken.isNotEmpty()) {
            appendGroupsIn(
                connection,
                taken.map { parts[it] },
                taken.map { group[it] },
                marks,
                deadline,
                grants,
                sending,
            )
                .forEachIndexed { at, outcome -> outcomes[taken[at]] = outcome }
        }
        return outcomes.asList()
    }

    private fun unwritableOf(entry: Append, refusals: Map<AggregateType, IllegalStateException>): AppendOutcome? =
        refusals[entry.stream.ref.type]?.let { AppendOutcome.Unwritable(it) }

    /**
     * [group] in one statement, each stream of the partition in [parts] beside it: the single-partition statement
     * ([PostgresEventLogTables.appendGroup]) when they are of one, the cross-partition one
     * ([PostgresEventLogTables.appendGroupAcross]) otherwise. A definite abort appends them again: one
     * by one in one partition, a partition at a time across several; [grants] as [appendAlone] takes it.
     */
    private fun appendGroupsIn(
        connection: Connection,
        parts: List<Int>,
        group: List<Append>,
        marks: StoreCallMarks?,
        deadline: PostgresAppendDeadline,
        grants: Boolean,
        sending: () -> Unit,
    ): List<AppendOutcome> {
        val across = parts.distinct().size > 1
        val byType = group.map { it.stream.ref.type }.distinct().associateWith { catalog.tableOf(connection, it) }
        val tablesOf = group.map { byType.getValue(it.stream.ref.type) }
        // Sorted: every group takes its tables' request keys in one order ([PostgresEventLogTables.appendGroup]).
        val tables = tablesOf.distinctBy { it.base }.sortedBy { it.base }
        val branches = tablesOf.map { table -> tables.indexOf(table) }
        val arrays = across && group.size > arraysAbove
        val rows = try {
            if (arrays) {
                val sql = this.tables.appendGroupAcrossArrays(tables)
                runGroupArrays(connection, deadline.prefixed(sql), branches, parts, group, marks, sending)
            } else {
                val sql = if (across) {
                    this.tables.appendGroupAcross(tables, branches)
                } else {
                    this.tables.appendGroup(parts[0], tables, branches)
                }
                runGroup(connection, deadline.prefixed(sql), across, parts, group, marks, sending)
            }
        } catch (failure: PSQLException) {
            if (arrays) unbound(failure, group.size)
            // PostgreSQL rolls back the statement it picks to end a deadlock: that is a definite abort too.
            val definite = PostgresFailures.isRefused(failure) || failure.sqlState == DEADLOCK_DETECTED ||
                isLogUniqueKeyViolation(connection, tables, failure)
            if (!definite) throw failure
            // Its streams are appended again by statements of their own, sent at once.
            sending()
            return if (across) {
                appendByPartition(connection, parts, group, marks, deadline, grants)
            } else {
                appendAlone(connection, parts[0], group, tablesOf, marks, deadline, grants)
            }
        }
        val failed = HashMap<AggregateRef, AppendOutcome>()
        return group.mapIndexed { index, entry ->
            val stream = entry.stream
            val (version, sequence) = rows[index]
            failed[stream.ref] ?: if (sequence == null) {
                refusedOutcome(connection, tablesOf[index], stream, version)
                    .also { failed[stream.ref] = notAppendedAfter(stream, it) }
            } else {
                AppendOutcome.Committed(LogPosition(parts[index], sequence))
            }
        }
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

    /** [group]'s statement [sql], its streams bound, run: each stream's version, and its sequence when appended. */
    private fun runGroup(
        connection: Connection,
        sql: String,
        across: Boolean,
        parts: List<Int>,
        group: List<Append>,
        marks: StoreCallMarks?,
        sending: () -> Unit,
    ): List<Pair<Int, Long?>> = connection.prepareStatement(sql).use { statement ->
        group.forEachIndexed { index, entry ->
            if (across) {
                val first = index * PostgresEventLogTables.ACROSS_STREAM_PARAMETERS + 1
                statement.setInt(first, parts[index])
                logRows.bindStream(statement, first + 1, entry.stream, entry.transport)
            } else {
                logRows.bindStream(
                    statement,
                    index * AggregateLogTable.STREAM_PARAMETERS + 1,
                    entry.stream,
                    entry.transport
                )
            }
        }
        sending()
        marks?.sent()
        PostgresAppendDeadline.query(statement).use { rows ->
            rows.map { it.getInt("version") to it.getLong("sequence").takeUnless { _ -> it.wasNull() } }
        }.also { marks?.read() }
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

    /** [runGroup] of [PostgresEventLogTables.appendGroupAcrossArrays]: each column of the group as one array. */
    private fun runGroupArrays(
        connection: Connection,
        sql: String,
        branches: List<Int>,
        parts: List<Int>,
        group: List<Append>,
        marks: StoreCallMarks?,
        sending: () -> Unit,
    ): List<Pair<Int, Long?>> = connection.prepareStatement(sql).use { statement ->
        statement.setArray(1, connection.createArrayOf("int4", branches.toTypedArray()))
        statement.setArray(2, connection.createArrayOf("int4", parts.toTypedArray()))
        logRows.bindStreamArrays(statement, connection, 3, group)
        sending()
        marks?.sent()
        PostgresAppendDeadline.query(statement).use { rows ->
            rows.map { it.getInt("version") to it.getLong("sequence").takeUnless { _ -> it.wasNull() } }
        }.also { marks?.read() }
    }

    /**
     * [group] a partition at a time, each its own group, whose conflicts and duplicates are its own. A partition's
     * statement refused for a privilege (`42501`) or for a table gone (`42P01`) after an earlier partition's ran is
     * thrown as [AfterCommits]: the earlier one may have committed streams of the type the refusal names, which
     * [appendRefusing] would otherwise answer [AppendOutcome.Unwritable].
     */
    private fun appendByPartition(
        connection: Connection,
        parts: List<Int>,
        group: List<Append>,
        marks: StoreCallMarks?,
        deadline: PostgresAppendDeadline,
        grants: Boolean,
    ): List<AppendOutcome> {
        val outcomes = arrayOfNulls<AppendOutcome>(group.size)
        val ranTypes = HashSet<AggregateType>()
        group.indices.groupBy { parts[it] }.values.forEach { indexes ->
            val partition = indexes.map { group[it] }
            // Told sent already, before the group's statements a partition at a time.
            val appended = try {
                appendGroupsIn(connection, indexes.map { parts[it] }, partition, marks, deadline, grants) {}
            } catch (failure: PSQLException) {
                val refusal = failure.sqlState == INSUFFICIENT_PRIVILEGE || failure.sqlState == UNDEFINED_TABLE
                if (ranTypes.isNotEmpty() && refusal) throw AfterCommits(failure, ranTypes)
                throw failure
            }
            partition.forEach { ranTypes += it.stream.ref.type }
            appended.forEachIndexed { at, outcome -> outcomes[indexes[at]] = outcome }
        }
        return outcomes.map { checkNotNull(it) }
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
     * its type ([PostgresTypeRefusals.ungrantedRefusal]); without, when a statement of the chunk may have committed it
     * already ([appendRefusing]), it is unknown, as before.
     */
    private fun appendAlone(
        connection: Connection,
        partition: Int,
        group: List<Append>,
        tablesOf: List<AggregateLogTable>,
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
            refused[stream.ref.type] ?: failed[stream.ref] ?: try {
                single.appendIn(connection, tablesOf[index], partition, stream, transport, marks, deadline)
            } catch (alone: SQLException) {
                val refusal = if (grants && alone.sqlState == INSUFFICIENT_PRIVILEGE) {
                    typeRefusals.ungrantedRefusal(connection, stream.ref.type)
                } else {
                    null
                }
                refusal?.let { AppendOutcome.Unwritable(it).also { refused[stream.ref.type] = it } }
                    ?: single.outcomeOf(alone)
            }.also { if (it !is AppendOutcome.Committed) failed[stream.ref] = notAppendedAfter(stream, it) }
        }
    }

    /** [failure], not PostgreSQL's, thrown while nothing was sent, else unknown: the statement may have committed. */
    private fun unknownIfSent(failure: Exception, sent: Boolean): AppendOutcome =
        if (!sent) throw failure else AppendOutcome.Unknown(failure)

    internal companion object {
        /**
         * The target streams of one group commit statement: 19 parameters each in one partition
         * ([AggregateLogTable.STREAM_PARAMETERS]) or 20 across partitions
         * ([PostgresEventLogTables.ACROSS_STREAM_PARAMETERS]), well within the wire protocol's 65,535.
         */
        const val MAX_GROUP = 1000

        /** The wire protocol's parameter limit: PostgreSQL's Bind message counts parameters in 16 bits. */
        private const val PROTOCOL_MAX_PARAMETERS = 65_535

        /**
         * The most streams one group commit statement ever holds: keeps parameters within [PROTOCOL_MAX_PARAMETERS]
         * at [PostgresEventLogTables.ACROSS_STREAM_PARAMETERS] (20) parameters a stream (and at 19 in one partition,
         * #7916).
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
