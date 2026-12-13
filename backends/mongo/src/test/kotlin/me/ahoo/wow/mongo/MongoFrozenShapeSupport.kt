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
import com.mongodb.client.ListCollectionNamesIterable
import com.mongodb.client.ListIndexesIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.result.InsertOneResult
import io.mockk.every
import io.mockk.mockk
import me.ahoo.wow.spi.json.WowJson
import org.bson.Document
import org.bson.conversions.Bson
import org.bson.json.JsonMode
import org.bson.json.JsonWriterSettings
import tools.jackson.databind.JsonNode

internal object MongoFrozenShapeSupport {
    const val DB = "wow_test"
    private val EXTENDED_JSON: JsonWriterSettings = JsonWriterSettings.builder().outputMode(JsonMode.EXTENDED).build()

    fun recordingMongo(
        recorded: MutableMap<String, MutableList<JsonNode>>,
    ): Pair<MongoClient, MongoDatabase> {
        val collections = HashMap<String, MongoCollection<Document>>()
        val existing = HashSet<String>()
        val formats = HashMap<String, Document>()
        val database = mockk<MongoDatabase>(relaxed = true)
        val client = mockMongoClient(database)
        configureRecordingDatabase(database, existing)
        every { database.getCollection(any()) } answers {
            val name = firstArg<String>()
            collections.computeIfAbsent(name) { colName ->
                if (colName == MongoFormat.COLLECTION) {
                    formatCollectionMock(colName, existing, formats)
                } else {
                    recordingCollectionMock(colName, existing, recorded)
                }
            }
        }
        return client to database
    }

    private fun mockMongoClient(database: MongoDatabase): MongoClient {
        val adminDb = mockk<MongoDatabase>(relaxed = true) {
            every { withTimeout(any(), any()) } returns this
            every { runCommand(any<Bson>()) } returns Document("ok", 1)
        }
        val configDb = mockk<MongoDatabase>(relaxed = true) {
            every { withTimeout(any(), any()) } returns this
            every { getCollection(any()) } returns mockk(relaxed = true) {
                every { find(any<Bson>()) } returns findIterableOf(emptyList())
            }
        }
        return mockk(relaxed = true) {
            every { getDatabase(DB) } returns database
            every { getDatabase("admin") } returns adminDb
            every { getDatabase("config") } returns configDb
        }
    }

    private fun configureRecordingDatabase(database: MongoDatabase, existing: MutableSet<String>) {
        every { database.name } returns DB
        every { database.withCodecRegistry(any()) } returns database
        every { database.withWriteConcern(any()) } returns database
        every { database.withReadConcern(any()) } returns database
        every { database.withReadPreference(any()) } returns database
        every { database.withTimeout(any(), any()) } returns database
        every { database.createCollection(any<String>()) } answers { existing += firstArg<String>() }
        every { database.listCollectionNames() } answers { filterableCollectionNames(existing.toList()) }
    }

    private fun filterableCollectionNames(snapshot: List<String>): ListCollectionNamesIterable {
        var filtered: String? = null
        return mockk(relaxed = true) {
            every { filter(any<Bson>()) } answers {
                filtered = firstArg<Bson>().toBsonDocument().getString("name", null)?.value
                this@mockk
            }
            every { first() } answers {
                val f = filtered
                if (f == null) snapshot.firstOrNull() else snapshot.firstOrNull { it == f }
            }
            every { iterator() } answers {
                val f = filtered
                mongoCursorOf(if (f == null) snapshot else snapshot.filter { it == f })
            }
            every { spliterator() } answers { snapshot.spliterator() }
        }
    }

    private fun formatCollectionMock(
        colName: String,
        existing: MutableSet<String>,
        formats: MutableMap<String, Document>,
    ): MongoCollection<Document> = mockk(relaxed = true) {
        every { namespace } returns MongoNamespace(DB, colName)
        every { withWriteConcern(any()) } returns this
        every { withReadConcern(any()) } returns this
        every { withReadPreference(any()) } returns this
        every { withTimeout(any(), any()) } returns this
        every { insertOne(any<Document>()) } answers {
            val doc = firstArg<Document>()
            existing += colName
            formats[doc.getString("_id")] = doc
            mockk<InsertOneResult>(relaxed = true)
        }
        every { find(any<Bson>()) } answers {
            val id = firstArg<Bson>().toBsonDocument().getString("_id", null)?.value
            findIterableOf(listOfNotNull(id?.let(formats::get)))
        }
    }

