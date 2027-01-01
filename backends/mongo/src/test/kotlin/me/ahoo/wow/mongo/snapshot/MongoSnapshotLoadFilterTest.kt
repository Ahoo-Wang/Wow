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
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.mongo.MongoFrozenShapeSupport.findIterableOf
import me.ahoo.wow.mongo.MongoSharding
import me.ahoo.wow.mongo.MongoShards
import me.ahoo.wow.mongo.recordedFormats
import me.ahoo.wow.spi.Ddl
import org.bson.BsonDocument
import org.bson.BsonString
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * On a replica set or standalone server, [MongoSnapshotStore.load] filters by `_id` alone so MongoDB takes its `_id`
 * fast path and [MongoSnapshotStore.loadAll] filters by `_id: { $in: [...] }` alone; on a sharded or load-balanced
 * cluster, both carry `tenant_id` and `aggregate_id` so `mongos` routes by shard key instead of scatter-gathering
 * (#8930, #10716).
 */
class MongoSnapshotLoadFilterTest {
    private val type = AggregateType("shop", "order")
    private val ref = type.ref("tenant-1", "order-1")
    private val refSameTenant = type.ref("tenant-1", "order-2")
    private val refSameAggregate = type.ref("tenant-2", "order-1")
    private val refOtherTenant = type.ref("tenant-2", "order-3")
    private val expectedId = BsonDocument("t", BsonString("tenant-1")).append("a", BsonString("order-1"))
    private val idSameTenant = BsonDocument("t", BsonString("tenant-1")).append("a", BsonString("order-2"))
    private val idSameAggregate = BsonDocument("t", BsonString("tenant-2")).append("a", BsonString("order-1"))
    private val idOtherTenant = BsonDocument("t", BsonString("tenant-2")).append("a", BsonString("order-3"))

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
    fun `loadAll filters by _id alone on replica set and uses keyFilter for single-ref sharded batches`(): Unit =
        runBlocking {
            val (rsStore, rsFilter) = harness(
                Case(Document("setName", "rs0"), ClusterType.REPLICA_SET, Ddl.AUTO, MongoSharding.AUTO),
            )
            rsStore.loadAll(listOf(ref, refSameTenant)).assert().isEmpty()
            val renderedRs = rsFilter.captured.toBsonDocument(Document::class.java, CODEC_REGISTRY)
            renderedRs.assert().isEqualTo(
                Filters.`in`(MongoSnapshotStore.ID, listOf(expectedId, idSameTenant))
                    .toBsonDocument(Document::class.java, CODEC_REGISTRY),
            )
            renderedRs.containsKey(MongoSnapshotStore.TENANT_ID).assert().isFalse()
            renderedRs.containsKey(MongoSnapshotStore.AGGREGATE_ID).assert().isFalse()

            val expectedSingle = Filters.and(
                Filters.eq(MongoSnapshotStore.ID, expectedId),
                Filters.eq(MongoSnapshotStore.TENANT_ID, "tenant-1"),
                Filters.eq(MongoSnapshotStore.AGGREGATE_ID, "order-1"),
            ).toBsonDocument(Document::class.java, CODEC_REGISTRY)
            // Single-ref batch on sharded cluster (including sharded = true with UNKNOWN ClusterType) uses keyFilter.
            val singleCases = listOf(
                Case(Document("msg", "isdbgrid"), ClusterType.SHARDED, Ddl.AUTO, MongoSharding.AUTO),
                Case(Document("msg", "isdbgrid"), ClusterType.UNKNOWN, Ddl.AUTO, MongoSharding.AUTO),
            )
            for (case in singleCases) {
                val (store, filter) = harness(case)
                store.loadAll(listOf(ref)).assert().isEmpty()
                filter.captured.toBsonDocument(Document::class.java, CODEC_REGISTRY).assert().isEqualTo(expectedSingle)
            }
        }

    @Test
    fun `loadAll carries tenant_id and aggregate_id predicates for multi-ref sharded batches`(): Unit = runBlocking {
        // Same-tenant batch on sharded cluster uses eq(tenant_id) + in(aggregate_id).
        val (shardedSameTenant, sameTenantFilter) = harness(
            Case(Document("msg", "isdbgrid"), ClusterType.SHARDED, Ddl.NONE, MongoSharding.NONE),
        )
        shardedSameTenant.loadAll(listOf(ref, refSameTenant)).assert().isEmpty()
        sameTenantFilter.captured.toBsonDocument(Document::class.java, CODEC_REGISTRY).assert().isEqualTo(
            Filters.and(
                Filters.`in`(MongoSnapshotStore.ID, listOf(expectedId, idSameTenant)),
                Filters.eq(MongoSnapshotStore.TENANT_ID, "tenant-1"),
                Filters.`in`(MongoSnapshotStore.AGGREGATE_ID, listOf("order-1", "order-2")),
            ).toBsonDocument(Document::class.java, CODEC_REGISTRY),
        )

        // Same-aggregate-id across tenants uses in(tenant_id) + eq(aggregate_id).
        val (shardedSameAgg, sameAggFilter) = harness(
            Case(Document("msg", "isdbgrid"), ClusterType.SHARDED, Ddl.VALIDATE, MongoSharding.AUTO),
        )
        shardedSameAgg.loadAll(listOf(ref, refSameAggregate)).assert().isEmpty()
        sameAggFilter.captured.toBsonDocument(Document::class.java, CODEC_REGISTRY).assert().isEqualTo(
            Filters.and(
                Filters.`in`(MongoSnapshotStore.ID, listOf(expectedId, idSameAggregate)),
                Filters.`in`(MongoSnapshotStore.TENANT_ID, listOf("tenant-1", "tenant-2")),
                Filters.eq(MongoSnapshotStore.AGGREGATE_ID, "order-1"),
            ).toBsonDocument(Document::class.java, CODEC_REGISTRY),
        )

        // Multi-tenant batch on load-balanced topology carries both $in predicates.
        val (lbMulti, multiFilter) = harness(
            Case(Document(), ClusterType.LOAD_BALANCED, Ddl.NONE, MongoSharding.NONE),
        )
        lbMulti.loadAll(listOf(ref, refOtherTenant)).assert().isEmpty()
        multiFilter.captured.toBsonDocument(Document::class.java, CODEC_REGISTRY).assert().isEqualTo(
            Filters.and(
                Filters.`in`(MongoSnapshotStore.ID, listOf(expectedId, idOtherTenant)),
                Filters.`in`(MongoSnapshotStore.TENANT_ID, listOf("tenant-1", "tenant-2")),
                Filters.`in`(MongoSnapshotStore.AGGREGATE_ID, listOf("order-1", "order-3")),
            ).toBsonDocument(Document::class.java, CODEC_REGISTRY),
        )
    }

    @Test
    fun `loadAll of no refs asks the server nothing, and a filter of none is refused`(): Unit = runBlocking {
        for (case in listOf(REPLICA_SET, SHARDED)) {
            val (store, filter) = harness(case, documents = listOf(snapshotDoc(ref)))
            store.loadAll(emptyList()).assert().isEmpty()
            filter.isCaptured.assert().isFalse()
            assertThrows<IllegalArgumentException> { store.loadAllFilter(emptyList()) }
                .message.assert().contains("at least one ref")
        }
    }

    @Test
    fun `loadAll asks a ref given twice once, by keyFilter when it is the only one of a sharded batch`(): Unit =
        runBlocking {
            val (sharded, single) = harness(SHARDED, documents = listOf(snapshotDoc(ref)))
            sharded.loadAll(listOf(ref, ref)).keys.assert().containsExactly(ref)
            rendered(single.captured).assert().isEqualTo(
                rendered(
                    Filters.and(
                        Filters.eq(MongoSnapshotStore.ID, expectedId),
                        Filters.eq(MongoSnapshotStore.TENANT_ID, "tenant-1"),
                        Filters.eq(MongoSnapshotStore.AGGREGATE_ID, "order-1"),
                    ),
                ),
            )

            val (shardedPair, pair) = harness(SHARDED)
            shardedPair.loadAll(listOf(ref, refSameTenant, ref)).assert().isEmpty()
            rendered(pair.captured).assert().isEqualTo(
                rendered(
                    Filters.and(
                        Filters.`in`(MongoSnapshotStore.ID, listOf(expectedId, idSameTenant)),
                        Filters.eq(MongoSnapshotStore.TENANT_ID, "tenant-1"),
                        Filters.`in`(MongoSnapshotStore.AGGREGATE_ID, listOf("order-1", "order-2")),
                    ),
                ),
            )

            val (replicaSet, idOnly) = harness(REPLICA_SET, documents = listOf(snapshotDoc(ref)))
            replicaSet.loadAll(listOf(ref, ref)).keys.assert().containsExactly(ref)
            rendered(idOnly.captured).assert()
                .isEqualTo(rendered(Filters.`in`(MongoSnapshotStore.ID, listOf(expectedId))))
        }

    @Test
    fun `loadAll of several tenants keeps only the refs asked, not the other pairs of their tenants and ids`(): Unit =
        runBlocking {
            // The tenants and the ids of (tenant-1, order-1) and (tenant-2, order-3) also pair as these two.
            val crossed = listOf(type.ref("tenant-1", "order-3"), refSameAggregate)
            val asked = listOf(ref, refOtherTenant)
            for (case in listOf(REPLICA_SET, SHARDED)) {
                val (store, filter) = harness(case, documents = (crossed + asked).map(::snapshotDoc))
                store.loadAll(asked).keys.assert().containsExactlyInAnyOrder(ref, refOtherTenant)
                // The filter itself asks the server for the two keys alone.
                rendered(filter.captured).toJson().assert()
                    .contains(rendered(Filters.`in`(MongoSnapshotStore.ID, listOf(expectedId, idOtherTenant))).inner())
            }
        }

    private fun rendered(filter: Bson): BsonDocument = filter.toBsonDocument(Document::class.java, CODEC_REGISTRY)

    /** The document's JSON without its outer braces: as it reads inside another one. */
    private fun BsonDocument.inner(): String = toJson().removeSurrounding("{", "}")

    private fun snapshotDoc(ref: AggregateRef): Document = Document()
        .append(MongoSnapshotStore.ID, MongoSnapshotStore.keyOf(ref))
        .append(MongoSnapshotStore.TENANT_ID, ref.tenantId)
        .append(MongoSnapshotStore.AGGREGATE_ID, ref.id)
        .append(MongoSnapshotStore.VERSION, 1)
        .append(MongoSnapshotStore.SCHEMA_FINGERPRINT, "fp")
        .append(MongoSnapshotStore.STATE, Document("id", ref.id))
        .append(MongoSnapshotStore.DELETED, false)
        .append(MongoSnapshotStore.FIRST_EVENT_TIME, 10L)
        .append(MongoSnapshotStore.LAST_EVENT_TIME, 20L)
        .append(MongoSnapshotStore.APPEND_ID, "append-1")
        .append(MongoSnapshotStore.ACCESS, Document())
        .append(MongoSnapshotStore.STATE_REVISION, 1)

    /** A store on [case]'s topology whose collection answers any find with [documents], and the filter it was given. */
    private fun harness(
        case: Case,
        documents: List<Document> = emptyList(),
    ): Pair<MongoSnapshotStore, CapturingSlot<Bson>> {
        val capturedFilter = slot<Bson>()
        val database = mockDatabase(capturedFilter, case.hello.getString("msg") == "isdbgrid", documents)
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

    private fun mockDatabase(
        capturedFilter: CapturingSlot<Bson>,
        sharded: Boolean,
        documents: List<Document>,
    ): MongoDatabase {
        val emptyFind = mockk<FindIterable<Document>>(relaxed = true) {
            every { first() } returns null
        }
        val indexDocs = indexDocsFor(sharded)
        val indexListing = mockk<ListIndexesIterable<Document>>()
        every { indexListing.into(any<ArrayList<Document>>()) } answers {
            firstArg<ArrayList<Document>>().apply { addAll(indexDocs) }
        }
        val snapshots = mockk<MongoCollection<Document>>(relaxed = true) {
            every { find(capture(capturedFilter)) } returns findIterableOf(documents)
            every { namespace } returns MongoNamespace("wow", "wow_snapshot__shop__order")
            every { withTimeout(any(), any()) } returns this
            every { listIndexes() } returns indexListing
        }
        val tables = mockk<MongoCollection<Document>>(relaxed = true) {
            every { withReadConcern(any()) } returns this
            every { find(any<Bson>()) } returns emptyFind
        }
        val format = recordedFormats("wow_snapshot__shop__order", MongoSnapshotStore.TABLES)
        return mockk(relaxed = true) {
            every { runCommand(any<Bson>()) } returns Document("setName", "rs0")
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
                    .append(
                        "key",
                        Document(MongoSnapshotStore.TENANT_ID, 1).append(field, 1).append(MongoSnapshotStore.ID, 1),
                    )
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
        val REPLICA_SET = Case(Document("setName", "rs0"), ClusterType.REPLICA_SET, Ddl.AUTO, MongoSharding.AUTO)
        val SHARDED = Case(Document("msg", "isdbgrid"), ClusterType.SHARDED, Ddl.AUTO, MongoSharding.AUTO)
    }
}
