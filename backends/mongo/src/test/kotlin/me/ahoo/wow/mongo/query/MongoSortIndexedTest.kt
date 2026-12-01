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

package me.ahoo.wow.mongo.query

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.ManifestQuerySchemaSource
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QueryStorageAdapter
import me.ahoo.wow.query.schema.QueryStorageFacts
import org.junit.jupiter.api.Test

/**
 * Whether an index backs a sort (#7588): a field that leads, after the tenant, an index the model declares
 * (`x-wow-index`, an access attribute's) or one the collection's own DDL creates; any other is sorted without one.
 */
class MongoSortIndexedTest {
    private val type = AggregateType("shop", "order")

    /** `shop.order`, whose state declares an index on its status then its creation time, with an access attribute. */
    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "order",
                        state = StateManifest(Manifest.schemaRef("shop.OrderState")),
                        access = listOf(AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING)),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "shop.OrderState" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "status" to mapOf("type" to "string"),
                    "createdAt" to mapOf("type" to "integer", "format" to "int64"),
                    "note" to mapOf("type" to "string"),
                ),
                "x-wow-index" to listOf(
                    mapOf("name" to "ix_order_status", "keys" to listOf("state.status", "state.createdAt")),
                ),
            ),
        ),
    )

    /** A snapshot collection's facts with no index listed and no validator: what the declaration and DDL prove. */
    private object Collection : QueryStorageAdapter {
        override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts =
            MongoQuerySchemaAdapter.facts(logicalSchema, indexes = emptyList(), validatorSchema = null)
    }

    private val snapshot: QueryModelSchema by lazy {
        runBlocking {
            DefaultQueryModelSchemaProvider(
                QuerySchemaContext(type, QueryModel.SNAPSHOT),
                listOf(ManifestQuerySchemaSource(manifest)),
                Collection,
            ).schema()
        }
    }

    private val events: QueryModelSchema by lazy {
        runBlocking {
            QueryModelCompiler.of(events = EventsQuerySchemas(manifest))
                .compile(QuerySchemaContext(type, QueryModel.EVENTS), MongoEventStorageAdapter)
                .schema()
        }
    }

    private fun QueryModelSchema.sortIndexed(path: String): Boolean? = field(QueryField(path))?.sortIndexed()

    @Test
    fun `a snapshot sort is indexed when its field leads a declared index or one of the collection's own`() {
        snapshot.sortIndexed("state.status").assert().isEqualTo(true)
        snapshot.sortIndexed("state.createdAt").assert().isEqualTo(false)
        snapshot.sortIndexed("state.note").assert().isEqualTo(false)
        snapshot.sortIndexed("access.region").assert().isEqualTo(true)
        // The collection's own: its `_id`, `{tenant, aggregate}`, and its two scope indexes, each led by the tenant.
        val own = setOf("tenant_id", "aggregate_id") + MongoSnapshotStore.SCOPE_INDEXES.values
        MongoSnapshotDocuments.PHYSICAL.filterKeys { snapshot.field(QueryField(it)) != null }
            .filter { (field, _) -> snapshot.sortIndexed(field) == true }.values.toSet()
            .assert().isEqualTo(own)
    }

    @Test
    fun `an events sort is indexed when its field leads an access attribute's index, never by the log's own`() {
        // A log collection's own indexes lead with the partition, not the tenant: no system field sorts by one.
        listOf("tenantId", "aggregateId", "requestId", "version", "commitTime").forEach {
            events.sortIndexed(it).assert().isEqualTo(false)
        }
        listOf("access.owner", "access.space", "access.region").forEach {
            events.sortIndexed(it).assert().isEqualTo(true)
        }
    }
}
