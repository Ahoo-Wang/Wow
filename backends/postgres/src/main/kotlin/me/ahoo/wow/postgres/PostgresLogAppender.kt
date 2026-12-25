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
     * [stream], of [partition], in one autocommitted statement; [marks] when the call is clocked. It is
     * [AppendOutcome.Unwritable], with what says so, when nothing of it was written:
     * - its table is one the store, as it now stands, cannot make sure of ([PostgresLogCatalog.tableOf]'s or
     *   [PostgresLogCatalog.requireKeys]'s [IllegalStateException]), one gone under the statement (`42P01`) that the
     *   store then cannot make sure of again or that still does not exist ([PostgresTypeRefusals.missingRefusal]), or
     *   one the store's account may not insert into or read, once PostgreSQL refused the statement for a privilege
     *   (`42501`) and ran nothing ([PostgresTypeRefusals.ungrantedRefusal]);
     * - its statement was never sent, whatever failed before it, or the one sent ran nothing (`42P01`, `42501`) and
     *   the store failed before it sent another ([unsentOrOutcome]);
     * - the server cancelled it at its bound, and it was the append's first ([PostgresAppendDeadline.cancelledFirst]):
     *   it rolled back.
     *
     * A failure once it was sent is its outcome ([outcomeOf]). Nothing is thrown but an [Error].
     */
    fun append(
        partition: Int,
        stream: EventStreamRecord,
        transport: ByteArray?,
        marks: StoreCallMarks?,
        deadline: PostgresAppendDeadline,
    ): AppendOutcome {
        var sent = false
        return try {
            dataSource.autoCommitted { connection ->
                marks?.acquired()
                deadline.within(connection) {
                    val type = stream.ref.type
                    typeRefusals.refusalOf(connection, type)?.let { return@autoCommitted AppendOutcome.Unwritable(it) }
                    val table = catalog.tableOf(connection, type)
                    try {
                        appendIn(connection, table, partition, stream, transport, marks, deadline) { sent = true }
                    } catch (failure: PSQLException) {
                        // It ran nothing: until it is sent again, nothing of the stream was.
                        if (isRefusedUnrun(failure)) sent = false
                        val one = AppendOne(partition, stream, transport, marks, deadline)
                        appendAgain(connection, table, one, failure) { sent = true }
                    }
                }
            }
        } catch (failure: SQLException) {
            if (deadline.cancelledFirst(failure)) {
                AppendOutcome.Unwritable(PostgresFailures.translate(deadline.expired(failure)))
            } else {
                unsentOrOutcome(failure, sent)
            }
        } catch (
            @Suppress("TooGenericExceptionCaught") // Once sent, whatever failed, the statement may have committed.
            failure: Exception,
        ) {
            if (sent) AppendOutcome.Unknown(failure) else AppendOutcome.Unwritable(failure)
        }
    }

    /** One stream's [append]: its partition, transport, clock and bound. */
    private class AppendOne(
        val partition: Int,
        val stream: EventStreamRecord,
        val transport: ByteArray?,
        val marks: StoreCallMarks?,
        val deadline: PostgresAppendDeadline,
    )

    /**
     * [one]'s outcome once its statement on [table] failed with [failure], which ran nothing for the two it reads:
     * - the table gone (`42P01`, [withTable]): made sure of again, once, refused when the store cannot make sure of it
     *   or it still does not exist ([PostgresTypeRefusals.missingRefusal]), else appended again;
     * - a privilege refused (`42501`): refused when the type's table lacks it
     *   ([PostgresTypeRefusals.ungrantedRefusal]), else unknown.
     *
     * Any other failure is thrown, for [append] to answer; [sending] told when a statement is sent again.
     */
    private fun appendAgain(
        connection: Connection,
        table: AggregateLogTable,
        one: AppendOne,
        failure: PSQLException,
        sending: () -> Unit,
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
                    ?.let { AppendOutcome.Unwritable(it) }
                    ?: try {
                        val again = catalog.tableOf(connection, type)
                        appendIn(
                            connection,
                            again,
                            one.partition,
                            one.stream,
                            one.transport,
                            one.marks,
                            one.deadline,
                            sending,
                        )
                    } catch (denied: PSQLException) {
                        if (denied.sqlState != INSUFFICIENT_PRIVILEGE) throw denied
                        ungrantedOrUnknown(connection, type, denied)
                    }
            }

            INSUFFICIENT_PRIVILEGE -> ungrantedOrUnknown(connection, type, failure)
            else -> throw failure
        }
    }

    /** [type] refused for the privilege its table lacks, after [denied] (`42501`); else [denied]'s outcome. */
    private fun ungrantedOrUnknown(connection: Connection, type: AggregateType, denied: PSQLException): AppendOutcome =
        typeRefusals.ungrantedRefusal(connection, type)?.let { AppendOutcome.Unwritable(it) } ?: outcomeOf(denied)

    /**
     * [stream]'s statement on [table], [sending] told as it is sent. A failure that ran nothing ([ranNothing]) is thrown
     * for the caller to answer; any other is the stream's outcome.
     */
    @Suppress("LongParameterList")
    fun appendIn(
        connection: Connection,
        table: AggregateLogTable,
        partition: Int,
        stream: EventStreamRecord,
        transport: ByteArray?,
        marks: StoreCallMarks?,
        deadline: PostgresAppendDeadline,
        sending: () -> Unit = {},
    ): AppendOutcome {
        var sent = false
        val sequence = try {
            connection.prepareStatement(deadline.prefixed(table.append)).use { append ->
                append.setString(1, stream.ref.id)
                append.setString(2, stream.ref.tenantId)
                append.setInt(3, partition)
                append.setInt(4, stream.version - 1)
                append.setInt(5, partition)
                logRows.bindStream(append, 6, stream, transport)
                sent = true
                sending()
                marks?.sent()
                deadline.query(append).use { rows -> if (rows.next()) rows.getLong(1) else null }
                    .also { marks?.read() }
            }
        } catch (failure: PSQLException) {
            if (ranNothing(failure, sent)) throw failure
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

    /**
     * Whether a stream's statement that failed with [failure] ran nothing, for the caller to tell why: the table is gone
     * or a privilege is missing; the server cancelled it at the append's bound, and it rolled back (the caller tells
     * whether that is definite); or it was not [sent], and not for a value of the stream.
     */
    private fun ranNothing(failure: PSQLException, sent: Boolean): Boolean =
        isRefusedUnrun(failure) || PostgresAppendDeadline.isCancelled(failure) ||
            !sent && !PostgresFailures.isRefused(failure)

    /** Whether PostgreSQL refused a statement for a table it does not have or a privilege: it ran nothing of it. */
    fun isRefusedUnrun(failure: SQLException): Boolean =
        failure.sqlState == UNDEFINED_TABLE || failure.sqlState == INSUFFICIENT_PRIVILEGE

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

    /**
     * The outcome of an append that failed with [failure]; [sent] says whether its statement may have reached the
     * server. One that surely did not, failing to get a connection or the table, wrote nothing, whatever the failure:
     * it is [AppendOutcome.Unwritable] with it, translated as every failure of the log is (a transient one is the
     * retryable storage error), never an unknown outcome, which is kept for what may have reached the store.
     */
    fun unsentOrOutcome(failure: SQLException, sent: Boolean): AppendOutcome =
        if (!sent) AppendOutcome.Unwritable(PostgresFailures.translate(failure)) else outcomeOf(failure)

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
