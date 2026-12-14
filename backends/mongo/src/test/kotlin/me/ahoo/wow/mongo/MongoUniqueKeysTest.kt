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

package me.ahoo.wow.mongo

import com.mongodb.MongoCommandException
import com.mongodb.MongoException
import com.mongodb.MongoNamespace
import com.mongodb.MongoTimeoutException
import com.mongodb.ServerAddress
import com.mongodb.client.ListIndexesIterable
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.spi.Ddl
import org.bson.BsonDocument
import org.bson.BsonInt32
import org.bson.BsonString
import org.bson.Document
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The unique keys a collection's writes stand on, made sure of under `ddl: none` before its first write (#7545): one
 * listing a collection a process, however many first writes arrive at once, and none after a refusal is remembered.
 * Against a real MongoDB in `MongoNoneFirstWriteTest` and `MongoNoneKeysTest`.
 */
class MongoUniqueKeysTest {
    private val key = MongoIndexDefinition(
        Indexes.ascending("partition", "key"),
        IndexOptions().unique(true).name("the_key"),
    )
    private val due = MongoIndexDefinition(Indexes.ascending("due"), IndexOptions().name("by_due"))

    /** The indexes of a collection that holds the key as it is created. */
    private val held = listOf(
        ID_INDEX,
        Document("key", Document("partition", 1).append("key", 1)).append("name", "the_key").append("unique", true),
    )

    /** A collection `things` whose indexes, at each listing, are what [listing] answers. */
    private fun collection(listing: () -> List<Document>): MongoCollection<Document> {
        val collection = mockk<MongoCollection<Document>>()
        every { collection.withTimeout(any(), any()) } returns collection
        every { collection.namespace } returns MongoNamespace("db", "things")
        every { collection.listIndexes() } answers {
            mockk<ListIndexesIterable<Document>> {
                every { into(any<ArrayList<Document>>()) } answers {
                    firstArg<ArrayList<Document>>().apply { addAll(listing()) }
                }
            }
        }
        return collection
    }

