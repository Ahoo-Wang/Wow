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

package me.ahoo.wow.postgres.ledger

import kotlinx.coroutines.CoroutineDispatcher
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.postgres.PostgresFormat
import me.ahoo.wow.postgres.autoCommitted
import me.ahoo.wow.postgres.jdbc
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.SkippedRange
import me.ahoo.wow.spi.store.UnknownStoredValues
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import javax.sql.DataSource
import kotlin.time.Duration.Companion.milliseconds

/**
 * The [FailureLedger] of one service on PostgreSQL (documentation/designs/04-subscriptions.md §2), in the
 * service's own database: one row per (subscription, aggregate) that is parked, or whose parking left something behind
 * ([ParkedAggregate.parked]). The key starts with [service], the service the ledger is of, then the subscription's
 * context and name ([SubscriptionId]): services that share a database, and subscriptions of one name in two contexts,
 * see and modify only their own entries. The table's layout is recorded as format [PostgresFailureLedgerTables.FORMAT]
 * ([PostgresFormat]), with an index answering what is due in a node's partitions and one answering a tenant's listing.
 *
 * Every write is one autocommitted statement, whatever the autocommit default of the [dataSource]'s pool: [replace]
 * inserts if absent, deletes under the two-field guard `(parking_id, revision)`, or updates only the columns that
 * changed between `before` and `after` under that same guard; [hold] increments `revision` and raises `held_through`
 * in one HOT-eligible update. A table of another format, or without a format record, is refused ([PostgresFormat]):
 * nothing is converted.
 * Key columns use the "C" collation, so [list] orders by code point on every database, whatever its default collation.
 *
 * JDBC calls run on [dispatcher], virtual threads by default (JDK 21).
 */
