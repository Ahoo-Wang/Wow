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
import com.mongodb.client.result.DeleteResult
import com.mongodb.client.result.UpdateResult
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.mongo.MongoSharding
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.Reservation
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationHold
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.reservation.ReserveOutcome
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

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
        val formats: MongoCollection<Document> = mockk {
            val empty: FindIterable<Document> = mockk { every { first() } returns null }
            every { find(any<Bson>()) } returns empty
        }
        val database: MongoDatabase = mockk(relaxed = true) {
            every { withCodecRegistry(any()) } answers { self as MongoDatabase }
            every { withWriteConcern(any()) } answers { self as MongoDatabase }
            every { withReadPreference(any()) } answers { self as MongoDatabase }
            every { withTimeout(any(), any()) } answers { self as MongoDatabase }
            every { getCollection(any()) } returns collection
            every { getCollection(MongoFormat.COLLECTION) } returns formats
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
            runBlocking { store(collection).reserve(scope, "k", owner, ATTEMPT, 30.seconds) }
        }.hasMessageContaining("Reserving a key in $scope for $owner kept racing other writers.")
        verify(exactly = 8) {
            collection.findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>())
        }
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

            store(collection).reserve(scope, "k", owner, ATTEMPT, 30.seconds)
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

        val outcome = store(collection).reserve(scope, "k", owner, ATTEMPT, 30.seconds)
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

            val held = store(collection).reserve(scope, "k", owner, ATTEMPT, 30.seconds)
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
                "k",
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
            store(crossCollection).takeOver(scope, "k", owner, ATTEMPT, 30.seconds, expired)!!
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
            store(sameCollection).takeOver(scope, "k", other, ATTEMPT, 30.seconds, expired)!!
                .owner.assert().isEqualTo(other)
            val sameSet = samePipeline.captured.single().get("\$set", Document::class.java)
            // Same-owner renewal does not rewrite aggregate and preserves extra fields on holds via $mergeObjects.
            sameSet.containsKey("aggregate").assert().isFalse()
            sameSet.get("holds", Document::class.java).toJson().assert().contains("\$mergeObjects", "\$concatArrays")
        }

    @Test
    fun `confirm recognizes already-confirmed owner without upsert write or DuplicateKeyError`(): Unit = runBlocking {
        val options = slot<FindOneAndUpdateOptions>()
        val alreadyConfirmed = document(owner.id, expiresAt = null, holds = emptyList()).append("version", 3)
        val collection: MongoCollection<Document> = mockk {
            every {
                findOneAndUpdate(any<Bson>(), any<List<Document>>(), capture(options))
            } returns null
            val found: FindIterable<Document> = mockk { every { first() } returns alreadyConfirmed }
            every { find(any<Bson>()) } returns found
        }

        val store = store(collection)
        store.confirm(scope, "k", owner, 2).assert().isEqualTo(ConfirmOutcome.Confirmed)
        options.captured.isUpsert.assert().isFalse()
        verify(exactly = 1) {
            collection.findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>())
        }
        verify(exactly = 1) { collection.find(any<Bson>()) }
    }

    @Test
    fun `confirm inserts absent reservation via upsert only after find sees no holder`(): Unit = runBlocking {
        val upserts = mutableListOf<Boolean>()
        val confirmedDoc = document(owner.id, expiresAt = null, holds = emptyList()).append("version", 1)
        val collection: MongoCollection<Document> = mockk {
            every {
                findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>())
            } answers {
                val upsert = thirdArg<FindOneAndUpdateOptions>().isUpsert
                upserts += upsert
                if (upsert) confirmedDoc else null
            }
            val absent: FindIterable<Document> = mockk { every { first() } returns null }
            every { find(any<Bson>()) } returns absent
        }

        store(collection).confirm(scope, "k", owner, 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
        upserts.assert().containsExactly(false, true)
    }

    @Test
    fun `concurrent confirms for the same owner and version coalesce into one MongoDB call`(): Unit = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val confirmedDoc = document(owner.id, expiresAt = null, holds = emptyList()).append("version", 1)
        val collection: MongoCollection<Document> = mockk {
            every {
                findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>())
            } answers {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS).assert().isTrue()
                confirmedDoc
            }
        }
        val store = MongoReservationStore(
            mockClient(collection),
            DATABASE,
            clock = Clock.fixed(Instant.ofEpochMilli(NOW), ZoneId.of("UTC")),
            dispatcher = Dispatchers.IO,
            ddl = Ddl.NONE,
            sharding = MongoSharding.NONE,
        )

        val outcomes = coroutineScope {
            val first = async(Dispatchers.Default) { store.confirm(scope, "k", owner, 1) }
            entered.await(5, TimeUnit.SECONDS).assert().isTrue()
            val second = async(Dispatchers.Default) { store.confirm(scope, "k", owner, 1) }
            // Wait until second is suspended awaiting the shared in-flight deferred, then release the leader.
            Thread.sleep(30)
            release.countDown()
            awaitAll(first, second)
        }
        outcomes.assert().containsExactly(ConfirmOutcome.Confirmed, ConfirmOutcome.Confirmed)
        verify(exactly = 1) {
            collection.findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>())
        }
    }

    @Test
    fun `settled confirm and release skip redundant round trips and invalidate on mutation or TTL`(): Unit = runBlocking {
        val time = TestTimeSource()
        val confirmedDoc = document(owner.id, expiresAt = null, holds = emptyList()).append("version", 2)
        val collection: MongoCollection<Document> = mockk {
            every {
                findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>())
            } returns confirmedDoc
            every { updateOne(any<Bson>(), any<List<Document>>()) } returns UpdateResult.acknowledged(1L, 1L, null)
            every { deleteOne(any<Bson>()) } returns DeleteResult.acknowledged(1L)
        }
        val store = store(collection).also { it.timeSource = time }

        // First confirm hits MongoDB; second confirm for same or lower version hits settled cache (0 extra calls).
        store.confirm(scope, "k", owner, 2).assert().isEqualTo(ConfirmOutcome.Confirmed)
        store.confirm(scope, "k", owner, 2).assert().isEqualTo(ConfirmOutcome.Confirmed)
        store.confirm(scope, "k", owner, 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
        verify(exactly = 1) {
            collection.findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>())
        }

        // Release hits MongoDB; redundant release for same version returns false from settled cache (0 extra calls).
        store.release(scope, "k", owner, 2).assert().isTrue()
        store.release(scope, "k", owner, 2).assert().isFalse()
        verify(exactly = 1) { collection.updateOne(any<Bson>(), any<List<Document>>()) }

        // ANY_VERSION bypasses settled cache.
        store.release(scope, "k", owner, ReservationStore.ANY_VERSION).assert().isTrue()
        verify(exactly = 2) { collection.updateOne(any<Bson>(), any<List<Document>>()) }

        // After TTL expiry (10s), confirm hits MongoDB again.
        store.confirm(scope, "k", owner, 2).assert().isEqualTo(ConfirmOutcome.Confirmed)
        time += 11.seconds
        store.confirm(scope, "k", owner, 2).assert().isEqualTo(ConfirmOutcome.Confirmed)
        verify(exactly = 3) {
            collection.findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>())
        }
    }

    @Test
    fun `cancelling the leader of a coalesced confirm does not cancel an active waiter`(): Unit = runBlocking {
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val confirmedDoc = document(owner.id, expiresAt = null, holds = emptyList()).append("version", 1)
        val collection: MongoCollection<Document> = mockk {
            every {
                findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>())
            } answers {
                val n = calls.incrementAndGet()
                if (n == 1) {
                    entered.countDown()
                    proceed.await(5, TimeUnit.SECONDS).assert().isTrue()
                    throw CancellationException("leader cancelled on handover")
                }
                confirmedDoc
            }
        }
        val store = MongoReservationStore(
            mockClient(collection),
            DATABASE,
            clock = Clock.fixed(Instant.ofEpochMilli(NOW), ZoneId.of("UTC")),
            dispatcher = Dispatchers.IO,
            ddl = Ddl.NONE,
            sharding = MongoSharding.NONE,
        )

        val waiterOutcome = coroutineScope {
            val leader = async(Dispatchers.Default) { store.confirm(scope, "k", owner, 1) }
            entered.await(5, TimeUnit.SECONDS).assert().isTrue()
            val waiter = async(Dispatchers.Default) {
                withContext(NonCancellable) { store.confirm(scope, "k", owner, 1) }
            }
            Thread.sleep(30)
            proceed.countDown()
            runCatching { leader.await() }
            waiter.await()
        }
        waiterOutcome.assert().isEqualTo(ConfirmOutcome.Confirmed)
        calls.get().assert().isEqualTo(2)
    }

    @Test
    fun `concurrent reserve during in-flight confirm prevents stale settled cache entry`(): Unit = runBlocking {
        val confirmEntered = CountDownLatch(1)
        val reserveDone = CountDownLatch(1)
        val confirmedDoc = document(owner.id, expiresAt = null, holds = emptyList()).append("version", 1)
        val reservedDoc = document(owner.id, expiresAt = NOW + 30_000L, holds = listOf("hold-2"))
        val confirmCalls = java.util.concurrent.atomic.AtomicInteger()
        val collection: MongoCollection<Document> = mockk {
            every {
                findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>())
            } answers {
                val upsert = thirdArg<FindOneAndUpdateOptions>().isUpsert
                if (upsert) {
                    reservedDoc
                } else {
                    if (confirmCalls.incrementAndGet() == 1) {
                        confirmEntered.countDown()
                        reserveDone.await(5, TimeUnit.SECONDS).assert().isTrue()
                    }
                    confirmedDoc
                }
            }
        }
        val store = MongoReservationStore(
            mockClient(collection),
            DATABASE,
            clock = Clock.fixed(Instant.ofEpochMilli(NOW), ZoneId.of("UTC")),
            dispatcher = Dispatchers.IO,
            ddl = Ddl.NONE,
            sharding = MongoSharding.NONE,
        )

        coroutineScope {
            val confirming = async(Dispatchers.Default) { store.confirm(scope, "k", owner, 1) }
            confirmEntered.await(5, TimeUnit.SECONDS).assert().isTrue()
            // Concurrent reserve mutates the key while confirm(v1) is in flight.
            store.reserve(scope, "k", owner, ReservationAttempt.of("hold-2", "r-2", 1), 30.seconds)
                .assert().isInstanceOf(ReserveOutcome.Reserved::class.java)
            reserveDone.countDown()
            confirming.await().assert().isEqualTo(ConfirmOutcome.Confirmed)
        }
        // Because reserve mutated the key while confirm was in flight, settled cache must NOT hide the next confirm!
        store.confirm(scope, "k", owner, 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
        confirmCalls.get().assert().isEqualTo(2)
    }

    @Test
    fun `contention retries invoke bounded jittered backoff between attempts`() {
        val collection: MongoCollection<Document> = mockk {
            every { findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>()) } returns null
            val noHolder: FindIterable<Document> = mockk { every { first() } returns null }
            every { find(any<Bson>()) } returns noHolder
        }
        val retries = CopyOnWriteArrayList<Int>()
        val store = store(collection).also {
            it.retryBackoff = { retry -> retries += retry }
        }
        assertThrownBy<IllegalStateException> {
            runBlocking { store.reserve(scope, "k", owner, ATTEMPT, 30.seconds) }
        }
        retries.toList().assert().containsExactly(1, 2, 3, 4, 5, 6, 7)
    }

    private fun mockClient(collection: MongoCollection<Document>): MongoClient {
        val formats: MongoCollection<Document> = mockk {
            val empty: FindIterable<Document> = mockk { every { first() } returns null }
            every { find(any<Bson>()) } returns empty
        }
        val database: MongoDatabase = mockk(relaxed = true) {
            every { withCodecRegistry(any()) } answers { self as MongoDatabase }
            every { withWriteConcern(any()) } answers { self as MongoDatabase }
            every { withReadPreference(any()) } answers { self as MongoDatabase }
            every { withTimeout(any(), any()) } answers { self as MongoDatabase }
            every { getCollection(any()) } returns collection
            every { getCollection(MongoFormat.COLLECTION) } returns formats
        }
        return mockk {
            every { getDatabase(DATABASE) } returns database
        }
    }

    private companion object {
        val ATTEMPT = ReservationAttempt.of("hold-1", "r-hold-1", 1)
        const val DATABASE = "wow"
        const val TENANT = "tenant"
        const val NOW = 10_000L
    }
}
