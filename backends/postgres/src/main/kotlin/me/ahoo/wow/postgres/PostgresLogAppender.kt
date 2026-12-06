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
 * The appends of a [PostgresEventLog]: one stream ([append]) and a group commit ([appendAll]), and the outcome each
 * stream gets.
 */
internal class PostgresLogAppender(
    private val dataSource: DataSource,
    private val tables: PostgresEventLogTables,
    private val logRows: PostgresLogRows,
    private val lookups: PostgresLogLookups,
    private val catalog: PostgresLogCatalog,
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
     * [stream], of [partition], in one autocommitted statement; [marks] when the call is clocked. A table the store, as
     * it now stands, cannot make sure of ([PostgresLogCatalog.tableOf]'s [IllegalStateException]) is thrown, or, when
     * [grouped] (a group of this one stream, [appendAll]), answered [AppendOutcome.Unwritable] with it; so is a table
     * gone under the statement (`42P01`) that the store then cannot make sure of again or that still does not exist
     * ([missingRefusal]), and a table the store's account may not insert into or read, once PostgreSQL refused the
     * statement for a privilege (`42501`) and ran nothing ([ungrantedRefusal]).
     */
    fun append(
        partition: Int,
        stream: EventStreamRecord,
        transport: ByteArray?,
        marks: StoreCallMarks?,
        grouped: Boolean = false,
    ): AppendOutcome {
        var sent = false
        return try {
            dataSource.autoCommitted { connection ->
                marks?.acquired()
                val type = stream.ref.type
                refusalOf(connection, type)?.let { return@autoCommitted refused(it, grouped) }
                sent = true
                val table = catalog.tableOf(connection, type)
                try {
                    appendIn(connection, table, partition, stream, transport, marks)
                } catch (failure: PSQLException) {
                    appendAgain(connection, table, AppendOne(partition, stream, transport, marks, grouped), failure)
                }
            }
        } catch (failure: SQLException) {
            unsentOrOutcome(failure, sent)
        }
    }

    /** One stream's [append]: its partition, transport and clock, and whether a group of one carries it. */
    private class AppendOne(
        val partition: Int,
        val stream: EventStreamRecord,
        val transport: ByteArray?,
        val marks: StoreCallMarks?,
        val grouped: Boolean,
    )

    /**
     * [one]'s outcome once its statement on [table] failed with [failure], which ran nothing for the two it reads:
     * - the table gone (`42P01`, [withTable]): made sure of again, once, refused when the store cannot make sure of it
     *   or it still does not exist ([missingRefusal]), else appended again;
     * - a privilege refused (`42501`): refused when the type's table lacks it ([ungrantedRefusal]), else unknown.
     *
     * Any other failure is thrown, for [append] to answer.
     */
    private fun appendAgain(
        connection: Connection,
        table: AggregateLogTable,
        one: AppendOne,
        failure: PSQLException,
    ): AppendOutcome {
        val type = one.stream.ref.type
        return when (failure.sqlState) {
            UNDEFINED_TABLE -> {
                catalog.forget(type.name, table)
                (refusalOf(connection, type) ?: missingRefusal(connection, type))?.let { refused(it, one.grouped) }
                    ?: try {
                        val again = catalog.tableOf(connection, type)
                        appendIn(connection, again, one.partition, one.stream, one.transport, one.marks)
                    } catch (denied: PSQLException) {
                        if (denied.sqlState != INSUFFICIENT_PRIVILEGE) throw denied
                        ungrantedOrUnknown(connection, type, denied, one.grouped)
                    }
            }

            INSUFFICIENT_PRIVILEGE -> ungrantedOrUnknown(connection, type, failure, one.grouped)
            else -> throw failure
        }
    }

    /** [type] refused for the privilege its table lacks, after [denied] (`42501`); else [denied]'s outcome. */
    private fun ungrantedOrUnknown(
        connection: Connection,
        type: AggregateType,
        denied: PSQLException,
        grouped: Boolean,
    ): AppendOutcome = ungrantedRefusal(connection, type)?.let { refused(it, grouped) } ?: outcomeOf(denied)

    private fun appendIn(
        connection: Connection,
        table: AggregateLogTable,
        partition: Int,
        stream: EventStreamRecord,
        transport: ByteArray?,
        marks: StoreCallMarks?,
    ): AppendOutcome {
        val sequence = try {
            connection.prepareStatement(table.append).use { append ->
                append.setString(1, stream.ref.id)
                append.setString(2, stream.ref.tenantId)
                append.setInt(3, partition)
                append.setInt(4, stream.version - 1)
                append.setInt(5, partition)
                logRows.bindStream(append, 6, stream, transport)
                marks?.sent()
                append.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else null }
                    .also { marks?.read() }
            }
        } catch (failure: PSQLException) {
            // The table is gone, or a privilege is missing: the statement ran nothing, and the caller tells which.
            if (failure.sqlState == UNDEFINED_TABLE || failure.sqlState == INSUFFICIENT_PRIVILEGE) throw failure
            return lookedUp {
                when (failure.serverErrorMessage?.constraint) {
                    table.versionKey -> conflictOf(connection, table, stream)
                    table.requestKey ->
                        lookups.findByRequestIdIn(connection, table, stream.ref.tenantId, stream.requestId)
                            ?.let { AppendOutcome.AlreadyCommitted(it) }
                            ?: AppendOutcome.Unknown(failure)

                    else -> outcomeOf(failure)
                }
            }
        }
        return if (sequence == null) {
            lookedUp { conflictOf(connection, table, stream) }
        } else {
            AppendOutcome.Committed(LogPosition(partition, sequence))
        }
    }

    /**
     * [lookup]'s outcome, a read after the statement (its conflict's version, its request's commit), or the outcome of
     * the read's failure: never thrown for a caller to take as the statement's own (a `42501` read as a refused type).
     */
    private inline fun lookedUp(lookup: () -> AppendOutcome): AppendOutcome = try {
        lookup()
    } catch (failure: SQLException) {
        outcomeOf(failure)
    }

    /**
     * Group commit: the streams of one partition in one autocommitted statement
     * ([PostgresEventLogTables.appendGroup]), so a group costs one round trip, as one [append] does.
     *
     * **Version checks.** Each stream keeps its own check: the statement reads every aggregate's version and takes a
     * sequence only for the streams exactly one version ahead of theirs, bumping the partition's
     * counter once by their count `k` and writing them at the `k` sequences after it, in the group's order. A stream
     * that does not fit gets its conflict, or its duplicate when its request is committed, as [append]
     * answers it; the others commit.
     *
     * **No gaps**. The bump and the inserts are one statement: they commit together or not at
     * all, and the counter row stays locked until then, so the order in which commits become visible is the sequence
     * order, whichever node appends to the partition. Another node may append to the partition at once (Local mode
     * during a handover): its statement queues on the counter row. When it commits a version a stream of
     * the group needs after this statement read the versions, the group's insert hits the unique version key; a stream
     * repeating a committed request hits the request key; a value PostgreSQL refuses fails the statement too, and so
     * does PostgreSQL ending a deadlock with it (`40P01`; the group takes its locks in one order, so none is expected).
     * Each rolls the whole statement back, the bump included, and is a definite abort: the streams are then appended one by
     * one, each getting the outcome [append] gives it, and the rest commit (as MongoDB's group commit does).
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
     * A group of more than [MAX_GROUP] streams is committed [MAX_GROUP] at a time, keeping a statement's parameters
     * within the protocol's limit. A chunk that fails, whatever it throws, throws ([unsentOrOutcome]) only while no
     * chunk of the call was sent: once one was, the call returns, and that chunk's streams and the streams of the
     * chunks after it, which it does not try, are [AppendOutcome.Unknown] ([EventLog.appendAll]).
     *
     * **Unwritable**. A stream whose aggregate's table the store, as it now stands, cannot make sure of (the
     * [IllegalStateException] of [PostgresLogCatalog.tableOf]: a table missing under `ddl: validate`, a format or a
     * registry record it cannot take) is [AppendOutcome.Unwritable] with it, and its chunk goes on with the other
     * types; a chunk of such streams alone sends nothing. A table gone under the statement (`42P01`) that the store
     * then cannot make sure of again, or that still does not exist (`ddl: none`), is answered so too, the chunk's other
     * types appended again without it; so is a table the store's account may not insert into or read, read after
     * PostgreSQL refused the statement for a privilege (`42501`), which ran nothing ([appendRefusing]); not once a
     * statement of the chunk may have committed ([appendByPartition]). A statement that fails keeps each refused
     * stream's answer.
     *
     * [marks], when the call is clocked: its first connection acquired, its first statement sent and its last
     * statement's result read, a definite abort's appends again among them.
     */
    fun appendAll(parts: List<Int>, streams: List<Append>, marks: StoreCallMarks?): List<AppendOutcome> {
        val outcomes = arrayOfNulls<AppendOutcome>(streams.size)
        var sent = false
        var stopped: Exception? = null
        chunksOf(streams, MAX_GROUP).forEach { chunk ->
            val group = chunk.map { it.value }
            val chunkOutcomes = stopped?.let { failure -> group.map { AppendOutcome.Unknown(failure) } } ?: try {
                appendChunk(chunk.map { parts[it.index] }, group, marks)
                    .also { outcomes -> sent = sent || outcomes.any { it !is AppendOutcome.Unwritable } }
            } catch (
                @Suppress("TooGenericExceptionCaught") // Whatever a later chunk threw, what the earlier committed stands.
                failure: Exception,
            ) {
                if (!sent) throw failure
                stopped = failure
                group.map { AppendOutcome.Unknown(failure) }
            }
            chunkOutcomes.forEachIndexed { at, outcome -> outcomes[chunk[at].index] = outcome }
        }
        return outcomes.map { checkNotNull(it) }
    }

    /**
     * One statement's [group], each stream of the partition in [parts] beside it: their outcomes, every one the same
     * when the statement's outcome is a failure, but for the streams of a type whose table is refused, each
     * [AppendOutcome.Unwritable], which the statement does not hold.
     */
    private fun appendChunk(parts: List<Int>, group: List<Append>, marks: StoreCallMarks?): List<AppendOutcome> {
        var sent = false
        // Outside the connection's block, so that a statement that fails keeps each refused stream's own answer.
        val refusals = HashMap<AggregateType, IllegalStateException>()
        return try {
            dataSource.autoCommitted { connection ->
                marks?.acquired()
                refuseIn(connection, group, refusals)
                val appended = appendRefusing(connection, parts, group, refusals, marks) { sent = true }
                group.mapIndexed { at, entry -> unwritableOf(entry, refusals) ?: checkNotNull(appended[at]) }
            }
        } catch (failure: SQLException) {
            val outcome = unsentOrOutcome(failure, sent)
            group.map { unwritableOf(it, refusals) ?: outcome }
        } catch (
            @Suppress("TooGenericExceptionCaught") // Once sent, whatever failed, the statement may have committed.
            failure: Exception,
        ) {
            val outcome = unknownIfSent(failure, sent)
            group.map { unwritableOf(it, refusals) ?: outcome }
        }
    }

    /** Adds to [refusals] each type of [group] whose table the store, as it now stands, cannot make sure of. */
    private fun refuseIn(
        connection: Connection,
        group: List<Append>,
        refusals: MutableMap<AggregateType, IllegalStateException>,
    ) {
        group.map { it.stream.ref.type }.distinct().filter { it !in refusals }.forEach { type ->
            refusalOf(connection, type)?.let { refusals[type] = it }
        }
    }

    /**
     * [appendTaken], sent again after a statement that ran nothing for a type the store cannot take as it stands.
     * - A table gone (`42P01`, [withTable]): the chunk's tables are made sure of again, once, each type whose table
     *   still does not exist is refused ([missingRefusal]: `ddl: none` makes none), and the others are sent again.
     *   After a partition at a time committed some, those are appended again and answered AlreadyCommitted.
     * - A privilege refused (`42501`): each type whose table the account may not insert into or read is refused
     *   ([ungrantedRefusal]), and the others are sent again.
     *
     * Every round after the first `42P01`'s sends again only when it refused one more type, so the call ends within
     * the chunk's types. A round that refuses none throws the failure, which the chunk answers as before. Once a
     * partition's statement ran after a definite abort ([AfterCommits]), it may have committed streams of any type:
     * no type is refused after it, and a `42P01` only makes the tables sure of again, once, as before.
     */
    private fun appendRefusing(
        connection: Connection,
        parts: List<Int>,
        group: List<Append>,
        refusals: MutableMap<AggregateType, IllegalStateException>,
        marks: StoreCallMarks?,
        sending: () -> Unit,
    ): List<AppendOutcome?> {
        val rounds = Rounds()
        while (true) {
            try {
                return appendTaken(connection, parts, group, refusals, marks, sending)
            } catch (failure: AfterCommits) {
                rounds.ran = true
                if (!refusedAgain(connection, group, refusals, failure.refused, rounds)) throw failure
            } catch (failure: PSQLException) {
                if (!refusedAgain(connection, group, refusals, failure, rounds)) throw failure
            }
        }
    }

    /** What [appendRefusing]'s rounds so far did: made the tables sure of again, ran a partition's statement. */
    private class Rounds {
        var remade = false
        var ran = false
    }

    /**
     * Whether [appendRefusing] sends [group] again after [refused], having added to [refusals] each type it names that
     * the store cannot take (see there).
     */
    private fun refusedAgain(
        connection: Connection,
        group: List<Append>,
        refusals: MutableMap<AggregateType, IllegalStateException>,
        refused: PSQLException,
        rounds: Rounds,
    ): Boolean {
        val pending = group.map { it.stream.ref.type }.distinct().filter { it !in refusals }
        return when (refused.sqlState) {
            UNDEFINED_TABLE -> {
                val first = !rounds.remade
                if (first) {
                    rounds.remade = true
                    pending.forEach { catalog.forget(it.name, catalog.tableOf(connection, it)) }
                    refuseIn(connection, group, refusals)
                }
                val missing = if (rounds.ran) {
                    0
                } else {
                    pending.filter { it !in refusals }.count { type ->
                        missingRefusal(connection, type)?.also { refusals[type] = it } != null
                    }
                }
                first || missing > 0
            }

            INSUFFICIENT_PRIVILEGE -> !rounds.ran && pending.count { type ->
                ungrantedRefusal(connection, type)?.also { refusals[type] = it } != null
            } > 0

            else -> false
        }
    }

    /**
     * After a statement that met no table (`42P01`), which ran nothing, and once the table was made sure of again: the
     * refusal of [type] when its table still does not exist, as under `ddl: none`, which makes none. Null when it
     * exists, or when the read fails: the failure is then answered as before.
     */
    private fun missingRefusal(connection: Connection, type: AggregateType): IllegalStateException? {
        val table = tables.aggregate(type.name)
        val exists = try {
            PostgresSchema.exists(connection, table.log)
        } catch (_: SQLException) {
            return null
        }
        if (exists) return null
        return IllegalStateException(
            "The log table ${table.base} of the aggregate ${type.name} in ${type.context} does not exist, and the " +
                "store did not create it: PostgreSQL refused the append, which wrote nothing. Create the table first, " +
                "or open the log under ddl auto."
        )
    }

    /**
     * After a statement PostgreSQL refused for a privilege (`42501`), which ran nothing: the refusal of [type] when the
     * store's account may not insert into or read its table, as each append of it does. Null when it may, when the
     * table does not exist, or when the read fails: the failure is then answered as before.
     */
    private fun ungrantedRefusal(connection: Connection, type: AggregateType): IllegalStateException? {
        val table = tables.aggregate(type.name)
        val lacking = try {
            connection.prepareStatement(TABLE_PRIVILEGES).use { query ->
                query.setString(1, table.log)
                query.executeQuery().use { rows ->
                    if (!rows.next()) return null
                    listOfNotNull(
                        "INSERT".takeUnless { rows.getBoolean(1) },
                        "SELECT".takeUnless { rows.getBoolean(2) },
                    )
                }
            }
        } catch (_: SQLException) {
            return null
        }
        if (lacking.isEmpty()) return null
        val privileges = lacking.joinToString(" and ")
        return IllegalStateException(
            "The store's account lacks $privileges on the log table ${table.base} of the aggregate ${type.name} in " +
                "${type.context}, which an append of it needs: PostgreSQL refused the append, which wrote nothing. " +
                "Grant $privileges on ${table.base} to the store's account."
        )
    }

    /**
     * The outcomes of [group]'s streams whose type is not in [refusals], in one statement ([appendGroupsIn]), [sending]
     * told as it is sent; null for the refused streams, and no statement when every stream is.
     */
    private fun appendTaken(
        connection: Connection,
        parts: List<Int>,
        group: List<Append>,
        refusals: Map<AggregateType, IllegalStateException>,
        marks: StoreCallMarks?,
        sending: () -> Unit,
    ): List<AppendOutcome?> {
        val outcomes = arrayOfNulls<AppendOutcome>(group.size)
        val taken = group.indices.filter { group[it].stream.ref.type !in refusals }
        if (taken.isNotEmpty()) {
            appendGroupsIn(connection, taken.map { parts[it] }, taken.map { group[it] }, marks, sending)
                .forEachIndexed { at, outcome -> outcomes[taken[at]] = outcome }
        }
        return outcomes.asList()
    }

    private fun unwritableOf(entry: Append, refusals: Map<AggregateType, IllegalStateException>): AppendOutcome? =
        refusals[entry.stream.ref.type]?.let { AppendOutcome.Unwritable(it) }

    /**
     * [type]'s refusal, when the store cannot take it: a table that would take the counter table's name, found by the
     * name alone, else [PostgresLogCatalog.tableOf]'s [IllegalStateException], or a privilege the store's account lacks
     * to make sure of the table (`42501`: its schema's CREATE, the format table's, the catalogs' reads), naming the
     * table and what PostgreSQL refused. It runs before any statement of the type's streams, so nothing of them was
     * sent.
     */
    private fun refusalOf(connection: Connection, type: AggregateType): IllegalStateException? {
        tables.countersRefusal(type)?.let { return it }
        return try {
            catalog.tableOf(connection, type)
            null
        } catch (refused: IllegalStateException) {
            refused
        } catch (denied: SQLException) {
            if (denied.sqlState != INSUFFICIENT_PRIVILEGE) throw denied
            IllegalStateException(
                "The store's account may not make sure of the log table ${tables.aggregate(type.name).base} of the " +
                    "aggregate ${type.name} in ${type.context} (${denied.message}): the store makes sure of a table " +
                    "before its first append. Grant the store's account that privilege, or make the table with an " +
                    "account that has it.",
                denied,
            )
        }
    }

    /** [refusal] thrown, as an append alone throws it, or, when [grouped], answered [AppendOutcome.Unwritable]. */
    private fun refused(refusal: IllegalStateException, grouped: Boolean): AppendOutcome =
        if (grouped) AppendOutcome.Unwritable(refusal) else throw refusal

    /**
     * [group] in one statement, each stream of the partition in [parts] beside it: the single-partition statement
     * ([PostgresEventLogTables.appendGroup]) when they are of one, the cross-partition one
     * ([PostgresEventLogTables.appendGroupAcross]) otherwise. A definite abort appends them again: one
     * by one in one partition, a partition at a time across several.
     */
    private fun appendGroupsIn(
        connection: Connection,
        parts: List<Int>,
        group: List<Append>,
        marks: StoreCallMarks?,
        sending: () -> Unit,
    ): List<AppendOutcome> {
        val across = parts.distinct().size > 1
        val tablesOf = group.map { catalog.tableOf(connection, it.stream.ref.type) }
        // Sorted: every group takes its tables' request keys in one order ([PostgresEventLogTables.appendGroup]).
        val tables = tablesOf.distinctBy { it.base }.sortedBy { it.base }
        val branches = tablesOf.map { table -> tables.indexOf(table) }
        val arrays = across && group.size > arraysAbove
        val rows = try {
            if (arrays) {
                val sql = this.tables.appendGroupAcrossArrays(tables)
                runGroupArrays(connection, sql, branches, parts, group, marks, sending)
            } else {
                val sql = if (across) {
                    this.tables.appendGroupAcross(tables, branches)
                } else {
                    this.tables.appendGroup(parts[0], tables, branches)
                }
                runGroup(connection, sql, across, parts, group, marks, sending)
            }
        } catch (failure: PSQLException) {
            if (arrays) unbound(failure, group.size)
            val constraint = failure.serverErrorMessage?.constraint
            // PostgreSQL rolls back the statement it picks to end a deadlock: that is a definite abort too.
            val definite = PostgresFailures.isRefused(failure) || failure.sqlState == DEADLOCK_DETECTED ||
                tables.any { constraint == it.versionKey || constraint == it.requestKey }
            if (!definite) throw failure
            // Its streams are appended again by statements of their own, sent at once.
            sending()
            return if (across) {
                appendByPartition(connection, parts, group, marks)
            } else {
                appendAlone(connection, parts[0], group, tablesOf, marks)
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
        duplicateOr(connection, table, stream) { AppendOutcome.Conflict(version) }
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
        statement.executeQuery().use { rows ->
            rows.map { it.getInt("version") to it.getLong("sequence").takeUnless { _ -> it.wasNull() } }
        }.also { marks?.read() }
    }

    /**
     * Throws [failure] of an array append of [streams] when its statement did not bind
     * ([PostgresBatches.INVALID_PARAMETER_VALUE]), logged and counted: never a refusal to append again a partition at a
     * time. Returns otherwise.
     */
    private fun unbound(failure: PSQLException, streams: Int) {
        if (failure.sqlState != PostgresBatches.INVALID_PARAMETER_VALUE) return
        failedBinds.incrementAndGet()
        logger.error("An append of {} streams as arrays did not bind; it is failed whole.", streams, failure)
        throw failure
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
        statement.executeQuery().use { rows ->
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
    ): List<AppendOutcome> {
        val outcomes = arrayOfNulls<AppendOutcome>(group.size)
        var ran = false
        group.indices.groupBy { parts[it] }.values.forEach { indexes ->
            val partition = indexes.map { group[it] }
            // Told sent already, before the group's statements a partition at a time.
            val appended = try {
                appendGroupsIn(connection, indexes.map { parts[it] }, partition, marks) {}
            } catch (failure: PSQLException) {
                val refusal = failure.sqlState == INSUFFICIENT_PRIVILEGE || failure.sqlState == UNDEFINED_TABLE
                if (ran && refusal) throw AfterCommits(failure)
                throw failure
            }
            ran = true
            appended.forEachIndexed { at, outcome -> outcomes[indexes[at]] = outcome }
        }
        return outcomes.map { checkNotNull(it) }
    }

    /**
     * [refused], a partition's statement refused for a privilege or a table gone after an earlier partition's statement
     * of its chunk ran ([appendByPartition]). It carries no SQLSTATE of its own, so that only [appendRefusing], which
     * knows it, reads [refused]'s; anything else answers it unknown.
     */
    private class AfterCommits(val refused: PSQLException) : SQLException(refused.message, null, refused)

    /**
     * [group] appended one by one, after its statement aborted for one of them: an aggregate's later streams are not
     * appended once one did not commit ([EventLog.appendAll]).
     */
    private fun appendAlone(
        connection: Connection,
        partition: Int,
        group: List<Append>,
        tablesOf: List<AggregateLogTable>,
        marks: StoreCallMarks?,
    ): List<AppendOutcome> {
        val failed = HashMap<AggregateRef, AppendOutcome>()
        // A type refused for a privilege: each of its streams answered by it, as the group's check answers one.
        val refused = HashMap<AggregateType, AppendOutcome.Unwritable>()
        return group.mapIndexed { index, entry ->
            val stream = entry.stream
            val transport = entry.transport
            refused[stream.ref.type] ?: failed[stream.ref] ?: try {
                appendIn(connection, tablesOf[index], partition, stream, transport, marks)
            } catch (alone: SQLException) {
                val refusal = if (alone.sqlState == INSUFFICIENT_PRIVILEGE) {
                    ungrantedRefusal(connection, stream.ref.type)
                } else {
                    null
                }
                refusal?.let { AppendOutcome.Unwritable(it).also { refused[stream.ref.type] = it } } ?: outcomeOf(alone)
            }.also { if (it !is AppendOutcome.Committed) failed[stream.ref] = notAppendedAfter(stream, it) }
        }
    }

    /**
     * The outcome of an append that failed with [failure]; [sent] says whether its statement may have reached the
     * server. One that surely did not, failing to get a connection or the table, wrote nothing, whatever the failure:
     * it is thrown, translated as every failure of the log is (a transient one is the retryable storage error), never
     * an unknown outcome, which is kept for what may have reached the store. In a group, [appendAll] decides whether a
     * later chunk may still throw.
     */
    private fun unsentOrOutcome(failure: SQLException, sent: Boolean): AppendOutcome =
        if (!sent) throw failure else outcomeOf(failure)

    /** [failure], not PostgreSQL's, thrown while nothing was sent, else unknown: the statement may have committed. */
    private fun unknownIfSent(failure: Exception, sent: Boolean): AppendOutcome =
        if (!sent) throw failure else AppendOutcome.Unknown(failure)

    /**
     * The outcome of an append that failed with [failure]: [AppendOutcome.Rejected] when PostgreSQL refused a value of
     * the stream, for good and committing nothing (a `\u0000`, a key too long for its index);
     * otherwise whether it committed is unknown.
     */
    private fun outcomeOf(failure: SQLException): AppendOutcome =
        if (PostgresFailures.isRefused(failure)) {
            AppendOutcome.Rejected(PostgresFailures.refusal(failure))
        } else {
            AppendOutcome.Unknown(failure)
        }

    /**
     * The outcome of [stream] refused for its version: [AppendOutcome.AlreadyCommitted] when its request is committed
     * (a retry of one request at one version collides on both keys, and the version key is checked
     * first), else the conflict, with the aggregate's current version.
     */
    private fun conflictOf(connection: Connection, table: AggregateLogTable, stream: EventStreamRecord): AppendOutcome =
        duplicateOr(connection, table, stream) {
            AppendOutcome.Conflict(lookups.currentVersion(connection, table, stream.ref))
        }

    /** [AppendOutcome.AlreadyCommitted] when [stream]'s request is committed, else [conflict]. */
    private inline fun duplicateOr(
        connection: Connection,
        table: AggregateLogTable,
        stream: EventStreamRecord,
        conflict: () -> AppendOutcome.Conflict,
    ): AppendOutcome =
        lookups.findByRequestIdIn(connection, table, stream.ref.tenantId, stream.requestId)
            ?.let { AppendOutcome.AlreadyCommitted(it) }
            ?: conflict()

    private companion object {
        /** The most streams one group commit statement takes: 17 parameters each, well within the protocol's 65535. */
        const val MAX_GROUP = 1000

        /** SQLSTATE `40P01`: the statement was rolled back to end a deadlock. */
        const val DEADLOCK_DETECTED = "40P01"

        /**
         * Whether the current account may insert into and read a table, by its quoted name, at the table's level or a
         * column's (a type is refused only when it surely lacks one); no row when no table is.
         */
        const val TABLE_PRIVILEGES =
            "SELECT has_any_column_privilege(r, 'INSERT'), has_any_column_privilege(r, 'SELECT') " +
                "FROM (SELECT to_regclass(?) AS r) t WHERE r IS NOT NULL"
    }
}

/**
 * [streams] cut into groups of about [size] each, with their places in [streams]: an aggregate's streams go into the
 * group of its first one, whose statement checks each against its predecessor ([PostgresEventLogTables.appendGroup]).
 */
private fun chunksOf(streams: List<Append>, size: Int): List<List<IndexedValue<Append>>> {
    val chunks = ArrayList<ArrayList<IndexedValue<Append>>>()
    val chunkOf = HashMap<AggregateRef, ArrayList<IndexedValue<Append>>>()
    streams.withIndex().forEach { entry ->
        val ref = entry.value.stream.ref
        val chunk = chunkOf[ref]
            ?: chunks.lastOrNull()?.takeIf { it.size < size }
            ?: ArrayList<IndexedValue<Append>>().also { chunks += it }
        chunk += entry
        chunkOf[ref] = chunk
    }
    return chunks
}

private val logger = LoggerFactory.getLogger(PostgresLogAppender::class.java)
