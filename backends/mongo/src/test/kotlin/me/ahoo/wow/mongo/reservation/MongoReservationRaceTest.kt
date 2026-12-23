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
        store.confirm(scope, scope.digestOf("k"), owner, 2).assert().isEqualTo(ConfirmOutcome.Confirmed)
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

        store(collection).confirm(scope, scope.digestOf("k"), owner, 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
        upserts.assert().containsExactly(false, true)
    }

    @Test
    fun `concurrent confirms for the same owner and version coalesce into one MongoDB call`(): Unit = runBlocking {
        val entered = CountDownLatch(1)
        val joined = CountDownLatch(1)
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
        ).also { it.coalescer.onCoalesced = { joined.countDown() } }

        val digest = scope.digestOf("k")
        val outcomes = coroutineScope {
            val first = async(Dispatchers.Default) { store.confirm(scope, digest, owner, 1) }
            entered.await(5, TimeUnit.SECONDS).assert().isTrue()
            val second = async(Dispatchers.Default) { store.confirm(scope, digest, owner, 1) }
            joined.await(5, TimeUnit.SECONDS).assert().isTrue()
            release.countDown()
            awaitAll(first, second)
        }
        outcomes.assert().containsExactly(ConfirmOutcome.Confirmed, ConfirmOutcome.Confirmed)
        verify(exactly = 1) {
            collection.findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>())
        }
    }

    @Test
    fun `sequential confirm and release always query MongoDB so cross-node changes are never hidden`(): Unit =
        runBlocking {
            val confirmedDoc = document(owner.id, expiresAt = null, holds = emptyList()).append("version", 2)
            val takenByOther = document(other.id, expiresAt = null, holds = emptyList()).append("version", 1)
            val collection: MongoCollection<Document> = mockk {
                every {
                    findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>())
                } returnsMany listOf(confirmedDoc, null)
                val otherHolder: FindIterable<Document> = mockk { every { first() } returns takenByOther }
                every { find(any<Bson>()) } returns otherHolder
                every { updateOne(any<Bson>(), any<List<Document>>()) } returns UpdateResult.acknowledged(1L, 1L, null)
                every { deleteOne(any<Bson>()) } returns DeleteResult.acknowledged(1L)
            }
            val store = store(collection)

            val digest = scope.digestOf("k")
            // First confirm succeeds; another node then releases and awards the key to `other`.
            store.confirm(scope, digest, owner, 2).assert().isEqualTo(ConfirmOutcome.Confirmed)
            // Second confirm on this node MUST query MongoDB and report Taken(other) instead of a stale local cache hit.
            val second = store.confirm(scope, digest, owner, 2)
            (second as ConfirmOutcome.Taken).by.owner.assert().isEqualTo(other)
            verify(exactly = 2) {
                collection.findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>())
            }

            // Sequential releases likewise always reach MongoDB rather than short-circuiting from process-local state.
            store.release(scope, digest, owner, 2).assert().isTrue()
            store.release(scope, digest, owner, 2).assert().isTrue()
            verify(exactly = 2) { collection.updateOne(any<Bson>(), any<List<Document>>()) }
        }

    @Test
    fun `cancelling the leader of a coalesced confirm does not cancel an active waiter`(): Unit = runBlocking {
        val entered = CountDownLatch(1)
        val joined = CountDownLatch(1)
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
        ).also { it.coalescer.onCoalesced = { joined.countDown() } }

        val digest = scope.digestOf("k")
        val waiterOutcome = coroutineScope {
            val leader = async(Dispatchers.Default) { store.confirm(scope, digest, owner, 1) }
            entered.await(5, TimeUnit.SECONDS).assert().isTrue()
            val waiter = async(Dispatchers.Default) {
                withContext(NonCancellable) { store.confirm(scope, digest, owner, 1) }
            }
            joined.await(5, TimeUnit.SECONDS).assert().isTrue()
            proceed.countDown()
            runCatching { leader.await() }
            waiter.await()
        }
        waiterOutcome.assert().isEqualTo(ConfirmOutcome.Confirmed)
        calls.get().assert().isEqualTo(2)
    }

    @Test
    fun `concurrent releases coalesce with only leader reporting true`(): Unit = runBlocking {
        val entered = CountDownLatch(1)
        val joined = CountDownLatch(1)
        val releaseGate = CountDownLatch(1)
        val collection: MongoCollection<Document> = mockk {
            every { updateOne(any<Bson>(), any<List<Document>>()) } answers {
                entered.countDown()
                releaseGate.await(5, TimeUnit.SECONDS).assert().isTrue()
                UpdateResult.acknowledged(1L, 1L, null)
            }
            every { deleteOne(any<Bson>()) } returns DeleteResult.acknowledged(1L)
        }
        val store = MongoReservationStore(
            mockClient(collection),
            DATABASE,
            clock = Clock.fixed(Instant.ofEpochMilli(NOW), ZoneId.of("UTC")),
            dispatcher = Dispatchers.IO,
            ddl = Ddl.NONE,
            sharding = MongoSharding.NONE,
        ).also { it.coalescer.onCoalesced = { joined.countDown() } }

        val digest = scope.digestOf("k")
        val outcomes = coroutineScope {
            val leader = async(Dispatchers.Default) { store.release(scope, digest, owner, 2) }
            entered.await(5, TimeUnit.SECONDS).assert().isTrue()
            val follower = async(Dispatchers.Default) { store.release(scope, digest, owner, 2) }
            joined.await(5, TimeUnit.SECONDS).assert().isTrue()
            releaseGate.countDown()
            awaitAll(leader, follower)
        }
        outcomes.assert().containsExactly(true, false)
        verify(exactly = 1) { collection.updateOne(any<Bson>(), any<List<Document>>()) }
    }

    @Test
    fun `cancelling the leader of a coalesced release does not cancel an active waiter`(): Unit = runBlocking {
        val cancelEntered = CountDownLatch(1)
        val cancelJoined = CountDownLatch(1)
        val cancelProceed = CountDownLatch(1)
        val releaseCalls = java.util.concurrent.atomic.AtomicInteger()
        val cancelCollection: MongoCollection<Document> = mockk {
            every { updateOne(any<Bson>(), any<List<Document>>()) } answers {
                if (releaseCalls.incrementAndGet() == 1) {
                    cancelEntered.countDown()
                    cancelProceed.await(5, TimeUnit.SECONDS).assert().isTrue()
                    throw CancellationException("leader cancelled")
                }
                UpdateResult.acknowledged(1L, 1L, null)
            }
            every { deleteOne(any<Bson>()) } returns DeleteResult.acknowledged(1L)
        }
        val cancelStore = MongoReservationStore(
            mockClient(cancelCollection),
            DATABASE,
            clock = Clock.fixed(Instant.ofEpochMilli(NOW), ZoneId.of("UTC")),
            dispatcher = Dispatchers.IO,
            ddl = Ddl.NONE,
            sharding = MongoSharding.NONE,
        ).also { it.coalescer.onCoalesced = { cancelJoined.countDown() } }

        val digest = scope.digestOf("k")
        val waiterReleased = coroutineScope {
            val leader = async(Dispatchers.Default) { cancelStore.release(scope, digest, owner, 2) }
            cancelEntered.await(5, TimeUnit.SECONDS).assert().isTrue()
            val waiter = async(Dispatchers.Default) {
                withContext(NonCancellable) { cancelStore.release(scope, digest, owner, 2) }
            }
            cancelJoined.await(5, TimeUnit.SECONDS).assert().isTrue()
            cancelProceed.countDown()
            runCatching { leader.await() }
            waiter.await()
        }
        waiterReleased.assert().isTrue()
        releaseCalls.get().assert().isEqualTo(2)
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
            runBlocking { store.reserve(scope, scope.digestOf("k"), owner, ATTEMPT, 30.seconds) }
        }
        retries.toList().assert().containsExactly(1, 2, 3, 4, 5, 6, 7)
    }

    @Test
    fun `confirm retries with backoff across racing holders and throws after max attempts`() {
        val expiredOther = document(other.id, expiresAt = NOW - 1L)
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val collection: MongoCollection<Document> = mockk {
            every { findOneAndUpdate(any<Bson>(), any<List<Document>>(), any<FindOneAndUpdateOptions>()) } returns null
            val findIterable: FindIterable<Document> = mockk {
                every { first() } answers { if (reads.incrementAndGet() == 1) expiredOther else null }
            }
            every { find(any<Bson>()) } returns findIterable
        }
        val retries = CopyOnWriteArrayList<Int>()
        val store = store(collection).also { it.retryBackoff = { retry -> retries += retry } }
        val digest = scope.digestOf("k")

        assertThrownBy<IllegalStateException> {
            runBlocking { store.confirm(scope, digest, owner, 1) }
        }.hasMessage("Confirming a key in $scope for $owner kept racing other writers.")
            .hasMessageNotContaining(digest)
        retries.toList().assert().containsExactly(1, 2, 3, 4, 5, 6, 7)
    }

    private fun mockClient(collection: MongoCollection<Document>): MongoClient {
        every { collection.find() } returns mockk {
            every { sort(any()) } returns mockk { every { first() } returns null }
        }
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
