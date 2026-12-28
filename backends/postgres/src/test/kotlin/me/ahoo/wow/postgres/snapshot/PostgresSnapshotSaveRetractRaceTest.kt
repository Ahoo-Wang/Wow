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

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.answersSession
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import javax.sql.DataSource

/**
 * A save is an upsert, then, when a stored row refused it, a settle over that row: what [PostgresSnapshotStore] does
 * when the settle finds the row, whatever it answers, and when a retract deleted it in between.
 */
class PostgresSnapshotSaveRetractRaceTest {
    private val snapshot = SnapshotRecord(
        ref = AggregateType("shop", "order").ref("t1", "a"),
        version = 1,
        schemaFingerprint = "fp",
        state = """{"v":1}""",
        firstEventTime = 1_000L,
        lastEventTime = 1_000L,
        epoch = 1,
    )

    /** The statements of the saves as they ran, [UPSERT] or [SETTLE] each. */
    private val ran = mutableListOf<String>()

    /** Whether each upsert writes its snapshot, in turn; none does once these are used up. */
    private val upserts = ArrayDeque<Boolean>()

    /** The outcome each settle answers, in turn, null for no row; there is no row once these are used up. */
    private val settles = ArrayDeque<Int?>()

    private val lent = mockk<Connection>(relaxed = true) {
        every { autoCommit } returns true
        answersSession()
        every { prepareStatement(any<String>()) } answers { statementOf(firstArg<String>()) }
    }
    private val dataSource = mockk<DataSource> { every { getConnection() } returns lent }
    private val store = PostgresSnapshotStore(dataSource, "shop", Dispatchers.Unconfined, ddl = Ddl.NONE)

    private fun statementOf(sql: String): PreparedStatement = mockk(relaxed = true) {
        // Only the first statement of a batch's transaction runs so: PostgreSQL refuses a value of it.
        every { execute() } throws SQLException("unsupported Unicode escape sequence", "22P05")
        every { executeQuery() } answers {
            when {
                "FOR UPDATE OF locked" in sql -> {
                    ran += SETTLE
                    rowOf(settles.removeFirstOrNull())
                }
                sql.startsWith("INSERT INTO") -> {
                    ran += UPSERT
                    rowOf(if (upserts.removeFirstOrNull() == true) 0 else null)
                }
                else -> rowOf(null)
            }
        }
    }

    /** The snapshot's row, its [outcome] in every number and no stale mark; no row when [outcome] is null. */
    private fun rowOf(outcome: Int?): ResultSet {
        var left = if (outcome == null) 0 else 1
        return mockk(relaxed = true) {
            every { next() } answers { left-- > 0 }
            every { getString(1) } returns snapshot.ref.tenantId
            every { getString(2) } returns snapshot.ref.id
            every { getInt(any<Int>()) } returns (outcome ?: 0)
            every { wasNull() } returns true
        }
    }

    @Test
    fun `a settle that finds the row ends the save with the outcome it answers`(): Unit = runBlocking {
        mapOf(
            PostgresSnapshotTables.OUTCOME_WRITTEN to SnapshotSaveOutcome.Written,
            PostgresSnapshotTables.OUTCOME_WRITTEN_PENDING to SnapshotSaveOutcome.WrittenPending,
            PostgresSnapshotTables.OUTCOME_REFUSED_PENDING to SnapshotSaveOutcome.RefusedPending,
            PostgresSnapshotTables.OUTCOME_REFUSED to SnapshotSaveOutcome.Refused,
        ).forEach { (code, outcome) ->
            ran.clear()
            settles.add(code)
            store.save(snapshot).assert().isEqualTo(outcome)
            ran.assert().containsExactly(UPSERT, SETTLE)
        }
    }

    @Test
    fun `a save whose row was deleted before the settle starts over and inserts`(): Unit = runBlocking {
        upserts.addAll(listOf(false, true))
        store.save(snapshot).assert().isEqualTo(SnapshotSaveOutcome.Written)
        ran.assert().containsExactly(UPSERT, SETTLE, UPSERT)
    }

    @Test
    fun `a save whose row is deleted every time gives up as unavailable, never as refused`() {
        assertThrows<StorageUnavailableException> { runBlocking { store.save(snapshot) } }
            .message.assert().contains("${snapshot.ref}@1").contains("${PostgresSnapshotStore.MAX_SAVE_ATTEMPTS}")
        ran.count { it == UPSERT }.assert().isEqualTo(PostgresSnapshotStore.MAX_SAVE_ATTEMPTS)
        ran.count { it == SETTLE }.assert().isEqualTo(PostgresSnapshotStore.MAX_SAVE_ATTEMPTS)
    }

    @Test
    fun `a batch run again statement by statement saves alone a snapshot whose row was deleted before the settle`():
        Unit = runBlocking {
        upserts.addAll(listOf(false, true))
        store.saveAll(listOf(snapshot)).assert().containsExactly(SnapshotSaveOutcome.Written)
        ran.assert().containsExactly(UPSERT, SETTLE, UPSERT)

        // One whose row is there and refuses it is refused, and not tried again.
        ran.clear()
        settles.add(PostgresSnapshotTables.OUTCOME_REFUSED)
        store.saveAll(listOf(snapshot)).assert().containsExactly(SnapshotSaveOutcome.Refused)
        ran.assert().containsExactly(UPSERT, SETTLE)
    }

    private companion object {
        const val UPSERT = "upsert"
        const val SETTLE = "settle"
    }
}
