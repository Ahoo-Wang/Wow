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

import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.PostgresFormat
import me.ahoo.wow.postgres.answersSession
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.reservation.Reservation
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationHold
import me.ahoo.wow.spi.reservation.ReservationScope
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import javax.sql.DataSource
import kotlin.time.Duration.Companion.seconds

class PostgresReservationTablesTest {
    private val user = AggregateType("shop", "user")
    private val scope = ReservationScope.of(user, "tenant", "user.name")
    private val owner1 = user.ref("tenant", "u-1")
    private val owner2 = user.ref("tenant", "u-2")
    private val attempt1 = ReservationAttempt.of("a-1", "r-1", 1)
    private val attempt2 = ReservationAttempt.of("a-2", "r-2", 1)

    @Test
    fun `takeOver and renew project holds to the four known fields instead of comparing full jsonb`() {
        val tables = PostgresReservationTables("shop", "user")
        listOf(tables.takeOver, tables.renew).forEach { sql ->
            sql.assert().doesNotContain("AND holds = ?::jsonb")
            sql.assert().contains("jsonb_build_object('attempt', h -> 'attempt'")
            sql.assert().contains("'request_id', h -> 'request_id'")
            sql.assert().contains("'version', h -> 'version'")
            sql.assert().contains("'expires_at', h -> 'expires_at'")
            sql.assert().contains("ORDER BY o")
        }
        tables.takeOver.assert().contains("holds = jsonb_build_array(?::jsonb)")
        tables.renew.assert().contains("h || incoming.hold", "ELSE h", "held.holds || jsonb_build_array(incoming.hold)")
    }

    @Test
    fun `a confirm that loses every attempt fails, telling the scope and the owner but not the key`() {
        val noRows: ResultSet = mockk(relaxed = true) { every { next() } returns false }
        val statement: PreparedStatement = mockk(relaxed = true) { every { executeQuery() } returns noRows }
        val connection: Connection = mockk(relaxed = true) {
            answersSession()
            every { autoCommit } returns true
            every { prepareStatement(any<String>()) } returns statement
        }
        val dataSource: DataSource = mockk { every { this@mockk.connection } returns connection }
        val store = PostgresReservationStore(dataSource, dispatcher = Dispatchers.Unconfined, ddl = Ddl.NONE)
        val digest = scope.digestOf("alice")

        assertThrownBy<IllegalStateException> { runBlocking { store.confirm(scope, digest, owner1, 1) } }
            .hasMessage("Confirming a key in $scope for $owner1 kept racing other writers.")
            .hasMessageNotContaining(digest)
    }

    @Test
    fun `takeOver routes cross-owner to takeOver SQL and same-owner to renew SQL while ignoring extra hold fields`():
        Unit = runBlocking {
        val capturedSql = mutableListOf<String>()
        val returnedHolds = """[{"attempt":"a-1","request_id":"r-1","version":1,"expires_at":40000,"node":"n-10.1"}]"""
        val rows: ResultSet = mockk(relaxed = true) {
            every { next() } returns true
            every { getString("aggregate_tenant_id") } returns "tenant"
            every { getString("aggregate_id") } returnsMany listOf("u-2", "u-1")
            every { getObject("expires_at") } returns 40_000L
            every { getString("holds") } returns returnedHolds
            every { getInt("version") } returns 0
        }
        val statement: PreparedStatement = mockk(relaxed = true) {
            every { executeQuery() } returns rows
        }
        val emptyRows: ResultSet = mockk(relaxed = true) {
            every { next() } returns false
        }
        val emptyStatement: PreparedStatement = mockk(relaxed = true) {
            every { executeQuery() } returns emptyRows
        }
        val sqlSlot = slot<String>()
        val connection: Connection = mockk(relaxed = true) {
            answersSession()
            every { autoCommit } returns true
            every { prepareStatement(capture(sqlSlot)) } answers {
                val sql = sqlSlot.captured
                if (sql.contains("pg_class") || sql.contains(PostgresFormat.TABLE)) {
                    emptyStatement
                } else {
                    capturedSql += sql
                    statement
                }
            }
        }
        val dataSource: DataSource = mockk {
            every { this@mockk.connection } returns connection
        }
        val store = PostgresReservationStore(
            dataSource = dataSource,
            clock = Clock.fixed(Instant.ofEpochMilli(10_000L), ZoneId.of("UTC")),
            dispatcher = Dispatchers.Unconfined,
            ddl = Ddl.NONE,
        )
        val expired = Reservation.of(
            scope,
            scope.digestOf("alice"),
            owner1,
            9_000L,
            listOf(ReservationHold.of(attempt1, 9_000L))
        )

        val taken = store.takeOver(scope, scope.digestOf("alice"), owner2, attempt2, 30.seconds, expired)
        taken!!.owner.assert().isEqualTo(owner2)

        val renewed = store.takeOver(scope, scope.digestOf("alice"), owner1, attempt1, 30.seconds, expired)
        renewed!!.owner.assert().isEqualTo(owner1)
        renewed.holds.single().attempt.assert().isEqualTo(attempt1)

        val tables = PostgresReservationTables("shop", "user")
        capturedSql.assert().containsExactly(tables.takeOver, tables.renew)
    }
}
