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

package me.ahoo.wow.mongo.log

import com.mongodb.Function
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.MongoDatabase
import com.mongodb.client.MongoIterable
import io.mockk.every
import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.spi.Ddl
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Unit tests for [MongoLogCollections.checkNoSurvivingEntries] (#8736): covers the empty registry, empty partition,
 * surviving entry under a still-missing counter, and surviving entry whose counter appeared concurrently during a
 * raced first start.
 */
class MongoMissingCounterCheckTest {
    private val context = "shop"
    private val countersName = "wow_log_partition__shop"
    private val orderCollectionName = "wow_log__shop__order"

    private fun collectionsWith(
        registryDocs: List<Document>,
        orderEntry: Document?,
    ): MongoLogCollections {
        val registryIterable = iterableOf(registryDocs)
        val registry = mockk<MongoCollection<Document>> {
            every { find(any<Bson>()) } returns registryIterable
        }
        val orderFind = mockk<FindIterable<Document>> {
            every { sort(any()) } returns this
            every { limit(any()) } returns this
            every { projection(any()) } returns this
            every { first() } returns orderEntry
        }
        val orderLog = mockk<MongoCollection<Document>>(relaxed = true) {
            every { find(any<Bson>()) } returns orderFind
        }
        val recorded = iterableOf(listOf(Document("_id", orderCollectionName).append("version", MongoEventLog.FORMAT)))
        val formats = mockk<MongoCollection<Document>> { every { find(any<Bson>()) } returns recorded }
        val database = mockk<MongoDatabase>(relaxed = true) {
            every { getCollection(orderCollectionName) } returns orderLog
            every { getCollection(MongoFormat.COLLECTION) } returns formats
        }
        return MongoLogCollections(
            client = mockk<MongoClient>(relaxed = true),
            database = database,
            registry = registry,
            context = context,
            partitions = 2,
            countersName = countersName,
            ddl = Ddl.AUTO,
            sharded = false,
            appendMillis = 5_000L,
        )
    }

    private fun countersReturning(document: Document?): MongoCollection<Document> {
        val find = mockk<FindIterable<Document>> {
            every { first() } returns document
        }
        return mockk {
            every { find(any<Bson>()) } returns find
        }
    }

    private fun iterableOf(documents: List<Document>): FindIterable<Document> {
        fun <T : Any> cursorOf(items: List<T>): MongoCursor<T> {
            val inner = items.iterator()
            return mockk(relaxed = true) {
                every { hasNext() } answers { inner.hasNext() }
                every { next() } answers { inner.next() }
            }
        }
        return mockk {
            every { sort(any()) } returns this
            every { iterator() } answers { cursorOf(documents) }
            every { (this@mockk as Iterable<Document>).iterator() } answers { cursorOf(documents) }
            every { map(any<Function<Document, Any>>()) } answers {
                val mapper = firstArg<Function<Document, Any>>()
                val mapped = documents.map(mapper::apply)
                val mappedIterable = mockk<MongoIterable<Any>>()
                every { mappedIterable.iterator() } answers { cursorOf(mapped) }
                every { (mappedIterable as Iterable<Any>).iterator() } answers { cursorOf(mapped) }
                mappedIterable
            }
        }
    }

    @Test
    fun `empty registry allows creating missing counters`() {
        val collections = collectionsWith(registryDocs = emptyList(), orderEntry = null)
        collections.checkNoSurvivingEntries(countersReturning(null), listOf(0, 1))
    }

    @Test
    fun `registered collection with no entry in the missing partition allows creating the counter`() {
        val regDoc = Document("_id", orderCollectionName).append("context", context).append("aggregate", "order")
        val collections = collectionsWith(registryDocs = listOf(regDoc), orderEntry = null)
        collections.checkNoSurvivingEntries(countersReturning(null), listOf(0))
    }

    @Test
    fun `surviving entry with counter still missing is refused naming context, partition, collection and sequence`() {
        val regDoc = Document("_id", orderCollectionName).append("context", context).append("aggregate", "order")
        val entry = Document("_id", MongoEventLog.positionId(1, 7L)).append("sequence", 7L)
        val collections = collectionsWith(registryDocs = listOf(regDoc), orderEntry = entry)

        val failure = assertThrows<IllegalStateException> {
            collections.checkNoSurvivingEntries(countersReturning(null), listOf(1))
        }
        failure.message.assert()
            .contains(context)
            .contains("partition 1")
            .contains(orderCollectionName)
            .contains("sequence 7")
            .contains(countersName)
    }

    @Test
    fun `surviving entry whose counter appeared concurrently is not mistaken for a damaged store`() {
        val regDoc = Document("_id", orderCollectionName).append("context", context).append("aggregate", "order")
        val entry = Document("_id", MongoEventLog.positionId(1, 3L)).append("sequence", 3L)
        val collections = collectionsWith(registryDocs = listOf(regDoc), orderEntry = entry)

        collections.checkNoSurvivingEntries(countersReturning(Document("_id", 1)), listOf(1))
    }
}
