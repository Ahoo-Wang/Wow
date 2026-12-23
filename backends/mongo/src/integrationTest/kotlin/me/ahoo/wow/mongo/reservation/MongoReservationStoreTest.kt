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

package me.ahoo.wow.mongo.reservation

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.Reservation
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.reservation.ReserveOutcome
import me.ahoo.wow.tck.reservation.ReservationStoreSpec
import org.bson.Document
import org.junit.jupiter.api.Test
import java.time.Clock

class MongoReservationStoreTest : ReservationStoreSpec() {
    override fun createStore(clock: Clock): ReservationStore = store(clock)

    private fun store(clock: Clock = this.clock) =
        MongoReservationStore(MongoLogFixture.client, MongoLogFixture.DATABASE, clock = clock)

    @Test
    fun `a type's collection is created on its first use, once`(): Unit = runBlocking {
        val type = AggregateType("reservation_first", "user")
        val scope = ReservationScope(type, "t", "names")
        store().reserve(
            scope,
            scope.digestOf("k"),
            type.ref("t", "u-1"),
            ReservationAttempt.of("h", "r-h", 1),
            TTL
        ).assert().isNotNull()
        store().find(scope, scope.digestOf("k"))?.owner.assert().isEqualTo(type.ref("t", "u-1"))
        // Every operation finds a reservation by its key: no index but the _id's (and the shard key's when sharded).
        MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            .getCollection(MongoNames.of("wow_reservation", type.context, type.name))
            .listIndexes().map { it.getString("name") }.toList()
            .assert().containsExactlyInAnyOrderElementsOf(listOf("_id_") + MongoLogFixture.shardIndexes)
    }

    @Test
    fun `a collection without a format record, or of another format, is refused`() {
        val unrecorded = AggregateType("reservation_unrecorded", "user")
        MongoLogFixture.createUnrecorded(MongoNames.of("wow_reservation", unrecorded.context, unrecorded.name))
        assertThrownBy<IllegalStateException> {
            runBlocking { store().find(names(unrecorded), names(unrecorded).digestOf("k")) }
        }
        val newer = AggregateType("reservation_newer", "user")
        runBlocking { store().find(names(newer), names(newer).digestOf("k")) }
        MongoLogFixture.bumpFormat(MongoNames.of("wow_reservation", newer.context, newer.name))
        assertThrownBy<IllegalStateException> {
            runBlocking { store().find(names(newer), names(newer).digestOf("k")) }
        }
    }

    @Test
    fun `reservations that hold their keys as text, as a release candidate wrote them, are refused`(): Unit =
        runBlocking {
            val type = AggregateType("reservation_text", "user")
            val scope = names(type)
            // This version's own reservation is no such one, to a store that opens the collection after it.
            store().confirm(scope, scope.digestOf("bob"), type.ref("t", "u-2"), 1)
            store().find(scope, scope.digestOf("bob"))?.owner.assert().isEqualTo(type.ref("t", "u-2"))

            val name = MongoNames.of("wow_reservation", type.context, type.name)
            val collection = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE).getCollection(name)
            collection.deleteMany(Document())
            collection.insertOne(
                Document("_id", Document("t", "t").append("n", "names").append("k", "alice"))
                    .append("tenant_id", "t").append("key", "alice")
                    .append("aggregate", Document("tenant_id", "t").append("id", "u-1"))
                    .append("expires_at", null).append("holds", emptyList<Document>()).append("version", 1),
            )
            Ddl.entries.forEach { ddl ->
                val store = MongoReservationStore(MongoLogFixture.client, MongoLogFixture.DATABASE, ddl = ddl)
                assertThrownBy<IllegalStateException> {
                    runBlocking {
                        store.reserve(scope, scope.digestOf("alice"), type.ref("t", "u-2"), ATTEMPT, TTL)
                    }
                }.hasMessageContaining(name).hasMessageContaining("start from an empty database")
                    .hasMessageNotContaining("alice")
            }
            collection.countDocuments().assert().isEqualTo(1)
        }

    @Test
    fun `an owner, a key and a hold that look like field paths are stored as they are`(): Unit = runBlocking {
        val store = store()
        val type = AggregateType("ctx", "\$aggregate")
        val scope = ReservationScope(type, "\$tenant", "field-path-" + System.nanoTime())
        val owner = type.ref("\$tenant.x", "\$id")
        suspend fun reserved(hold: String): Reservation {
            val outcome = store.reserve(
                scope,
                scope.digestOf("\$key"),
                owner,
                ReservationAttempt.of(hold, "\$request.$hold", 1),
                TTL
            )
            return (outcome as ReserveOutcome.Reserved).reservation
        }
        reserved("\$hold").owner.assert().isEqualTo(owner)
        reserved("\$hold.2").holds.map { it.attempt.id to it.attempt.requestId }
            .assert().containsExactly("\$hold" to "\$request.\$hold", "\$hold.2" to "\$request.\$hold.2")
        store.abandon(
            scope,
            scope.digestOf("\$key"),
            owner,
            ReservationAttempt.of("\$hold", "\$request.\$hold", 1)
        ).assert().isTrue()
        store.confirm(scope, scope.digestOf("\$key"), owner, 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
        reserved("\$hold").confirmed.assert().isEqualTo(true)
        store.find(scope, scope.digestOf("\$key"))?.owner.assert().isEqualTo(owner)
    }

    private fun names(type: AggregateType) = ReservationScope(type, "t", "names")

    private companion object {
        val ATTEMPT = ReservationAttempt.of("h", "r-h", 1)
    }
}
