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
import com.mongodb.MongoCommandException
import com.mongodb.MongoSocketException
import com.mongodb.ServerAddress
import com.mongodb.client.FindIterable
import com.mongodb.client.ListCollectionNamesIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.MongoDatabase
import com.mongodb.client.MongoIterable
import io.mockk.every
import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.wow.mongo.MongoFailures
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.Partitioner
import org.bson.BsonDocument
import org.bson.BsonInt32
import org.bson.BsonString
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Unit tests for [MongoLogCollections.checkNoSurvivingEntries] (#8736): it asks the database which log collections the
 * context has, whether or not the registry lists them (#11102), and refuses a surviving entry under a still-missing
 * counter, a collection it may not read and a listing it may not take; an entry whose counter appeared concurrently
 * during a raced first start is none of these.
 */
class MongoMissingCounterCheckTest {
    private val order = "wow_log__shop__order"
    private val cart = "wow_log__shop__cart"
    private val countersName = "wow_log_partition__shop"

    /** One log collection of the database: its highest entry, or what a read of it fails with. */
    private class Stored(
        val entry: Document? = null,
        val failure: Throwable? = null,
        val filters: MutableList<Bson> = mutableListOf(),
    )

    /** The collections of a database holding [stored], of which the registry lists [registered] by name and context. */
    private fun collectionsWith(
        stored: Map<String, Stored>,
        registered: Map<String, String> = emptyMap(),
        context: String = CONTEXT,
        format: Int = MongoEventLog.FORMAT,
        listing: Throwable? = null,
    ): MongoLogCollections {
        val registryDocs = registered.map { (name, owner) ->
            Document("_id", name).append("context", owner).append("aggregate", name.substringAfterLast("__"))
        }
        val registryIterable = iterableOf(registryDocs)
        val registry = mockk<MongoCollection<Document>> {
            every { find(any<Bson>()) } returns registryIterable
        }
        val formatDocs = stored.keys.map { Document("_id", it).append("version", format) }
        val formats = mockk<MongoCollection<Document>> {
            every { find(any<Bson>()) } answers {
                val filter = firstArg<Bson>().toBsonDocument().toJson()
                iterableOf(formatDocs.filter { "\"${it["_id"]}\"" in filter })
            }
        }
        val logs = stored.mapValues { (_, collection) -> logOf(collection) }
        val names = mockk<ListCollectionNamesIterable> {
            every { filter(any()) } returns this
            every { iterator() } answers {
                listing?.let { throw it }
                cursorOf(stored.keys.toList())
            }
        }
        val database = mockk<MongoDatabase>(relaxed = true) {
            every { withTimeout(any(), any()) } returns this
            every { listCollectionNames() } returns names
            every { getCollection(any()) } answers { logs[firstArg<String>()] ?: mockk(relaxed = true) }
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

    private fun logOf(stored: Stored): MongoCollection<Document> {
        val find = mockk<FindIterable<Document>> {
            every { sort(any()) } returns this
            every { limit(any()) } returns this
            every { projection(any()) } returns this
            every { first() } answers { stored.failure?.let { throw it } ?: stored.entry }
        }
        return mockk(relaxed = true) {
            every { find(any<Bson>()) } answers {
                stored.filters += firstArg<Bson>()
                find
            }
        }
    }

    private fun countersReturning(document: Document?): MongoCollection<Document> {
        val find = mockk<FindIterable<Document>> {
            every { first() } returns document
        }
        return mockk {
            every { find(any<Bson>()) } returns find
        }
    }

    private fun <T : Any> cursorOf(items: List<T>): MongoCursor<T> {
        val inner = items.iterator()
        return mockk(relaxed = true) {
            every { hasNext() } answers { inner.hasNext() }
            every { next() } answers { inner.next() }
        }
    }

    private fun iterableOf(documents: List<Document>): FindIterable<Document> = mockk {
        every { sort(any()) } returns this
        every { projection(any()) } returns this
        every { first() } returns documents.firstOrNull()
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

    private fun entry(partition: Int, sequence: Long) =
        Document("partition", partition).append("sequence", sequence)

    private fun unauthorized(command: String) = MongoCommandException(
        BsonDocument("ok", BsonInt32(0))
            .append("code", BsonInt32(MongoFailures.UNAUTHORIZED))
            .append("codeName", BsonString("Unauthorized"))
            .append(
                "errmsg",
                BsonString("not authorized to execute command { $command: 1, lsid: { id: 1 }, maxTimeMS: 5000 }"),
            ),
        ServerAddress(),
    )

    @Test
    fun `a database without a log collection of the context allows creating missing counters`() {
        // The names the server's filter lets through and the context's shape does not: another context's, and the log's
        // own registry and counters.
        val others = listOf("wow_log__shop_2__order", "wow_log__shopping__order", MongoEventLog.REGISTRY, countersName)
        listOf(emptyMap(), others.associateWith { Stored(entry(0, 9)) }).forEach { stored ->
            collectionsWith(stored).checkNoSurvivingEntries(countersReturning(null), listOf(0, 1))
        }
    }

    @Test
    fun `a collection with no entry in the missing partition allows creating the counter, registered or not`() {
        listOf(emptyMap(), mapOf(order to CONTEXT)).forEach { registered ->
            collectionsWith(mapOf(order to Stored()), registered)
                .checkNoSurvivingEntries(countersReturning(null), listOf(0))
        }
    }

    @Test
    fun `surviving entry with counter still missing is refused naming context, partition, collection and sequence`() {
        val collections = collectionsWith(mapOf(order to Stored(entry(1, 7))), mapOf(order to CONTEXT))

        val failure = assertThrows<IllegalStateException> {
            collections.checkNoSurvivingEntries(countersReturning(null), listOf(1))
        }
        failure.message.assert()
            .contains(CONTEXT)
            .contains("partition 1")
            .contains(order)
            .contains("sequence 7")
            .contains(countersName)
    }

    @Test
    fun `a surviving entry of a collection the registry lost is refused, whether it lost every document or one`() {
        val stored = mapOf(order to Stored(), cart to Stored(entry(1, 7)))
        listOf(emptyMap(), mapOf(order to CONTEXT)).forEach { registered ->
            assertThrows<IllegalStateException>("$registered") {
                collectionsWith(stored, registered).checkNoSurvivingEntries(countersReturning(null), listOf(1))
            }.message.assert()
                .contains("partition 1", cart, "sequence 7", countersName, MongoEventLog.REGISTRY)
                .doesNotContain("ddl auto")
        }
    }

    @Test
    fun `surviving entry whose counter appeared concurrently is not mistaken for a damaged store`() {
        listOf(emptyMap(), mapOf(order to CONTEXT)).forEach { registered ->
            collectionsWith(mapOf(order to Stored(entry(1, 3))), registered)
                .checkNoSurvivingEntries(countersReturning(Document("_id", 1)), listOf(1))
        }
    }

    @Test
    fun `a hashed name two long contexts share is another's only while the registry says so`() {
        val long = "c".repeat(60)
        val sibling = MongoNames.of(MongoEventLog.PREFIX, long + "x", "order")
        MongoNames.matchesContext(MongoEventLog.PREFIX, long, sibling).assert().isTrue()
        val stored = mapOf(sibling to Stored(entry(0, 1)))

        collectionsWith(stored, mapOf(sibling to long + "x"), long)
            .checkNoSurvivingEntries(countersReturning(null), listOf(0))
        assertThrows<IllegalStateException> {
            collectionsWith(stored, context = long).checkNoSurvivingEntries(countersReturning(null), listOf(0))
        }.message.assert().contains(sibling, "sequence 1")
    }

    @Test
    fun `a listing or a collection the account may not read is refused, naming the grant, not taken as empty`() {
        val denied = unauthorized("listCollections")
        assertThrows<IllegalStateException> {
            collectionsWith(emptyMap(), listing = denied).checkNoSurvivingEntries(countersReturning(null), listOf(0))
        }.also { it.cause.assert().isSameAs(denied) }.message.assert()
            .contains(CONTEXT, countersName, "listCollections", "code 13, Unauthorized")
            .doesNotContain("lsid", "maxTimeMS", "ddl auto")

        val unreadable = unauthorized("find")
        assertThrows<IllegalStateException> {
            collectionsWith(mapOf(order to Stored(failure = unreadable)))
                .checkNoSurvivingEntries(countersReturning(null), listOf(0))
        }.also { it.cause.assert().isSameAs(unreadable) }.message.assert()
            .contains(CONTEXT, countersName, "find on $order", "code 13, Unauthorized")
            .doesNotContain("lsid", "maxTimeMS", "ddl auto")
    }

    @Test
    fun `a listing or a read that fails otherwise fails as it is, to be tried again`() {
        val lost = MongoSocketException("connection reset", ServerAddress())
        assertThrows<MongoSocketException> {
            collectionsWith(emptyMap(), listing = lost).checkNoSurvivingEntries(countersReturning(null), listOf(0))
        }
        assertThrows<MongoSocketException> {
            collectionsWith(mapOf(order to Stored(failure = lost)))
                .checkNoSurvivingEntries(countersReturning(null), listOf(0))
        }
    }

    @Test
    fun `a collection recorded in another format is refused as that, not read as this version's`() {
        assertThrows<IllegalStateException> {
            collectionsWith(mapOf(order to Stored()), format = MongoEventLog.FORMAT + 1)
                .checkNoSurvivingEntries(countersReturning(null), listOf(0))
        }.message.assert().contains("$order is stored in format 2")
    }

    @Test
    fun `surviving entry beyond reduced partition count is refused naming the missing partition marker`() {
        val stored = Stored(entry(1, 7))
        val collections = collectionsWith(mapOf(order to stored), mapOf(order to CONTEXT))

        val failure = assertThrows<IllegalStateException> {
            collections.checkNoSurvivingEntries(countersReturning(null), emptyList(), beyond = 1)
        }
        failure.message.assert()
            .contains(CONTEXT, "partition 1", order, "sequence 7", countersName, MongoEventLog.REGISTRY)
            .contains("has no partition count for $CONTEXT", "refusing to start with 2 partitions")
            .doesNotContain("recreate the counter at sequence 0")
        stored.filters.single().toBsonDocument().toJson().assert()
            .contains("\"_id\"")
            .doesNotContain("\"\$nin\"")
    }

    @Test
    fun `unreadable listing when only partition marker is missing names the registry and configured partitions`() {
        val denied = unauthorized("listCollections")
        assertThrows<IllegalStateException> {
            collectionsWith(emptyMap(), listing = denied)
                .checkNoSurvivingEntries(countersReturning(null), emptyList(), beyond = 1)
        }.also { it.cause.assert().isSameAs(denied) }.message.assert()
            .contains(CONTEXT, countersName, MongoEventLog.REGISTRY, "listCollections", "code 13, Unauthorized")
            .contains("has no partition count in ${MongoEventLog.REGISTRY}", "refusing to start with 2 partitions")
            .doesNotContain("lacks partition counters", "recreate the counter at sequence 0")
    }

    @Test
    fun `beyond at max partitions neither overflows positionId nor lists collections`() {
        collectionsWith(emptyMap(), listing = AssertionError("must not list collections"))
            .checkNoSurvivingEntries(countersReturning(null), emptyList(), beyond = Partitioner.SLOTS)
    }

    @Test
    fun `no catalog lookup runs when neither missing counters nor an unrecorded partition count needs checking`() {
        collectionsWith(emptyMap(), listing = AssertionError("must not list collections"))
            .checkNoSurvivingEntries(countersReturning(null), emptyList(), beyond = null)
    }

    private companion object {
        const val CONTEXT = "shop"
    }
}
