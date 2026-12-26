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

import com.mongodb.MongoClientSettings
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Sorts
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.bson.BsonDocument
import org.bson.BsonInt32
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test

/**
 * Verifies the narrow projections used on conflict lookups and access-walk reads so MongoDB serves covered index
 * queries without fetching full stream documents or `_id` (#9282).
 */
class MongoLogProjectionsTest {
    private val type = AggregateType("shop", "order")
    private val ref = type.ref("tenant-1", "order-1")

    @Test
    fun `currentVersion filters by version gte 1 and projects version without _id`() {
        val capturedFilter = slot<Bson>()
        val capturedSort = slot<Bson>()
        val capturedProjection = slot<Bson>()
        val capturedLimit = slot<Int>()
        var result: Document? = Document(MongoEventLog.VERSION, 7)

        val iterable = mockk<FindIterable<Document>>()
        every { iterable.sort(capture(capturedSort)) } returns iterable
        every { iterable.projection(capture(capturedProjection)) } returns iterable
        every { iterable.limit(capture(capturedLimit)) } returns iterable
        every { iterable.first() } answers { result }

        val committed = mockk<MongoCollection<Document>>()
        every { committed.withTimeout(any(), any()) } returns committed
        every { committed.find(capture(capturedFilter)) } returns iterable

        val collection = mockk<AggregateCollection> {
            every { this@mockk.committed } returns committed
        }
        val lookups = MongoLogLookups(partitions = 4, documents = MongoLogDocuments("shop"))
        val deadline = AppendDeadline(5_000L)

        lookups.currentVersion(collection, ref, deadline).assert().isEqualTo(7)

        val filter = capturedFilter.captured.toBsonDocument(Document::class.java, CODEC_REGISTRY)
        val expectedFilter = Filters.and(
            Filters.eq(MongoEventLog.PARTITION, lookups.partitionOf(ref)),
            Filters.eq(MongoEventLog.AGGREGATE_ID, ref.id),
            Filters.eq(MongoEventLog.TENANT_ID, ref.tenantId),
            Filters.gte(MongoEventLog.VERSION, 1),
        ).toBsonDocument(Document::class.java, CODEC_REGISTRY)
        filter.assert().isEqualTo(expectedFilter)
        val expectedSort = Sorts.descending(MongoEventLog.VERSION).toBsonDocument(Document::class.java, CODEC_REGISTRY)
        capturedSort.captured.toBsonDocument(Document::class.java, CODEC_REGISTRY).assert().isEqualTo(expectedSort)
        val expectedProjection = BsonDocument(MongoEventLog.VERSION, BsonInt32(1))
            .append(MongoEventLog.ID, BsonInt32(0))
        capturedProjection.captured.toBsonDocument(Document::class.java, CODEC_REGISTRY)
            .assert().isEqualTo(expectedProjection)
        capturedLimit.captured.assert().isEqualTo(1)

        result = null
        lookups.currentVersion(collection, ref, deadline).assert().isEqualTo(0)
    }

