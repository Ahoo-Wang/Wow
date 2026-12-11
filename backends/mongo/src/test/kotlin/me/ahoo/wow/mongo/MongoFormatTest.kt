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
import com.mongodb.ServerAddress
import com.mongodb.client.FindIterable
import com.mongodb.client.ListCollectionNamesIterable
import com.mongodb.client.ListIndexesIterable
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.Ddl
import org.bson.BsonDocument
import org.bson.BsonInt32
import org.bson.BsonString
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Recording the format of a structure whose collection exists already, with or without another node's claim. */
class MongoFormatTest {
    private val formats = mockk<MongoCollection<Document>>(relaxed = true)

    /** A database where the collection `wow_log__shop` exists, and its format record reads as [records] say in turn. */
    private fun database(vararg records: Document?): MongoDatabase {
        val reads = mockk<FindIterable<Document>> { every { first() } returnsMany records.toList() }
        every { formats.find(any<Bson>()) } returns reads
        val names = mockk<ListCollectionNamesIterable>()
        every { names.filter(any()) } returns names
        every { names.first() } returns STRUCTURE
        return mockk {
            every { withTimeout(any(), any()) } answers { self as MongoDatabase }
            every { getCollection(MongoFormat.COLLECTION) } returns formats
            every { listCollectionNames() } returns names
        }
    }

    @Test
    fun `a collection a concurrent claim created after the first read should be recorded, not refused`() {
        // No record at the first read; the collection exists by the check, and so does the claim's record.
        MongoFormat.record(database(null, Document("_id", STRUCTURE).append("version", 2)), STRUCTURE, 2)
        verify(exactly = 1) { formats.insertOne(any()) }
    }

    @Test
    fun `a collection that exists without a record should be refused, and nothing recorded`() {
        assertThrows<IllegalStateException> { MongoFormat.record(database(null, null), STRUCTURE, 2) }
            .message.assert().startsWith("$STRUCTURE exists without a format record")
        verify(exactly = 0) { formats.insertOne(any()) }
    }

    @Test
    fun `a creation the server refuses for another reason than a conflicting index is thrown as it is`() {
        val collection = mockk<MongoCollection<Document>>(relaxed = true)
        every { collection.withTimeout(any(), any()) } returns collection
        val refused = MongoCommandException(
            BsonDocument(
                "ok",
                BsonInt32(0)
            ).append("code", BsonInt32(UNAUTHORIZED)).append("errmsg", BsonString("not authorized")),
            ServerAddress(),
        )
        every { collection.createIndex(any(), any<IndexOptions>()) } throws refused

        assertThrows<MongoCommandException> {
            val index = MongoIndexDefinition(Indexes.ascending("version"), IndexOptions().name("version_key"))
            MongoFormat.index(collection, index, Ddl.AUTO)
        }.code.assert().isEqualTo(UNAUTHORIZED)
    }

    @Test
    fun `indexIfPresent passes when absent or matching, and refuses when the named index differs`() {
        val definition = MongoIndexDefinition(Indexes.ascending("partition", "_id"), IndexOptions().name("shard_key"))
        fun collectionOf(docs: List<Document>): MongoCollection<Document> {
            val iterable = mockk<ListIndexesIterable<Document>> {
                every { into(any<ArrayList<Document>>()) } answers {
                    firstArg<ArrayList<Document>>().apply { addAll(docs) }
                }
            }
            return mockk {
                every { withTimeout(any(), any()) } answers { self as MongoCollection<Document> }
                every { namespace } returns com.mongodb.MongoNamespace("wow.wow_log__shop__order")
                every { listIndexes() } returns iterable
            }
        }
        MongoFormat.indexIfPresent(collectionOf(listOf(Document("name", "_id_"))), definition)
        MongoFormat.indexIfPresent(
            collectionOf(
                listOf(Document("name", "shard_key").append("key", Document("partition", 1).append("_id", 1))),
            ),
            definition,
        )
        assertThrows<IllegalStateException> {
            MongoFormat.indexIfPresent(
                collectionOf(listOf(Document("name", "shard_key").append("key", Document("partition", 1)))),
                definition,
            )
        }.message.assert().contains(
            "The index shard_key of wow_log__shop__order is not the one this version of Wow creates"
        )
    }

    @Test
    fun `claim under ddl none refuses a higher recorded wow_format and allows matching or absent records`() {
        assertThrows<IllegalStateException> {
            MongoFormat.claim(database(Document("_id", STRUCTURE).append("version", 2)), STRUCTURE, 1, Ddl.NONE)
        }.message.assert().contains("$STRUCTURE is stored in format 2", "reads format 1")
        verify(exactly = 0) { formats.insertOne(any()) }

        MongoFormat.claim(database(Document("_id", STRUCTURE).append("version", 1)), STRUCTURE, 1, Ddl.NONE)
        MongoFormat.claim(database(null), STRUCTURE, 1, Ddl.NONE)
        verify(exactly = 0) { formats.insertOne(any()) }
    }

    private companion object {
        const val STRUCTURE = "wow_log__shop"
        const val UNAUTHORIZED = 13
    }
}
