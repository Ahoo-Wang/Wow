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

package me.ahoo.wow.mongo.snapshot

import com.mongodb.MongoClientSettings
import com.mongodb.MongoNamespace
import com.mongodb.client.FindIterable
import com.mongodb.client.ListIndexesIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.connection.ClusterConnectionMode
import com.mongodb.connection.ClusterDescription
import com.mongodb.connection.ClusterType
import io.mockk.CapturingSlot
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.mongo.MongoSharding
import me.ahoo.wow.mongo.MongoShards
import me.ahoo.wow.spi.Ddl
import org.bson.BsonDocument
import org.bson.BsonString
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test

/**
 * [MongoSnapshotStore.load] filters by `_id` alone on a replica set or standalone server so MongoDB takes its `_id`
 * fast path, and keeps `tenant_id` and `aggregate_id` on a sharded or load-balanced cluster so `mongos` targets one
 * shard (#8930).
 */
class MongoSnapshotLoadFilterTest {
    private val type = AggregateType("shop", "order")
    private val ref = type.ref("tenant-1", "order-1")
    private val expectedId = BsonDocument("t", BsonString("tenant-1")).append("a", BsonString("order-1"))

    @Test
    fun `replica set and standalone loads filter by _id alone`(): Unit = runBlocking {
        val cases = listOf(
            Case(Document("setName", "rs0"), ClusterType.REPLICA_SET, Ddl.AUTO, MongoSharding.AUTO),
            Case(Document("setName", "rs0"), ClusterType.REPLICA_SET, Ddl.VALIDATE, MongoSharding.AUTO),
            Case(Document("setName", "rs0"), ClusterType.REPLICA_SET, Ddl.NONE, MongoSharding.NONE),
            Case(Document(), ClusterType.STANDALONE, Ddl.NONE, MongoSharding.NONE),
        )
        for (case in cases) {
            val (store, filter) = harness(case)
            store.load(ref).assert().isNull()
            val rendered = filter.captured.toBsonDocument(Document::class.java, CODEC_REGISTRY)
            rendered.assert().isEqualTo(BsonDocument("_id", expectedId))
            rendered.containsKey(MongoSnapshotStore.TENANT_ID).assert().isFalse()
            rendered.containsKey(MongoSnapshotStore.AGGREGATE_ID).assert().isFalse()
        }
    }

    @Test
    fun `sharded and load-balanced loads keep tenant_id and aggregate_id beside _id`(): Unit = runBlocking {
        val expected = Filters.and(
            Filters.eq(MongoSnapshotStore.ID, expectedId),
            Filters.eq(MongoSnapshotStore.TENANT_ID, "tenant-1"),
            Filters.eq(MongoSnapshotStore.AGGREGATE_ID, "order-1"),
        ).toBsonDocument(Document::class.java, CODEC_REGISTRY)
        val cases = listOf(
            Case(Document("msg", "isdbgrid"), ClusterType.SHARDED, Ddl.AUTO, MongoSharding.AUTO),
            Case(Document("msg", "isdbgrid"), ClusterType.SHARDED, Ddl.VALIDATE, MongoSharding.AUTO),
            Case(Document("msg", "isdbgrid"), ClusterType.SHARDED, Ddl.NONE, MongoSharding.NONE),
            Case(Document(), ClusterType.LOAD_BALANCED, Ddl.NONE, MongoSharding.NONE),
        )
        for (case in cases) {
            val (store, filter) = harness(case)
            store.load(ref).assert().isNull()
            filter.captured.toBsonDocument(Document::class.java, CODEC_REGISTRY).assert().isEqualTo(expected)
        }
    }

    @Test
    fun `loadAll filters by _id alone on replica set and includes tenant_id and aggregate_id on sharded clusters`():
        Unit = runBlocking {
        val ref2 = type.ref("tenant-1", "order-2")
        val refOtherTenant = type.ref("tenant-2", "order-3")
        val id2 = BsonDocument("t", BsonString("tenant-1")).append("a", BsonString("order-2"))
        val idOther = BsonDocument("t", BsonString("tenant-2")).append("a", BsonString("order-3"))

        // Replica set: `_id: { $in: [...] }` alone.
        val (rsStore, rsFilter) = harness(
            Case(Document("setName", "rs0"), ClusterType.REPLICA_SET, Ddl.NONE, MongoSharding.NONE),
        )
        rsStore.loadAll(listOf(ref, ref2)).assert().isEmpty()
        rsFilter.captured.toBsonDocument(Document::class.java, CODEC_REGISTRY).assert().isEqualTo(
            Filters.`in`(MongoSnapshotStore.ID, listOf(expectedId, id2))
                .toBsonDocument(Document::class.java, CODEC_REGISTRY),
        )

        // Sharded single ref: exact keyFilter (`_id`, `tenant_id`, `aggregate_id`).
        val (shardedSingle, singleFilter) = harness(
            Case(Document("msg", "isdbgrid"), ClusterType.SHARDED, Ddl.NONE, MongoSharding.NONE),
        )
        shardedSingle.loadAll(listOf(ref)).assert().isEmpty()
        singleFilter.captured.toBsonDocument(Document::class.java, CODEC_REGISTRY).assert().isEqualTo(
            Filters.and(
                Filters.eq(MongoSnapshotStore.ID, expectedId),
                Filters.eq(MongoSnapshotStore.TENANT_ID, "tenant-1"),
                Filters.eq(MongoSnapshotStore.AGGREGATE_ID, "order-1"),
            ).toBsonDocument(Document::class.java, CODEC_REGISTRY),
        )

        // Sharded single-tenant batch: `_id $in`, `tenant_id == t`, `aggregate_id $in`.
        val (shardedTenant, tenantFilter) = harness(
            Case(Document("msg", "isdbgrid"), ClusterType.SHARDED, Ddl.NONE, MongoSharding.NONE),
        )
        shardedTenant.loadAll(listOf(ref, ref2)).assert().isEmpty()
        tenantFilter.captured.toBsonDocument(Document::class.java, CODEC_REGISTRY).assert().isEqualTo(
            Filters.and(
                Filters.`in`(MongoSnapshotStore.ID, listOf(expectedId, id2)),
                Filters.eq(MongoSnapshotStore.TENANT_ID, "tenant-1"),
                Filters.`in`(MongoSnapshotStore.AGGREGATE_ID, listOf("order-1", "order-2")),
            ).toBsonDocument(Document::class.java, CODEC_REGISTRY),
        )

        // Sharded multi-tenant batch: `_id $in`, `tenant_id $in`, `aggregate_id $in`.
        val (shardedMulti, multiFilter) = harness(
            Case(Document("msg", "isdbgrid"), ClusterType.SHARDED, Ddl.NONE, MongoSharding.NONE),
        )
        shardedMulti.loadAll(listOf(ref, refOtherTenant)).assert().isEmpty()
        multiFilter.captured.toBsonDocument(Document::class.java, CODEC_REGISTRY).assert().isEqualTo(
            Filters.and(
                Filters.`in`(MongoSnapshotStore.ID, listOf(expectedId, idOther)),
                Filters.`in`(MongoSnapshotStore.TENANT_ID, listOf("tenant-1", "tenant-2")),
                Filters.`in`(MongoSnapshotStore.AGGREGATE_ID, listOf("order-1", "order-3")),
            ).toBsonDocument(Document::class.java, CODEC_REGISTRY),
        )
    }

