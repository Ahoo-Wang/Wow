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
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.reservation.ReserveOutcome
import me.ahoo.wow.tck.reservation.ReservationHoldsSpec
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.UUID

class PostgresReservationHoldsTest : ReservationHoldsSpec() {
    override fun createStore(clock: Clock): ReservationStore =
        PostgresReservationStore(PostgresFixture.dataSource, clock = clock).also { it.createSchema() }

    @Test
    fun `takeOver succeeds when holds carry unknown fields and same-owner renewal preserves them`(): Unit = runBlocking {
        val store = createStore(clock)
        val namespace = "later-fields-" + UUID.randomUUID()
        val scope = ReservationScope.of(USER, "tenant-a", namespace)
        val user1 = USER.ref("tenant-a", "u-1")
        val user2 = USER.ref("tenant-a", "u-2")
        val h1 = ReservationAttempt.of("h-1", "r-1", 1)
        val h2 = ReservationAttempt.of("h-2", "r-2", 2)
        val h3 = ReservationAttempt.of("h-3", "r-3", 3)
        val tables = PostgresReservationTables(USER.context, USER.name)

        store.reserve(scope, scope.digestOf("alice"), user1, h1, TTL)
        store.reserve(scope, scope.digestOf("alice"), user1, h2, TTL)
        // Simulate a 10.1 node writing an extra field into each hold object.
        PostgresFixture.dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                UPDATE ${tables.table}
                SET holds = (
                    SELECT jsonb_agg(h || '{"node":"n-10.1"}'::jsonb ORDER BY o)
                    FROM jsonb_array_elements(holds) WITH ORDINALITY AS e(h, o)
                )
                WHERE tenant_id = ? AND namespace = ? AND key_digest = ?
                """.trimIndent(),
            ).use { update ->
                update.setString(1, scope.tenantId)
                update.setString(2, scope.namespace)
                update.setString(3, scope.digestOf("alice"))
                update.executeUpdate().assert().isEqualTo(1)
            }
        }

        clock.advance(TTL)
        val expired = (store.reserve(scope, scope.digestOf("alice"), user2, h3, TTL) as ReserveOutcome.Expired).by

        // Same-owner renewal of an existing hold succeeds and preserves unknown fields on every hold.
        val renewed = store.takeOver(scope, scope.digestOf("alice"), user1, h1, TTL, expired)
        renewed.assert().isNotNull()
        checkNotNull(renewed).holds.map { it.attempt }.assert().containsExactly(h1, h2)
        fun storedHolds(): List<Map<String, Any?>> = PostgresFixture.dataSource.connection.use { connection ->
            connection.prepareStatement(
                "SELECT holds::text FROM ${tables.table} WHERE tenant_id = ? AND namespace = ? AND key_digest = ?",
            ).use { query ->
                query.setString(1, scope.tenantId)
                query.setString(2, scope.namespace)
                query.setString(3, scope.digestOf("alice"))
                query.executeQuery().use { rows ->
                    rows.next().assert().isTrue()
                    val tree = WowJson.mapper.readTree(rows.getString(1))
                    (0 until tree.size()).map { idx ->
                        val node = tree.get(idx)
                        mapOf("attempt" to node.get("attempt").asString(), "node" to node.get("node")?.asString())
                    }
                }
            }
        }
        storedHolds().assert().containsExactly(
            mapOf("attempt" to "h-1", "node" to "n-10.1"),
            mapOf("attempt" to "h-2", "node" to "n-10.1"),
        )

        // Same-owner renewal adding a new hold also succeeds and preserves existing holds' unknown fields.
        clock.advance(TTL)
        val expiredAgain = (store.reserve(scope, scope.digestOf("alice"), user2, h3, TTL) as ReserveOutcome.Expired).by
        val appended = store.takeOver(scope, scope.digestOf("alice"), user1, h3, TTL, expiredAgain)
        appended.assert().isNotNull()
        storedHolds().assert().containsExactly(
            mapOf("attempt" to "h-1", "node" to "n-10.1"),
            mapOf("attempt" to "h-2", "node" to "n-10.1"),
            mapOf("attempt" to "h-3", "node" to null),
        )

        // Cross-owner takeover succeeds even when stored holds carry unknown fields.
        clock.advance(TTL)
        val expiredThird = (store.reserve(scope, scope.digestOf("alice"), user2, h3, TTL) as ReserveOutcome.Expired).by
        val taken = store.takeOver(scope, scope.digestOf("alice"), user2, h3, TTL, expiredThird)
        taken.assert().isNotNull()
        checkNotNull(taken).owner.assert().isEqualTo(user2)
        taken.holds.map { it.attempt }.assert().containsExactly(h3)
    }
}
