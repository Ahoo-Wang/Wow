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
import me.ahoo.wow.postgres.answersSession
import me.ahoo.wow.spi.ledger.AwaitedReceipts
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ReceiptMark
import me.ahoo.wow.spi.ledger.SkippedRange
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Types
import javax.sql.DataSource

/**
 * What an entry of the ledger keeps besides its parking, or once it ended, on PostgreSQL: the text of `awaited`, the
 * columns a write binds, and which statements see an entry that parks nothing.
 */
class PostgresFailureLedgerRemainsTest {
    @Test
    fun `what is awaited is one text whatever the order of its commands, and reads back as it was`() {
        val pending = AwaitedReceipts.of(3, 2, true, linkedSetOf("c-2", "c-1"))
        PostgresAwaitedReceipts.textOf(pending).assert()
            .isEqualTo(PostgresAwaitedReceipts.textOf(pending.copyWith(commands = linkedSetOf("c-1", "c-2"))))
        listOf(
            pending,
            AwaitedReceipts.of(3, 0, false, emptySet(), ReceiptMark.of(4, 41)),
            AwaitedReceipts.of(9, 1, false, setOf("c-1"), ReceiptMark.of(0, Long.MAX_VALUE, "topic-1")),
            AwaitedReceipts.of(1, 0, false, emptySet(), receipt = null, skippedVersions = setOf(1, 3)),
            AwaitedReceipts.of(2, 1, true, setOf("c-1"), ReceiptMark.of(4, 41), setOf(Int.MAX_VALUE)),
        ).forEach { awaited ->
            PostgresAwaitedReceipts.awaitedOf(PostgresAwaitedReceipts.textOf(awaited)).assert().isEqualTo(awaited)
        }
    }

    @Test
    fun `the versions skipped are written in order, and left out when there are none`() {
        PostgresAwaitedReceipts.textOf(pending).assert()
            .isEqualTo("""{"version":3,"retries":2,"automatic":true,"commands":["c-1"]}""")
        PostgresAwaitedReceipts.textOf(pending.copyWith(skippedVersions = linkedSetOf(3, 1))).assert()
            .isEqualTo("""{"version":3,"retries":2,"automatic":true,"commands":["c-1"],"skippedVersions":[1,3]}""")
    }

    @Test
    fun `a member a later version wrote is passed over`() {
        val stored = """{"version":3,"retries":2,"automatic":true,"commands":["c-1"],"later":[1]}"""
        PostgresAwaitedReceipts.awaitedOf(stored).assert().isEqualTo(AwaitedReceipts.of(3, 2, true, setOf("c-1")))
    }

    @Test
    fun `an insert binds the five columns after the revision`(): Unit = runBlocking {
        val entry = base.copyWith(skipped = SkippedRange.of(3, 9), awaited = pending, heldThrough = 12L)
        captured { it.replace(null, entry) }.let { (sql, statement) ->
            sql.assert().contains("revision, parked, skipped_from, skipped_through, awaited, held_through)")
            sql.count { it == '?' }.assert().isEqualTo(INSERTED)
            verify { statement.setLong(INSERTED - 5, entry.revision) }
            verify { statement.setBoolean(INSERTED - 4, true) }
            verify { statement.setLong(INSERTED - 3, 3L) }
            verify { statement.setLong(INSERTED - 2, 9L) }
            verify { statement.setString(INSERTED - 1, PostgresAwaitedReceipts.textOf(pending)) }
            verify { statement.setLong(INSERTED, 12L) }
        }
        captured { it.replace(null, base.copyWith(parked = false, awaited = pending)) }.let { (_, statement) ->
            verify { statement.setBoolean(INSERTED - 4, false) }
            verify { statement.setNull(INSERTED - 3, Types.BIGINT) }
            verify { statement.setNull(INSERTED - 2, Types.BIGINT) }
            verify { statement.setNull(INSERTED, Types.BIGINT) }
        }
        captured { it.replace(null, base) }.let { (_, statement) ->
            verify { statement.setString(INSERTED - 1, null) }
        }
    }