    @Test
    fun `access aggregates and walk exclude _id and unneeded fields`(): Unit = runBlocking {
        val aggProjections = mutableListOf<Bson>()
        val pageDocs = listOf(
            Document(MongoEventLog.AGGREGATE_ID, "order-1").append(MongoEventLog.TENANT_ID, "tenant-1"),
        )
        val committed = mockk<MongoCollection<Document>>()
        every { committed.find(any<Bson>()) } answers {
            iterableOf(pageDocs, aggProjections)
        }
        val aggregateCollection = mockk<AggregateCollection> {
            every { this@mockk.committed } returns committed
        }
        val collections = mockk<MongoLogCollections> {
            every { existing(type) } returns aggregateCollection
            every { registryOf(type) } returns Filters.eq(MongoEventLog.ID, "wow_log__shop__order")
        }

        val walkProjection = slot<Bson>()
        val walk = AccessWalk.first("region:string", mapOf(0 to 5L))
        val walkIterable = mockk<FindIterable<Document>>()
        every { walkIterable.projection(capture(walkProjection)) } returns walkIterable
        every { walkIterable.first() } returns Document(MongoEventLog.ACCESS_WALK, MongoLogAccess.documentOf(walk))
        val walks = mockk<MongoCollection<Document>> {
            every { find(any<Bson>()) } returns walkIterable
        }

        val access = MongoLogAccess(
            mockk(),
            standalone = true,
            Dispatchers.Unconfined,
            collections,
            mockk(relaxed = true),
            walks,
            partitions = 1,
        )
        access.aggregates(type, after = null, limit = 5, point = null).refs.assert().containsExactly(ref)
        aggProjections.single().toBsonDocument(Document::class.java, CODEC_REGISTRY).assert().isEqualTo(
            BsonDocument(MongoEventLog.AGGREGATE_ID, BsonInt32(1))
                .append(MongoEventLog.TENANT_ID, BsonInt32(1))
                .append(MongoEventLog.ID, BsonInt32(0)),
        )

        access.walk(type).assert().isEqualTo(walk)
        walkProjection.captured.toBsonDocument(Document::class.java, CODEC_REGISTRY).assert().isEqualTo(
            BsonDocument(MongoEventLog.ACCESS_WALK, BsonInt32(1)).append(MongoEventLog.ID, BsonInt32(0)),
        )
    }

    @Test
    fun `previousOf projects version and sequence without _id`() {
        val capturedProjection = slot<Bson>()
        val iterable = mockk<FindIterable<Document>>()
        every { iterable.sort(any<Bson>()) } returns iterable
        every { iterable.projection(capture(capturedProjection)) } returns iterable
        every { iterable.limit(1) } returns iterable
        every { iterable.first() } returns Document(MongoEventLog.VERSION, 1).append(MongoEventLog.SEQUENCE, 11L)

        val committed = mockk<MongoCollection<Document>>()
        every { committed.withTimeout(any(), any()) } returns committed
        every { committed.find(any<Bson>()) } returns iterable

        val collection = mockk<AggregateCollection> {
            every { this@mockk.committed } returns committed
        }
        val appender = MongoLogAppender(
            context = "shop",
            partitions = 4,
            sequencer = mockk(relaxed = true),
            collections = mockk(relaxed = true),
            documents = MongoLogDocuments("shop"),
            lookups = MongoLogLookups(4, MongoLogDocuments("shop")),
            lastSequences = LastSequences(16),
            placeholders = mockk(relaxed = true),
        )
        val stream = EventStreamRecord(
            ref = ref,
            version = 2,
            commandId = "cmd-2",
            requestId = "req-2",
            commandType = "shop.order.Update",
            commitTime = 2L,
            events = listOf(EventRecord("shop.order.Updated", 1, "{}")),
            scope = Scope.NONE,
        )

        appender.previousOf(collection, stream, AppendDeadline(5_000L)).assert().isEqualTo(11L)
        capturedProjection.captured.toBsonDocument(Document::class.java, CODEC_REGISTRY).assert().isEqualTo(
            BsonDocument(MongoEventLog.VERSION, BsonInt32(1))
                .append(MongoEventLog.SEQUENCE, BsonInt32(1))
                .append(MongoEventLog.ID, BsonInt32(0)),
        )
    }

    private fun iterableOf(docs: List<Document>, projections: MutableList<Bson>): FindIterable<Document> {
        fun cursor(): MongoCursor<Document> {
            val iterator = docs.iterator()
            return mockk(relaxed = true) {
                every { hasNext() } answers { iterator.hasNext() }
                every { next() } answers { iterator.next() }
            }
        }
        return mockk(relaxed = true) {
            every { sort(any<Bson>()) } returns this
            every { projection(any<Bson>()) } answers {
                projections += firstArg<Bson>()
                this@mockk
            }
            every { limit(any()) } returns this
            every { iterator() } answers { cursor() }
            every { (this@mockk as Iterable<Document>).iterator() } answers { cursor() }
        }
    }

    private companion object {
        val CODEC_REGISTRY = MongoClientSettings.getDefaultCodecRegistry()
    }
}
