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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.bson.Document
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * [MongoSnapshotStore.load] takes MongoDB's `_id` fast path on a replica set instead of `IXSCAN` + `FETCH`, and still
 * targets a single shard on a sharded cluster (#8930).
 */
class MongoSnapshotLoadPlanTest {
    @Test
    fun `snapshot load takes _id fast path on a replica set and targets one shard on a sharded cluster`(): Unit =
        runBlocking {
            val dbName = "wow_snap_load_plan_${UUID.randomUUID().toString().take(8)}"
            val database = MongoLogFixture.client.getDatabase(dbName)
            val context = "shop"
            val ref = AggregateType(context, "order").ref("tenant-a", "order-1")
            val record = SnapshotRecord(
                ref = ref,
                version = 3,
                schemaFingerprint = "fp-1",
                state = """{"total":42}""",
                firstEventTime = 100L,
                lastEventTime = 300L,
            )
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
