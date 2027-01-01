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

import com.mongodb.client.MongoCollection
import com.mongodb.client.model.Accumulators
import com.mongodb.client.model.Aggregates
import com.mongodb.client.model.Filters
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
import me.ahoo.wow.mongo.query.MongoSnapshotQueryStorage
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.index.QueryIndexDeclaration
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.schema.BeanQuerySchemaSource
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaRegistration
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.querySchema
import me.ahoo.wow.query.store.QueryIndexNames
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.bson.Document
import org.junit.jupiter.api.Test

/**
 * #7425: MongoDB snapshots record declared access attributes held as explicit null in `access_null`, indexed by the
 * managed `access_null_marker` index so a policy's `IS_NULL` count answers index-only (`COUNT_SCAN`, 0 documents read).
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
        appendId = "append-$version",
    )

    private fun marker(collection: MongoCollection<Document>, id: String): List<String>? =
        collection.find(Document("aggregate_id", id)).first()
            ?.getList(MongoSnapshotWrites.ACCESS_NULL, String::class.java)

    /** The aggregation [block] sent to [collection], as the profiler saw it: its command. */
    private suspend fun profiled(collection: MongoCollection<Document>, block: suspend () -> Unit): String {
        val database = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
        database.getCollection("system.profile").drop()
        database.runCommand(Document("profile", 2))
        try {
            block()
        } finally {
            database.runCommand(Document("profile", 0))
        }
        val sent = Filters.and(Filters.eq("ns", collection.namespace.fullName), Filters.exists("command.aggregate"))
        return database.getCollection(
            "system.profile"
        ).find(sent).first()!!.get("command", Document::class.java).toJson()
    }

    private suspend fun schemaOf(type: AggregateType, storage: MongoSnapshotQueryStorage): QueryModelSchema {
        val context = QuerySchemaContext(QueryModelRef.Snapshot(type))
        val declaration = querySchema {
            field("access.region") { types(QueryValueType.STRING) }
            field("access.department") { types(QueryValueType.STRING) }
        }
        return DefaultQueryModelSchemaProvider(
            context,
            listOf(BeanQuerySchemaSource(listOf(QuerySchemaRegistration(context, declaration)))),
            checkNotNull(storage.binding(type)).storage,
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
            .written.assert().isTrue()
        marker(collection, "d-1").assert().containsExactly("department", "region")
        store.save(snapshot(type, "d-1", 2, mapOf("region" to "eu", "department" to null, "level" to 2L)))
            .written.assert().isTrue()
        marker(collection, "d-1").assert().containsExactly("department")
        store.save(snapshot(type, "d-1", 3, mapOf("region" to "eu", "department" to "sales", "level" to 2L)))
            .written.assert().isTrue()
        marker(collection, "d-1").assert().isNull()
        // The rebuild's rewrite writes it too, and saveAll does as well.
        val tag = checkNotNull(store.load(type.ref("tenant", "d-1"))).tag
        store.rewrite(snapshot(type, "d-1", 3, mapOf("region" to "eu", "department" to "sales", "level" to null)), tag)
            .assert().isTrue()
        marker(collection, "d-1").assert().containsExactly("level")
        store.saveAll(listOf(snapshot(type, "d-2", 1, mapOf("region" to null)))).single().written.assert().isTrue()
        marker(collection, "d-2").assert().containsExactly("region")
    }

    @Test
    fun `a declared null pair reads the marker, and its count answers from the managed marker index`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext("markerix")
            val type = AggregateType(context, "document")
            val store = MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, context)
                .also { it.createCollection(type.name) }
            val collection = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
                .getCollection(MongoSnapshotStore.collectionName(context, type.name))
            store.save(
                snapshot(type, "d-1", 1, mapOf("region" to null, "department" to "sales"))
            ).written.assert().isTrue()
            store.save(snapshot(type, "d-2", 1, mapOf("department" to "hr"))).written.assert().isTrue()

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
            val backend = checkNotNull(storage.binding(type)).backend
            // The pair is the marker's equality: the snapshot without the attribute is not a declared null.
            MongoMatchCompiler.compile(admittedCount.query.filter, admittedCount).toBsonDocument().toJson()
                .assert().contains(MongoSnapshotWrites.ACCESS_NULL).doesNotContain("\$exists")
            backend.list(admittedList).toList().map { it.path("aggregateId").stringValue() }
                .assert().containsExactly("d-1")
            backend.count(admittedCount).assert().isEqualTo(1L)

            val plan = QueryIndexPlan.of(
                schema,
                listOf(QueryIndexDeclaration("access_region", listOf("access.region")))
            )
            val indexes = MongoQueryIndexes.plan(context, type.name, plan)
            val marker = indexes.single { it.name.startsWith(MongoQueryIndexes.ACCESS_NULL_INDEX) }.name
            QueryIndexNames.isManaged(marker).assert().isTrue()
            storage.manageIndexes(type.name, indexes).created.assert().contains(marker)

            // Count answers via the marker index: COUNT_SCAN on a replica set, or SHARDING_FILTER -> FETCH -> IXSCAN on a
            // sharded collection where MongoDB filters orphans against the shard key.
            val countPlan = collection.aggregate(
                listOf(
                    Aggregates.match(MongoMatchCompiler.compile(admittedCount.query.filter, admittedCount)),
                    Aggregates.group(null, Accumulators.sum("n", 1)),
                ),
            ).explain().toJson()
            val expectedStage = if (MongoLogFixture.sharded) "IXSCAN" else "COUNT_SCAN"
            countPlan.assert().contains("\"indexName\": \"$marker\"").contains("\"stage\": \"$expectedStage\"")
            // The backend's own count, as the profiler saw it, reads the marker, never `$exists` + `null`: no table falls
            // back to the pair. A mongos keeps no profile.
            if (!MongoLogFixture.sharded) {
                profiled(collection) { backend.count(admittedCount).assert().isEqualTo(1L) }
                    .assert().contains(MongoSnapshotWrites.ACCESS_NULL).doesNotContain("\$exists")
            }
        }

    @Test
    fun `an aggregation metric filter over a declared null pair stays exact`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext("metricnull")
        val type = AggregateType(context, "document")
        val store = MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, context)
        store.save(snapshot(type, "d-1", 1, mapOf("region" to null, "department" to "sales"))).written.assert().isTrue()
        store.save(snapshot(type, "d-2", 1, mapOf("department" to "hr"))).written.assert().isTrue()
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
        val rows = checkNotNull(storage.binding(type)).backend.aggregate(metricQuery, GroupWindow.First(10)).toList()
        rows.single().path("nullRegions").longValue().assert().isEqualTo(1L)
    }
}
