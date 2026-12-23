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

import com.mongodb.client.model.Filters
import com.mongodb.client.model.Updates
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.reservation.ReserveOutcome
import me.ahoo.wow.tck.reservation.ReservationHoldsSpec
import org.bson.Document
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.UUID

class MongoReservationHoldsTest : ReservationHoldsSpec() {
    override fun createStore(clock: Clock): ReservationStore =
        MongoReservationStore(MongoLogFixture.client, MongoLogFixture.DATABASE, clock = clock)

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

        store.reserve(scope, scope.digestOf("alice"), user1, h1, TTL)
        store.reserve(scope, scope.digestOf("alice"), user1, h2, TTL)

        val collection = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            .getCollection(MongoNames.of("wow_reservation", USER.context, USER.name))
        val idFilter = Filters.eq(
            "_id",
            Document("t", scope.tenantId).append("n", scope.namespace).append("k", scope.digestOf("alice"))
        )
        // Simulate a 10.1 node writing extra fields into holds[*] (and aggregate), with non-default field order.
        val original = collection.find(idFilter).first()!!
        val originalHolds = original.getList("holds", Document::class.java)
        val extendedHolds = originalHolds.map { hold ->
            Document("node", "n-10.1")
                .append("expires_at", hold.getLong("expires_at"))
                .append("version", hold.getInteger("version"))
                .append("request_id", hold.getString("request_id"))
                .append("attempt", hold.getString("attempt"))
        }
        collection.updateOne(
            idFilter,
            Updates.combine(
                Updates.set("holds", extendedHolds),
                Updates.set("aggregate.extra", "v10.1"),
            ),
        ).modifiedCount.assert().isEqualTo(1L)

        clock.advance(TTL)
        val expired = (store.reserve(scope, scope.digestOf("alice"), user2, h3, TTL) as ReserveOutcome.Expired).by

        // Same-owner renewal of an existing hold succeeds and preserves unknown fields on aggregate and every hold.
        val renewed = store.takeOver(scope, scope.digestOf("alice"), user1, h1, TTL, expired)
        renewed.assert().isNotNull()
        checkNotNull(renewed).holds.map { it.attempt }.assert().containsExactly(h1, h2)
        val afterRenew = collection.find(idFilter).first()!!
        afterRenew.get("aggregate", Document::class.java).getString("extra").assert().isEqualTo("v10.1")
        afterRenew.getList("holds", Document::class.java).map { it.getString("attempt") to it.getString("node") }
            .assert().containsExactly("h-1" to "n-10.1", "h-2" to "n-10.1")

        // Same-owner renewal adding a new hold also preserves existing holds' unknown fields.
        clock.advance(TTL)
        val expiredAgain = (store.reserve(scope, scope.digestOf("alice"), user2, h3, TTL) as ReserveOutcome.Expired).by
        store.takeOver(scope, scope.digestOf("alice"), user1, h3, TTL, expiredAgain).assert().isNotNull()
        val afterAppend = collection.find(idFilter).first()!!
        afterAppend.get("aggregate", Document::class.java).getString("extra").assert().isEqualTo("v10.1")
        afterAppend.getList("holds", Document::class.java).map { it.getString("attempt") to it.getString("node") }
            .assert().containsExactly("h-1" to "n-10.1", "h-2" to "n-10.1", "h-3" to null)

        // Cross-owner takeover succeeds even when stored holds carry unknown fields.
        clock.advance(TTL)
        val expiredThird = (store.reserve(scope, scope.digestOf("alice"), user2, h3, TTL) as ReserveOutcome.Expired).by
        val taken = store.takeOver(scope, scope.digestOf("alice"), user2, h3, TTL, expiredThird)
        taken.assert().isNotNull()
        checkNotNull(taken).owner.assert().isEqualTo(user2)
        taken.holds.map { it.attempt }.assert().containsExactly(h3)
    }
}
