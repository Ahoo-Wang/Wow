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

import com.mongodb.ExplainVerbosity
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.bson.Document
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * [MongoSnapshotStore.load] takes MongoDB's `_id` fast path on a replica set instead of `IXSCAN` + `FETCH`, and still
 * targets a single shard on a sharded cluster (#8930). [MongoSnapshotStore.loadAll] reads a batch along the `_id`
 * index, or on its keys' shard, and answers the refs asked alone (#10716).
 */
class MongoSnapshotLoadPlanTest {
    @Test
    fun `snapshot load takes _id fast path on a replica set and targets one shard on a sharded cluster`(): Unit =
        runBlocking {
            val dbName = "wow_snap_load_plan_${UUID.randomUUID().toString().take(8)}"
            val database = MongoLogFixture.client.getDatabase(dbName)
            val context = "shop"
            val ref = AggregateType(context, "order").ref("tenant-a", "order-1")
            val record = recordOf(ref)
            try {
                val store = MongoSnapshotStore(MongoLogFixture.client, dbName, context)
                store.save(record).written.assert().isTrue()
                val collectionName = MongoSnapshotStore.collectionName(context, "order")
                val collection = database.getCollection(collectionName)
                if (MongoLogFixture.sharded) {
                    val shards = explainPlan(collection, store.loadFilter(ref))
                        .getList("shards", Document::class.java)
                    shards.assert().hasSize(1)
                    store.load(ref).assert().isEqualTo(record)
                } else {
                    assertReplicaSetFastPath(database, dbName, collectionName, collection, store, record)
                }
            } finally {
                if (!MongoLogFixture.sharded) {
                    database.runCommand(Document("profile", 0))
                }
                database.drop()
            }
        }

    @Test
    fun `a batch load returns the refs asked and saved, by the _id index on a replica set and on one shard`(): Unit =
        runBlocking {
            val dbName = "wow_snap_batch_plan_${UUID.randomUUID().toString().take(8)}"
            val database = MongoLogFixture.client.getDatabase(dbName)
            val type = AggregateType("shop", "order")
            val first = recordOf(type.ref("tenant-a", "order-1"))
            val second = recordOf(type.ref("tenant-a", "order-2"))
            // The tenants and the ids of `first` and `other` also pair as this one, saved and never asked.
            val crossed = recordOf(type.ref("tenant-b", "order-1"))
            val other = recordOf(type.ref("tenant-b", "order-3"))
            val missing = type.ref("tenant-a", "order-9")
            try {
                val store = MongoSnapshotStore(MongoLogFixture.client, dbName, type.context)
                listOf(first, second, crossed, other).forEach { store.save(it).written.assert().isTrue() }

                store.loadAll(emptyList()).assert().isEmpty()
                store.loadAll(listOf(first.ref, first.ref)).assert().isEqualTo(mapOf(first.ref to first))
                store.loadAll(listOf(first.ref, second.ref, first.ref)).assert()
                    .isEqualTo(mapOf(first.ref to first, second.ref to second))
                store.loadAll(listOf(first.ref, other.ref)).assert()
                    .isEqualTo(mapOf(first.ref to first, other.ref to other))
                store.loadAll(listOf(second.ref, missing)).assert().isEqualTo(mapOf(second.ref to second))
                store.loadAll(listOf(missing)).assert().isEmpty()

                val collectionName = MongoSnapshotStore.collectionName(type.context, type.name)
                val collection = database.getCollection(collectionName)
                val batch = listOf(first.ref, other.ref)
                if (MongoLogFixture.sharded) {
                    explainPlan(collection, store.loadAllFilter(batch)).getList("shards", Document::class.java)
                        .assert().hasSize(1)
                } else {
                    assertReplicaSetBatch(collection, store, batch)
                    val finds = profiled(database, dbName, collectionName) {
                        runBlocking {
                            store.loadAll(emptyList())
                            store.loadAll(batch)
                        }
                    }
                    // No refs ask the server nothing: the one find is the batch's.
                    finds.single().get("command", Document::class.java).get("filter", Document::class.java)
                        .keys.assert().containsExactly(MongoSnapshotStore.ID)
                }
            } finally {
                if (!MongoLogFixture.sharded) {
                    database.runCommand(Document("profile", 0))
                }
                database.drop()
            }
        }

    /** [batch], every ref of it saved, is read along the `_id` index: no document beyond its own. */
    private fun assertReplicaSetBatch(
        collection: MongoCollection<Document>,
        store: MongoSnapshotStore,
        batch: List<AggregateRef>,
    ) {
        val explain = collection.find(store.loadAllFilter(batch)).explain(ExplainVerbosity.EXECUTION_STATS)
        explain.get("queryPlanner", Document::class.java).get("winningPlan", Document::class.java).toJson().assert()
            .contains("\"stage\": \"IXSCAN\"")
            .contains("\"indexName\": \"_id_\"")
        val stats = explain.get("executionStats", Document::class.java)
        stats.getInteger("nReturned").assert().isEqualTo(batch.size)
        stats.getInteger("totalDocsExamined").assert().isEqualTo(batch.size)
    }

    private fun recordOf(ref: AggregateRef) = SnapshotRecord(
        ref = ref,
        version = 3,
        schemaFingerprint = "fp-1",
        state = """{"total":42}""",
        firstEventTime = 100L,
        lastEventTime = 300L,
        appendId = "append-3",
    )

    private fun assertReplicaSetFastPath(
        database: MongoDatabase,
        dbName: String,
        collectionName: String,
        collection: MongoCollection<Document>,
        store: MongoSnapshotStore,
        record: SnapshotRecord,
    ) {
        val ref = record.ref
        val explain = collection.find(store.loadFilter(ref)).explain(ExplainVerbosity.EXECUTION_STATS)
        val stage = explain.get("queryPlanner", Document::class.java)
            .get("winningPlan", Document::class.java)
            .getString("stage")
        stage.assert().isIn("IDHACK", "EXPRESS_IXSCAN")
        val stats = explain.get("executionStats", Document::class.java)
        stats.getInteger("totalKeysExamined").assert().isEqualTo(1)
        stats.getInteger("totalDocsExamined").assert().isEqualTo(1)

        val compound = Filters.and(
            Filters.eq(MongoSnapshotStore.ID, MongoSnapshotStore.keyOf(ref)),
            Filters.eq(MongoSnapshotStore.TENANT_ID, ref.tenantId),
            Filters.eq(MongoSnapshotStore.AGGREGATE_ID, ref.id),
        )
        explainPlan(collection, compound).getString("stage").assert().isEqualTo("FETCH")

        var loaded: SnapshotRecord? = null
        val finds = profiled(database, dbName, collectionName) {
            runBlocking { loaded = store.load(ref) }
        }
        loaded.assert().isEqualTo(record)
        val profile = finds.single()
        val summary = profile.getString("planSummary")
        (summary == "IDHACK" || summary.startsWith("EXPRESS_IXSCAN")).assert()
            .describedAs("Expected _id fast path planSummary, got: $summary")
            .isTrue()
        profile.get("command", Document::class.java)
            .get("filter", Document::class.java)
            .keys.assert().containsExactly(MongoSnapshotStore.ID)
    }

    private fun explainPlan(collection: MongoCollection<Document>, filter: org.bson.conversions.Bson): Document =
        collection.find(filter).explain(ExplainVerbosity.EXECUTION_STATS)
            .get("queryPlanner", Document::class.java)
            .get("winningPlan", Document::class.java)

    private fun profiled(database: MongoDatabase, dbName: String, collection: String, block: () -> Unit): List<Document> {
        database.runCommand(Document("profile", 0))
        database.getCollection("system.profile").drop()
        database.runCommand(Document("profile", 2))
        block()
        database.runCommand(Document("profile", 0))
        return database.getCollection("system.profile")
            .find(Document("op", "query").append("ns", "$dbName.$collection"))
            .toList()
    }
}
