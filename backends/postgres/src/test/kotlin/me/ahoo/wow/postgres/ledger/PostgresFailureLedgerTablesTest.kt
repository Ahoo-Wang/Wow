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

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.postgres.PostgresIdentifiers
import me.ahoo.wow.postgres.answersSession
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAmendment
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import javax.sql.DataSource
import kotlin.time.Duration.Companion.seconds

/**
 * The failure ledger's derived index names stay within PostgreSQL's 63-byte identifier limit and distinct from each
 * other and from the table name, through [PostgresIdentifiers.limited] (#7928).
 */
class PostgresFailureLedgerTablesTest {
    private fun indexNamesOf(tables: PostgresFailureLedgerTables): List<String> =
        tables.ddls.filter { it.startsWith("CREATE INDEX") }.map { statement ->
            statement.substringAfter('"').substringBefore('"')
        }

    @Test
    fun `62 and 63 character table names derive distinct index and primary key names keeping each suffix whole`() {
        listOf(PostgresIdentifiers.MAX_LENGTH - 1, PostgresIdentifiers.MAX_LENGTH).forEach { length ->
            val name = "w".repeat(length)
            val tables = PostgresFailureLedgerTables(name)
            val indexNames = indexNamesOf(tables)
            indexNames.assert().hasSize(2)
            indexNames.distinct().assert().hasSize(2)
            tables.primaryKey.assert().endsWith("__pkey")
            tables.dueIndex.assert().endsWith("__due")
            tables.tenantIndex.assert().endsWith("__tenant")
            (indexNames + tables.primaryKey).forEach { derived ->
                (derived.length <= PostgresIdentifiers.MAX_LENGTH).assert()
                    .describedAs("derived \"$derived\" length ${derived.length}")
                    .isTrue()
                derived.assert().isNotEqualTo(name)
                IDENTIFIER.matches(derived).assert().describedAs("derived \"$derived\" identifier").isTrue()
            }
            val truncated = (indexNames + tables.primaryKey).map { it.take(PostgresIdentifiers.MAX_LENGTH) }
            truncated.distinct().assert().hasSize(3)
        }
    }

    @Test
    fun `the default table name keeps its exact derived index and primary key names`() {
        val tables = PostgresFailureLedgerTables("wow_failure_ledger")
        tables.primaryKey.assert().isEqualTo("wow_failure_ledger__pkey")
        indexNamesOf(tables).assert().containsExactly("wow_failure_ledger__due", "wow_failure_ledger__tenant")
    }

    @Test
    fun `entryOf keeps an unrecognized request apart from no request`() {
        fun rowWith(request: String?): ResultSet = mockk {
            every { getString("subscription_context") } returns "shop"
            every { getString("subscription") } returns "projection"
            every { getString("context") } returns "shop"
            every { getString("aggregate") } returns "order"
            every { getString("tenant_id") } returns "t"
            every { getString("aggregate_id") } returns "o-1"
            every { getInt("partition") } returns 0
            every { getInt("from_version") } returns 2
            every { getString("reason") } returns "boom"
            every { getLong("failed_at") } returns 100L
            every { getLong("from_position") } returns 0L
            every { wasNull() } returns true
            every { getBoolean("skip_only") } returns false
            every { getInt("retries") } returns 0
            every { getLong("last_retry_at") } returns 0L
            every { getInt("retry_max_retries") } returns 0
            every { getString("recoverable") } returns "unknown"
            every { getString("request") } returns request
            every { getLong("next_attempt_at") } returns 0L
            every { getLong("revision") } returns 1L
            every { getString("from_incarnation") } returns null
        }

        val unknown = PostgresFailureLedger.entryOf(rowWith("later-request"))
        unknown.request.assert().isNull()
        unknown.unknownRequest.assert().isEqualTo("later-request")
        unknown.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)

        val known = PostgresFailureLedger.entryOf(rowWith("retry"))
        known.request.assert().isEqualTo(LedgerRequest.RETRY)
        known.unknownRequest.assert().isNull()

