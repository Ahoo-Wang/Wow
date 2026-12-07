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

import com.mongodb.client.FindIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.FindOneAndUpdateOptions
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoSharding
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.reservation.ReservationScope
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import kotlin.time.Duration.Companion.seconds

/**
 * [MongoReservationStore.reserve] returns `null` only when another owner's live reservation holds the key; losing
 * every attempt to concurrent writers while no live holder is ever seen fails the call instead of answering `null`
 * (#7926).
 */
class MongoReservationRaceTest {
    private val order = AggregateType("shop", "order")
    private val scope = ReservationScope.of(order, TENANT, "user.name")
    private val owner = order.ref(TENANT, "o-1")
    private val other = order.ref(TENANT, "o-2")

    private fun store(collection: MongoCollection<Document>): MongoReservationStore {
        val database: MongoDatabase = mockk(relaxed = true) {
            every { withWriteConcern(any()) } answers { self as MongoDatabase }
            every { withReadPreference(any()) } answers { self as MongoDatabase }
            every { withTimeout(any(), any()) } answers { self as MongoDatabase }
            every { getCollection(any()) } returns collection
        }
        val client: MongoClient = mockk {
            every { getDatabase(DATABASE) } returns database
        }
        return MongoReservationStore(
            client,
            DATABASE,
            clock = Clock.fixed(Instant.ofEpochMilli(NOW), ZoneId.of("UTC")),
            dispatcher = Dispatchers.Unconfined,
            ddl = Ddl.NONE,
            sharding = MongoSharding.NONE,
        )
    }

    private fun document(
        ownerId: String,
        expiresAt: Long?,
        holds: List<String> = if (expiresAt == null) emptyList() else listOf("h"),
    ): Document =
        Document("aggregate", Document("tenant_id", TENANT).append("id", ownerId))
            .append("expires_at", expiresAt)
            .append("holds", holds)
            .apply { if (expiresAt == null) append("version", 1) }

    @Test
    fun `losing every attempt while reads find no holder throws instead of answering held`() {
        val collection: MongoCollection<Document> = mockk {
            every { findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>()) } returns null
            val noHolder: FindIterable<Document> = mockk { every { first() } returns null }
            every { find(any<Bson>()) } returns noHolder
        }

        assertThrownBy<IllegalStateException> {
            runBlocking { store(collection).reserve(scope, "k", owner, "hold-1", 30.seconds) }
        }.hasMessageContaining("Reserving k in $scope for $owner kept racing other writers.")
        verify(exactly = 8) {
            collection.findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>())
        }
    }

    @Test
    fun `another owner's live pending or confirmed reservation still returns null at once`(): Unit = runBlocking {
        listOf(NOW + 10_000L, null).forEach { expiresAt ->
            val collection: MongoCollection<Document> = mockk {
                every {
                    findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>())
                } returns null
                val held: FindIterable<Document> = mockk {
                    every { first() } returns document(other.id, expiresAt)
                }
                every { find(any<Bson>()) } returns held
            }

            store(collection).reserve(scope, "k", owner, "hold-1", 30.seconds).assert().isNull()
            verify(exactly = 1) {
                collection.findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>())
            }
        }
    }

    @Test
    fun `an expired or same-owner reservation seen after a lost race is retried and taken`(): Unit = runBlocking {
        val won = document(owner.id, NOW + 30_000L, listOf("hold-1"))
        listOf(
            document(other.id, NOW - 1L),
            document(owner.id, NOW + 10_000L),
        ).forEach { seen ->
            val collection: MongoCollection<Document> = mockk {
                every {
                    findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>())
                } returnsMany listOf(null, won)
                val read: FindIterable<Document> = mockk { every { first() } returns seen }
                every { find(any<Bson>()) } returns read
            }

            val held = store(collection).reserve(scope, "k", owner, "hold-1", 30.seconds)
            held.assert().isNotNull()
            held!!.owner.assert().isEqualTo(owner)
            verify(exactly = 2) {
                collection.findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>())
            }
        }
    }

    private companion object {
        const val DATABASE = "wow"
        const val TENANT = "tenant"
        const val NOW = 10_000L
    }
}
