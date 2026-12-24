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
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.MongoDatabase
import io.mockk.every
import io.mockk.mockk
import org.bson.Document
import org.bson.conversions.Bson

/**
 * A database holding a store's [registry], its format records and its data collections, all of them empty: what the
 * store reads before it reads a registered collection. A filter picks the documents whose names it holds.
 */
internal class RegisteredCollections(private val registry: String, private val context: String) {
    /** The aggregate of each collection the registry lists. */
    private val listed = LinkedHashMap<String, String>()

    /** The version each collection's format is recorded at, for those that have a record. */
    val records = HashMap<String, Int>()

    /** The collections that exist. */
    val existing = HashSet<String>()

    /** Runs as the collections' names are listed. */
    var onListing: () -> Unit = {}

    /** The reads of the format records. */
    var formatReads = 0
        private set

    /** Lists [collection] in the registry as [aggregate]'s, existing, its format recorded at [version] unless null. */
    fun register(collection: String, aggregate: String, version: Int?) {
        listed[collection] = aggregate
        existing += collection
        version?.let { records[collection] = it }
    }

    val database: MongoDatabase = mockk(relaxed = true) {
        every { withCodecRegistry(any()) } answers { self as MongoDatabase }
        every { withWriteConcern(any()) } answers { self as MongoDatabase }
        every { withReadPreference(any()) } answers { self as MongoDatabase }
        every { withTimeout(any(), any()) } answers { self as MongoDatabase }
        every { getCollection(any()) } answers { collection(firstArg()) }
        every { listCollectionNames() } answers {
            onListing()
            names()
        }
    }

    val client: MongoClient = mockk { every { getDatabase(any()) } returns database }

    private fun collection(name: String): MongoCollection<Document> = mockk(relaxed = true) {
        every { namespace } returns MongoNamespace("wow", name)
        every { withReadConcern(any()) } answers { self as MongoCollection<Document> }
        every { find(any<Bson>()) } answers { found(documentsOf(name, firstArg<Bson>().toBsonDocument().toJson())) }
    }

    private fun documentsOf(collection: String, filter: String): List<Document> = when (collection) {
        MongoFormat.COLLECTION -> {
            formatReads++
            records.filterKeys { "\"$it\"" in filter }
                .map { (name, version) -> Document("_id", name).append("version", version) }
        }
        // The registry is asked for all of a context's collections, or for all but those the store knows ("nin").
        registry -> listed.filterKeys { "\"$it\"" !in filter }.map { (name, aggregate) ->
            Document("_id", name).append("context", context).append("aggregate", aggregate)
        }

        else -> emptyList()
    }

    private fun found(documents: List<Document>): FindIterable<Document> = mockk(relaxed = true) {
        every { sort(any()) } returns this
        every { limit(any()) } returns this
        every { projection(any()) } returns this
        every { first() } returns documents.firstOrNull()
        every { iterator() } answers { cursorOf(documents) }
    }

    private fun names(): ListCollectionNamesIterable {
        val names = mockk<ListCollectionNamesIterable>()
        every { names.filter(any()) } answers {
            val filter = firstArg<Bson>().toBsonDocument().toJson()
            mockk { every { first() } returns existing.firstOrNull { "\"$it\"" in filter } }
        }
        return names
    }

    private fun cursorOf(documents: List<Document>): MongoCursor<Document> {
        val left = documents.iterator()
        return mockk(relaxed = true) {
            every { hasNext() } answers { left.hasNext() }
            every { next() } answers { left.next() }
        }
    }
}
