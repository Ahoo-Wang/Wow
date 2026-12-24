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

import com.mongodb.MongoNamespace
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.FindOneAndUpdateOptions
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.mongo.MongoSharding
import me.ahoo.wow.mongo.recordedFormats
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.reservation.Reservation
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationHold
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReserveOutcome
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import kotlin.time.Duration.Companion.seconds

/**
 * [MongoReservationStore.reserve] answers another owner's reservation only when it read one holding the key: live,
 * [ReserveOutcome.Held]; expired, [ReserveOutcome.Expired], never taken (#8436). Losing every attempt to concurrent
 * writers while no holder of another owner is ever seen fails the call instead of answering held (#7926).
 */
class MongoReservationRaceTest {
    private val order = AggregateType("shop", "order")
    private val scope = ReservationScope.of(order, TENANT, "user.name")
    private val owner = order.ref(TENANT, "o-1")
    private val other = order.ref(TENANT, "o-2")

    private fun store(collection: MongoCollection<Document>): MongoReservationStore {
        // The oldest reservation, which the store reads as it opens the collection: there is none.
        every { collection.find() } returns mockk {
            every { sort(any()) } returns mockk { every { first() } returns null }
        }
        every { collection.namespace } returns MongoNamespace(DATABASE, COLLECTION)
        val database: MongoDatabase = mockk(relaxed = true) {
            every { withCodecRegistry(any()) } answers { self as MongoDatabase }
            every { withWriteConcern(any()) } answers { self as MongoDatabase }
            every { withReadPreference(any()) } answers { self as MongoDatabase }
            every { withTimeout(any(), any()) } answers { self as MongoDatabase }
            every { getCollection(any()) } returns collection
            every { getCollection(MongoFormat.COLLECTION) } returns recordedFormats(COLLECTION)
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
            .append("holds", holds.map { hold(it, expiresAt ?: NOW) })
            .apply { if (expiresAt == null) append("version", 1) }

    /** An attempt [id]'s hold as the store keeps it. */
    private fun hold(id: String, expiresAt: Long): Document =
        Document("attempt", id).append("request_id", "r-$id").append("version", 1).append("expires_at", expiresAt)

    @Test
    fun `losing every attempt while reads find no holder throws instead of answering held`() {
        val collection: MongoCollection<Document> = mockk {
            every { findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>()) } returns null
            val noHolder: FindIterable<Document> = mockk { every { first() } returns null }
            every { find(any<Bson>()) } returns noHolder
        }

        assertThrownBy<IllegalStateException> {
            runBlocking { store(collection).reserve(scope, scope.digestOf("k"), owner, ATTEMPT, 30.seconds) }
        }.hasMessageContaining("Reserving a key in $scope for $owner kept racing other writers.")
        verify(exactly = 8) {
            collection.findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>())
        }
    }

    @Test
    fun `a confirm that loses every attempt fails, telling the scope and the owner but not the key`() {
        val collection: MongoCollection<Document> = mockk {
            every { findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>()) } returns null
            val noHolder: FindIterable<Document> = mockk { every { first() } returns null }
            every { find(any<Bson>()) } returns noHolder
        }
        val digest = scope.digestOf("k")

