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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.snapshot.SnapshotTag
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Types

/** Parameter binding helpers for [PostgresSnapshotStore] statements. */
internal object PostgresSnapshotBindings {
    /** Sets the parameters of [snapshot]'s row, the [PostgresSnapshotTables.ROW_PARAMETERS] after [offset]. */
    fun bind(save: PreparedStatement, offset: Int, snapshot: SnapshotRecord) {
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
        save.setNullableString(
            offset + 14,
            snapshot.schedules.takeIf { it.isNotEmpty() }?.let(PostgresSnapshotStore::encodeSchedules),
        )
        save.setInt(offset + 15, snapshot.stateRevision)
        save.setInt(offset + 16, snapshot.epoch)
        save.setString(offset + 17, snapshot.appendId)
        save.setNullableInt(offset + 18, snapshot.version.takeIf { snapshot.incomplete })
    }

    /** Sets the parameters of [PostgresSnapshotTables.rewrite] for [snapshot] against [before]. */
    fun bindRewrite(update: PreparedStatement, snapshot: SnapshotRecord, before: SnapshotTag) {
        val columns = bindColumns(update, snapshot)
        update.setInt(columns + 1, snapshot.version)
        update.setNullableInt(columns + 2, snapshot.version.takeIf { snapshot.incomplete })
        val tagged = bindTag(update, columns + 3, snapshot.ref, before)
        update.setInt(tagged + 1, snapshot.version)
    }

    /**
     * Sets the first parameters of an [update] of a row to [snapshot]: every column but its key and its stale mark, in
     * the order [PostgresSnapshotTables.rewrite] sets them; answers the last it set.
     */
    fun bindColumns(update: PreparedStatement, snapshot: SnapshotRecord): Int {
        update.setInt(1, snapshot.version)
        update.setString(2, snapshot.schemaFingerprint)
        update.setString(3, snapshot.state)
        update.setNullableString(4, snapshot.scope.ownerId)
        update.setNullableString(5, snapshot.scope.spaceId)
        update.setBoolean(6, snapshot.deleted)
        update.setLong(7, snapshot.firstEventTime)
        update.setLong(8, snapshot.lastEventTime)
        update.setString(9, AccessValues.text(snapshot.access))
        update.setNullableString(10, snapshot.operator?.let(PostgresOperators::encode))
        update.setNullableString(11, snapshot.firstOperator?.let(PostgresOperators::encode))
        update.setNullableString(
            12,
            snapshot.schedules.takeIf { it.isNotEmpty() }?.let(PostgresSnapshotStore::encodeSchedules),
        )
        update.setInt(13, snapshot.stateRevision)
        update.setInt(14, snapshot.epoch)
        update.setString(15, snapshot.appendId)
        return 15
    }

    /**
     * Sets the parameters from [first] on of a guard on the row of [ref] that [before] names: its key, then the tag's
     * version, claim epoch, fingerprint and stale mark; answers the last it set.
     */
    fun bindTag(statement: PreparedStatement, first: Int, ref: AggregateRef, before: SnapshotTag): Int {
        statement.setString(first, ref.tenantId)
        statement.setString(first + 1, ref.id)
        statement.setInt(first + 2, before.version)
        statement.setInt(first + 3, before.epoch)
        statement.setString(first + 4, before.schemaFingerprint)
        statement.setNullableInt(first + 5, before.staleVersion)
        return first + 5
    }

    /** [snapshots] as one array per column, in their order ([PostgresSnapshotTables.saveRowsArrays]). */
    fun bindArrays(save: PreparedStatement, connection: Connection, snapshots: List<SnapshotRecord>) {
        fun col(index: Int, sqlType: String, values: Array<out Any?>) =
            save.setArray(index, connection.createArrayOf(sqlType, values))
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
        val claimEpochs = arrayOfNulls<Int>(size)
        val appendIds = arrayOfNulls<String>(size)
        val staleVersions = arrayOfNulls<Int>(size)
        for (i in 0 until size) {
            val s = snapshots[i]
            tenantIds[i] = s.ref.tenantId
            aggregateIds[i] = s.ref.id
            versions[i] = s.version
            fingerprints[i] = s.schemaFingerprint
            states[i] = s.state
            ownerIds[i] = s.scope.ownerId
            spaceIds[i] = s.scope.spaceId
            deleted[i] = s.deleted
            firstEventTimes[i] = s.firstEventTime
            lastEventTimes[i] = s.lastEventTime
            accesses[i] = AccessValues.text(s.access)
            operators[i] = s.operator?.let(PostgresOperators::encode)
            firstOperators[i] = s.firstOperator?.let(PostgresOperators::encode)
            schedules[i] = s.schedules.takeIf { it.isNotEmpty() }?.let(PostgresSnapshotStore::encodeSchedules)
            stateRevisions[i] = s.stateRevision
            claimEpochs[i] = s.epoch
            appendIds[i] = s.appendId
            staleVersions[i] = s.version.takeIf { s.incomplete }
        }
        val columns: List<Pair<String, Array<out Any?>>> = listOf(
            "text" to tenantIds, "text" to aggregateIds, "int4" to versions, "text" to fingerprints,
            "text" to states, "text" to ownerIds, "text" to spaceIds, "bool" to deleted,
            "int8" to firstEventTimes, "int8" to lastEventTimes, "text" to accesses, "text" to operators,
            "text" to firstOperators, "text" to schedules, "int4" to stateRevisions, "int4" to claimEpochs,
            "text" to appendIds, "int4" to staleVersions,
        )
        columns.forEachIndexed { idx, (type, values) -> col(idx + 1, type, values) }
    }

    /** Sets the 9 columns of [table] starting at parameter [first]. */
    fun bindTable(statement: PreparedStatement, first: Int, table: SnapshotTable) {
        statement.setInt(first, table.revision)
        statement.setString(first + 1, table.accessSchema)
        statement.setInt(first + 2, table.epoch)
        statement.setBoolean(first + 3, table.rebuilding)
        statement.setBoolean(first + 4, table.backfilled)
        statement.setString(first + 5, WireNames.of(table.fill))
        statement.setBoolean(first + 6, table.removed)
        statement.setInt(first + 7, table.generation)
        statement.setLong(first + 8, table.marks)
    }

    private fun PreparedStatement.setNullableString(index: Int, value: String?) {
        if (value == null) setNull(index, Types.VARCHAR) else setString(index, value)
    }

    private fun PreparedStatement.setNullableInt(index: Int, value: Int?) {
        if (value == null) setNull(index, Types.INTEGER) else setInt(index, value)
    }
}
