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

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.PostgresLogAccess.Companion.INSUFFICIENT_PRIVILEGE
import me.ahoo.wow.postgres.PostgresLogCatalog.Companion.UNDEFINED_TABLE
import me.ahoo.wow.postgres.PostgresLogCatalog.Companion.UNIQUE_VIOLATION
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.store.StoreCallMarks
import org.postgresql.util.PSQLException
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource

/**
 * The appends of a [PostgresEventLog] of a stream alone ([append]), and the outcome each stream gets. A group's are
 * [PostgresLogGroupAppender]'s.
 */
internal class PostgresLogAppender(
    private val dataSource: DataSource,
    private val logRows: PostgresLogRows,
    internal val lookups: PostgresLogLookups,
    private val catalog: PostgresLogCatalog,
    private val typeRefusals: PostgresTypeRefusals,
) {
    /**
     * [stream], of [partition], in one autocommitted statement; [marks] when the call is clocked. A table the store, as
     * it now stands, cannot make sure of ([PostgresLogCatalog.tableOf]'s [IllegalStateException]) is thrown, or, when
     * [grouped] (a group of this one stream, [PostgresEventLog.appendAll]), answered [AppendOutcome.Unwritable] with
     * it; so is a table gone under the statement (`42P01`) that the store then cannot make sure of again or that still
     * does not exist ([PostgresTypeRefusals.missingRefusal]), and a table the store's account may not insert into or
     * read, once PostgreSQL refused the statement for a privilege (`42501`) and ran nothing
     * ([PostgresTypeRefusals.ungrantedRefusal]).
     */
    fun append(
        partition: Int,
        stream: EventStreamRecord,
        transport: ByteArray?,
        marks: StoreCallMarks?,
        deadline: PostgresAppendDeadline,
        grouped: Boolean = false,
    ): AppendOutcome {
        var sent = false
        return try {
            dataSource.autoCommitted { connection ->
                marks?.acquired()
                deadline.within(connection) {
                    val type = stream.ref.type
                    typeRefusals.refusalOf(connection, type)?.let { return@autoCommitted refused(it, grouped) }
                    sent = true
                    val table = catalog.tableOf(connection, type)
                    try {
                        appendIn(connection, table, partition, stream, transport, marks, deadline)
                    } catch (failure: PSQLException) {
                        appendAgain(
                            connection,
                            table,
                            AppendOne(partition, stream, transport, marks, grouped, deadline),
                            failure,
                        )
                    }
                }
            }
        } catch (failure: SQLException) {
            if (deadline.cancelledFirst(failure)) throw deadline.expired(failure)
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
        val deadline: PostgresAppendDeadline,
    )

    /**
     * [one]'s outcome once its statement on [table] failed with [failure], which ran nothing for the two it reads:
     * - the table gone (`42P01`, [withTable]): made sure of again, once, refused when the store cannot make sure of it
     *   or it still does not exist ([PostgresTypeRefusals.missingRefusal]), else appended again;
     * - a privilege refused (`42501`): refused when the type's table lacks it
     *   ([PostgresTypeRefusals.ungrantedRefusal]), else unknown.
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
                (
                    typeRefusals.refusalOf(connection, type)
                        ?: typeRefusals.missingRefusal(connection, type)
                        ?: typeRefusals.countersMissingRefusal(connection)
                    )
                    ?.let { refused(it, one.grouped) }
                    ?: try {
                        val again = catalog.tableOf(connection, type)
                        appendIn(connection, again, one.partition, one.stream, one.transport, one.marks, one.deadline)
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
    ): AppendOutcome =
        typeRefusals.ungrantedRefusal(connection, type)?.let { refused(it, grouped) } ?: outcomeOf(denied)

    fun appendIn(
        connection: Connection,
        table: AggregateLogTable,
        partition: Int,
        stream: EventStreamRecord,
        transport: ByteArray?,
        marks: StoreCallMarks?,
        deadline: PostgresAppendDeadline,
    ): AppendOutcome {
        val sequence = try {
            connection.prepareStatement(deadline.prefixed(table.append)).use { append ->
                append.setString(1, stream.ref.id)
                append.setString(2, stream.ref.tenantId)
                append.setInt(3, partition)
                append.setInt(4, stream.version - 1)
                append.setInt(5, partition)
                logRows.bindStream(append, 6, stream, transport)
                marks?.sent()
                PostgresAppendDeadline.query(append).use { rows -> if (rows.next()) rows.getLong(1) else null }
                    .also { marks?.read() }
            }
        } catch (failure: PSQLException) {
            // The table is gone, or a privilege is missing: the statement ran nothing, and the caller tells which. The
            // server cancelled it at the append's bound: it rolled back, and the caller tells whether that is definite.
            if (failure.sqlState == UNDEFINED_TABLE || failure.sqlState == INSUFFICIENT_PRIVILEGE) throw failure
            if (PostgresAppendDeadline.isCancelled(failure)) throw failure
            return lookedUp {
                when (uniqueKeyOf(connection, table, failure)) {
                    LogUniqueKey.VERSION -> conflictOf(connection, table, stream)
                    LogUniqueKey.REQUEST ->
                        lookups.findByRequestIdIn(connection, table, stream.ref.tenantId, stream.requestId)
                            ?.let(::heldBy)
                            ?: AppendOutcome.Unknown(failure)

                    LogUniqueKey.OTHER -> outcomeOf(failure)
                }
            }
        }
        return if (sequence == null) {
            lookedUp { conflictOf(connection, table, stream) }
        } else {
            AppendOutcome.Committed(LogPosition(partition, sequence))
        }
    }

    private fun uniqueKeyOf(connection: Connection, table: AggregateLogTable, failure: PSQLException): LogUniqueKey {
        if (failure.sqlState != UNIQUE_VIOLATION) return LogUniqueKey.OTHER
        val error = failure.serverErrorMessage ?: return LogUniqueKey.OTHER
        val constraint = error.constraint ?: return LogUniqueKey.OTHER
        val violatedTable: String? = error.table
        if (violatedTable != null && violatedTable != table.base) return LogUniqueKey.OTHER
        return catalog.uniqueKeyOf(connection, table, constraint)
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

    /** [refusal] thrown, as an append alone throws it, or, when [grouped], answered [AppendOutcome.Unwritable]. */
    private fun refused(refusal: IllegalStateException, grouped: Boolean): AppendOutcome =
        if (grouped) AppendOutcome.Unwritable(refusal) else throw refusal

    /**
     * The outcome of an append that failed with [failure]; [sent] says whether its statement may have reached the
     * server. One that surely did not, failing to get a connection or the table, wrote nothing, whatever the failure:
     * it is thrown, translated as every failure of the log is (a transient one is the retryable storage error), never
     * an unknown outcome, which is kept for what may have reached the store. Its callers throw the server's cancel of
     * the append's first insert at its bound so too ([PostgresAppendDeadline.cancelledFirst]): it rolled back, and
     * nothing ran before it. In a group,
     * [PostgresLogGroupAppender.appendAll] decides whether a later chunk may still throw.
     */
    fun unsentOrOutcome(failure: SQLException, sent: Boolean): AppendOutcome =
        if (!sent) throw failure else outcomeOf(failure)

    /**
     * The outcome of an append that failed with [failure]: [AppendOutcome.Rejected] when PostgreSQL refused a value of
     * the stream, for good and committing nothing (a `\u0000`, a key too long for its index);
     * otherwise whether it committed is unknown.
     */
    fun outcomeOf(failure: SQLException): AppendOutcome =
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

    /**
     * [AppendOutcome.AlreadyCommitted] when [stream]'s request is committed, [AppendOutcome.Voided] when it was
     * voided, else [conflict].
     */
    internal inline fun duplicateOr(
        connection: Connection,
        table: AggregateLogTable,
        stream: EventStreamRecord,
        conflict: () -> AppendOutcome.Conflict,
    ): AppendOutcome =
        lookups.findByRequestIdIn(connection, table, stream.ref.tenantId, stream.requestId)
            ?.let(::heldBy)
            ?: conflict()

    /** The outcome of an append whose request key [held] holds: its committed stream's duplicate, or the void's. */
    internal fun heldBy(held: RequestLookup): AppendOutcome = when (held) {
        is EventStreamRecord -> AppendOutcome.AlreadyCommitted(held)
        RequestLookup.Voided -> AppendOutcome.Voided
    }
}