    @Test
    fun `under auto and validate nothing is listed`() {
        listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
            val collection = collection { emptyList() }
            MongoUniqueKeys(listOf(key), ddl).beforeWrite(collection)
            verify(exactly = 0) { collection.listIndexes() }
        }
    }

    @Test
    fun `under none the indexes are listed at the first write alone`() {
        val collection = collection { held }
        val keys = MongoUniqueKeys(listOf(key, due), Ddl.NONE)
        repeat(3) { keys.beforeWrite(collection) }
        // `by_due` is not a unique key: it is not looked for.
        verify(exactly = 1) { collection.listIndexes() }
    }

    @Test
    fun `a refusal is not remembered, so a key made after it is taken at the next write`() {
        var listing = emptyList<Document>()
        val collection = collection { listing }
        val keys = MongoUniqueKeys(listOf(key), Ddl.NONE)
        assertThrownBy<IllegalStateException> { keys.beforeWrite(collection) }
            .hasMessageContaining("The collection things does not exist")
            .hasMessageContaining("the_key")
        listing = listOf(ID_INDEX)
        assertThrownBy<IllegalStateException> { keys.beforeWrite(collection) }
            .hasMessageContaining("The index the_key of things is missing")
        listing = held
        keys.beforeWrite(collection)
        keys.beforeWrite(collection)
        verify(exactly = 3) { collection.listIndexes() }
    }

    @Test
    fun `concurrent first writes wait for one listing`() {
        // The first write's listing is held until the second write is parked: on the keys' lock, which it then takes
        // after the listing passed, so it lists nothing. A second write that did not wait would list, and be parked
        // in the held listing instead (a timed wait), then list once it is released.
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val collection = collection {
            entered.countDown()
            check(release.await(WAIT.inWholeSeconds, TimeUnit.SECONDS)) { "The listing was never released." }
            held
        }
        val keys = MongoUniqueKeys(listOf(key), Ddl.NONE)
        val first = thread { keys.beforeWrite(collection) }
        entered.await(WAIT.inWholeSeconds, TimeUnit.SECONDS).assert().isTrue()
        val second = thread { keys.beforeWrite(collection) }
        val started = TimeSource.Monotonic.markNow()
        while (second.state != Thread.State.WAITING && second.state != Thread.State.TIMED_WAITING) {
            check(started.elapsedNow() < WAIT) { "The second write is ${second.state}, never parked." }
            Thread.onSpinWait()
        }
        release.countDown()
        first.join()
        second.join()
        verify(exactly = 1) { collection.listIndexes() }
    }

    @Test
    fun `a write that waits on another's listing past what its call gives fails as a timeout`() {
        // A lease call gives what is left of its deadline: it does not wait out another call's listing past it.
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val collection = collection {
            entered.countDown()
            check(release.await(WAIT.inWholeSeconds, TimeUnit.SECONDS)) { "The listing was never released." }
            held
        }
        val keys = MongoUniqueKeys(listOf(key), Ddl.NONE)
        val first = thread { keys.beforeWrite(collection) }
        try {
            entered.await(WAIT.inWholeSeconds, TimeUnit.SECONDS).assert().isTrue()
            assertThrownBy<MongoTimeoutException> { keys.beforeWrite(collection, wait = 10.milliseconds) }
                .hasMessageContaining("The check of the unique keys of things did not end within the call's 10ms")
        } finally {
            release.countDown()
            first.join()
        }
        verify(exactly = 1) { collection.listIndexes() }
    }

    @Test
    fun `an account that may not list the indexes is refused, naming the grant`() {
        val collection = mockk<MongoCollection<Document>>()
        val denied = MongoCommandException(
            BsonDocument("ok", BsonInt32(0)).append("code", BsonInt32(MongoFailures.UNAUTHORIZED))
                .append("errmsg", BsonString("not authorized lsid: { id: 1 } maxTimeMS: 5000")),
            ServerAddress(),
        )
        every { collection.namespace } returns MongoNamespace("db", "things")
        every { collection.listIndexes() } throws denied
        val thrown = assertThrows<IllegalStateException> {
            MongoUniqueKeys(listOf(key), Ddl.NONE).beforeWrite(collection)
        }
        thrown.message.assert()
            .contains("This store's account may not list the indexes of the collection things")
            .contains("code 13, Unauthorized")
            .contains("Grant the store's account listIndexes on things.")
            .doesNotContain(denied.message)
            .doesNotContain("lsid")
            .doesNotContain("maxTimeMS")
    }

    @Test
    fun `a hinted write refused for a missing index marks the collection lost and remakes it under auto`() {
        val allIndexes = held + Document("key", Document("due", 1)).append("name", "by_due")
        val collection = collection { allIndexes }
        every { collection.createIndex(any(), any<IndexOptions>()) } returns "ok"
        val keys = MongoUniqueKeys(listOf(key, due), Ddl.AUTO, held = "items")
        keys.hint.assert().isEqualTo("the_key")

        // A succeeding write returns its value, and a non-hint MongoException passes through unchanged.
        fun failWith(failure: MongoException): Nothing = throw failure
        keys.hinted(collection) { 42 }.assert().isEqualTo(42)
        val other = MongoException(11000, "E11000 duplicate key error")
        assertThrows<MongoException> { keys.hinted(collection) { failWith(other) } }.assert().isSameAs(other)

        // A refused hint throws IllegalStateException naming the collection and key, and marks the collection lost.
        val missingHint = MongoException(
            MongoFailures.BAD_VALUE,
            "hint provided does not correspond to an existing index",
        )
        assertThrows<IllegalStateException> { keys.hinted(collection) { failWith(missingHint) } }
            .message.assert().contains("things").contains("the_key").contains("items")
        // A second refusal before remake still throws without duplicating the lost marker.
        assertThrows<IllegalStateException> { keys.hinted(collection) { failWith(missingHint) } }
            .message.assert().contains("the_key")

        // The next beforeWrite under auto remakes every index and clears the lost marker.
        keys.beforeWrite(collection)
        verify(exactly = 2) { collection.createIndex(any(), any<IndexOptions>()) }
        // Once remade, subsequent beforeWrite under auto does nothing again.
        keys.beforeWrite(collection)
        verify(exactly = 2) { collection.createIndex(any(), any<IndexOptions>()) }
    }

    @Test
    fun `a lost collection under validate or none is verified again on the next write`() {
        listOf(Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
            var listing = emptyList<Document>()
            val collection = collection { listing }
            val keys = MongoUniqueKeys(listOf(key), ddl)
            val missingHint = MongoException(
                MongoFailures.BAD_VALUE,
                "hint provided does not correspond to an existing index",
            )
            assertThrows<IllegalStateException> { keys.hinted(collection) { throw missingHint } }
            assertThrownBy<IllegalStateException> { keys.beforeWrite(collection) }
                .hasMessageContaining("under ddl ${ddl.name.lowercase()}")
                .hasMessageContaining("the_key")
            listing = held
            keys.beforeWrite(collection)
            keys.beforeWrite(collection)
            verify(exactly = 2) { collection.listIndexes() }
        }
    }

    private companion object {
        val ID_INDEX: Document = Document("key", Document("_id", 1)).append("name", "_id_")
        val WAIT = 10.seconds
    }
}
