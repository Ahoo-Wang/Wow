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

package me.ahoo.wow.migrate

import com.mongodb.client.AggregateIterable
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.MongoDatabase
import io.mockk.every
import io.mockk.mockk
import me.ahoo.test.asserts.assert
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/**
 * How the tenants of the streams at given versions, and the ids that split a walk, are asked for; what MongoDB answers is
 * the integration test's.
 */
class MongoNineXHistoriesTest {
    private val filters = mutableListOf<Bson>()
    private val projections = mutableListOf<Bson>()

    /** A collection whose reads answer [reads], one each, in turn. */
    private fun collectionOf(vararg reads: List<Document>): MongoCollection<Document> = mockk {
        every { find(capture(filters)) } returnsMany reads.map { documents ->
            mockk<FindIterable<Document>> {
                every { projection(capture(projections)) } returns this
                every { cursor() } returns cursorOf(documents)
            }
        }
    }

    private fun cursorOf(documents: List<Document>): MongoCursor<Document> {
        val iterator = documents.iterator()
        return mockk(relaxed = true) {
            every { hasNext() } answers { iterator.hasNext() }
            every { next() } answers { iterator.next() }
        }
    }

    private fun stream(id: String, version: Number, tenant: Any?): Document =
        Document("_id", "s-$id-$version-$tenant").append("aggregateId", id).append("version", version)
            .append("tenantId", tenant)

    /** The streams each read asked for, as `<aggregate id>@<version>`. */
    private fun asked(): List<List<String>> = filters.map { filter ->
        val and = filter.toBsonDocument().getArray("\$and").map { it.asDocument() }
        and.first().getString("contextName").value.assert().isEqualTo("example-service")
        // Neither an id nor a version that is a list, which MongoDB matches by any of its elements.
        and.drop(2).assert().isEqualTo(
            listOf("aggregateId", "version").map { field ->
                Document(field, Document("\$not", Document("\$type", "array"))).toBsonDocument()
            },
        )
        and[1].getArray("\$or").map { key ->
            val fields = key.asDocument().getArray("\$and").map { it.asDocument() }
            "${fields[0].getString("aggregateId").value}@${fields[1].getInt32("version").value}"
        }
    }

    @Test
    fun `the tenants at the streams' keys are read a bounded number of keys at a time, without a body`() {
        val collection = collectionOf(
            listOf(stream("o-1", 1, "t1"), stream("o-1", 1, "t2")),
            // Stored as a double, as an old mongo shell saves it, and recording no tenant.
            listOf(stream("o-2", 8.0, "t1"), stream("o-3", 2L, null)),
            emptyList(),
        )
        val keys = listOf("o-1" to 1, "o-1" to 2, "o-1" to 1, "o-2" to 8, "o-3" to 2, "o-4" to 1)
            .map { (id, version) -> NineXStreamKey(id, version) }
        MongoNineXHistories(collection, idsPerRead = 2).tenantsAt("example-service", keys).assert().isEqualTo(
            mapOf(
                NineXStreamKey("o-1", 1) to setOf("t1", "t2"),
                NineXStreamKey("o-2", 8) to setOf("t1"),
                NineXStreamKey("o-3", 2) to setOf(""),
            ),
        )
        asked().assert().containsExactly(listOf("o-1@1", "o-1@2"), listOf("o-2@8", "o-3@2"), listOf("o-4@1"))
        projections.map { it.toBsonDocument().keys.toSet() }.distinct().assert()
            .containsExactly(setOf("aggregateId", "version", "tenantId"))
    }

    @Test
    fun `the event source asks the aggregate's own collection, and none for no key`() {
        val collection = collectionOf(listOf(stream("o-1", 1, "t1")))
        val database = mockk<MongoDatabase>(relaxed = true) {
            every { withCodecRegistry(any()) } returns this
            every { getCollection("order_event_stream") } returns collection
        }
        val source = MongoNineXEventSource(database)
        val order = NineXAggregate("example-service", "order")
        source.tenantsAt(order, emptyList()).assert().isEmpty()
        filters.assert().isEmpty()
        source.tenantsAt(order, listOf(NineXStreamKey("o-1", 1))).assert()
            .isEqualTo(mapOf(NineXStreamKey("o-1", 1) to setOf("t1")))
    }

    @ParameterizedTest(name = "{0} ranges")
    @CsvSource("2, 200", "21474836, 2147483600", "21474837, 2147483647")
    fun `the event source samples a hundred streams for each range, and no more than an Int counts`(
        ranges: Int,
        sampled: Int,
    ) {
        val pipelines = mutableListOf<List<Bson>>()
        val collection = mockk<MongoCollection<Document>> {
            // A collection that holds no stream.
            every { aggregate(capture(pipelines)) } returns mockk<AggregateIterable<Document>>(relaxed = true)
        }
        val database = mockk<MongoDatabase>(relaxed = true) {
            every { withCodecRegistry(any()) } returns this
            every { getCollection("order_event_stream") } returns collection
        }
        MongoNineXEventSource(
            database
        ).idBoundaries(NineXAggregate("example-service", "order"), ranges).assert().isEmpty()
        pipelines.single().first().toBsonDocument().assert()
            .isEqualTo(Document("\$sample", Document("size", sampled)).toBsonDocument())
    }
}
