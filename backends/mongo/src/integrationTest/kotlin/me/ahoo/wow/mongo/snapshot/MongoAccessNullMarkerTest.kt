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

import com.mongodb.client.MongoClients
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.Accumulators
import com.mongodb.client.model.Aggregates
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Updates
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.DeletionFilter
import me.ahoo.wow.api.query.DeletionState
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.query.MongoMatchCompiler
import me.ahoo.wow.mongo.query.MongoQueryIndexes
import me.ahoo.wow.mongo.query.MongoQueryOptions
import me.ahoo.wow.mongo.query.MongoSnapshotQueryStorage
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.index.QueryIndexDeclaration
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.schema.BeanQuerySchemaSource
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaRegistration
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.querySchema
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.Document
import org.junit.jupiter.api.Test
import org.testcontainers.utility.MountableFile

/**
 * #7425: MongoDB snapshots record declared access attributes held as explicit null in `accessNull`, indexed by
 * `access_null_marker` so a policy's `IS_NULL` count answers index-only (`COUNT_SCAN`, 0 documents read); pre-marker
 * tables fall back to `$exists` + `null` until their one-time backfill marks `wow_snapshot_table.nulls_marked: true`.
 */
class MongoAccessNullMarkerTest {
    private fun snapshot(type: AggregateType, id: String, version: Int, access: Map<String, Any?>) = SnapshotRecord.of(
        type.ref("tenant", id),
        version,
        "fingerprint",
        "{}",
        firstEventTime = 0,
        lastEventTime = version.toLong(),
        access = access,
    )

    private fun marker(collection: MongoCollection<Document>, id: String): List<String>? =
        collection.find(Document("aggregate_id", id)).first()
            ?.getList(MongoSnapshotWrites.ACCESS_NULL, String::class.java)

    private suspend fun schemaOf(type: AggregateType, storage: MongoSnapshotQueryStorage): QueryModelSchema {
        val context = QuerySchemaContext(type, QueryModel.SNAPSHOT)
        val declaration = querySchema {
            field("access.region") { types(QueryValueType.STRING) }
            field("access.department") { types(QueryValueType.STRING) }
        }
        return DefaultQueryModelSchemaProvider(
            context,
            listOf(BeanQuerySchemaSource(listOf(QuerySchemaRegistration(context, declaration)))),
            storage.binding(type)!!.storage,
        ).schema()
    }

