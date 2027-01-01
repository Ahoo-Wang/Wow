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
import me.ahoo.wow.postgres.PostgresLogCatalog.Companion.UNIQUE_VIOLATION
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.log.RequestLookup
import org.postgresql.util.PSQLException
import java.sql.Connection

/**
 * Where a stream is found in its aggregate's log table by a key: what holds its request's key (the stream, or a void),
 * and the aggregate's version. It writes one thing, the void of a request ([voidIn]), whose answer is such a lookup.
 */
internal class PostgresLogLookups(private val logRows: PostgresLogRows) {
    /** What holds the request key `(tenantId, requestId)` in [table]: its stream, a void (a row without a version), or none. */
    fun findByRequestIdIn(
        connection: Connection,
        table: AggregateLogTable,
        tenantId: String,
        requestId: String,
    ): RequestLookup? = connection.prepareStatement(table.byRequest).use { query ->
        query.setString(1, tenantId)
        query.setString(2, requestId)
        query.executeQuery().use { rows ->
            when {
                !rows.next() -> null
                rows.getObject("version") == null -> logRows.voidOf(table.aggregate, rows)
                else -> logRows.streamOf(table.aggregate, rows)
            }
        }
    }

    /**
     * Voids `(tenantId, requestId)` in [table] where no row holds the key: [RequestLookup.Voided] when the void
     * holds it (this one, of [sourceAppendId], or an earlier one, of its own), else the stream committed for it. The insert waits for a row of the key
     * another transaction is writing; once it commits, a statement of its own reads it ([AggregateLogTable.void]).
     *
     * A void takes the position after the table's last void's. Another void committed since this one read it takes
     * that position first, and the position key refuses this one (`23505`: the request key is the insert's arbiter,
     * and every other column a unique index of a void could meet is its position). The insert runs again, then reads
     * the position past it, or meets the request key of a void of the same request. After [VOID_ATTEMPTS] refusals
     * the store is too busy to void now ([StorageBusyException]). On [connection], autocommitted: a refused insert
     * leaves nothing behind.
     */
    fun voidIn(
        connection: Connection,
        table: AggregateLogTable,
        tenantId: String,
        requestId: String,
        sourceAppendId: String?,
    ): RequestLookup {
        val void = RequestLookup.Voided.of(sourceAppendId)
        var attempt = 1
        while (true) {
            try {
                return voidOnce(connection, table, tenantId, requestId, void)
            } catch (failure: PSQLException) {
                if (failure.sqlState != UNIQUE_VIOLATION) throw failure
                if (attempt == VOID_ATTEMPTS) {
                    throw StorageBusyException(
                        "Voids of ${table.log} took the position of $requestId's void $VOID_ATTEMPTS times running.",
                        failure,
                    )
                }
                attempt++
            }
        }
    }

    private fun voidOnce(
        connection: Connection,
        table: AggregateLogTable,
        tenantId: String,
        requestId: String,
        void: RequestLookup.Voided,
    ): RequestLookup {
        val voided = connection.prepareStatement(table.void).use { insert ->
            insert.setString(1, tenantId)
            insert.setString(2, requestId)
            insert.setNullableString(3, void.sourceAppendId)
            insert.executeQuery().use { it.next() }
        }
        return if (voided) {
            void
        } else {
            checkNotNull(findByRequestIdIn(connection, table, tenantId, requestId)) {
                "Request $requestId of $tenantId conflicted with a row of ${table.log} that is not there."
            }
        }
    }

    fun currentVersion(connection: Connection, table: AggregateLogTable, ref: AggregateRef): Int =
        connection.prepareStatement(table.currentVersion).use { query ->
            query.setString(1, ref.id)
            query.setString(2, ref.tenantId)
            query.executeQuery().use { rows ->
                rows.next()
                rows.getInt(1)
            }
        }

    private companion object {
        /** How many times a void is inserted while other voids take its position, before the store is busy. */
        const val VOID_ATTEMPTS = 8
    }
}
