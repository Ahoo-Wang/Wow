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
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.postgres.PostgresIdentifiers
import me.ahoo.wow.postgres.answersSession
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import javax.sql.DataSource
import kotlin.time.Duration.Companion.seconds

/**
 * The failure ledger's derived index names stay within PostgreSQL's 63-byte identifier limit and distinct from each
 * other and from the table name (#7928), `entryOf` preserves unknown request and recoverability wire names, and
 * `replace` / `hold` emit minimal column-diffed guarded statements.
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
    fun `entryOf keeps unrecognized request and recoverable apart from known and absent values`() {
        fun rowWith(request: String?, recoverable: String = "unknown"): ResultSet = mockk {
            every { getString("subscription_context") } returns "shop"
            every { getString("subscription") } returns "projection"
            every { getString("context") } returns "shop"
            every { getString("aggregate") } returns "order"
            every { getString("tenant_id") } returns "t"
            every { getString("aggregate_id") } returns "o-1"
            every { getString("parking_id") } returns "park-1"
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
            every { getString("recoverable") } returns recoverable
            every { getString("request") } returns request
            every { getLong("next_attempt_at") } returns 0L
            every { getLong("revision") } returns 1L
            every { getString("from_incarnation") } returns null
            every { getBoolean("parked") } returns true
            every { getLong("skipped_from") } returns 0L
            every { getString("awaited") } returns null
            every { getLong("held_through") } returns 0L
        }

        val unknown = PostgresFailureLedger.entryOf(rowWith("later-request", "later-mark"))
        unknown.request.assert().isNull()
        unknown.unknownRequest.assert().isEqualTo("later-request")
        unknown.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)
        unknown.unknownRecoverable.assert().isEqualTo("later-mark")

        val known = PostgresFailureLedger.entryOf(rowWith("retry", "recoverable"))
        known.request.assert().isEqualTo(LedgerRequest.RETRY)
        known.unknownRequest.assert().isNull()
        known.recoverable.assert().isEqualTo(Recoverable.RECOVERABLE)
        known.unknownRecoverable.assert().isNull()

        val absent = PostgresFailureLedger.entryOf(rowWith(null, "unknown"))
        absent.request.assert().isNull()
        absent.unknownRequest.assert().isNull()
        absent.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)
        absent.unknownRecoverable.assert().isNull()
    }

    @Test
    fun `replace diffs columns under two-field guard and hold updates revision alone`(): Unit = runBlocking {
        val subscription = SubscriptionId("shop", "projection")
        val ref = AggregateType("shop", "order").ref("t", "o-1")
        val base = ParkedAggregate(
            subscription = subscription,
            ref = ref,
            parkingId = "park-1",
            partition = 2,
            fromVersion = 3,
            reason = "boom",
            failedAt = 100L,
            retrySpec = ParkedRetrySpec.of(3, 5.seconds, 10.seconds),
            revision = 4L,
        )

        suspend fun captureSql(op: suspend (PostgresFailureLedger) -> Boolean): Pair<String, PreparedStatement> {
            val capturedSql = mutableListOf<String>()
            val statement: PreparedStatement = mockk(relaxed = true) { every { executeUpdate() } returns 1 }
            val connection: Connection = mockk(relaxed = true) {
                answersSession()
                every { autoCommit } returns true
                every { prepareStatement(any()) } answers {
                    capturedSql += firstArg<String>()
                    statement
                }
            }
            val dataSource: DataSource = mockk { every { getConnection() } returns connection }
            op(PostgresFailureLedger(dataSource, dispatcher = Dispatchers.Unconfined)).assert().isTrue()
            return capturedSql.single() to statement
        }

        // Schedule change touches only next_attempt_at and revision, leaving retry_spec, recoverable, request untouched.
        captureSql { it.replace(base, base.copyWith(nextAttemptAt = 999L, revision = 5L)) }.let { (sql, stmt) ->
            sql.assert()
                .contains("SET next_attempt_at = ?, revision = ?")
                .contains("AND parking_id = ? AND revision = ?")
                .doesNotContain("retry_max_retries", "recoverable", "request", "reason")
            verify { stmt.setLong(1, 999L) }
            verify { stmt.setLong(2, 5L) }
        }

        // Delete uses the two-field guard.
        captureSql { it.replace(base, null) }.let { (sql, _) ->
            sql.assert()
                .startsWith("DELETE FROM")
                .contains("AND parking_id = ? AND revision = ?")
        }

        // Hold is a single HOT-eligible update of the revision and what is held back, with no guard beyond the key.
        captureSql { it.hold(subscription, ref, through = 41L) }.let { (sql, stmt) ->
            sql.assert()
                .isEqualTo(PostgresFailureLedgerTables(PostgresFailureLedger.DEFAULT_TABLE).hold)
                .contains("SET revision = revision + 1, held_through = GREATEST(COALESCE(held_through, -1), ?) WHERE")
                .doesNotContain("retry_max_retries", "failed_at")
            verify { stmt.setLong(1, 41L) }
            verify { stmt.setString(3, subscription.context) }
            verify { stmt.setString(8, ref.id) }
        }
        assertThrownBy<IllegalArgumentException> {
            runBlocking { captureSql { it.hold(subscription, ref, through = -1L) } }
        }
    }

    private companion object {
        val IDENTIFIER = Regex("[a-z_][a-z0-9_]{0,62}")
    }
}
