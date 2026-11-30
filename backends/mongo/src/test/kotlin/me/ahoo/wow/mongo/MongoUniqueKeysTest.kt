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

import com.mongodb.MongoNamespace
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
import org.bson.Document
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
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
            MongoUniqueKeys(collection, listOf(key), ddl).beforeWrite()
            verify(exactly = 0) { collection.listIndexes() }
        }
    }

    @Test
    fun `under none the indexes are listed at the first write alone`() {
        val collection = collection { held }
        val keys = MongoUniqueKeys(collection, listOf(key, due), Ddl.NONE)
        repeat(3) { keys.beforeWrite() }
        // `by_due` is not a unique key: it is not looked for.
        verify(exactly = 1) { collection.listIndexes() }
    }

    @Test
    fun `a refusal is not remembered, so a key made after it is taken at the next write`() {
        var listing = emptyList<Document>()
        val collection = collection { listing }
        val keys = MongoUniqueKeys(collection, listOf(key), Ddl.NONE)
        assertThrownBy<IllegalStateException> { keys.beforeWrite() }
            .hasMessageContaining("The collection things does not exist")
            .hasMessageContaining("the_key")
        listing = listOf(ID_INDEX)
        assertThrownBy<IllegalStateException> { keys.beforeWrite() }
            .hasMessageContaining("The index the_key of things is missing")
        listing = held
        keys.beforeWrite()
        keys.beforeWrite()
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
        val keys = MongoUniqueKeys(collection, listOf(key), Ddl.NONE)
        val first = thread { keys.beforeWrite() }
        entered.await(WAIT.inWholeSeconds, TimeUnit.SECONDS).assert().isTrue()
        val second = thread { keys.beforeWrite() }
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

    private companion object {
        val ID_INDEX: Document = Document("key", Document("_id", 1)).append("name", "_id_")
        val WAIT = 10.seconds
    }
}