    private fun harness(case: Case): Pair<MongoSnapshotStore, CapturingSlot<Bson>> {
        val capturedFilter = slot<Bson>()
        val database = mockDatabase(capturedFilter, sharded = case.hello.getString("msg") == "isdbgrid")
        val admin = mockk<MongoDatabase>(relaxed = true) {
            every { withTimeout(any(), any()) } returns this
            every { runCommand(any<Bson>()) } returns case.hello
        }
        val mode = if (case.clusterType == ClusterType.LOAD_BALANCED) {
            ClusterConnectionMode.LOAD_BALANCED
        } else {
            ClusterConnectionMode.SINGLE
        }
        val client = mockk<MongoClient>(relaxed = true) {
            every { getDatabase("admin") } returns admin
            every { getDatabase("wow") } returns database
            every { clusterDescription } returns ClusterDescription(mode, case.clusterType, emptyList())
        }
        val store = MongoSnapshotStore(
            client = client,
            databaseName = "wow",
            context = "shop",
            dispatcher = Dispatchers.Unconfined,
            ddl = case.ddl,
            sharding = case.sharding,
        )
        return store to capturedFilter
    }

    private fun mockDatabase(capturedFilter: CapturingSlot<Bson>, sharded: Boolean): MongoDatabase {
        val emptyFind = mockk<FindIterable<Document>>(relaxed = true) {
            every { first() } returns null
        }
        val indexDocs = indexDocsFor(sharded)
        val indexListing = mockk<ListIndexesIterable<Document>>()
        every { indexListing.into(any<ArrayList<Document>>()) } answers {
            firstArg<ArrayList<Document>>().apply { addAll(indexDocs) }
        }
        val snapshots = mockk<MongoCollection<Document>>(relaxed = true) {
            every { find(capture(capturedFilter)) } returns emptyFind
            every { namespace } returns MongoNamespace("wow", "wow_snapshot__shop__order")
            every { withTimeout(any(), any()) } returns this
            every { listIndexes() } returns indexListing
        }
        val tables = mockk<MongoCollection<Document>>(relaxed = true) {
            every { find(any<Bson>()) } returns emptyFind
        }
        val formatFind = mockk<FindIterable<Document>>(relaxed = true) {
            every { first() } returns Document("_id", "x").append("version", MongoSnapshotStore.FORMAT)
        }
        val format = mockk<MongoCollection<Document>>(relaxed = true) {
            every { find(any<Bson>()) } returns formatFind
            every { withTimeout(any(), any()) } returns this
        }
        return mockk(relaxed = true) {
            every { withCodecRegistry(any()) } returns this
            every { withReadConcern(any()) } returns this
            every { withWriteConcern(any()) } returns this
            every { withReadPreference(any()) } returns this
            every { withTimeout(any(), any()) } returns this
            every { getCollection(MongoFormat.COLLECTION) } returns format
            every { getCollection(MongoSnapshotStore.TABLES) } returns tables
            every { getCollection(MongoSnapshotStore.collectionName("shop", "order")) } returns snapshots
        }
    }

    private fun indexDocsFor(sharded: Boolean): List<Document> = buildList {
        MongoSnapshotStore.SCOPE_INDEXES.forEach { (name, field) ->
            add(
                Document("name", name)
                    .append("key", Document(MongoSnapshotStore.TENANT_ID, 1).append(field, 1))
                    .append("partialFilterExpression", MongoSnapshotStore.notDeleted()),
            )
        }
        if (sharded) {
            add(
                Document("name", MongoShards.SHARD_KEY)
                    .append(
                        "key",
                        Document(MongoSnapshotStore.TENANT_ID, 1)
                            .append(MongoSnapshotStore.AGGREGATE_ID, "hashed"),
                    ),
            )
        }
    }

    private data class Case(
        val hello: Document,
        val clusterType: ClusterType,
        val ddl: Ddl,
        val sharding: MongoSharding,
    )

    private companion object {
        val CODEC_REGISTRY = MongoClientSettings.getDefaultCodecRegistry()
    }
}
