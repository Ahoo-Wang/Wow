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

package me.ahoo.wow.postgres.query

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.postgres.AggregateLogTable
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.ManifestQuerySchemaSource
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import org.junit.jupiter.api.Test

/**
 * Whether an index backs a sort (#7588): a field that leads, after the tenant, an index the model declares
 * (`x-wow-index`, an access attribute's) or one the table's own DDL creates; any other is sorted without one.
 */
class PostgresSortIndexedTest {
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

    private val snapshot: QueryModelSchema by lazy {
        runBlocking {
            DefaultQueryModelSchemaProvider(
                QuerySchemaContext(QueryModelRef.Snapshot(type)),
                listOf(ManifestQuerySchemaSource(manifest)),
                PostgresSnapshotStorageAdapter,
            ).schema()
        }
    }

    private val events: QueryModelSchema by lazy {
        runBlocking {
            QueryModelCompiler.of(events = EventsQuerySchemas(manifest))
                .compile(QuerySchemaContext(QueryModelRef.Events(type)), PostgresEventStorageAdapter)
                .schema()
        }
    }

    private fun QueryModelSchema.sortIndexed(path: String): Boolean? = field(QueryField(path))?.sortIndexed()

    @Test
    fun `a snapshot sort is indexed when its field leads a declared index or one of the table's own`() {
        // Declared: the index's leading key, not its second; an access attribute is indexed on its own.
        snapshot.sortIndexed("state.status").assert().isEqualTo(true)
        snapshot.sortIndexed("state.createdAt").assert().isEqualTo(false)
        snapshot.sortIndexed("state.note").assert().isEqualTo(false)
        snapshot.sortIndexed("access.region").assert().isEqualTo(true)
        // The table's own: its key and its two scope indexes, each led by the tenant.
        listOf("tenantId", "aggregateId", "ownerId", "spaceId").forEach {
            snapshot.sortIndexed(it).assert().isEqualTo(true)
        }
        listOf("version", "firstEventTime", "lastEventTime").forEach {
            snapshot.sortIndexed(it).assert().isEqualTo(false)
        }
    }

    @Test
    fun `an events sort is indexed when its field leads an access attribute's index or one of the log table's own`() {
        // The log's own: its version key and its request key, each led by the tenant.
        listOf("tenantId", "aggregateId", "requestId").forEach { events.sortIndexed(it).assert().isEqualTo(true) }
        // Each access attribute's index on the log, the built-in owner and space among them.
        listOf("access.owner", "access.space", "access.region").forEach {
            events.sortIndexed(it).assert().isEqualTo(true)
        }
        listOf("version", "commitTime", "commandType").forEach { events.sortIndexed(it).assert().isEqualTo(false) }
    }

    @Test
    fun `the indexes a snapshot sort and an events sort count as the tables' own are those their DDL creates`() {
        // Every column the DDL's keys and indexes lead with, after the tenant, the tenant itself among them.
        fun leading(ddl: String): Set<String> =
            Regex("""(?:PRIMARY KEY|UNIQUE|ON "[^"]+") \(([^)]*)\)""").findAll(ddl).mapNotNull { match ->
                val columns = match.groupValues[1].split(',').map { it.trim().substringBefore(' ') }
                if (columns.first() == "tenant_id") columns.take(2) else null
            }.flatten().toSet()
        fun indexed(schema: QueryModelSchema, columns: Map<String, String>): Set<String> =
            columns.filter { (field, _) -> schema.sortIndexed(field) == true }.values.toSet()
        val snapshotColumns = PostgresSnapshotQueryExpressions.COLUMNS
            .filterKeys { snapshot.field(QueryField(it)) != null }
        indexed(snapshot, snapshotColumns).assert()
            .isEqualTo(leading(PostgresSnapshotTables("shop", "order").ddl().joinToString("\n")))
        val logColumns = PostgresEventQueryExpressions.COLUMNS.filterKeys { events.field(QueryField(it)) != null }
        val logDdl = AggregateLogTable("order", "wow_log__shop__order", "\"partitions\"").ddl().joinToString("\n")
        indexed(events, logColumns).assert().isEqualTo(leading(logDdl))
    }
}
