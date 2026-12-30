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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.postgres.losingFirstUpdate
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.tck.reservation.ReservationStoreSpec
import org.junit.jupiter.api.Test

class PostgresReservationStoreTest : ReservationStoreSpec() {
    override fun createStore(): ReservationStore =
        PostgresReservationStore(PostgresFixture.dataSource).also { it.createSchema() }

    override fun losingAnswer(lost: () -> Unit): ReservationStore {
        createStore()
        return PostgresReservationStore(losingFirstUpdate(PostgresFixture.dataSource, "wow_reservation__", lost))
    }

    private fun names(type: AggregateType) = ReservationScope(type, "t", "ns")

    private suspend fun touch(store: ReservationStore, type: AggregateType) =
        store.replace(names(type), names(type).digestOf("k"), null, "row")

    @Test
    fun `an aggregate type's table is created on its first use, and again harmlessly`(): Unit = runBlocking {
        // Decision D307: one table per aggregate type, wow_reservation__<context>__<aggregate>.
        val type = AggregateType(PostgresFixture.newContext("reservation"), "user")
        touch(PostgresReservationStore(PostgresFixture.dataSource), type).assert().isTrue()
        PostgresReservationTables(type.context, type.name).name.assert()
            .isEqualTo("wow_reservation__${type.context.replace('-', '_')}__user")
        PostgresReservationStore(PostgresFixture.dataSource).read(names(type), names(type).digestOf("k"))
            .assert().isEqualTo("row")
    }

    @Test
    fun `a table of another format, or without a record, is refused`() {
        // In a schema of its own: a store that starts on the shared one checks each table recorded there.
        PostgresFixture.isolated("reservation_format").use { isolated ->
            val unrecorded = AggregateType(PostgresFixture.newContext("reservation"), "user")
            PostgresFixture.createUnrecorded(tableOf(unrecorded), isolated)
            assertThrownBy<IllegalStateException> {
                runBlocking { touch(PostgresReservationStore(isolated), unrecorded) }
            }
            val newer = AggregateType(PostgresFixture.newContext("reservation"), "user")
            runBlocking { touch(PostgresReservationStore(isolated), newer) }
            PostgresFixture.bumpFormat(tableOf(newer), dataSource = isolated)
            assertThrownBy<IllegalStateException> {
                runBlocking { touch(PostgresReservationStore(isolated), newer) }
            }
        }
    }

    private fun tableOf(type: AggregateType) = PostgresReservationTables(type.context, type.name).name

    /** A key such a table holds would otherwise look free, or fail as a statement no operator can place. */
    @Test
    fun `a table missing the reservation column is refused by every call`(): Unit = runBlocking {
        PostgresFixture.isolated("reservation_column").use { isolated ->
            val type = AggregateType(PostgresFixture.newContext("reservation"), "user")
            val scope = names(type)
            touch(PostgresReservationStore(isolated), type)
            val tables = PostgresReservationTables(type.context, type.name)
            isolated.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute("DROP TABLE ${tables.table}")
                    statement.execute(
                        """
                        CREATE TABLE ${tables.table} (
                            tenant_id text COLLATE "C" NOT NULL,
                            namespace text COLLATE "C" NOT NULL,
                            key_digest text COLLATE "C" NOT NULL,
                            aggregate_tenant_id text NOT NULL,
                            aggregate_id text NOT NULL,
                            expires_at bigint,
                            holds jsonb NOT NULL DEFAULT '[]',
                            version integer NOT NULL DEFAULT 0,
                            PRIMARY KEY (tenant_id, namespace, key_digest)
                        )
                        """.trimIndent(),
                    )
                    statement.execute(
                        "INSERT INTO ${tables.table} VALUES " +
                            "('t', 'ns', '${scope.digestOf("alice")}', 't', 'u-1', NULL, '[]', 1)",
                    )
                }
            }
            Ddl.entries.forEach { ddl ->
                val store = PostgresReservationStore(isolated, ddl = ddl)
                listOf<suspend () -> Any?>(
                    { store.read(scope, scope.digestOf("alice")) },
                    { store.replace(scope, scope.digestOf("alice"), null, "row") },
                    { store.replace(scope, scope.digestOf("alice"), "row", "other") },
                    { store.replace(scope, scope.digestOf("alice"), "row", null) },
                ).forEach { call ->
                    assertThrownBy<IllegalStateException> { runBlocking { call() } }
                        .hasMessageContaining(tables.name)
                        .hasMessageNotContaining("alice").hasMessageNotContaining(scope.digestOf("alice"))
                }
            }
        }
    }
}
