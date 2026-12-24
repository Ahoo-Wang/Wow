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

package me.ahoo.wow.postgres.reservation

import kotlinx.coroutines.CoroutineDispatcher
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.postgres.PostgresEnsuredTables
import me.ahoo.wow.postgres.PostgresFormat
import me.ahoo.wow.postgres.autoCommitted
import me.ahoo.wow.postgres.inTransaction
import me.ahoo.wow.postgres.jdbc
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.Reservation
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationHold
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationLookup
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.reservation.ReserveOutcome
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.Clock
import javax.sql.DataSource
import kotlin.time.Duration

/**
 * The [ReservationStore] on PostgreSQL (documentation/designs/01-programming-model.md §7), in the
 * same database as the log: one table per aggregate type, `wow_reservation__<context>__<aggregate>`,
 * created with its format record on the type's first use, as the log's and the snapshots' tables are; in it one row per
 * reserved key, keyed by `(tenant_id, namespace, key_digest)`, its owner in two columns and the holds of its owner's attempts
 * in a `jsonb` array, each hold's fields its own ([PostgresReservationTables]).
 *
 * A reserve, a take-over, a confirm and a release are each one autocommitted statement: a reserve is an upsert whose
 * conflict condition admits only the key's owner, and which reads the holder when it is another; a take-over replaces
 * only the expired reservation it names; a confirm is an upsert whose condition admits the key's owner or an expired
 * pending reservation. An abandon removes its hold, putting a pending reservation's expiry back to that of the holds
 * left, and frees one left without holds in one short transaction, the row locked by the first statement. Expiry is
 * judged by [clock], not by the database's clock, so it behaves the same in memory and here.
 *
 * JDBC calls run on [dispatcher], virtual threads by default (JDK 21).
 */