    private fun recordingCollectionMock(
        colName: String,
        existing: MutableSet<String>,
        recorded: MutableMap<String, MutableList<JsonNode>>,
    ): MongoCollection<Document> {
        val created = ArrayList<Document>()
        return mockk(relaxed = true) {
            every { namespace } returns MongoNamespace(DB, colName)
            every { withWriteConcern(any()) } returns this
            every { withReadConcern(any()) } returns this
            every { withReadPreference(any()) } returns this
            every { withTimeout(any(), any()) } returns this
            every { find(any<Bson>()) } returns findIterableOf(emptyList())
            every { listIndexes() } answers { listIndexesOf(created.toList()) }
            every { createIndex(any<Bson>(), any<IndexOptions>()) } answers {
                val def = MongoIndexDefinition(firstArg(), secondArg())
                existing += colName
                recorded.getOrPut(colName) { mutableListOf() }.add(parseJson(def.specification))
                created += indexDocumentOf(def)
                def.name
            }
        }
    }

    fun mockClientWithCollections(
        overrides: Map<String, MongoCollection<Document>>,
    ): Pair<MongoClient, MongoDatabase> {
        val database = mockk<MongoDatabase>(relaxed = true) {
            every { name } returns DB
            every { withCodecRegistry(any()) } returns this
            every { withWriteConcern(any()) } returns this
            every { withReadConcern(any()) } returns this
            every { withReadPreference(any()) } returns this
            every { withTimeout(any(), any()) } returns this
            every { listCollectionNames() } returns listCollectionNamesOf(emptyList())
            every { getCollection(any()) } answers {
                val name = firstArg<String>()
                overrides[name] ?: mockk(relaxed = true) {
                    every { find(any<Bson>()) } returns findIterableOf(emptyList())
                }
            }
        }
        val client = mockk<MongoClient>(relaxed = true) {
            every { getDatabase(DB) } returns database
        }
        return client to database
    }

    fun indexDocumentOf(def: MongoIndexDefinition): Document = Document.parse(def.specification)

    fun listCollectionNamesOf(names: List<String>): ListCollectionNamesIterable = mockk(relaxed = true) {
        every { filter(any()) } returns this
        every { first() } answers { names.firstOrNull() }
        every { iterator() } answers { mongoCursorOf(names) }
        every { spliterator() } answers { names.spliterator() }
    }

    fun listIndexesOf(docs: List<Document>): ListIndexesIterable<Document> = mockk(relaxed = true) {
        every { into(any<MutableCollection<Document>>()) } answers {
            firstArg<MutableCollection<Document>>().apply { addAll(docs) }
        }
        every { iterator() } answers { mongoCursorOf(docs) }
        every { spliterator() } answers { docs.spliterator() }
    }

    fun findIterableOf(docs: List<Document>): FindIterable<Document> = mockk(relaxed = true) {
        every { filter(any()) } returns this
        every { first() } answers { docs.firstOrNull() }
        every { sort(any()) } returns this
        every { projection(any()) } returns this
        every { limit(any()) } returns this
        every { iterator() } answers { mongoCursorOf(docs) }
    }

    private fun <T : Any> mongoCursorOf(items: List<T>): MongoCursor<T> {
        val iterator = items.iterator()
        return mockk(relaxed = true) {
            every { hasNext() } answers { iterator.hasNext() }
            every { next() } answers { iterator.next() }
        }
    }

    fun extendedJson(bson: Bson): JsonNode = parseJson(bson.toBsonDocument().toJson(EXTENDED_JSON))

    fun parseJson(text: String): JsonNode = WowJson.mapper.readTree(text)
}
