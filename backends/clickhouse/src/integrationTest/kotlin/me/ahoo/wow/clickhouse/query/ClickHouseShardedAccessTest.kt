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

package me.ahoo.wow.clickhouse.query

import com.clickhouse.client.api.Client
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.Pagination
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.TotalMode
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.clickhouse.sink.AccessColumns
import me.ahoo.wow.clickhouse.sink.AggregateSinkOptions
import me.ahoo.wow.clickhouse.sink.ClickHouseRows
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkSchema
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.DatasetQueryGateway
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.policy.AccessPolicies
import me.ahoo.wow.query.policy.AccessQueryPolicy
import me.ahoo.wow.query.policy.OwnerRestrictions
import me.ahoo.wow.query.policy.QueryOwnership
import me.ahoo.wow.query.policy.ScopeQueryPolicy
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.tck.containers.ClickHouseCluster
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.concurrent.TimeUnit

/**
 * Multi-shard ClickHouse verification of dataset access semi-joins (`GLOBAL IN`) across `Distributed` tables,
 * `FINAL`, tenantless datasets, views over `Distributed`, and node-local `_state` tables (B1-B6).
 *
 * Rows are inserted directly into each shard's local table with every partner on the opposite shard so any
 * shard-local semi-join fails visibly.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClickHouseShardedAccessTest {
    private data class DocumentState(val id: String)

    private val docType = AggregateType("bi", "document")
    private val deptAttr: AccessAttribute.Single<DocumentState, String> =
        AccessAttribute.single("department", String::class.java)
    private val docPolicy = accessPolicy<DocumentState> {
        read(deptAttr eq callerClaim("dept"))
        write(denyAll())
    }
    private val policies: AccessPolicies = AccessPolicies.of(
        manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "bi",
                    aggregates = listOf(
                        AggregateManifest(
                            name = "document",
                            state = StateManifest(Manifest.schemaRef("Document")),
                            ownership = Ownership.TENANT,
                            access = listOf(
                                AccessAttributeManifest("department", AccessAttributeManifest.Type.STRING),
                            ),
                        ),
                    ),
                ),
            ),
        ),
        contexts = setOf("bi"),
        policies = listOf(docPolicy),
        aggregatesOf = { listOf(docType) },
    )

    private val cluster = WowContainers.clickHouseCluster
    private val ch1: Client = clientFor(cluster.first)
    private val ch2: Client = clientFor(cluster.second)

    private val alice = QueryCaller.of(
        Caller.of(subject = "alice", tenantId = "t1", attributes = mapOf("dept" to listOf("sales"))),
    )
    private val defaultTenantAlice = QueryCaller.of(
        Caller.of(subject = "alice", tenantId = Caller.DEFAULT_TENANT, attributes = mapOf("dept" to listOf("sales"))),
    )
    private val byId = listOf(Sort(QueryField("id"), Sort.Direction.ASC))

    private fun clientFor(container: org.testcontainers.clickhouse.ClickHouseContainer): Client = Client.Builder()
        .addEndpoint(container.httpUrl)
        .setUsername(container.username)
        .setPassword(container.password)
        .build()

    private fun execute(client: Client, sql: String) {
        client.execute(sql).get(1, TimeUnit.MINUTES).close()
    }

    private fun executeBoth(sql: String) {
        execute(ch1, sql)
        execute(ch2, sql)
    }

    @BeforeAll
    fun setupCluster() {
        setupDistributedStateDb()
        setupLocalEmptyStateDb()
        setupStaleStateDb()
        setupSameNameShardStateDb()
    }

    @AfterAll
    fun tearDown() {
        listOf(DB_DIST, DB_LOCAL_EMPTY, DB_STALE, DB_SAME_NAME).forEach { db ->
            runCatching { executeBoth("DROP DATABASE IF EXISTS $db") }
        }
        ch1.close()
        ch2.close()
    }

    private fun setupDistributedStateDb() {
        executeBoth("DROP DATABASE IF EXISTS $DB_DIST")
        executeBoth("CREATE DATABASE $DB_DIST")
        val stateSchema = stateSchema(DB_DIST)
        val localStateDdl = stateSchema.ddl.single()
            .replace("`${stateSchema.state}`", "`${stateSchema.state}_local`")
        executeBoth(localStateDdl)
        executeBoth(
            "CREATE TABLE `$DB_DIST`.`${stateSchema.state}` AS `$DB_DIST`.`${stateSchema.state}_local` " +
                "ENGINE = Distributed('${ClickHouseCluster.TWO_SHARDS}', `$DB_DIST`, `${stateSchema.state}_local`, " +
                "sipHash64(tenant_id, aggregate_id))",
        )
        executeBoth("SYSTEM STOP MERGES `$DB_DIST`.`${stateSchema.state}_local`")

        // Partner _state rows are placed on the opposite shard from their dataset rows.
        insertState(ch2, DB_DIST, "${stateSchema.state}_local", "t1", "d1", 1, "finance")
        insertState(ch2, DB_DIST, "${stateSchema.state}_local", "t1", "d1", 2, "sales")
        insertState(ch2, DB_DIST, "${stateSchema.state}_local", "t1", "d2", 1, "sales")
        insertState(ch2, DB_DIST, "${stateSchema.state}_local", "t1", "d2", 2, "finance")
        insertState(ch1, DB_DIST, "${stateSchema.state}_local", "t1", "d3", 1, "sales")
        insertState(ch1, DB_DIST, "${stateSchema.state}_local", "t1", "d4", 1, "finance")

        // Tenantless default-tenant records on opposite shards as well.
        insertState(ch2, DB_DIST, "${stateSchema.state}_local", Caller.DEFAULT_TENANT, "d1", 1, "sales")
        insertState(ch2, DB_DIST, "${stateSchema.state}_local", Caller.DEFAULT_TENANT, "d2", 1, "finance")
        insertState(ch1, DB_DIST, "${stateSchema.state}_local", Caller.DEFAULT_TENANT, "d3", 1, "sales")
        insertState(ch1, DB_DIST, "${stateSchema.state}_local", Caller.DEFAULT_TENANT, "d4", 1, "finance")

        setupDistributedOrderTables()
    }

    private fun setupDistributedOrderTables() {
        // B1: Distributed MergeTree orders
        executeBoth(
            "CREATE TABLE `$DB_DIST`.`orders_local` (tenant_id String, id String, amount Int64) " +
                "ENGINE = MergeTree ORDER BY (tenant_id, id)",
        )
        executeBoth(
            "CREATE TABLE `$DB_DIST`.`orders` AS `$DB_DIST`.`orders_local` " +
                "ENGINE = Distributed('${ClickHouseCluster.TWO_SHARDS}', `$DB_DIST`, `orders_local`, " +
                "sipHash64(tenant_id, id))",
        )
        execute(ch1, "INSERT INTO `$DB_DIST`.`orders_local` VALUES ('t1', 'd1', 100), ('t1', 'd2', 200)")
        execute(ch2, "INSERT INTO `$DB_DIST`.`orders_local` VALUES ('t1', 'd3', 300), ('t1', 'd4', 400)")

        // B2a: Distributed ReplacingMergeTree (FINAL) orders
        executeBoth(
            "CREATE TABLE `$DB_DIST`.`orders_final_local` (tenant_id String, id String, ver UInt32, amount Int64) " +
                "ENGINE = ReplacingMergeTree(ver) ORDER BY (tenant_id, id)",
        )
        executeBoth(
            "CREATE TABLE `$DB_DIST`.`orders_final` AS `$DB_DIST`.`orders_final_local` " +
                "ENGINE = Distributed('${ClickHouseCluster.TWO_SHARDS}', `$DB_DIST`, `orders_final_local`, " +
                "sipHash64(tenant_id, id))",
        )
        executeBoth("SYSTEM STOP MERGES `$DB_DIST`.`orders_final_local`")
        execute(
            ch1,
            "INSERT INTO `$DB_DIST`.`orders_final_local` VALUES " +
                "('t1', 'd1', 1, 999), ('t1', 'd1', 2, 100), ('t1', 'd2', 1, 200)",
        )
        execute(
            ch2,
            "INSERT INTO `$DB_DIST`.`orders_final_local` VALUES " +
                "('t1', 'd3', 1, 888), ('t1', 'd3', 2, 300), ('t1', 'd4', 1, 400)",
        )

        // B2b: Distributed tenantless orders
        executeBoth(
            "CREATE TABLE `$DB_DIST`.`orders_tenantless_local` (id String, amount Int64) " +
                "ENGINE = MergeTree ORDER BY id",
        )
        executeBoth(
            "CREATE TABLE `$DB_DIST`.`orders_tenantless` AS `$DB_DIST`.`orders_tenantless_local` " +
                "ENGINE = Distributed('${ClickHouseCluster.TWO_SHARDS}', `$DB_DIST`, `orders_tenantless_local`, " +
                "sipHash64(id))",
        )
        execute(ch1, "INSERT INTO `$DB_DIST`.`orders_tenantless_local` VALUES ('d1', 100), ('d2', 200)")
        execute(ch2, "INSERT INTO `$DB_DIST`.`orders_tenantless_local` VALUES ('d3', 300), ('d4', 400)")

        // B6: local orders on ch1 joined against Distributed _state
        execute(
            ch1,
            "CREATE TABLE `$DB_DIST`.`orders_local_only` (tenant_id String, id String, amount Int64) " +
                "ENGINE = MergeTree ORDER BY (tenant_id, id)",
        )
        execute(
            ch1,
            "INSERT INTO `$DB_DIST`.`orders_local_only` VALUES " +
                "('t1', 'd1', 100), ('t1', 'd2', 200), ('t1', 'd3', 300), ('t1', 'd4', 400)",
        )
    }

    private fun setupLocalEmptyStateDb() {
        executeBoth("DROP DATABASE IF EXISTS $DB_LOCAL_EMPTY")
        executeBoth("CREATE DATABASE $DB_LOCAL_EMPTY")
        val stateSchema = stateSchema(DB_LOCAL_EMPTY)
        stateSchema.ddl.forEach(::executeBoth)
        // Only ch1 holds the local _state rows; ch2's local _state table exists and is empty.
        insertState(ch1, DB_LOCAL_EMPTY, stateSchema.state, "t1", "d1", 1, "sales")
        insertState(ch1, DB_LOCAL_EMPTY, stateSchema.state, "t1", "d2", 1, "finance")
        insertState(ch1, DB_LOCAL_EMPTY, stateSchema.state, "t1", "d3", 1, "sales")
        insertState(ch1, DB_LOCAL_EMPTY, stateSchema.state, "t1", "d4", 1, "finance")

        executeBoth(
            "CREATE TABLE `$DB_LOCAL_EMPTY`.`orders_local` (tenant_id String, id String, amount Int64) " +
                "ENGINE = MergeTree ORDER BY (tenant_id, id)",
        )
        executeBoth(
            "CREATE TABLE `$DB_LOCAL_EMPTY`.`orders` AS `$DB_LOCAL_EMPTY`.`orders_local` " +
                "ENGINE = Distributed('${ClickHouseCluster.TWO_SHARDS}', `$DB_LOCAL_EMPTY`, `orders_local`, " +
                "sipHash64(tenant_id, id))",
        )
        execute(ch1, "INSERT INTO `$DB_LOCAL_EMPTY`.`orders_local` VALUES ('t1', 'd1', 100), ('t1', 'd2', 200)")
        execute(ch2, "INSERT INTO `$DB_LOCAL_EMPTY`.`orders_local` VALUES ('t1', 'd3', 300), ('t1', 'd4', 400)")

        // B5: View over Distributed table, plus GLOBAL LEFT JOIN view over Distributed table
        execute(
            ch1,
            "CREATE VIEW `$DB_LOCAL_EMPTY`.`orders_view` AS " +
                "SELECT tenant_id, id, amount FROM `$DB_LOCAL_EMPTY`.`orders`",
        )
        executeBoth(
            "CREATE TABLE `$DB_LOCAL_EMPTY`.`labels_local` (tenant_id String, id String, label String) " +
                "ENGINE = MergeTree ORDER BY (tenant_id, id)",
        )
        execute(
            ch1,
            "INSERT INTO `$DB_LOCAL_EMPTY`.`labels_local` VALUES ('t1', 'd1', 'L1'), ('t1', 'd3', 'L3')",
        )
        execute(
            ch1,
            "CREATE VIEW `$DB_LOCAL_EMPTY`.`orders_joined_view` AS " +
                "SELECT o.tenant_id AS tenant_id, o.id AS id, o.amount AS amount " +
                "FROM `$DB_LOCAL_EMPTY`.`orders` AS o " +
                "GLOBAL LEFT JOIN `$DB_LOCAL_EMPTY`.`labels_local` AS l " +
                "ON o.tenant_id = l.tenant_id AND o.id = l.id SETTINGS join_use_nulls = 1",
        )
        execute(
            ch1,
            "CREATE VIEW `$DB_DIST`.`orders_view` AS SELECT tenant_id, id, amount FROM `$DB_DIST`.`orders`",
        )
    }

    private fun setupStaleStateDb() {
        executeBoth("DROP DATABASE IF EXISTS $DB_STALE")
        executeBoth("CREATE DATABASE $DB_STALE")
        val stateSchema = stateSchema(DB_STALE)
        stateSchema.ddl.forEach(::executeBoth)
        // ch1 (initiator) revoked d1 (finance); ch2 (remote shard) holds a stale record granting d1 (sales).
        insertState(ch1, DB_STALE, stateSchema.state, "t1", "d1", 2, "finance")
        insertState(ch1, DB_STALE, stateSchema.state, "t1", "d3", 1, "sales")
        insertState(ch2, DB_STALE, stateSchema.state, "t1", "d1", 1, "sales")
        insertState(ch2, DB_STALE, stateSchema.state, "t1", "d3", 1, "sales")

        executeBoth(
            "CREATE TABLE `$DB_STALE`.`orders_local` (tenant_id String, id String, amount Int64) " +
                "ENGINE = MergeTree ORDER BY (tenant_id, id)",
        )
        execute(
            ch1,
            "CREATE TABLE `$DB_STALE`.`orders_one_shard` AS `$DB_STALE`.`orders_local` " +
                "ENGINE = Distributed('${ClickHouseCluster.ONE_SHARD}', `$DB_STALE`, `orders_local`, " +
                "sipHash64(tenant_id, id))",
        )
        execute(
            ch1,
            "CREATE VIEW `$DB_STALE`.`orders_one_shard_view` AS " +
                "SELECT tenant_id, id, amount FROM `$DB_STALE`.`orders_one_shard`",
        )
        execute(ch2, "INSERT INTO `$DB_STALE`.`orders_local` VALUES ('t1', 'd1', 100), ('t1', 'd3', 300)")
    }

    private fun setupSameNameShardStateDb() {
        executeBoth("DROP DATABASE IF EXISTS $DB_SAME_NAME")
        executeBoth("CREATE DATABASE $DB_SAME_NAME")
        val stateSchema = stateSchema(DB_SAME_NAME)
        val localStateDdl = stateSchema.ddl.single()
            .replace("`${stateSchema.state}`", "`${stateSchema.state}_local`")
        executeBoth(localStateDdl)
        // ch1 holds Distributed _state spanning both shards; ch2 also holds a shard-local table named _state containing
        // only ch2's own rows (d1), NOT ch1's rows (d3).
        execute(
            ch1,
            "CREATE TABLE `$DB_SAME_NAME`.`${stateSchema.state}` AS `$DB_SAME_NAME`.`${stateSchema.state}_local` " +
                "ENGINE = Distributed('${ClickHouseCluster.TWO_SHARDS}', `$DB_SAME_NAME`, `${stateSchema.state}_local`, " +
                "sipHash64(tenant_id, aggregate_id))",
        )
        execute(ch2, stateSchema.ddl.single())
        insertState(ch2, DB_SAME_NAME, "${stateSchema.state}_local", "t1", "d1", 1, "sales")
        insertState(ch2, DB_SAME_NAME, stateSchema.state, "t1", "d1", 1, "sales")
        insertState(ch1, DB_SAME_NAME, "${stateSchema.state}_local", "t1", "d3", 1, "sales")

        executeBoth(
            "CREATE TABLE `$DB_SAME_NAME`.`orders_local` (tenant_id String, id String, amount Int64) " +
                "ENGINE = MergeTree ORDER BY (tenant_id, id)",
        )
        execute(
            ch1,
            "CREATE TABLE `$DB_SAME_NAME`.`orders` AS `$DB_SAME_NAME`.`orders_local` " +
                "ENGINE = Distributed('${ClickHouseCluster.TWO_SHARDS}', `$DB_SAME_NAME`, `orders_local`, " +
                "sipHash64(tenant_id, id))",
        )
        execute(
            ch1,
            "CREATE VIEW `$DB_SAME_NAME`.`orders_view` AS " +
                "SELECT tenant_id, id, amount FROM `$DB_SAME_NAME`.`orders`",
        )
        execute(ch1, "INSERT INTO `$DB_SAME_NAME`.`orders_local` VALUES ('t1', 'd1', 100)")
        execute(ch2, "INSERT INTO `$DB_SAME_NAME`.`orders_local` VALUES ('t1', 'd3', 300)")
        execute(
            ch2,
            "INSERT INTO `$DB_SAME_NAME`.`orders_local` " +
                "SELECT 't_other', concat('other_', toString(number)), number FROM numbers(99)",
        )
    }

    private fun stateSchema(db: String) = ClickHouseSinkSchema(
        type = docType,
        database = db,
        aggregate = AggregateSinkOptions(history = false),
        flatColumns = emptyList(),
        accessColumns = AccessColumns.of(
            listOf(AccessAttributeManifest("department", AccessAttributeManifest.Type.STRING)),
        ),
    )

    private fun insertState(
        client: Client,
        db: String,
        table: String,
        tenantId: String,
        id: String,
        version: Int,
        department: String,
    ) {
        val row = StateEventRecord(
            ref = docType.ref(tenantId, id),
            version = version,
            commandId = "cmd-$id-$version",
            requestId = "req-$id-$version",
            commandType = "bi.document.Change",
            commitTime = 1_760_000_000_000L + version,
            state = PublishedState(version, "fp-1", WowJson.mapper.createObjectNode()),
            events = listOf(StateEventPayload("changed", 1, WowJson.mapper.createObjectNode())),
            access = mapOf("owner" to "u1", "space" to "s", "department" to department),
        )
        val body = ClickHouseRows.bodyOf(listOf(row), history = false).toString(Charsets.UTF_8)
        execute(client, "INSERT INTO `$db`.`$table` FORMAT JSONEachRow $body")
    }

    private fun dataset(
        name: String,
        db: String,
        table: String,
        deduplicate: String? = null,
        tenantless: Boolean = false,
    ): QueryDataset = QueryDataset.of(DatasetName.of("bi", name)) {
        if (tenantless) tenantless() else tenant("tenant_id")
        identity("id")
        access("bi.document", "id")
        val storageNode = WowJson.mapper.createObjectNode().put("table", "$db.$table")
        if (deduplicate != null) {
            storageNode.put("deduplicate", deduplicate)
        }
        storage(storageNode)
        if (!tenantless) {
            field("tenant_id") {
                types(QueryValueType.STRING)
                nullable(false)
            }
        }
        field("id") {
            types(QueryValueType.STRING)
            nullable(false)
        }
        field("amount") {
            types(QueryValueType.INTEGER)
            nullable(false)
        }
    }

    private fun gatewayFor(dataset: QueryDataset, stateDb: String): DatasetQueryGateway {
        val datasets = QueryDatasets(listOf(dataset))
        val bindings = ClickHouseDatasetBindings(ch1, ClickHouseDatasetOptions(stateDb))
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = bindings, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val queryPolicies = listOf(
            ScopeQueryPolicy(
                ownerships = QueryOwnership.OWNERS,
                restrictions = OwnerRestrictions.BY_OWNERSHIP,
                access = policies,
            ),
            AccessQueryPolicy(policies),
        )
        return DatasetQueryGateways.of(datasets, catalog, bindings, policies = queryPolicies)[dataset.name]!!
    }

    private suspend fun assertAllQueryKinds(
        gw: DatasetQueryGateway,
        caller: QueryCaller,
        expectedIds: List<String>,
        expectedSum: Long,
    ) {
        val listed = gw.list(ListQuery(MatchAllFilter, sort = byId), caller).toList()
        listed.map { it["id"].asString() }.assert().containsExactlyElementsOf(expectedIds)

        val paged = gw.paged(
            PagedQuery(MatchAllFilter, sort = byId, pagination = Pagination(1, 10), total = TotalMode.EXACT),
            caller,
        )
        paged.total.assert().isEqualTo(expectedIds.size.toLong())
        paged.list.map { it["id"].asString() }.assert().containsExactlyElementsOf(expectedIds)

        gw.count(CountQuery(MatchAllFilter), caller).count.assert().isEqualTo(expectedIds.size.toLong())

        val agg = gw.aggregate(
            AggregationQuery(
                filter = MatchAllFilter,
                metrics = listOf(
                    AggregationMetric.Numeric(
                        AggregationFunction.SUM,
                        AggregationExpression.Field(QueryField("amount")),
                        "total",
                    ),
                ),
            ),
            caller,
        ).toList().single()
        agg["total"].asLong().assert().isEqualTo(expectedSum)

        val cursorIds = mutableListOf<String>()
        var next: String? = null
        do {
            val page = gw.cursor(CursorQuery(MatchAllFilter, sort = byId, size = 1, cursor = next), caller)
            cursorIds += page.list.map { it["id"].asString() }
            next = page.nextCursor
        } while (next != null)
        cursorIds.assert().containsExactlyElementsOf(expectedIds)
    }

    @Test
    fun `B1 Distributed dataset with Distributed _state serves list, counted page, count, aggregate, and cursor page`(): Unit =
        runBlocking {
            val gw = gatewayFor(dataset("b1_orders", DB_DIST, "orders"), DB_DIST)
            assertAllQueryKinds(gw, alice, listOf("d1", "d3"), 400L)
        }

    @Test
    fun `B2 Distributed FINAL and tenantless Distributed datasets with Distributed _state succeed across shards`(): Unit =
        runBlocking {
            val finalGw = gatewayFor(
                dataset("b2_orders_final", DB_DIST, "orders_final", deduplicate = "FINAL"),
                DB_DIST,
            )
            assertAllQueryKinds(finalGw, alice, listOf("d1", "d3"), 400L)

            val tenantlessGw = gatewayFor(
                dataset("b2_orders_tenantless", DB_DIST, "orders_tenantless", tenantless = true),
                DB_DIST,
            )
            assertAllQueryKinds(tenantlessGw, defaultTenantAlice, listOf("d1", "d3"), 400L)
        }

    @Test
    fun `B3 Distributed dataset with node-local _state empty on remote shard preserves remote rows`(): Unit =
        runBlocking {
            val gw = gatewayFor(dataset("b3_orders", DB_LOCAL_EMPTY, "orders"), DB_LOCAL_EMPTY)
            assertAllQueryKinds(gw, alice, listOf("d1", "d3"), 400L)
        }

    @Test
    fun `B4 single-remote-shard Distributed dataset with stale granting _state on remote shard honors initiator revocation`(): Unit =
        runBlocking {
            val gw = gatewayFor(dataset("b4_orders", DB_STALE, "orders_one_shard"), DB_STALE)
            assertAllQueryKinds(gw, alice, listOf("d3"), 300L)
        }

    @Test
    fun `B5 view over Distributed table preserves remote rows with local _state, Distributed _state, stale _state, and GLOBAL LEFT JOIN view`(): Unit =
        runBlocking {
            val localEmptyGw = gatewayFor(dataset("b5_orders_view", DB_LOCAL_EMPTY, "orders_view"), DB_LOCAL_EMPTY)
            assertAllQueryKinds(localEmptyGw, alice, listOf("d1", "d3"), 400L)

            val joinedViewGw = gatewayFor(
                dataset("b5_orders_joined_view", DB_LOCAL_EMPTY, "orders_joined_view"),
                DB_LOCAL_EMPTY,
            )
            assertAllQueryKinds(joinedViewGw, alice, listOf("d1", "d3"), 400L)

            val distViewGw = gatewayFor(dataset("b5_orders_view_dist", DB_DIST, "orders_view"), DB_DIST)
            assertAllQueryKinds(distViewGw, alice, listOf("d1", "d3"), 400L)

            val staleViewGw = gatewayFor(dataset("b5_orders_stale_view", DB_STALE, "orders_one_shard_view"), DB_STALE)
            assertAllQueryKinds(staleViewGw, alice, listOf("d3"), 300L)

            val sameNameViewGw = gatewayFor(
                dataset("b5_orders_same_name_view", DB_SAME_NAME, "orders_view"),
                DB_SAME_NAME,
            )
            assertAllQueryKinds(sameNameViewGw, alice, listOf("d1", "d3"), 400L)
        }

    @Test
    fun `B6 local dataset with Distributed _state serves all granted rows and preserves GLOBAL IN primary-key pruning`(): Unit =
        runBlocking {
            val gw = gatewayFor(dataset("b6_orders_local", DB_DIST, "orders_local_only"), DB_DIST)
            assertAllQueryKinds(gw, alice, listOf("d1", "d3"), 400L)

            // Verify GLOBAL IN preserves MergeTree primary-key granule pruning on a multi-granule local table.
            execute(ch1, "DROP TABLE IF EXISTS `$DB_DIST`.`pruned_local`")
            execute(
                ch1,
                "CREATE TABLE `$DB_DIST`.`pruned_local` (tenant_id String, id String, amount Int64) " +
                    "ENGINE = MergeTree ORDER BY (tenant_id, id) SETTINGS index_granularity = 1",
            )
            execute(
                ch1,
                "INSERT INTO `$DB_DIST`.`pruned_local` " +
                    "SELECT 't1', concat('d', toString(number)), number FROM numbers(64)",
            )
            val globalExplain = ch1.queryAll(
                "EXPLAIN indexes = 1 SELECT id FROM `$DB_DIST`.`pruned_local` " +
                    "WHERE (`tenant_id`, `id`) GLOBAL IN (" +
                    "SELECT tenant_id, aggregate_id FROM `$DB_DIST`.`bi__document__state` FINAL " +
                    "WHERE tenant_id IN ('t1') AND access != '' AND `access_department` IN ('sales')) " +
                    "SETTINGS ${ClickHouseDatasetAccess.PUSH_PREDICATE_AST_SETTING} = 0",
            ).joinToString("\n") { it.getString(1) }
            val plainExplain = ch1.queryAll(
                "EXPLAIN indexes = 1 SELECT id FROM `$DB_DIST`.`pruned_local` " +
                    "WHERE (`tenant_id`, `id`) IN (" +
                    "SELECT tenant_id, aggregate_id FROM `$DB_DIST`.`bi__document__state` FINAL " +
                    "WHERE tenant_id IN ('t1') AND access != '' AND `access_department` IN ('sales'))",
            ).joinToString("\n") { it.getString(1) }
            globalExplain.assert().contains("PrimaryKey").contains("in 2-element set").contains("Granules: 4/64")
            globalExplain.assert().isEqualTo(plainExplain)
        }

    private companion object {
        const val DB_DIST = "wow_sharded_access_dist"
        const val DB_LOCAL_EMPTY = "wow_sharded_access_local_empty"
        const val DB_STALE = "wow_sharded_access_stale"
        const val DB_SAME_NAME = "wow_sharded_access_same_name"
    }
}