    @Test
    fun `each save names the declared nulls, and unsets the marker when there is none`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext("marker")
        val type = AggregateType(context, "document")
        val store = MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, context)
            .also { it.createCollection(type.name) }
        val collection = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            .getCollection(MongoSnapshotStore.collectionName(context, type.name))

        store.save(snapshot(type, "d-1", 1, mapOf("region" to null, "department" to null, "level" to 2L)))
            .assert().isTrue()
        marker(collection, "d-1").assert().containsExactly("department", "region")
        store.save(snapshot(type, "d-1", 2, mapOf("region" to "eu", "department" to null, "level" to 2L)))
            .assert().isTrue()
        marker(collection, "d-1").assert().containsExactly("department")
        store.save(snapshot(type, "d-1", 3, mapOf("region" to "eu", "department" to "sales", "level" to 2L)))
            .assert().isTrue()
        marker(collection, "d-1").assert().isNull()
        // The access walk's rewrite writes it too, and saveAll does as well.
        store.rewrite(snapshot(type, "d-1", 3, mapOf("region" to "eu", "department" to "sales", "level" to null)))
            .assert().isTrue()
        marker(collection, "d-1").assert().containsExactly("level")
        store.saveAll(listOf(snapshot(type, "d-2", 1, mapOf("region" to null)))).single().written.assert().isTrue()
        marker(collection, "d-2").assert().containsExactly("region")
    }

    @Test
    fun `the backfill marks exactly the declared nulls of snapshots written without the marker`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext("backfill")
        val type = AggregateType(context, "document")
        val store = MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, context)
            .also { it.createCollection(type.name) }
        val collection = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            .getCollection(MongoSnapshotStore.collectionName(context, type.name))

        store.save(snapshot(type, "d-1", 1, mapOf("region" to null, "department" to "sales"))).assert().isTrue()
        store.save(snapshot(type, "d-2", 1, mapOf("region" to "eu", "department" to "hr"))).assert().isTrue()
        store.save(snapshot(type, "d-3", 1, mapOf("department" to null))).assert().isTrue()
        // Simulate pre-marker documents, plus a document whose `access` field is missing.
        collection.updateMany(Document(), Document("\$unset", Document(MongoSnapshotWrites.ACCESS_NULL, "")))
        collection.updateOne(Document("aggregate_id", "d-2"), Document("\$unset", Document("access", "")))
        listOf("d-1", "d-2", "d-3").map { marker(collection, it) }.assert().containsExactly(null, null, null)

        MongoAccessNullBackfill.backfill(collection).assert().isEqualTo(2L)
        marker(collection, "d-1").assert().containsExactly("region")
        marker(collection, "d-2").assert().isNull()
        marker(collection, "d-3").assert().containsExactly("department")
        MongoAccessNullBackfill.backfill(collection).assert().isEqualTo(0L)
    }

    @Test
    fun `pre-backfill table falls back to exists and null, manageIndexes backfills once and sets done-flag`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext("doneflag")
            val type = AggregateType(context, "document")
            val database = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            val store = MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, context)
            val collectionName = MongoSnapshotStore.collectionName(context, type.name)
            val collection = database.getCollection(collectionName)

            // Claim the table, then remove `nulls_marked` and `accessNull` to simulate a pre-marker deployment.
            store.claim(type, 1, SnapshotFill.SUBSCRIPTION, lower = false)
            store.save(snapshot(type, "d-1", 1, mapOf("region" to null, "department" to "sales"))).assert().isTrue()
            store.save(snapshot(type, "d-2", 1, mapOf("department" to "hr"))).assert().isTrue()
            collection.updateMany(Document(), Document("\$unset", Document(MongoSnapshotWrites.ACCESS_NULL, "")))
            database.getCollection(MongoSnapshotStore.TABLES)
                .updateOne(Filters.eq("_id", collectionName), Updates.unset(MongoSnapshotTables.NULLS_MARKED))

            val storage = MongoSnapshotQueryStorage(MongoLogFixture.client, MongoLogFixture.DATABASE, context)
            val schema = schemaOf(type, storage)
            val region = QueryField("access.region")
            val pair = AndFilter(
                listOf(
                    TenantIdFilter("tenant"),
                    DeletionFilter(DeletionState.ACTIVE),
                    ExistsFilter(region),
                    IsNullFilter(region),
                ),
            )
            val admittedList = QueryAdmission.Trusted.list(ListQuery(pair, limit = 10), schema)
            val admittedCount = QueryAdmission.Trusted.count(CountQuery(pair), schema)
            val backend = storage.binding(type)!!.backend

            // Before backfill: falls back to `$exists` + `null` so the unmarked pre-marker snapshot is still found.
            backend.list(admittedList).toList().map { it.path("aggregateId").stringValue() }
                .assert().containsExactly("d-1")
            backend.count(admittedCount).assert().isEqualTo(1L)

            // Under ddl: auto, manageIndexes runs the one-time backfill, sets `nulls_marked: true`, and builds index.
            val plan = QueryIndexPlan.of(
                schema,
                listOf(QueryIndexDeclaration("access_region", listOf("access.region")))
            )
            val indexes = MongoQueryIndexes.plan(context, type.name, plan)
            storage.manageIndexes(indexes).created.assert().contains(MongoQueryIndexes.ACCESS_NULL_INDEX)
            MongoSnapshotTables.nullsMarked(database, collectionName).assert().isEqualTo(true)
            marker(collection, "d-1").assert().containsExactly("region")

            // Count now answers via `access_null_marker`: COUNT_SCAN on a replica set, or SHARDING_FILTER -> FETCH ->
            // IXSCAN on a sharded collection where MongoDB filters orphans against the shard key.
            val countPlan = collection.aggregate(
                listOf(
                    Aggregates.match(MongoMatchCompiler.compile(admittedCount.query.filter, admittedCount)),
                    Aggregates.group(null, Accumulators.sum("n", 1)),
                ),
            ).explain().toJson()
            val expectedStage = if (MongoLogFixture.sharded) "IXSCAN" else "COUNT_SCAN"
            countPlan.assert().contains("\"indexName\": \"${MongoQueryIndexes.ACCESS_NULL_INDEX}\"")
                .contains("\"stage\": \"$expectedStage\"")

            // Fresh storage instance sees `nulls_marked: true` and skips backfill on subsequent starts.
            collection.updateOne(
                Document("aggregate_id", "d-1"),
                Document("\$unset", Document(MongoSnapshotWrites.ACCESS_NULL, "")),
            )
            MongoSnapshotQueryStorage(MongoLogFixture.client, MongoLogFixture.DATABASE, context)
                .manageIndexes(indexes).created.assert().isEmpty()
            marker(collection, "d-1").assert().isNull()
        }

    @Test
    fun `an aggregation metric filter over a declared null pair stays exact`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext("metricnull")
        val type = AggregateType(context, "document")
        val store = MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, context)
        store.save(snapshot(type, "d-1", 1, mapOf("region" to null, "department" to "sales"))).assert().isTrue()
        store.save(snapshot(type, "d-2", 1, mapOf("department" to "hr"))).assert().isTrue()
        val storage = MongoSnapshotQueryStorage(MongoLogFixture.client, MongoLogFixture.DATABASE, context)
        val schema = schemaOf(type, storage)
        val region = QueryField("access.region")
        val metricQuery = QueryAdmission.Trusted.aggregate(
            AggregationQuery(
                filter = MatchAllFilter,
                metrics = listOf(
                    AggregationMetric.Count(
                        alias = "nullRegions",
                        filter = AndFilter(listOf(ExistsFilter(region), IsNullFilter(region))),
                    ),
                ),
            ),
            schema,
        )
        val rows = storage.binding(type)!!.backend.aggregate(metricQuery, GroupWindow.First(10)).toList()
        rows.single().path("nullRegions").longValue().assert().isEqualTo(1L)
    }

    @Test
    fun `the published mongosh upgrade statements backfill, index and mark nulls_marked for validate`(): Unit =
        runBlocking {
            WowContainers.newMongo().use { mongo ->
                mongo.start()
                val databaseName = "wow_upgrade_access_null"
                MongoClients.create(mongo.replicaSetUrl).use { client ->
                    val type = AggregateType("shop", "order")
                    val database = client.getDatabase(databaseName)
                    val store = MongoSnapshotStore(client, databaseName, type.context)
                    val collectionName = MongoSnapshotStore.collectionName(type.context, type.name)
                    val collection = database.getCollection(collectionName)

                    store.claim(type, 1, SnapshotFill.SUBSCRIPTION, lower = false)
                    store.save(snapshot(type, "o-1", 1, mapOf("region" to null, "department" to "sales")))
                        .assert().isTrue()
                    store.save(snapshot(type, "o-2", 1, mapOf("region" to "eu", "department" to "hr")))
                        .assert().isTrue()
                    collection.updateMany(
                        Document(),
                        Document("\$unset", Document(MongoSnapshotWrites.ACCESS_NULL, ""))
                    )
                    database.getCollection(MongoSnapshotStore.TABLES)
                        .updateOne(Filters.eq("_id", collectionName), Updates.unset(MongoSnapshotTables.NULLS_MARKED))

                    val storage = MongoSnapshotQueryStorage(
                        client,
                        databaseName,
                        type.context,
                        MongoQueryOptions(Ddl.VALIDATE),
                    )
                    val schema = schemaOf(type, storage)
                    val plan = QueryIndexPlan.of(
                        schema,
                        listOf(QueryIndexDeclaration("access_region", listOf("access.region"))),
                    )
                    val indexes = MongoQueryIndexes.plan(type.context, type.name, plan)
                    storage.manageIndexes(indexes).missing.assert().contains(MongoQueryIndexes.ACCESS_NULL_INDEX)

                    val script = "/tmp/access-null-backfill.js"
                    mongo.copyFileToContainer(MountableFile.forClasspathResource(UPGRADE_SCRIPT), script)
                    val run = mongo.execInContainer("mongosh", "--quiet", databaseName, script)
                    run.exitCode.assert().describedAs(run.stderr).isEqualTo(0)

                    marker(collection, "o-1").assert().containsExactly("region")
                    marker(collection, "o-2").assert().isNull()
                    MongoSnapshotTables.nullsMarked(database, collectionName).assert().isEqualTo(true)
                    // Build the declared attribute index so validate passes cleanly for the whole plan.
                    MongoSnapshotQueryStorage(client, databaseName, type.context)
                        .manageIndexes(indexes.filterNot { it.name == MongoQueryIndexes.ACCESS_NULL_INDEX })
                    storage.manageIndexes(indexes).missing.assert().isEmpty()
                    storage.manageIndexes(indexes).invalid.assert().isEmpty()
                }
            }
        }

    private companion object {
        const val UPGRADE_SCRIPT = "upgrade/access-null-backfill.js"
    }
}
