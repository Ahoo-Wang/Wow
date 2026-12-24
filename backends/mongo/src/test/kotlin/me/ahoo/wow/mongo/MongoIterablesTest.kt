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
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.MongoDatabase
import com.mongodb.client.MongoIterable
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.mongo.timer.MongoTimerStore
import me.ahoo.wow.spi.Ddl
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Verifies that [MongoIterable] closing helpers always close the underlying [MongoCursor], including when a
 * per-document callback throws partway or exits early (#9798).
 */
class MongoIterablesTest {
    private fun <T : Any> iterableOf(items: List<T>): Pair<MongoIterable<T>, MongoCursor<T>> {
        val inner = items.iterator()
        val cursor: MongoCursor<T> = mockk(relaxed = true) {
            every { hasNext() } answers { inner.hasNext() }
            every { next() } answers { inner.next() }
        }
        val iterable: MongoIterable<T> = mockk {
            every { iterator() } returns cursor
        }
        return iterable to cursor
    }

    @Test
    fun `mapClosing closes cursor on normal completion and on mid-iteration throw`() {
        val (ok, okCursor) = iterableOf(listOf(1, 2, 3))
        ok.mapClosing { it * 10 }.assert().containsExactly(10, 20, 30)
        verify(exactly = 1) { okCursor.close() }

        val (failing, failingCursor) = iterableOf(listOf(1, 2, 3))
        assertThrows<IllegalStateException> {
            failing.mapClosing { value ->
                if (value == 2) throw IllegalStateException("corrupt document")
                value
            }
        }
        verify(exactly = 1) { failingCursor.close() }
    }

    @Test
    fun `mapNotNullClosing and forEachClosing close cursor on normal completion and on throw`() {
        val (filtered, filteredCursor) = iterableOf(listOf(1, 2, 3))
        filtered.mapNotNullClosing { if (it == 2) null else it }.assert().containsExactly(1, 3)
        verify(exactly = 1) { filteredCursor.close() }

        val (failingMap, failingMapCursor) = iterableOf(listOf(1, 2))
        assertThrows<IllegalStateException> {
            failingMap.mapNotNullClosing { if (it == 2) throw IllegalStateException("boom") else it }
        }
        verify(exactly = 1) { failingMapCursor.close() }

        val seen = mutableListOf<Int>()
        val (each, eachCursor) = iterableOf(listOf(1, 2, 3))
        each.forEachClosing { seen += it }
        seen.assert().containsExactly(1, 2, 3)
        verify(exactly = 1) { eachCursor.close() }

        val (failingEach, failingEachCursor) = iterableOf(listOf(1, 2, 3))
        assertThrows<IllegalStateException> {
            failingEach.forEachClosing { if (it == 2) throw IllegalStateException("boom") }
        }
        verify(exactly = 1) { failingEachCursor.close() }
    }

    @Test
    fun `anyClosing and hasMoreThan short-circuit and close cursor`() {
        val (matched, matchedCursor) = iterableOf(listOf("a", "b", "c"))
        matched.anyClosing { it == "a" }.assert().isTrue()
        verify(exactly = 1) { matchedCursor.close() }
        verify(exactly = 1) { matchedCursor.next() }

        val (unmatched, unmatchedCursor) = iterableOf(listOf("a", "b"))
        unmatched.anyClosing { it == "z" }.assert().isFalse()
        verify(exactly = 1) { unmatchedCursor.close() }

        val (many, manyCursor) = iterableOf(listOf(1, 2, 3, 4))
        many.hasMoreThan(1).assert().isTrue()
        verify(exactly = 1) { manyCursor.close() }
        verify(exactly = 2) { manyCursor.next() }

        val (few, fewCursor) = iterableOf(listOf(1))
        few.hasMoreThan(1).assert().isFalse()
        verify(exactly = 1) { fewCursor.close() }
    }

    @Test
    fun `MongoTimerStore due closes its cursor when a malformed document makes decoding throw`(): Unit = runBlocking {
        val regDoc = Document(MongoTimerStore.REGISTRY_ID, "wow_timer__shop__order")
            .append(MongoTimerStore.CONTEXT, "shop")
            .append(MongoTimerStore.AGGREGATE, "order")
        val corruptDoc = Document(MongoTimerStore.PARTITION, "not-an-integer")
        val regCursor = mockk<MongoCursor<Document>>(relaxed = true) {
            val iter = listOf(regDoc).iterator()
            every { hasNext() } answers { iter.hasNext() }
            every { next() } answers { iter.next() }
        }
        val timerCursor = mockk<MongoCursor<Document>>(relaxed = true) {
            val iter = listOf(corruptDoc).iterator()
            every { hasNext() } answers { iter.hasNext() }
            every { next() } answers { iter.next() }
        }
        val regFind = mockk<FindIterable<Document>>(relaxed = true) {
            every { sort(any()) } returns this
            every { projection(any()) } returns this
            every { iterator() } returns regCursor
        }
        val timerFind = mockk<FindIterable<Document>>(relaxed = true) {
            every { sort(any()) } returns this
            every { limit(any()) } returns this
            every { iterator() } returns timerCursor
        }
        val registry = mockk<MongoCollection<Document>>(relaxed = true) {
            every { find(any<Bson>()) } returns regFind
        }
        val timers = mockk<MongoCollection<Document>>(relaxed = true) {
            every { namespace } returns MongoNamespace("wow", "wow_timer__shop__order")
            every { find(any<Bson>()) } returns timerFind
        }
        val database = mockk<MongoDatabase>(relaxed = true) {
            every { withCodecRegistry(any()) } returns this
            every { withReadConcern(any()) } returns this
            every { withWriteConcern(any()) } returns this
            every { withReadPreference(any()) } returns this
            every { withTimeout(any(), any()) } returns this
            every { getCollection(MongoFormat.COLLECTION) } returns recordedFormats("wow_timer__shop__order")
            every { getCollection(MongoTimerStore.REGISTRY) } returns registry
            every { getCollection("wow_timer__shop__order") } returns timers
        }
        val client = mockk<MongoClient>(relaxed = true) {
            every { getDatabase("wow") } returns database
        }
        val store = MongoTimerStore(
            client = client,
            databaseName = "wow",
            context = "shop",
            partitions = 4,
            ddl = Ddl.NONE,
            sharding = MongoSharding.NONE,
        )

        assertThrows<ClassCastException> { store.due(setOf(0, 1), until = 1_000L, perPartition = 10) }
        verify(exactly = 1) { regCursor.close() }
        verify(exactly = 1) { timerCursor.close() }
    }
}