        val absent = PostgresFailureLedger.entryOf(rowWith(null))
        absent.request.assert().isNull()
        absent.unknownRequest.assert().isNull()
    }

    @Test
    fun `revision amendments fence on both revision and parking failure time (#9385)`(): Unit = runBlocking {
        val tables = PostgresFailureLedgerTables(PostgresFailureLedger.DEFAULT_TABLE)
        listOf(tables.claimRetry, tables.schedule, tables.takeRequest, tables.restate).forEach { sql ->
            sql.assert().contains("AND revision = ? AND failed_at = coalesce(?::bigint, failed_at)")
        }

        val subscription = SubscriptionId("shop", "projection")
        val ref = AggregateType("shop", "order").ref("t", "o-1")
        val spec = ParkedRetrySpec.of(3, 5.seconds, 10.seconds)

        suspend fun runAmend(amendment: ParkedAmendment): Pair<String, PreparedStatement> {
            val capturedSql = mutableListOf<String>()
            val rows: ResultSet = mockk(relaxed = true) { every { next() } returns false }
            val statement: PreparedStatement = mockk(relaxed = true) { every { executeQuery() } returns rows }
            val connection: Connection = mockk(relaxed = true) {
                answersSession()
                every { autoCommit } returns true
                every { prepareStatement(any()) } answers {
                    capturedSql += firstArg<String>()
                    statement
                }
            }
            val dataSource: DataSource = mockk { every { getConnection() } returns connection }
            val ledger = PostgresFailureLedger(dataSource, dispatcher = Dispatchers.Unconfined)
            ledger.amend(subscription, ref, amendment).assert().isNull()
            return capturedSql.single() to statement
        }

        runAmend(ParkedAmendment.ClaimRetry(2L, 500L, 100L)).let { (sql, stmt) ->
            sql.assert().isEqualTo(tables.claimRetry)
            verify { stmt.setLong(PostgresFailureLedger.KEY_COLUMNS + 2, 2L) }
            verify { stmt.setLong(PostgresFailureLedger.KEY_COLUMNS + 3, 100L) }
        }
        runAmend(ParkedAmendment.ClaimRetry(2L, 500L, null)).let { (_, stmt) ->
            verify { stmt.setNull(PostgresFailureLedger.KEY_COLUMNS + 3, Types.BIGINT) }
        }

        runAmend(ParkedAmendment.Schedule(3L, 600L, 101L)).let { (sql, stmt) ->
            sql.assert().isEqualTo(tables.schedule)
            verify { stmt.setLong(PostgresFailureLedger.KEY_COLUMNS + 2, 3L) }
            verify { stmt.setLong(PostgresFailureLedger.KEY_COLUMNS + 3, 101L) }
        }
        runAmend(ParkedAmendment.ClaimRequest(4L, 700L, 102L)).let { (sql, stmt) ->
            sql.assert().isEqualTo(tables.schedule)
            verify { stmt.setLong(PostgresFailureLedger.KEY_COLUMNS + 2, 4L) }
            verify { stmt.setLong(PostgresFailureLedger.KEY_COLUMNS + 3, 102L) }
        }
        runAmend(ParkedAmendment.TakeRequest(5L, 103L)).let { (sql, stmt) ->
            sql.assert().isEqualTo(tables.takeRequest)
            verify { stmt.setLong(PostgresFailureLedger.KEY_COLUMNS + 1, 5L) }
            verify { stmt.setLong(PostgresFailureLedger.KEY_COLUMNS + 2, 103L) }
        }
        // Sent for whatever a parked aggregate holds back, it is one write too (#10760).
        runAmend(ParkedAmendment.Hold).let { (sql, _) -> sql.assert().isEqualTo(tables.hold) }
        runAmend(
            ParkedAmendment.Restate(6L, "restated", 200L, 1, 150L, spec, Recoverable.UNRECOVERABLE, 104L),
        ).let { (sql, stmt) ->
            sql.assert().isEqualTo(tables.restate)
            val revIndex = PostgresFailureLedger.RESTATE_SPEC +
                PostgresFailureLedger.SPEC_COLUMNS +
                PostgresFailureLedger.KEY_COLUMNS + 1
            verify { stmt.setLong(revIndex, 6L) }
            verify { stmt.setLong(revIndex + 1, 104L) }
        }
    }

    @Test
    fun `adopt uses atomic upsert SQL and preserves request claim TTL and unknownRequest (#8961)`(): Unit =
        runBlocking {
            val tables = PostgresFailureLedgerTables(PostgresFailureLedger.DEFAULT_TABLE)
            tables.adopt.assert()
                .contains("ON CONFLICT")
                .contains("COALESCE(parked.request, excluded.request)")
                .contains("WHERE excluded.from_version < parked.from_version")
                .contains("parked.request IS NULL AND excluded.request IS NOT NULL")

            val subscription = SubscriptionId("shop", "OrderSaga.shared")
            val ref = AggregateType("shop", "order").ref("t", "o-1")

            suspend fun runAdopt(entry: ParkedAggregate, changed: Boolean): Pair<Boolean, PreparedStatement> {
                val capturedSql = mutableListOf<String>()
                val rows: ResultSet = mockk(relaxed = true) { every { next() } returns changed }
                val statement: PreparedStatement = mockk(relaxed = true) { every { executeQuery() } returns rows }
                val connection: Connection = mockk(relaxed = true) {
                    answersSession()
                    every { autoCommit } returns true
                    every { prepareStatement(any()) } answers {
                        capturedSql += firstArg<String>()
                        statement
                    }
                }
                val dataSource: DataSource = mockk { every { getConnection() } returns connection }
                val ledger = PostgresFailureLedger(dataSource, dispatcher = Dispatchers.Unconfined)
                val result = ledger.adopt(entry)
                capturedSql.single().assert().isEqualTo(tables.adopt)
                return result to statement
            }

            val nextAttemptIndex =
                PostgresFailureLedger.KEY_COLUMNS + PostgresFailureLedger.PLACE_COLUMNS + 5 + PostgresFailureLedger.SPEC_COLUMNS
            val requestIndex = nextAttemptIndex - 1

            // Claimed unknown request preserves both raw wire request and nextAttemptAt claim TTL.
            val unknownEntry = ParkedAggregate(
                subscription = subscription,
                ref = ref,
                partition = 0,
                fromVersion = 2,
                reason = "boom",
                failedAt = 100L,
                nextAttemptAt = 500L,
                unknownRequest = "later-request",
            )
            runAdopt(unknownEntry, changed = true).let { (changed, stmt) ->
                changed.assert().isTrue()
                verify { stmt.setString(requestIndex, "later-request") }
                verify { stmt.setLong(nextAttemptIndex, 500L) }
            }

            // Entry without a request clears automatic nextAttemptAt before upsert and returns false when unchanged.
            val scheduledEntry = ParkedAggregate(
                subscription = subscription,
                ref = ref,
                partition = 0,
                fromVersion = 2,
                reason = "boom",
                failedAt = 100L,
                nextAttemptAt = 500L,
            )
            runAdopt(scheduledEntry, changed = false).let { (changed, stmt) ->
                changed.assert().isFalse()
                verify { stmt.setString(requestIndex, null) }
                verify { stmt.setNull(nextAttemptIndex, Types.BIGINT) }
            }

            // park still routes through tables.park keeping nextAttemptAt untouched on insert.
            val capturedParkSql = mutableListOf<String>()
            val parkRows: ResultSet = mockk(relaxed = true) { every { next() } returns true }
            val parkStmt: PreparedStatement = mockk(relaxed = true) { every { executeQuery() } returns parkRows }
            val parkConn: Connection = mockk(relaxed = true) {
                answersSession()
                every { autoCommit } returns true
                every { prepareStatement(any()) } answers {
                    capturedParkSql += firstArg<String>()
                    parkStmt
                }
            }
            val parkDs: DataSource = mockk { every { getConnection() } returns parkConn }
            PostgresFailureLedger(parkDs, dispatcher = Dispatchers.Unconfined).park(scheduledEntry).assert().isTrue()
            capturedParkSql.single().assert().isEqualTo(tables.park)
            verify { parkStmt.setLong(nextAttemptIndex, 500L) }
        }

    private companion object {
        val IDENTIFIER = Regex("[a-z_][a-z0-9_]{0,62}")
    }
}