    @Test
    fun `an update writes them only when they change, under the same guard`(): Unit = runBlocking {
        val holding = base.copyWith(skipped = SkippedRange.of(3, 9), awaited = pending)
        captured { it.replace(holding, holding.copyWith(nextAttemptAt = 999L, revision = 5L)) }.let { (sql, _) ->
            sql.assert().contains("SET next_attempt_at = ?, revision = ? WHERE")
        }

        val marker = base.copyWith(parked = false, skipped = SkippedRange.of(3, 9), revision = 5L)
        captured { it.replace(base, marker) }.let { (sql, statement) ->
            sql.assert()
                .contains("SET parked = ?, skipped_from = ?, skipped_through = ?, revision = ? WHERE")
                .endsWith("AND parking_id = ? AND revision = ?")
            verify { statement.setBoolean(1, false) }
            verify { statement.setLong(2, 3L) }
            verify { statement.setLong(3, 9L) }
        }

        captured { it.replace(base, base.copyWith(awaited = pending, revision = 5L)) }.let { (sql, statement) ->
            sql.assert().contains("SET awaited = ?, revision = ? WHERE")
            verify { statement.setString(1, PostgresAwaitedReceipts.textOf(pending)) }
        }

        captured { it.replace(holding, base.copyWith(revision = 5L)) }.let { (sql, statement) ->
            sql.assert().contains("SET skipped_from = ?, skipped_through = ?, awaited = ?, revision = ? WHERE")
            verify { statement.setNull(1, Types.BIGINT) }
            verify { statement.setNull(2, Types.BIGINT) }
            verify { statement.setString(3, null) }
        }

        val held = base.copyWith(heldThrough = 12L)
        captured { it.replace(held, held.copyWith(heldThrough = 40L, revision = 5L)) }.let { (sql, statement) ->
            sql.assert().contains("SET held_through = ?, revision = ? WHERE")
            verify { statement.setLong(1, 40L) }
        }
        captured { it.replace(held, base.copyWith(revision = 5L)) }.let { (sql, statement) ->
            sql.assert().contains("SET held_through = ?, revision = ? WHERE")
            verify { statement.setNull(1, Types.BIGINT) }
        }
    }

    @Test
    fun `what asks for parked aggregates passes over an entry that parks nothing, and what looks after it does not`() {
        val tables = PostgresFailureLedgerTables(PostgresFailureLedger.DEFAULT_TABLE)
        with(tables) { listOf(hold, listFirst, listAfter, listTenantFirst, listTenantAfter, count) }.forEach { sql ->
            sql.assert().contains(" AND parked")
        }
        with(tables) { listOf(row, delete, dueFirst, dueAfterUnscheduled, dueAfterScheduled, parkedSubscriptions) }
            .forEach { sql -> sql.assert().doesNotContain("AND parked") }
    }

    @Test
    fun `awaited receipts round-trip coveredVersions and omit the field when empty`() {
        val plain = AwaitedReceipts.of(1, 0, false, setOf("c-1"))
        PostgresAwaitedReceipts.textOf(plain).assert().doesNotContain("coveredVersions")
        PostgresAwaitedReceipts.awaitedOf(PostgresAwaitedReceipts.textOf(plain)).assert().isEqualTo(plain)

        val covered = AwaitedReceipts.of(1, 0, false, emptySet(), coveredVersions = setOf(4, 2))
        val text = PostgresAwaitedReceipts.textOf(covered)
        text.assert().contains(""""coveredVersions":[2,4]""")
        PostgresAwaitedReceipts.awaitedOf(text).assert().isEqualTo(covered)
    }

    /** The one statement [write] runs, which changes one row, and what it was bound to. */
    private suspend fun captured(
        write: suspend (PostgresFailureLedger) -> Boolean,
    ): Pair<String, PreparedStatement> {
        val statements = mutableListOf<String>()
        val statement: PreparedStatement = mockk(relaxed = true) { every { executeUpdate() } returns 1 }
        val connection: Connection = mockk(relaxed = true) {
            answersSession()
            every { autoCommit } returns true
            every { prepareStatement(any()) } answers {
                statements += firstArg<String>()
                statement
            }
        }
        val dataSource: DataSource = mockk { every { getConnection() } returns connection }
        write(PostgresFailureLedger(dataSource, dispatcher = Dispatchers.Unconfined)).assert().isTrue()
        return statements.single() to statement
    }

    private companion object {
        /** The parameters of an insert: the key, the place, the retry state, the revision, and these five. */
        const val INSERTED = 29
        val pending = AwaitedReceipts.of(3, 2, true, setOf("c-1"))
        val base = ParkedAggregate(
            subscription = SubscriptionId("shop", "projection"),
            ref = AggregateType("shop", "order").ref("t", "o-1"),
            parkingId = "park-1",
            partition = 2,
            fromVersion = 3,
            reason = "boom",
            failedAt = 100L,
            revision = 4L,
        )
    }
}
