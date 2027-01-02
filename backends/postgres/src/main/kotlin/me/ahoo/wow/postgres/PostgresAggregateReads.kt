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

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.PostgresLogCatalog.Companion.UNDEFINED_TABLE
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.CommittedRequest
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.log.SnapshotTail
import me.ahoo.wow.spi.log.SnapshotTailReader
import me.ahoo.wow.spi.log.VersionPages
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource

/** The reads of one aggregate's streams in a [PostgresEventLog]: by version, its tail, its entries, by key. */
internal class PostgresAggregateReads(
    private val dataSource: DataSource,
    private val dispatcher: CoroutineDispatcher,
    private val context: String,
    private val catalog: PostgresLogCatalog,
    private val logRows: PostgresLogRows,
    private val lookups: PostgresLogLookups,
) {
    /** A page of [VersionPages.SIZE] streams a statement, each emitted before the next is read. */
    fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
        VersionPages.byVersion(fromVersion, toVersion, EventStreamRecord::version) { from ->
            dispatcher.jdbc {
                dataSource.autoCommitted { connection ->
                    catalog.withTable(connection, ref.type) { table ->
                        connection.prepareStatement(table.read).use { query ->
                            query.setString(1, ref.id)
                            query.setString(2, ref.tenantId)
                            query.setInt(3, from)
                            query.setInt(4, toVersion)
                            query.setInt(5, VersionPages.SIZE)
                            query.executeQuery().use { rows -> rows.map { logRows.streamOf(table.aggregate, it) } }
                        }
                    }
                }
            }
        }

    /** All non-null [KeyChanges] of [ref] from [fromVersion] onward in version order, via the partial index. */
    suspend fun readKeyChanges(ref: AggregateRef, fromVersion: Int): List<KeyChanges> {
        require(fromVersion >= 1) { "A stream has a version from 1." }
        return dispatcher.jdbc {
            dataSource.autoCommitted { connection ->
                catalog.withTable(connection, ref.type) { table ->
                    connection.prepareStatement(table.keyChanges).use { query ->
                        query.setString(1, ref.tenantId)
                        query.setString(2, ref.id)
                        query.setInt(3, fromVersion)
                        query.executeQuery().use { rows -> rows.map { KeyChanges.ofText(it.getString(1)) } }
                    }
                }
            }
        }
    }

    /** One statement: the tail's first page and the earlier request keys, both by the version key. */
    suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail {
        require(fromVersion >= 1) { "A stream has a version from 1." }
        require(earlier >= 0) { "At most a non-negative number of earlier requests." }
        return dispatcher.jdbc {
            dataSource.autoCommitted { connection ->
                catalog.withTable(connection, ref.type) { table -> tail(connection, table, ref, fromVersion, earlier) }
            }
        }
    }

    private fun tail(
        connection: Connection,
        table: AggregateLogTable,
        ref: AggregateRef,
        fromVersion: Int,
        earlier: Int,
    ): AggregateTail = connection.prepareStatement(table.tail).use { query ->
        query.setString(1, ref.id)
        query.setString(2, ref.tenantId)
        query.setInt(3, fromVersion)
        query.setString(4, ref.id)
        query.setString(5, ref.tenantId)
        query.setInt(6, fromVersion)
        query.setInt(7, earlier)
        query.executeQuery().use { rows ->
            val streams = ArrayList<EventStreamRecord>()
            val keys = ArrayList<CommittedRequest>()
            while (rows.next()) {
                if (rows.getInt("part") == 0) {
                    streams += logRows.streamOf(table.aggregate, rows)
                } else {
                    keys += CommittedRequest(
                        rows.getInt("version"),
                        rows.getString("request_id"),
                        rows.getString("command_type"),
                    )
                }
            }
            AggregateTail(streams, keys.asReversed())
        }
    }

    /**
     * The read of [store]'s snapshots with this log's tails in one statement, [store] keeping this context's snapshots
     * in this log's database: the snapshot, the first page of the tail from its version and the request keys before it,
     * as one snapshot of the database sees them; a failure of the statement is thrown, for the kernel to read apart,
     * warn and count it. A type whose snapshot table was removed under its record ([PostgresSnapshotStore.removed]) is
     * read as one with no snapshot ([fromLog]): its table is not read.
     */
    fun snapshotTailsWith(store: PostgresSnapshotStore): SnapshotTailReader {
        val shared = { connection: Connection, type: String ->
            checkNotNull(store.sharedTable(connection, dataSource, context, type)) {
                "The snapshots of $context are not in the database of its log."
            }
        }
        return SnapshotTailReader { ref, earlier ->
            require(earlier >= 0) { "At most a non-negative number of earlier requests." }
            // Interruptible: the kernel gives up on the read past its timeout, and the read ends with it.
            dispatcher.jdbcRead {
                dataSource.autoCommitted { connection ->
                    val snapshot = shared(connection, ref.type.name)
                    catalog.withTable(connection, ref.type) { table ->
                        if (store.removed(ref.type.name, connection)) {
                            fromLog(connection, table, ref)
                        } else {
                            try {
                                connection.readSnapshotTail(table.tailWithSnapshot(snapshot), store, ref, earlier) {
                                    logRows.streamOf(table.aggregate, it)
                                } ?: fromLog(connection, table, ref)
                            } catch (failure: SQLException) {
                                // The join missed the snapshot table, dropped under a running node, its record kept:
                                // removed, and the log alone is read, as from now on. A missing log table is withTable's.
                                if (failure.sqlState != UNDEFINED_TABLE || !store.missed(ref.type.name, connection)) {
                                    throw failure
                                }
                                fromLog(connection, table, ref)
                            }
                        }
                    }
                }
            }
        }
    }

    /** [ref] read as with no snapshot: the first page of its streams from version 1, and no earlier keys. */
    private fun fromLog(connection: Connection, table: AggregateLogTable, ref: AggregateRef): SnapshotTail =
        SnapshotTail(null, tail(connection, table, ref, fromVersion = 1, earlier = 0))

    /** A page of [VersionPages.SIZE] entries a statement, as [read]. */
    fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
        VersionPages.byVersion(fromVersion, toVersion, { it.stream.version }) { from ->
            dispatcher.jdbc {
                dataSource.autoCommitted { connection ->
                    catalog.withTable(connection, ref.type) { table ->
                        connection.prepareStatement(table.entries).use { query ->
                            query.setString(1, ref.id)
                            query.setString(2, ref.tenantId)
                            query.setInt(3, from)
                            query.setInt(4, toVersion)
                            query.setInt(5, VersionPages.SIZE)
                            query.executeQuery().use { rows ->
                                rows.map { logRows.entryOf(it.getInt("partition"), table.aggregate, it) }
                            }
                        }
                    }
                }
            }
        }

    suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? = dispatcher.jdbc {
        dataSource.autoCommitted { connection ->
            catalog.withTable(connection, ref.type) { table ->
                connection.prepareStatement(table.position).use { query ->
                    query.setString(1, ref.id)
                    query.setString(2, ref.tenantId)
                    query.setInt(3, version)
                    query.executeQuery().use { rows ->
                        if (rows.next()) LogPosition(rows.getInt("partition"), rows.getLong("sequence")) else null
                    }
                }
            }
        }
    }

    /**
     * What holds [requestId]'s key within [tenantId] in [type]'s table, its stream or a void: one indexed read of one
     * table.
     */
    suspend fun findByRequestId(type: AggregateType, tenantId: String, requestId: String): RequestLookup? =
        dispatcher.jdbc {
            dataSource.autoCommitted { connection ->
                catalog.withTable(connection, type) { lookups.findByRequestIdIn(connection, it, tenantId, requestId) }
            }
        }
}