@InternalWowApi
class PostgresReservationStore(
    private val dataSource: DataSource,
    private val clock: Clock = Clock.systemUTC(),
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
    /** How the store's tables are managed: created when missing by default. */
    private val ddl: Ddl = Ddl.AUTO,
) : ReservationStore {
    private val created = PostgresEnsuredTables<String, PostgresReservationTables>()

    /**
     * Nothing to create up front: each aggregate type's table is created on its first use, since the store does not
     * know the aggregate types. Kept for the host, which calls it at startup.
     */
    fun createSchema() = Unit

    /**
     * The table of [type]'s reservations, created on [connection] when this store has not yet made sure of it;
     * refuses one recorded in another format, or one without a record ([PostgresFormat]). Under `ddl: none` a table
     * that does not exist yet is not remembered, so its format is checked once it does.
     */
    private fun tablesOf(connection: Connection, type: AggregateType): PostgresReservationTables =
        created.getIfPresent(type.toString()) {
            val tables = PostgresReservationTables(type.context, type.name)
            val formats = listOf(tables.name to PostgresReservationTables.FORMAT)
            tables.takeIf { PostgresFormat.schema(connection, ddl, formats, tables.ddl) }
        } ?: PostgresReservationTables(type.context, type.name)

    override suspend fun reserve(
        scope: ReservationScope,
        digest: String,
        owner: AggregateRef,
        attempt: ReservationAttempt,
        ttl: Duration,
    ): ReserveOutcome {
        require(ttl.isPositive()) { "A reservation's time to live is positive." }
        requireOwnType(scope, owner)
        return jdbc { connection ->
            val tables = tablesOf(connection, scope.type)
            // A holder that went away, or committed after the statement's snapshot, is read again by the next reserve.
            repeat(RESERVE_ATTEMPTS) {
                val now = clock.millis()
                val outcome = connection.prepareStatement(tables.reserve).use { reserve ->
                    var index = reserve.setKey(1, scope, digest)
                    index = reserve.setOwner(index, owner)
                    val hold = ReservationHold(attempt, now + ttl.inWholeMilliseconds)
                    reserve.setLong(index++, hold.expiresAt)
                    reserve.setString(index++, holdJson(hold))
                    reserve.setKey(index, scope, digest)
                    reserve.executeQuery().use { rows ->
                        if (rows.next()) outcomeOf(scope, digest, rows, now) else null
                    }
                }
                if (outcome != null) {
                    return@jdbc outcome
                }
            }
            error("Reserving a key in $scope for $owner kept racing other writers.")
        }
    }

    override suspend fun takeOver(
        scope: ReservationScope,
        digest: String,
        owner: AggregateRef,
        attempt: ReservationAttempt,
        ttl: Duration,
        expired: Reservation,
    ): Reservation? {
        require(ttl.isPositive()) { "A reservation's time to live is positive." }
        requireOwnType(scope, owner)
        val expiresAt = expired.expiresAt ?: return null
        return jdbc { connection ->
            val now = clock.millis()
            val tables = tablesOf(connection, scope.type)
            val hold = ReservationHold(attempt, now + ttl.inWholeMilliseconds)
            if (owner == expired.owner) {
                connection.prepareStatement(tables.renew).use { renew ->
                    renew.setString(1, holdJson(hold))
                    renew.setLong(2, hold.expiresAt)
                    var index = renew.setOwner(renew.setKey(3, scope, digest), expired.owner)
                    renew.setLong(index++, expiresAt)
                    renew.setString(index++, holdsJson(expired.holds))
                    renew.setLong(index, now)
                    renew.executeQuery().use { rows -> if (rows.next()) reservationOf(scope, digest, rows) else null }
                }
            } else {
                connection.prepareStatement(tables.takeOver).use { takeOver ->
                    var index = takeOver.setOwner(1, owner)
                    takeOver.setLong(index++, hold.expiresAt)
                    takeOver.setString(index++, holdJson(hold))
                    index = takeOver.setOwner(takeOver.setKey(index, scope, digest), expired.owner)
                    takeOver.setLong(index++, expiresAt)
                    takeOver.setString(index++, holdsJson(expired.holds))
                    takeOver.setLong(index, now)
                    takeOver.executeQuery().use { rows ->
                        if (rows.next()) reservationOf(scope, digest, rows) else null
                    }
                }
            }
        }
    }

    override suspend fun abandon(
        scope: ReservationScope,
        digest: String,
        owner: AggregateRef,
        attempt: ReservationAttempt,
    ): Boolean =
        jdbc { connection ->
            val tables = tablesOf(connection, scope.type)
            inTransaction(connection) { bound ->
                // The holds left and whether the reservation is pending; null when it had no hold of the attempt.
                val left = bound.prepareStatement(tables.abandon).use { abandon ->
                    abandon.setString(1, attempt.id)
                    abandon.setString(2, attempt.id)
                    val index = abandon.setOwner(abandon.setKey(3, scope, digest), owner)
                    abandon.setString(index, attempt.id)
                    abandon.executeQuery().use { rows -> if (rows.next()) rows.getInt(1) to rows.getBoolean(2) else null }
                }
                // A confirmed reservation stays confirmed without holds; a pending one without holds is freed.
                if (left == (0 to true)) {
                    bound.prepareStatement(tables.abandoned).use { free ->
                        free.setOwner(free.setKey(1, scope, digest), owner)
                        free.executeUpdate()
                    }
                }
                left != null
            }
        }

    override suspend fun confirm(
        scope: ReservationScope,
        digest: String,
        owner: AggregateRef,
        version: Int,
    ): ConfirmOutcome {
        requireOwnType(scope, owner)
        return jdbc { connection ->
            val tables = tablesOf(connection, scope.type)
            // A holder that went away between the upsert and the read is retried: the next upsert takes the key.
            repeat(CONFIRM_ATTEMPTS) {
                val now = clock.millis()
                val confirmed = connection.prepareStatement(tables.confirm).use { confirm ->
                    val index = confirm.setOwner(confirm.setKey(1, scope, digest), owner)
                    confirm.setInt(index, version)
                    confirm.setLong(index + 1, now)
                    confirm.executeQuery().use { it.next() }
                }
                if (confirmed) {
                    return@jdbc ConfirmOutcome.Confirmed
                }
                val holder = connection.prepareStatement(tables.held).use { held ->
                    held.setKey(1, scope, digest)
                    held.executeQuery().use { rows -> if (rows.next()) reservationOf(scope, digest, rows) else null }
                }
                if (holder != null && holder.owner != owner && holder.isLive(now)) {
                    return@jdbc ConfirmOutcome.Taken(holder)
                }
            }
            error("Confirming a key in $scope for $owner kept racing other writers.")
        }
    }

    override suspend fun release(scope: ReservationScope, digest: String, owner: AggregateRef, version: Int): Boolean =
        jdbc { connection ->
            connection.prepareStatement(tablesOf(connection, scope.type).release).use { release ->
                release.setInt(1, version)
                var index = release.setOwner(release.setKey(2, scope, digest), owner)
                release.setInt(index++, version)
                repeat(2) { index = release.setOwner(release.setKey(index, scope, digest), owner) }
                release.executeQuery().use { rows -> rows.next() && rows.getLong(1) > 0 }
            }
        }

    override suspend fun find(scope: ReservationScope, digest: String): Reservation? = jdbc { connection ->
        connection.prepareStatement(tablesOf(connection, scope.type).find).use { query ->
            query.setLong(query.setKey(1, scope, digest), clock.millis())
            query.executeQuery().use { rows -> if (rows.next()) reservationOf(scope, digest, rows) else null }
        }
    }

    override suspend fun lookup(scope: ReservationScope, digest: String): ReservationLookup = jdbc { connection ->
        val now = clock.millis()
        connection.prepareStatement(tablesOf(connection, scope.type).held).use { query ->
            query.setKey(1, scope, digest)
            query.executeQuery().use { rows ->
                if (!rows.next()) return@use ReservationLookup.Absent
                val reservation = reservationOf(scope, digest, rows)
                if (reservation.isLive(now)) {
                    ReservationLookup.Live(reservation)
                } else {
                    ReservationLookup.Expired(reservation)
                }
            }
        }
    }

    private suspend fun <T> jdbc(block: (Connection) -> T): T =
        dispatcher.jdbc { dataSource.autoCommitted(block = block) }

    private companion object {
        const val RESERVE_ATTEMPTS = 8
        const val ATTEMPT = "attempt"
        const val REQUEST_ID = "request_id"
        const val VERSION = "version"
        const val EXPIRES_AT = "expires_at"
        val json = WowJson.mapper
        const val CONFIRM_ATTEMPTS = 8

        fun requireOwnType(scope: ReservationScope, owner: AggregateRef) =
            require(owner.type == scope.type) { "$owner reserves keys of its own aggregate type only." }

        /** Sets the key's three columns from [index]; the index after them. Refuses a text that is no digest. */
        fun PreparedStatement.setKey(index: Int, scope: ReservationScope, digest: String): Int {
            ReservationKey.requireDigest(digest)
            setString(index, scope.tenantId)
            setString(index + 1, scope.namespace)
            setString(index + 2, digest)
            return index + 3
        }

        /** Sets the owner's two columns from [index]; the index after them (its type is the table's). */
        fun PreparedStatement.setOwner(index: Int, owner: AggregateRef): Int {
            setString(index, owner.tenantId)
            setString(index + 1, owner.id)
            return index + 2
        }

        /** The reserve's outcome from its row: the owner's reservation, or the holder's, live or expired at [now]. */
        fun outcomeOf(scope: ReservationScope, digest: String, row: ResultSet, now: Long): ReserveOutcome {
            val reservation = reservationOf(scope, digest, row)
            return when {
                row.getBoolean("mine") -> ReserveOutcome.Reserved(reservation)
                reservation.isLive(now) -> ReserveOutcome.Held(reservation)
                else -> ReserveOutcome.Expired(reservation)
            }
        }

        /** [hold] as its `jsonb` object, each field its own. */
        fun holdJson(hold: ReservationHold): String = json.writeValueAsString(holdNode(hold))

        /** [holds] as their `jsonb` array, in order. */
        fun holdsJson(holds: List<ReservationHold>): String =
            json.writeValueAsString(json.createArrayNode().apply { holds.forEach { add(holdNode(it)) } })

        fun holdNode(hold: ReservationHold): ObjectNode = json.createObjectNode()
            .put(ATTEMPT, hold.attempt.id)
            .put(REQUEST_ID, hold.attempt.requestId)
            .put(VERSION, hold.attempt.version)
            .put(EXPIRES_AT, hold.expiresAt)

        /** The holds of a `holds` column, in order. */
        fun holdsOf(text: String): List<ReservationHold> {
            val holds = json.readTree(text)
            return (0 until holds.size()).map { at -> holdOf(holds.get(at)) }
        }

        fun holdOf(hold: JsonNode): ReservationHold =
            ReservationHold(
                ReservationAttempt(
                    hold.required(ATTEMPT).asString(),
                    hold.required(REQUEST_ID).asString(),
                    hold.required(VERSION).asInt(),
                ),
                hold.required(EXPIRES_AT).asLong(),
            )

        fun reservationOf(scope: ReservationScope, digest: String, row: ResultSet): Reservation {
            val holds = holdsOf(row.getString("holds"))
            return Reservation(
                scope = scope,
                digest = digest,
                owner = scope.type.ref(row.getString("aggregate_tenant_id"), row.getString("aggregate_id")),
                expiresAt = row.getObject("expires_at") as Long?,
                holds = holds,
                version = row.getInt("version"),
            )
        }
    }
}
