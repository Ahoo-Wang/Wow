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
import com.mongodb.MongoWriteException
import com.mongodb.ReadConcern
import com.mongodb.ServerAddress
import com.mongodb.WriteError
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.result.DeleteResult
import com.mongodb.client.result.InsertOneResult
import com.mongodb.client.result.UpdateResult
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.mongo.MongoSharding
import me.ahoo.wow.mongo.recordedFormats
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.store.StorageNames
import org.bson.BsonDocument
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Each call of [MongoReservationStore] is one operation, never tried again there, and a read of a majority is one. */
class MongoReservationCallsTest {
    private val scope = ReservationScope.of(AggregateType("shop", "order"), "tenant", "user.name")
    private val digest = scope.digestOf("alice")

    /** What a plain read finds, and a linearizable one. */
    private val plain: FindIterable<Document> = mockk { every { first() } returns row("plain") }
    private val linearizable: FindIterable<Document> = mockk { every { first() } returns row("linearizable") }
    private val majority: MongoCollection<Document> = mockk { every { find(any<Bson>()) } returns linearizable }
    private val collection: MongoCollection<Document> = mockk {
        every { find() } returns mockk { every { sort(any()) } returns mockk { every { first() } returns null } }
        every { namespace } returns MongoNamespace("wow", NAME)
        every { find(any<Bson>()) } returns plain
        every { withReadConcern(ReadConcern.LINEARIZABLE) } returns majority
    }

    /** The collections the stores opened but the format records. */
    private val opened = mutableSetOf<String>()

    private fun row(text: String) = Document("reservation", text)

    private fun store(hello: Document = Document("setName", "rs")): MongoReservationStore {
        val database: MongoDatabase = mockk(relaxed = true) {
            every { withCodecRegistry(any()) } answers { self as MongoDatabase }
            every { withWriteConcern(any()) } answers { self as MongoDatabase }
            every { withReadPreference(any()) } answers { self as MongoDatabase }
            every { withTimeout(any(), any()) } answers { self as MongoDatabase }
            every { getCollection(any()) } answers { collection.also { opened += firstArg<String>() } }
            every { getCollection(MongoFormat.COLLECTION) } returns recordedFormats(NAME)
            every { runCommand(any<Bson>()) } returns hello
        }
        val client: MongoClient = mockk { every { getDatabase("wow") } returns database }
        return MongoReservationStore(
            client,
            "wow",
            dispatcher = Dispatchers.Unconfined,
            ddl = Ddl.NONE,
            sharding = MongoSharding.NONE,
        )
    }

    private fun refused(code: Int) =
        MongoWriteException(WriteError(code, "refused", BsonDocument()), ServerAddress(), emptySet())

    @Test
    fun `a read of a majority is linearizable, and a plain one on a standalone server, which answers no such read`():
        Unit = runBlocking {
        val replicated = store()
        replicated.read(scope, digest).assert().isEqualTo("plain")
        replicated.read(scope, digest, majority = true).assert().isEqualTo("linearizable")
        store(Document("msg", "isdbgrid")).read(scope, digest, majority = true).assert().isEqualTo("linearizable")
        store(Document()).read(scope, digest, majority = true).assert().isEqualTo("plain")
    }

    @Test
    fun `the collection is of a kind the start checks for names two aggregates would share`(): Unit = runBlocking {
        store().read(scope, digest)
        opened.assert().containsExactly(NAME)
        StorageNames.AGGREGATE_KINDS.assert().contains(NAME.substringBefore("__"))
    }

    @Test
    fun `an insert that meets the key's document is false, and any other failure is the caller's`(): Unit = runBlocking {
        every { collection.insertOne(any<Document>()) } returns mockk<InsertOneResult>()
        store().replace(scope, digest, null, "row").assert().isTrue()
        every { collection.insertOne(any<Document>()) } throws refused(DUPLICATE_KEY)
        store().replace(scope, digest, null, "row").assert().isFalse()
        every { collection.insertOne(any<Document>()) } throws refused(DOCUMENT_VALIDATION)
        assertThrows<Exception> { runBlocking { store().replace(scope, digest, null, "row") } }
            .stackTraceToString().assert().contains("refused").doesNotContain(digest)
        verify(exactly = 3) { collection.insertOne(any<Document>()) }
    }

    @Test
    fun `an update and a delete are one write each, whether or not the row was the one they replace`(): Unit =
        runBlocking {
            val store = store()
            store.read(scope, digest)
            for (matched in listOf(1L, 0L)) {
                every { collection.updateOne(any<Bson>(), any<Bson>()) } returns
                    UpdateResult.acknowledged(matched, matched, null)
                every { collection.deleteOne(any<Bson>()) } returns DeleteResult.acknowledged(matched)
                store.replace(scope, digest, "row", "other").assert().isEqualTo(matched == 1L)
                store.replace(scope, digest, "row", null).assert().isEqualTo(matched == 1L)
            }
            verify(exactly = 2) { collection.updateOne(any<Bson>(), any<Bson>()) }
            verify(exactly = 2) { collection.deleteOne(any<Bson>()) }
            verify(exactly = 1) { collection.find(any<Bson>()) }
            verify { collection.find() }
            verify { collection.namespace }
            confirmVerified(collection)
        }

    @Test
    fun `a document without a string reservation field fails loud on open and on read without leaking the key`():
        Unit = runBlocking {
        every { collection.find() } returns mockk {
            every { sort(any()) } returns mockk { every { first() } returns Document("version", 1) }
        }
        assertThrows<IllegalStateException> { runBlocking { store().read(scope, digest) } }.message.assert()
            .contains(NAME, "reservation")
            .doesNotContain("alice").doesNotContain(digest)

        every { collection.find() } returns mockk {
            every { sort(any()) } returns mockk { every { first() } returns null }
        }
        every { plain.first() } returns Document("reservation", 123)
        assertThrows<IllegalStateException> { runBlocking { store().read(scope, digest) } }.message.assert()
            .contains(NAME, "reservation")
            .doesNotContain("alice").doesNotContain(digest)
    }

    private companion object {
        const val NAME = "wow_reservation__shop__order"
        const val DUPLICATE_KEY = 11000
        const val DOCUMENT_VALIDATION = 121
    }
}