@InternalWowApi
class PostgresFailureLedger(
    private val dataSource: DataSource,
    table: String = DEFAULT_TABLE,
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
    /** The service whose ledger this is: its entries alone are seen. */
    private val service: String = DEFAULT_SERVICE,
    /** How the store's tables are managed: created when missing by default. */
    private val ddl: Ddl = Ddl.AUTO,
) : FailureLedger {
    private val tables = PostgresFailureLedgerTables(table)

    /** Claims the table's format ([PostgresFormat]) and creates it when missing. */
    fun createSchema() {
        dataSource.autoCommitted { connection ->
            PostgresFormat.schema(
                connection,
                ddl,
                listOf(tables.name to PostgresFailureLedgerTables.FORMAT),
                tables.ddls,
            )
        }
    }

    override suspend fun row(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
        jdbc { connection ->
            connection.prepareStatement(tables.row).use { query ->
                query.setKey(subscription, ref)
                query.executeQuery().use { rows -> if (rows.next()) entryOf(rows) else null }
            }
        }

    override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
        require(before != null || after != null) {
            "A replace names the entry it expects, the one it stores, or both."
        }
        if (before != null && after != null) {
            require(before.subscription == after.subscription && before.ref == after.ref) {
                "A replace cannot move a parked entry from (${before.subscription}, ${before.ref}) " +
                    "to (${after.subscription}, ${after.ref})."
            }
        }
        return when {
            before == null -> insert(after!!)
            after == null -> delete(before)
            else -> update(before, after)
        }
    }

    private suspend fun insert(entry: ParkedAggregate): Boolean = jdbc { connection ->
        connection.prepareStatement(tables.insert).use { statement ->
            statement.setKey(entry.subscription, entry.ref)
            statement.setPlace(KEY_COLUMNS + 1, entry)
            statement.setRetryState(KEY_COLUMNS + PLACE_COLUMNS + 1, entry)
            val revision = KEY_COLUMNS + PLACE_COLUMNS + RETRY_STATE_COLUMNS + 1
            statement.setLong(revision, entry.revision)
            statement.setRemains(revision + 1, entry)
            statement.executeUpdate() == 1
        }
    }

    private suspend fun delete(before: ParkedAggregate): Boolean = jdbc { connection ->
        connection.prepareStatement(tables.delete).use { statement ->
            statement.setKey(before.subscription, before.ref)
            statement.setGuard(KEY_COLUMNS + 1, before)
            statement.executeUpdate() == 1
        }
    }

    private suspend fun update(before: ParkedAggregate, after: ParkedAggregate): Boolean {
        val diff = ColumnDiff()
        diff.appendPlacement(before, after)
        diff.appendRetryAndOperator(before, after)
        diff.appendRemains(before, after)
        if (before.revision != after.revision || diff.assignments.isEmpty()) {
            diff.column("revision") { setLong(it, after.revision) }
        }
        val sql = tables.update(diff.assignments)
        return jdbc { connection ->
            connection.prepareStatement(sql).use { statement ->
                var next = 1
                for (bind in diff.binders) {
                    next = statement.bind(next)
                }
                statement.setKey(before.subscription, before.ref, first = next)
                statement.setGuard(next + KEY_COLUMNS, before)
                statement.executeUpdate() == 1
            }
        }
    }

    private class ColumnDiff {
        val assignments = ArrayList<String>()
        val binders = ArrayList<PreparedStatement.(Int) -> Int>()

        fun column(name: String, bind: PreparedStatement.(Int) -> Unit) {
            assignments += "$name = ?"
            binders += { index ->
                bind(index)
                index + 1
            }
        }

        fun appendPlacement(before: ParkedAggregate, after: ParkedAggregate) {
            if (before.parkingId != after.parkingId) column("parking_id") { setString(it, after.parkingId) }
            if (before.partition != after.partition) column("partition") { setInt(it, after.partition) }
            if (before.fromVersion != after.fromVersion) column("from_version") { setInt(it, after.fromVersion) }
            if (before.reason != after.reason) column("reason") { setString(it, after.reason) }
            if (before.failedAt != after.failedAt) column("failed_at") { setLong(it, after.failedAt) }
            if (before.fromPosition != after.fromPosition) {
                column("from_position") { setNullableLong(it, after.fromPosition) }
            }
            if (before.skipOnly != after.skipOnly) column("skip_only") { setBoolean(it, after.skipOnly) }
            if (before.fromIncarnation != after.fromIncarnation) {
                column("from_incarnation") { setString(it, after.fromIncarnation) }
            }
        }

        fun appendRetryAndOperator(before: ParkedAggregate, after: ParkedAggregate) {
            if (before.retries != after.retries) column("retries") { setInt(it, after.retries) }
            if (before.lastRetryAt != after.lastRetryAt) {
                column("last_retry_at") { setNullableLong(it, after.lastRetryAt) }
            }
            if (before.retrySpec != after.retrySpec) {
                assignments += "retry_max_retries = ?"
                assignments += "retry_initial_backoff_millis = ?"
                assignments += "retry_claim_ttl_millis = ?"
                binders += { index ->
                    setSpec(index, after.retrySpec)
                    index + SPEC_COLUMNS
                }
            }
            if (before.recoverable != after.recoverable || before.unknownRecoverable != after.unknownRecoverable) {
                column("recoverable") { setString(it, storedRecoverableOf(after)) }
            }
            if (before.request != after.request || before.unknownRequest != after.unknownRequest) {
                column("request") { setString(it, storedRequestOf(after)) }
            }
            if (before.nextAttemptAt != after.nextAttemptAt) {
                column("next_attempt_at") { setNullableLong(it, after.nextAttemptAt) }
            }
        }

        fun appendRemains(before: ParkedAggregate, after: ParkedAggregate) {
            if (before.parked != after.parked) column("parked") { setBoolean(it, after.parked) }
            if (before.skipped != after.skipped) {
                column("skipped_from") { setNullableLong(it, after.skipped?.from) }
                column("skipped_through") { setNullableLong(it, after.skipped?.through) }
            }
            if (before.awaited != after.awaited) column("awaited") { setString(it, storedAwaitedOf(after)) }
            if (before.heldThrough != after.heldThrough) {
                column("held_through") { setNullableLong(it, after.heldThrough) }
            }
        }
    }

    override suspend fun hold(subscription: SubscriptionId, ref: AggregateRef, through: Long): Boolean {
        require(through >= 0) { "A partition's sequence is never negative: $through." }
        return jdbc { connection ->
            connection.prepareStatement(tables.hold).use { statement ->
                statement.setLong(1, through)
                statement.setKey(subscription, ref, first = 2)
                statement.executeUpdate() == 1
            }
        }
    }

    override suspend fun list(
        subscription: SubscriptionId,
        after: AggregateRef?,
        limit: Int,
        tenantId: String?,
    ): List<ParkedAggregate> {
        require(limit >= 1) { "A page holds at least one entry." }
        val sql = when {
            tenantId == null -> if (after == null) tables.listFirst else tables.listAfter
            else -> if (after == null) tables.listTenantFirst else tables.listTenantAfter
        }
        return page(sql, subscription, after) { query, next ->
            tenantId?.let { query.setString(next, it) }
            query.setInt(next + if (tenantId == null) 0 else 1, limit)
        }
    }

    override suspend fun due(
        subscription: SubscriptionId,
        partitions: Collection<Int>,
        now: Long,
        after: DueCursor?,
        limit: Int,
    ): List<ParkedAggregate> {
        require(limit >= 1) { "A page holds at least one entry." }
        val sorted = partitions.asSequence().distinct().sorted().toList()
        if (sorted.isEmpty()) {
            return emptyList()
        }
        if (after == null) {
            return queryDue(tables.dueFirst) { bindDuePartitions(1, subscription, sorted, now, limit) }
        }
        val later = sorted.filter { it > after.partition }
        val at = after.nextAttemptAt
        val samePartition = after.partition in sorted && (at == null || at <= now)
        if (!samePartition) {
            return if (later.isEmpty()) {
                emptyList()
            } else {
                queryDue(tables.dueFirst) { bindDuePartitions(1, subscription, later, now, limit) }
            }
        }
        return if (at == null) {
            queryDue(tables.dueAfterUnscheduled) {
                var i = setSubscription(subscription, 1)
                setInt(i++, after.partition)
                i = setRef(after.ref, i)
                setInt(i++, limit)
                i = setSubscription(subscription, i)
                setInt(i++, after.partition)
                setLong(i++, now)
                setInt(i++, limit)
                i = bindDuePartitions(i, subscription, later, now, limit)
                setInt(i, limit)
            }
        } else {
            queryDue(tables.dueAfterScheduled) {
                var i = setSubscription(subscription, 1)
                setInt(i++, after.partition)
                setLong(i++, now)
                setLong(i++, at)
                i = setRef(after.ref, i)
                setInt(i++, limit)
                i = bindDuePartitions(i, subscription, later, now, limit)
                setInt(i, limit)
            }
        }
    }

    private suspend fun queryDue(sql: String, bind: PreparedStatement.() -> Unit): List<ParkedAggregate> =
        jdbc { connection ->
            connection.prepareStatement(sql).use { query ->
                query.bind()
                query.executeQuery().use { rows ->
                    buildList {
                        while (rows.next()) {
                            add(entryOf(rows))
                        }
                    }
                }
            }
        }

    /** Binds [PostgresFailureLedgerTables.dueFirst]'s parameters from [first] and returns the next parameter index. */
    private fun PreparedStatement.bindDuePartitions(
        first: Int,
        subscription: SubscriptionId,
        partitions: List<Int>,
        now: Long,
        limit: Int,
    ): Int {
        var i = first
        setArray(i++, connection.createArrayOf("integer", partitions.toTypedArray()))
        i = setSubscription(subscription, i)
        setInt(i++, limit)
        i = setSubscription(subscription, i)
        setLong(i++, now)
        setInt(i++, limit)
        setInt(i++, limit)
        return i
    }

    override suspend fun count(subscription: SubscriptionId, max: Int): Int {
        require(max >= 1) { "At least one parked entry is counted." }
        return jdbc { connection ->
            connection.prepareStatement(tables.count).use { query ->
                query.setSubscription(subscription)
                query.setInt(SUBSCRIPTION_COLUMNS + 1, max)
                query.executeQuery().use { rows -> if (rows.next()) rows.getInt(1) else 0 }
            }
        }
    }

    override suspend fun parkedSubscriptions(subscriptions: Collection<SubscriptionId>): Set<SubscriptionId> {
        val distinct = subscriptions.distinct()
        if (distinct.isEmpty()) {
            return emptySet()
        }
        return jdbc { connection ->
            connection.prepareStatement(tables.parkedSubscriptions).use { query ->
                query.setArray(1, connection.createArrayOf("text", distinct.map { it.context }.toTypedArray()))
                query.setArray(2, connection.createArrayOf("text", distinct.map { it.name }.toTypedArray()))
                query.setString(3, service)
                query.executeQuery().use { rows ->
                    buildSet {
                        while (rows.next()) {
                            add(SubscriptionId(rows.getString(1), rows.getString(2)))
                        }
                    }
                }
            }
        }
    }

    /**
     * The rows [sql] selects: it starts with the service and the subscription ([setSubscription]), or with the key of
     * [after] when given, and [bind] binds the rest from the parameter it is given.
     */
    private suspend fun page(
        sql: String,
        subscription: SubscriptionId,
        after: AggregateRef?,
        bind: (PreparedStatement, Int) -> Unit,
    ): List<ParkedAggregate> = jdbc { connection ->
        connection.prepareStatement(sql).use { query ->
            if (after == null) {
                query.setSubscription(subscription)
                bind(query, SUBSCRIPTION_COLUMNS + 1)
            } else {
                query.setKey(subscription, after)
                bind(query, KEY_COLUMNS + 1)
            }
            query.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        add(entryOf(rows))
                    }
                }
            }
        }
    }

    /** Binds where [entry] is parked and why to the [PLACE_COLUMNS] parameters from [first]. */
    private fun PreparedStatement.setPlace(first: Int, entry: ParkedAggregate) {
        setString(first, entry.parkingId)
        setInt(first + 1, entry.partition)
        setInt(first + 2, entry.fromVersion)
        setString(first + 3, entry.reason)
        setLong(first + 4, entry.failedAt)
        setNullableLong(first + 5, entry.fromPosition)
        setBoolean(first + 6, entry.skipOnly)
        setString(first + 7, entry.fromIncarnation)
    }

    /** Binds [entry]'s retry state to the [RETRY_STATE_COLUMNS] parameters from [first]. */
    private fun PreparedStatement.setRetryState(first: Int, entry: ParkedAggregate) {
        setInt(first, entry.retries)
        setNullableLong(first + 1, entry.lastRetryAt)
        setSpec(first + 2, entry.retrySpec)
        setString(first + 2 + SPEC_COLUMNS, storedRecoverableOf(entry))
        setString(first + 3 + SPEC_COLUMNS, storedRequestOf(entry))
        setNullableLong(first + 4 + SPEC_COLUMNS, entry.nextAttemptAt)
    }

    /** Binds whether [entry] parks its aggregate, and what it keeps besides, to five parameters from [first]. */
    private fun PreparedStatement.setRemains(first: Int, entry: ParkedAggregate) {
        setBoolean(first, entry.parked)
        setNullableLong(first + 1, entry.skipped?.from)
        setNullableLong(first + 2, entry.skipped?.through)
        setString(first + 3, storedAwaitedOf(entry))
        setNullableLong(first + 4, entry.heldThrough)
    }

    /** Binds the two guard columns (`parking_id`, `revision`) from [first]. */
    private fun PreparedStatement.setGuard(first: Int, before: ParkedAggregate) {
        setString(first, before.parkingId)
        setLong(first + 1, before.revision)
    }

    /**
     * Binds the key (service, subscription context and name, context, aggregate name, tenant, id) to the [KEY_COLUMNS]
     * parameters from [first].
     */
    private fun PreparedStatement.setKey(subscription: SubscriptionId, ref: AggregateRef, first: Int = 1) =
        bindKey(service, subscription, ref, first)

    /** Binds the service and [subscription]'s context and name from [first], returning the next parameter index. */
    private fun PreparedStatement.setSubscription(subscription: SubscriptionId, first: Int = 1): Int {
        setString(first, service)
        setString(first + 1, subscription.context)
        setString(first + 2, subscription.name)
        return first + SUBSCRIPTION_COLUMNS
    }

    /** Binds [ref]'s four aggregate columns from [first], returning the next parameter index. */
    private fun PreparedStatement.setRef(ref: AggregateRef, first: Int): Int {
        setString(first, ref.type.context)
        setString(first + 1, ref.type.name)
        setString(first + 2, ref.tenantId)
        setString(first + 3, ref.id)
        return first + REF_COLUMNS
    }

    private suspend fun <T> jdbc(block: (Connection) -> T): T =
        dispatcher.jdbc { dataSource.autoCommitted(block = block) }

    internal companion object {
        const val DEFAULT_TABLE = "wow_failure_ledger"

        /** The service of a ledger built without one: a database of one service. */
        const val DEFAULT_SERVICE = ""
        const val SUBSCRIPTION_COLUMNS = 3
        const val REF_COLUMNS = 4
        const val KEY_COLUMNS = 7
        const val SPEC_COLUMNS = 3

        /**
         * Where an entry is parked and why: its parking id, partition, from version, reason, time, position,
         * skip-only, incarnation.
         */
        const val PLACE_COLUMNS = 8

        /** Its retry state: the retries, the last one's start, the spec's columns, the mark, the request, the next. */
        const val RETRY_STATE_COLUMNS = 5 + SPEC_COLUMNS

        /** The values of a later version this JVM's ledgers read, each warned of once. */
        internal val unknown = UnknownStoredValues(
            "the failure ledger",
            LoggerFactory.getLogger(UnknownStoredValues::class.java)::warn,
        )

        /** Binds [service]'s key of [subscription] and [ref] to the [KEY_COLUMNS] parameters from [first]. */
        fun PreparedStatement.bindKey(service: String, subscription: SubscriptionId, ref: AggregateRef, first: Int) {
            setString(first, service)
            setString(first + 1, subscription.context)
            setString(first + 2, subscription.name)
            setString(first + 3, ref.type.context)
            setString(first + 4, ref.type.name)
            setString(first + 5, ref.tenantId)
            setString(first + 6, ref.id)
        }

        fun PreparedStatement.setNullableLong(index: Int, value: Long?) {
            if (value == null) setNull(index, Types.BIGINT) else setLong(index, value)
        }

        /** Binds [spec] to the [SPEC_COLUMNS] parameters from [first]: its retries and its durations in ms. */
        fun PreparedStatement.setSpec(first: Int, spec: ParkedRetrySpec?) {
            if (spec == null) setNull(first, Types.INTEGER) else setInt(first, spec.maxRetries)
            setNullableLong(first + 1, spec?.initialBackoff?.inWholeMilliseconds)
            setNullableLong(first + 2, spec?.claimTtl?.inWholeMilliseconds)
        }

        fun ResultSet.nullableLong(column: String): Long? = getLong(column).takeUnless { wasNull() }

        fun storedRecoverableOf(entry: ParkedAggregate): String =
            entry.unknownRecoverable ?: WireNames.of(entry.recoverable)

        fun storedRequestOf(entry: ParkedAggregate): String? =
            entry.request?.let(WireNames::of) ?: entry.unknownRequest

        fun storedAwaitedOf(entry: ParkedAggregate): String? = entry.awaited?.let(PostgresAwaitedReceipts::textOf)

        /** What [row] says was skipped: both of its columns are set, or neither is. */
        private fun skippedOf(row: ResultSet): SkippedRange? {
            val from = row.nullableLong("skipped_from") ?: return null
            return SkippedRange(from = from, through = row.getLong("skipped_through"))
        }

        fun entryOf(row: ResultSet): ParkedAggregate {
            val storedRequest = row.getString("request")
            val request = storedRequest?.let { stored ->
                WireNames.entryOf<LedgerRequest>(stored).also { if (it == null) unknown.warn("request", stored) }
            }
            val storedRecoverable = row.getString("recoverable")
            val knownRecoverable = WireNames.entryOf<Recoverable>(storedRecoverable)
            val recoverable = knownRecoverable
                ?: Recoverable.UNKNOWN.also { unknown.warn("recoverable", storedRecoverable) }
            return ParkedAggregate(
                subscription = SubscriptionId(row.getString("subscription_context"), row.getString("subscription")),
                ref = AggregateType(row.getString("context"), row.getString("aggregate"))
                    .ref(row.getString("tenant_id"), row.getString("aggregate_id")),
                parkingId = row.getString("parking_id"),
                partition = row.getInt("partition"),
                fromVersion = row.getInt("from_version"),
                reason = row.getString("reason"),
                failedAt = row.getLong("failed_at"),
                fromPosition = row.nullableLong("from_position"),
                skipOnly = row.getBoolean("skip_only"),
                retries = row.getInt("retries"),
                lastRetryAt = row.nullableLong("last_retry_at"),
                retrySpec = row.getInt("retry_max_retries").takeUnless { row.wasNull() }?.let { maxRetries ->
                    ParkedRetrySpec(
                        maxRetries = maxRetries,
                        initialBackoff = row.getLong("retry_initial_backoff_millis").milliseconds,
                        claimTtl = row.getLong("retry_claim_ttl_millis").milliseconds,
                    )
                },
                recoverable = recoverable,
                request = request,
                nextAttemptAt = row.nullableLong("next_attempt_at"),
                revision = row.getLong("revision"),
                fromIncarnation = row.getString("from_incarnation"),
                unknownRequest = storedRequest?.takeIf { request == null },
                unknownRecoverable = storedRecoverable.takeIf { knownRecoverable == null },
                parked = row.getBoolean("parked"),
                skipped = skippedOf(row),
                awaited = row.getString("awaited")?.let(PostgresAwaitedReceipts::awaitedOf),
                heldThrough = row.nullableLong("held_through"),
            )
        }
    }
}