        assertThrownBy<IllegalStateException> {
            runBlocking { store(collection).confirm(scope, digest, owner, 1) }
        }.hasMessage("Confirming a key in $scope for $owner kept racing other writers.")
            .hasMessageNotContaining(digest)
    }

    @Test
    fun `another owner's live pending or confirmed reservation is answered held at once`(): Unit = runBlocking {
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

            store(collection).reserve(scope, scope.digestOf("k"), owner, ATTEMPT, 30.seconds)
                .assert().isInstanceOf(ReserveOutcome.Held::class.java)
            verify(exactly = 1) {
                collection.findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>())
            }
        }
    }

    @Test
    fun `another owner's expired pending reservation is answered expired, never taken`(): Unit = runBlocking {
        val collection: MongoCollection<Document> = mockk {
            every {
                findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>())
            } returns null
            val held: FindIterable<Document> = mockk { every { first() } returns document(other.id, NOW - 1L) }
            every { find(any<Bson>()) } returns held
        }

        val outcome = store(collection).reserve(scope, scope.digestOf("k"), owner, ATTEMPT, 30.seconds)
        (outcome as ReserveOutcome.Expired).by.owner.assert().isEqualTo(other)
        verify(exactly = 1) {
            collection.findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>())
        }
    }

    @Test
    fun `a same-owner reservation seen after a lost race is retried and taken`(): Unit = runBlocking {
        val won = document(owner.id, NOW + 30_000L, listOf("hold-1"))
        listOf(document(owner.id, NOW + 10_000L)).forEach { seen ->
            val collection: MongoCollection<Document> = mockk {
                every {
                    findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>())
                } returnsMany listOf(null, won)
                val read: FindIterable<Document> = mockk { every { first() } returns seen }
                every { find(any<Bson>()) } returns read
            }

            val held = store(collection).reserve(scope, scope.digestOf("k"), owner, ATTEMPT, 30.seconds)
            (held as ReserveOutcome.Reserved).reservation.owner.assert().isEqualTo(owner)
            verify(exactly = 2) {
                collection.findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>())
            }
        }
    }

    @Test
    fun `takeOver matches holds by four-field projection and preserves unknown fields on same-owner renewal`(): Unit =
        runBlocking {
            val expired = Reservation.of(
                scope,
                scope.digestOf("k"),
                other,
                NOW - 1L,
                listOf(ReservationHold.of(ATTEMPT, NOW - 1L)),
            )
            val crossFilter = slot<Bson>()
            val crossPipeline = slot<List<Document>>()
            val crossCollection: MongoCollection<Document> = mockk {
                every {
                    findOneAndUpdate(capture(crossFilter), capture(crossPipeline), any<FindOneAndUpdateOptions>())
                } returns document(owner.id, NOW + 30_000L, listOf("hold-1"))
            }
            store(crossCollection).takeOver(scope, scope.digestOf("k"), owner, ATTEMPT, 30.seconds, expired)!!
                .owner.assert().isEqualTo(owner)
            val crossFilterJson = crossFilter.captured.toBsonDocument().toJson()
            crossFilterJson.assert().contains(
                "\$expr",
                "\$map",
                "\"attempt\"",
                "\"request_id\"",
                "\"version\"",
                "\"expires_at\""
            )
            crossFilterJson.assert().doesNotContain("\"holds\": [")
            val crossSet = crossPipeline.captured.single().get("\$set", Document::class.java)
            crossSet.containsKey("aggregate").assert().isTrue()

            val sameFilter = slot<Bson>()
            val samePipeline = slot<List<Document>>()
            val sameCollection: MongoCollection<Document> = mockk {
                every {
                    findOneAndUpdate(capture(sameFilter), capture(samePipeline), any<FindOneAndUpdateOptions>())
                } returns document(other.id, NOW + 30_000L, listOf("hold-1"))
            }
            store(sameCollection).takeOver(scope, scope.digestOf("k"), other, ATTEMPT, 30.seconds, expired)!!
                .owner.assert().isEqualTo(other)
            val sameSet = samePipeline.captured.single().get("\$set", Document::class.java)
            // Same-owner renewal does not rewrite aggregate and preserves extra fields on holds via $mergeObjects.
            sameSet.containsKey("aggregate").assert().isFalse()
            sameSet.get("holds", Document::class.java).toJson().assert().contains("\$mergeObjects", "\$concatArrays")
        }

    private companion object {
        val ATTEMPT = ReservationAttempt.of("hold-1", "r-hold-1", 1)
        const val DATABASE = "wow"
        const val COLLECTION = "wow_reservation__shop__order"
        const val TENANT = "tenant"
        const val NOW = 10_000L
    }
}
