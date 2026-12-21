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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.access.AccessRule
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.clickhouse.sink.AccessColumns
import me.ahoo.wow.clickhouse.sink.AggregateSinkOptions
import me.ahoo.wow.clickhouse.sink.ClickHouseRows
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkSchema
import me.ahoo.wow.clickhouse.sink.FlatColumn
import me.ahoo.wow.clickhouse.sink.FlatLineage
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.dataset.QueryDatasetBuilder
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.error.QueryError
import me.ahoo.wow.query.policy.AccessPolicies
import me.ahoo.wow.query.policy.AccessQueryPolicy
import me.ahoo.wow.query.policy.DatasetAccessSourceResolver
import me.ahoo.wow.query.policy.OwnerRestrictions
import me.ahoo.wow.query.policy.QueryOwnership
import me.ahoo.wow.query.policy.ScopeQueryPolicy
import me.ahoo.wow.query.policy.SourceAccessDecision
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows

/**
 * End-to-end Docker ClickHouse verification of wide-table views with inlined hidden `__access_*` columns and
 * single-aggregate `_state_flat` direct pushdown.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClickHouseJoinAccessIntegrationTest {
    private data class OrderState(val id: String)
    private data class CustomerState(val id: String)
    private data class StoreState(val id: String)

    private val db = "wow_join_access_it"
    private val orderType = AggregateType("shop", "order")
    private val customerType = AggregateType("crm", "customer")
    private val storeType = AggregateType("org", "store")

    private val deptAttr: AccessAttribute.Single<OrderState, String> =
        AccessAttribute.single("department", String::class.java)
    private val regionAttr: AccessAttribute.Single<CustomerState, String> =
        AccessAttribute.single("region", String::class.java)
    private val storeRegionAttr: AccessAttribute.Single<StoreState, String> =
        AccessAttribute.single("region", String::class.java)

    private val orderPolicy = accessPolicy<OrderState> {
        read(deptAttr eq callerClaim("dept"))
        write(denyAll())
    }
    private val orderRule = orderPolicy.readRule!!
    private val customerRule = accessPolicy<CustomerState> {
        read(regionAttr eq callerClaim("region"))
        write(denyAll())
    }.readRule!!
    private val storeRule = accessPolicy<StoreState> {
        read(storeRegionAttr eq callerClaim("region"))
        write(denyAll())
    }.readRule!!

    private val orderIdAsc = listOf(Sort(QueryField("order_id"), Sort.Direction.ASC))
    private val alice = QueryCaller.of(
        Caller.of(
            subject = "alice",
            tenantId = "t1",
            attributes = mapOf("dept" to listOf("sales"), "region" to listOf("east")),
        ),
    )

    @BeforeAll
    fun setupTables() {
        ClickHouseContainers.execute("CREATE DATABASE IF NOT EXISTS $db")
        val (orderSchema, customerSchema, storeSchema) = createBaseTables()
        seedRows(orderSchema, customerSchema, storeSchema)
        createJoinViews()
    }

    private fun createBaseTables(): Triple<ClickHouseSinkSchema, ClickHouseSinkSchema, ClickHouseSinkSchema> {
        val orderSchema = ClickHouseSinkSchema(
            type = orderType,
            database = db,
            aggregate = AggregateSinkOptions(history = false),
            flatColumns = listOf(
                FlatColumn("customer_id", "String", "JSONExtractString(state, 'customer_id')", "customer_id"),
                FlatColumn("store_id", "String", "JSONExtractString(state, 'store_id')", "store_id"),
                FlatColumn("amount", "Int64", "JSONExtractInt(state, 'amount')", "amount"),
            ),
            accessColumns = AccessColumns.of(
                listOf(AccessAttributeManifest("department", AccessAttributeManifest.Type.STRING)),
            ),
        )
        val customerSchema = ClickHouseSinkSchema(
            type = customerType,
            database = db,
            aggregate = AggregateSinkOptions(history = false),
            flatColumns = listOf(
                FlatColumn("vip_level", "String", "JSONExtractString(state, 'vip_level')", "vip_level"),
            ),
            accessColumns = AccessColumns.of(
                listOf(AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING)),
            ),
        )
        val storeSchema = ClickHouseSinkSchema(
            type = storeType,
            database = db,
            aggregate = AggregateSinkOptions(history = false),
            flatColumns = listOf(
                FlatColumn("store_name", "String", "JSONExtractString(state, 'store_name')", "store_name"),
            ),
            accessColumns = AccessColumns.of(
                listOf(AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING)),
            ),
        )
        listOf(orderSchema, customerSchema, storeSchema).forEach { schema ->
            ClickHouseContainers.execute("DROP VIEW IF EXISTS ${schema.qualified(schema.stateFlat)}")
            ClickHouseContainers.execute("DROP TABLE IF EXISTS ${schema.qualified(schema.state)}")
            schema.ddl.forEach(ClickHouseContainers::execute)
            ClickHouseContainers.execute(schema.flatView(FlatLineage.EMPTY.then(schema.flatFingerprint)))
        }
        return Triple(orderSchema, customerSchema, storeSchema)
    }

    private fun seedRows(
        orderSchema: ClickHouseSinkSchema,
        customerSchema: ClickHouseSinkSchema,
        storeSchema: ClickHouseSinkSchema,
    ) {
        // o1 (sales, 100) -> c1 (east, S) + s1; o2 (sales, 200) -> c2 (west, S) + s1 (c2 unauthorized)
        // o3 (sales, 300) -> c_missing (unmatched) + s1; o4 (finance, 400) -> c1 + s1 (o4 unauthorized)
        insertState(
            orderSchema,
            "o1",
            mapOf("customer_id" to "c1", "store_id" to "s1", "amount" to 100),
            mapOf("owner" to "u1", "space" to "s", "department" to "sales"),
        )
        insertState(
            orderSchema,
            "o2",
            mapOf("customer_id" to "c2", "store_id" to "s1", "amount" to 200),
            mapOf("owner" to "u1", "space" to "s", "department" to "sales"),
        )
        insertState(
            orderSchema,
            "o3",
            mapOf("customer_id" to "c_missing", "store_id" to "s1", "amount" to 300),
            mapOf("owner" to "u1", "space" to "s", "department" to "sales"),
        )
        insertState(
            orderSchema,
            "o4",
            mapOf("customer_id" to "c1", "store_id" to "s1", "amount" to 400),
            mapOf("owner" to "u1", "space" to "s", "department" to "finance"),
        )
        insertState(
            customerSchema,
            "c1",
            mapOf("vip_level" to "S"),
            mapOf("owner" to "u1", "space" to "s", "region" to "east"),
        )
        insertState(
            customerSchema,
            "c2",
            mapOf("vip_level" to "S"),
            mapOf("owner" to "u2", "space" to "s", "region" to "west"),
        )
        insertState(
            storeSchema,
            "s1",
            mapOf("store_name" to "West Flagship"),
            mapOf("owner" to "u2", "space" to "s", "region" to "west"),
        )
    }

    private fun createJoinViews() {
        ClickHouseContainers.execute(
            """
            CREATE OR REPLACE VIEW `$db`.`ds_left_orders` AS
            SELECT
                `o`.`tenant_id` AS `tenant_id`,
                `o`.`aggregate_id` AS `order_id`,
                `o`.`amount` AS `amount`,
                `c`.`vip_level` AS `vip_level`,
                if(isNull(`c`.`vip_level`), NULL, concat(`o`.`aggregate_id`, ':', `c`.`vip_level`)) AS `order_vip`,
                `s`.`store_name` AS `store_name`,
                `o`.`access` AS `__access_o__raw`,
                `o`.`access_department` AS `__access_o_department`,
                `c`.`access` AS `__access_c__raw`,
                `c`.`access_region` AS `__access_c_region`
            FROM (SELECT `tenant_id`, `aggregate_id`, `customer_id`, `store_id`, `amount`, `access`, `access_department` FROM `$db`.`shop__order__state` FINAL) AS `o`
            LEFT JOIN (SELECT `tenant_id`, `aggregate_id`, `vip_level`, `access`, `access_region` FROM `$db`.`crm__customer__state` FINAL) AS `c`
                ON `o`.`tenant_id` = `c`.`tenant_id` AND `o`.`customer_id` = `c`.`aggregate_id`
            LEFT JOIN (SELECT `tenant_id`, `aggregate_id`, `store_name` FROM `$db`.`org__store__state` FINAL) AS `s`
                ON `o`.`tenant_id` = `s`.`tenant_id` AND `o`.`store_id` = `s`.`aggregate_id`
            SETTINGS join_use_nulls = 1
            """.trimIndent(),
        )
        ClickHouseContainers.execute(
            """
            CREATE OR REPLACE VIEW `$db`.`ds_inner_orders` AS
            SELECT
                `o`.`tenant_id` AS `tenant_id`,
                `o`.`aggregate_id` AS `order_id`,
                `o`.`amount` AS `amount`,
                `c`.`vip_level` AS `vip_level`,
                `o`.`access` AS `__access_o__raw`,
                `o`.`access_department` AS `__access_o_department`,
                `c`.`access` AS `__access_c__raw`,
                `c`.`access_region` AS `__access_c_region`
            FROM (SELECT `tenant_id`, `aggregate_id`, `customer_id`, `amount`, `access`, `access_department` FROM `$db`.`shop__order__state` FINAL) AS `o`
            INNER JOIN (SELECT `tenant_id`, `aggregate_id`, `vip_level`, `access`, `access_region` FROM `$db`.`crm__customer__state` FINAL) AS `c`
                ON `o`.`tenant_id` = `c`.`tenant_id` AND `o`.`customer_id` = `c`.`aggregate_id`
            """.trimIndent(),
        )
    }

    private fun insertState(
        schema: ClickHouseSinkSchema,
        id: String,
        state: Map<String, Any>,
        access: Map<String, Any>,
    ) {
        val stateNode = WowJson.mapper.valueToTree<tools.jackson.databind.node.ObjectNode>(state)
        val row = StateEventRecord(
            ref = schema.type.ref("t1", id),
            version = 1,
            commandId = "cmd-$id",
            requestId = "req-$id",
            commandType = "test.Create",
            commitTime = 1_760_000_000_000L,
            state = PublishedState(1, "fp-1", stateNode),
            events = listOf(StateEventPayload("created", 1, WowJson.mapper.createObjectNode())),
            access = access,
        )
        val body = ClickHouseRows.bodyOf(listOf(row), history = false).toString(Charsets.UTF_8)
        ClickHouseContainers.execute("INSERT INTO ${schema.qualified(schema.state)} FORMAT JSONEachRow $body")
    }

    private fun gatewayFor(
        dataset: QueryDataset,
        policies: AccessPolicies = AccessPolicies.NONE,
        sourceResolver: DatasetAccessSourceResolver = DatasetAccessSourceResolver.FAIL_CLOSED,
    ) = run {
        val datasets = QueryDatasets(listOf(dataset))
        val bindings = ClickHouseDatasetBindings(ClickHouseContainers.client, ClickHouseDatasetOptions(db))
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
            AccessQueryPolicy(policies, sourceResolver),
        )
        DatasetQueryGateways.of(datasets, catalog, bindings, policies = queryPolicies)[dataset.name]!!
    }

    private fun QueryDatasetBuilder.baseOrderFields(includeExtra: Boolean = false) {
        field("tenant_id") {
            types(QueryValueType.STRING)
            nullable(false)
        }
        field("order_id") {
            types(QueryValueType.STRING)
            nullable(false)
        }
        field("amount") {
            types(QueryValueType.INTEGER)
            nullable(false)
        }
        field("vip_level") {
            types(QueryValueType.STRING)
            nullable(true)
        }
        if (includeExtra) {
            field("order_vip") {
                types(QueryValueType.STRING)
                nullable(true)
            }
            field("store_name") {
                types(QueryValueType.STRING)
                nullable(true)
            }
        }
    }

    private fun primaryOrderSource(dependent: Set<String> = setOf("order_id", "amount")) =
        QueryDatasetAccessSource.of(
            alias = "o",
            aggregate = orderType,
            role = DatasetAccessSourceRole.PRIMARY,
            mode = DatasetJoinAccessMode.RESTRICT,
            allowUnmatched = false,
            accessColumnPrefix = "__access_o_",
            rawAccessColumn = "__access_o__raw",
            dependentColumns = dependent,
            accessRule = orderRule,
            ownership = Ownership.OWNER,
        )

    private fun leftMaskDataset(name: String = "left_mask", withRightRule: Boolean = true) =
        QueryDataset.of(AggregateType("bi", name)) {
            tenant("tenant_id")
            identity("order_id")
            lineage(QueryDatasetLineage.DECLARED)
            storage(WowJson.mapper.createObjectNode().put("table", "$db.ds_left_orders"))
            accessSource(primaryOrderSource(setOf("order_id", "amount", "order_vip")))
            accessSource(
                QueryDatasetAccessSource.of(
                    alias = "c",
                    aggregate = customerType,
                    role = DatasetAccessSourceRole.LEFT,
                    mode = DatasetJoinAccessMode.MASK_COLUMNS,
                    allowUnmatched = true,
                    accessColumnPrefix = "__access_c_",
                    rawAccessColumn = "__access_c__raw",
                    dependentColumns = setOf("vip_level", "order_vip"),
                    accessRule = if (withRightRule) customerRule else null,
                    ownership = Ownership.OWNER,
                ),
            )
            accessSource(
                QueryDatasetAccessSource.of(
                    alias = "s",
                    aggregate = storeType,
                    role = DatasetAccessSourceRole.LEFT,
                    mode = DatasetJoinAccessMode.REFERENCE_ONLY,
                    allowUnmatched = true,
                    dependentColumns = setOf("store_name"),
                    accessRule = storeRule,
                    ownership = Ownership.OWNER,
                ),
            )
            baseOrderFields(includeExtra = true)
        }

    private fun leftRestrictDataset(name: String, allowUnmatched: Boolean, withRightRule: Boolean = true) =
        QueryDataset.of(AggregateType("bi", name)) {
            tenant("tenant_id")
            identity("order_id")
            lineage(QueryDatasetLineage.DECLARED)
            storage(WowJson.mapper.createObjectNode().put("table", "$db.ds_left_orders"))
            accessSource(primaryOrderSource())
            accessSource(
                QueryDatasetAccessSource.of(
                    alias = "c",
                    aggregate = customerType,
                    role = DatasetAccessSourceRole.LEFT,
                    mode = DatasetJoinAccessMode.RESTRICT,
                    allowUnmatched = allowUnmatched,
                    accessColumnPrefix = "__access_c_",
                    rawAccessColumn = "__access_c__raw",
                    dependentColumns = setOf("vip_level"),
                    accessRule = if (withRightRule) customerRule else null,
                ),
            )
            baseOrderFields()
        }

    @Test
    fun `LEFT JOIN MASK_COLUMNS preserves GMV, masks unauthorized right & computed cols, and keeps REFERENCE_ONLY`(): Unit =
        runBlocking {
            val gw = gatewayFor(leftMaskDataset())
            val rows = gw.list(ListQuery(MatchAllFilter, sort = orderIdAsc), alice).toList()
            rows.map { it["order_id"].asString() }.assert().containsExactly("o1", "o2", "o3")
            rows[0]["vip_level"].asString().assert().isEqualTo("S")
            rows[0]["order_vip"].asString().assert().isEqualTo("o1:S")
            rows[0]["store_name"].asString().assert().isEqualTo("West Flagship")
            rows[1]["vip_level"].isNull.assert().isTrue()
            rows[1]["order_vip"].isNull.assert().isTrue()
            rows[1]["store_name"].asString().assert().isEqualTo("West Flagship")
            rows[2]["vip_level"].isNull.assert().isTrue()

            gw.count(CountQuery(MatchAllFilter), alice).count.assert().isEqualTo(3L)
            val totalGmv = gw.aggregate(
                AggregationQuery(
                    filter = MatchAllFilter,
                    metrics = listOf(
                        AggregationMetric.Numeric(
                            AggregationFunction.SUM,
                            AggregationExpression.Field(QueryField("amount")),
                            "gmv",
                        ),
                    ),
                ),
                alice,
            ).toList().single()
            totalGmv["gmv"].asLong().assert().isEqualTo(600L)
        }

    /** A governed primary source of another aggregate than the one the rows are bound to, which grants every row. */
    private fun grantingPrimary() = QueryDatasetAccessSource.of(
        alias = "o",
        aggregate = storeType,
        role = DatasetAccessSourceRole.PRIMARY,
        mode = DatasetJoinAccessMode.RESTRICT,
        allowUnmatched = false,
        accessColumnPrefix = "__access_o_",
        rawAccessColumn = "__access_o__raw",
        accessRule = AccessRule.Allow,
        ownership = Ownership.OWNER,
    )

    /** Rows bound to an order whose policy grants a department, and no governed source that says so. */
    @Test
    fun `a dataset bound to an aggregate is read under its policy beside its sources`(): Unit = runBlocking {
        val orders = AccessPolicies.of(
            manifest = Manifest(
                contexts = listOf(
                    ContextManifest(
                        name = "shop",
                        aggregates = listOf(
                            AggregateManifest(
                                name = "order",
                                state = StateManifest(Manifest.schemaRef("Order")),
                                ownership = Ownership.OWNER,
                                access = listOf(
                                    AccessAttributeManifest("department", AccessAttributeManifest.Type.STRING),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
            contexts = setOf("shop"),
            policies = listOf(orderPolicy),
            aggregatesOf = { listOf(orderType) },
        )
        val sources = leftMaskDataset().scope.accessSources
        mapOf(
            "bound_masked" to sources.filter { it.mode == DatasetJoinAccessMode.MASK_COLUMNS },
            "bound_references" to sources.filter { it.mode == DatasetJoinAccessMode.REFERENCE_ONLY },
            // A governed primary source that grants every order: the aggregate's policy alone leaves the finance one out.
            "bound_both" to sources.map { if (it.role == DatasetAccessSourceRole.PRIMARY) grantingPrimary() else it },
        ).forEach { (name, declared) ->
            val dataset = QueryDataset.of(AggregateType("bi", name)) {
                tenant("tenant_id")
                access("shop.order", "order_id")
                identity("order_id")
                lineage(QueryDatasetLineage.DECLARED)
                storage(WowJson.mapper.createObjectNode().put("table", "$db.ds_left_orders"))
                declared.forEach(::accessSource)
                baseOrderFields(includeExtra = true)
            }
            val rows = gatewayFor(dataset, orders).list(ListQuery(MatchAllFilter, sort = orderIdAsc), alice).toList()
            // o4 is the finance department's.
            rows.map { it["order_id"].asString() }.assert().describedAs(name).containsExactly("o1", "o2", "o3")
            rows[1]["vip_level"].isNull.assert().describedAs(name).isEqualTo(name != "bound_references")
            val gateway = gatewayFor(dataset, orders)
            gateway.count(CountQuery(MatchAllFilter), alice).count.assert().describedAs(name).isEqualTo(3L)
            val sum = AggregationMetric.Numeric(
                AggregationFunction.SUM,
                AggregationExpression.Field(QueryField("amount")),
                "gmv",
            )
            gateway.aggregate(AggregationQuery(filter = MatchAllFilter, metrics = listOf(sum)), alice).toList().single()
                .get("gmv").asLong().assert().describedAs(name).isEqualTo(600L)
        }
    }

    @Test
    fun `LEFT JOIN MASK_COLUMNS blocks probing on WHERE, NOT_EQUAL, GROUP BY, and right-side denial`(): Unit =
        runBlocking {
            val gw = gatewayFor(leftMaskDataset())
            val probed = gw.list(ListQuery(EqualFilter(QueryField("vip_level"), "S")), alice).toList()
            probed.map { it["order_id"].asString() }.assert().containsExactly("o1")

            val notS = gw.list(ListQuery(NotEqualFilter(QueryField("vip_level"), "S"), sort = orderIdAsc), alice)
                .toList()
            notS.map { it["order_id"].asString() }.assert().containsExactly("o2", "o3")

            val grouped = gw.aggregate(
                AggregationQuery(
                    filter = MatchAllFilter,
                    groupBy = listOf(AggregationGroup.Terms.of(QueryField("vip_level"), "vip")),
                    metrics = listOf(
                        AggregationMetric.Numeric(
                            AggregationFunction.SUM,
                            AggregationExpression.Field(QueryField("amount")),
                            "gmv",
                        ),
                    ),
                ),
                alice,
            ).toList().associateBy { if (it["vip"].isNull) null else it["vip"].asString() }
            grouped["S"]!!["gmv"].asLong().assert().isEqualTo(100L)
            grouped[null]!!["gmv"].asLong().assert().isEqualTo(500L)

            val deniedGw = gatewayFor(leftMaskDataset("left_mask_denied", withRightRule = false)) { _, _, _ ->
                SourceAccessDecision(authorized = false, predicate = AccessPredicate.Denied)
            }
            val maskedRows = deniedGw.list(ListQuery(MatchAllFilter, sort = orderIdAsc), alice).toList()
            maskedRows.map { it["order_id"].asString() }.assert().containsExactly("o1", "o2", "o3")
            maskedRows.all { it["vip_level"].isNull }.assert().isTrue()
        }

    @Test
    fun `LEFT JOIN RESTRICT honors allowUnmatched true vs false and returns 403 on right-side denial`(): Unit =
        runBlocking {
            val allowUnmatchedRows = gatewayFor(leftRestrictDataset("left_restrict_true", allowUnmatched = true))
                .list(ListQuery(MatchAllFilter, sort = orderIdAsc), alice)
                .toList()
            allowUnmatchedRows.map { it["order_id"].asString() }.assert().containsExactly("o1", "o3")

            val strictRows = gatewayFor(leftRestrictDataset("left_restrict_false", allowUnmatched = false))
                .list(ListQuery(MatchAllFilter, sort = orderIdAsc), alice)
                .toList()
            strictRows.map { it["order_id"].asString() }.assert().containsExactly("o1")

            val forbiddenGw = gatewayFor(
                leftRestrictDataset("left_restrict_denied", allowUnmatched = true, withRightRule = false),
            ) { _, _, _ ->
                SourceAccessDecision(authorized = false, predicate = AccessPredicate.Denied)
            }
            val denied = assertThrows<RuntimeException> {
                forbiddenGw.list(ListQuery(MatchAllFilter), alice).toList()
            }
            (denied as QueryError).errorCode.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        }

    @Test
    fun `INNER JOIN enforces Policy A AND Policy B`(): Unit = runBlocking {
        val innerDataset = QueryDataset.of(AggregateType("bi", "inner_orders")) {
            tenant("tenant_id")
            identity("order_id")
            lineage(QueryDatasetLineage.DECLARED)
            storage(WowJson.mapper.createObjectNode().put("table", "$db.ds_inner_orders"))
            accessSource(primaryOrderSource())
            accessSource(
                QueryDatasetAccessSource.of(
                    alias = "c",
                    aggregate = customerType,
                    role = DatasetAccessSourceRole.INNER,
                    mode = DatasetJoinAccessMode.RESTRICT,
                    allowUnmatched = false,
                    accessColumnPrefix = "__access_c_",
                    rawAccessColumn = "__access_c__raw",
                    accessRule = customerRule,
                ),
            )
            baseOrderFields()
        }
        val innerRows = gatewayFor(innerDataset).list(ListQuery(MatchAllFilter), alice).toList()
        innerRows.map { it["order_id"].asString() }.assert().containsExactly("o1")
    }

    private fun orderAccessPolicies(): AccessPolicies {
        val orderManifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            name = "order",
                            state = StateManifest(Manifest.schemaRef("Order")),
                            ownership = Ownership.OWNER,
                            access = listOf(
                                AccessAttributeManifest("department", AccessAttributeManifest.Type.STRING),
                            ),
                        ),
                    ),
                ),
            ),
        )
        return AccessPolicies.of(
            manifest = orderManifest,
            contexts = setOf("shop"),
            policies = listOf(orderPolicy),
            aggregatesOf = { listOf(orderType) },
        )
    }

    @Test
    fun `single-aggregate _state_flat pushes access directly without semi-join`(): Unit = runBlocking {
        val flatDataset = QueryDataset.of(AggregateType("bi", "orders_flat")) {
            tenant("tenant_id")
            identity("aggregate_id")
            lineage(QueryDatasetLineage.DECLARED)
            storage(WowJson.mapper.createObjectNode().put("table", "$db.shop__order__state_flat"))
            access("shop.order", "aggregate_id")
            field("tenant_id") { types(QueryValueType.STRING) }
            field("aggregate_id") { types(QueryValueType.STRING) }
            field("amount") { types(QueryValueType.INTEGER) }
        }
        val flatRows = gatewayFor(flatDataset, policies = orderAccessPolicies())
            .list(
                ListQuery(MatchAllFilter, sort = listOf(Sort(QueryField("aggregate_id"), Sort.Direction.ASC))),
                alice,
            )
            .toList()
        flatRows.map { it["aggregate_id"].asString() }.assert().containsExactly("o1", "o2", "o3")
    }

    @Test
    fun `bound _state_flat with active masked source executes via semi-join without unprojected access columns`() {
        runBlocking {
            val maskedFlat = QueryDataset.of(AggregateType("bi", "orders_flat_masked")) {
                tenant("tenant_id")
                identity("aggregate_id")
                lineage(QueryDatasetLineage.DECLARED)
                storage(WowJson.mapper.createObjectNode().put("table", "$db.shop__order__state_flat"))
                access("shop.order", "aggregate_id")
                accessSource(
                    QueryDatasetAccessSource.of(
                        alias = "m",
                        aggregate = customerType,
                        role = DatasetAccessSourceRole.LEFT,
                        mode = DatasetJoinAccessMode.MASK_COLUMNS,
                        allowUnmatched = true,
                        accessColumnPrefix = "access_",
                        rawAccessColumn = "access",
                        dependentColumns = setOf("amount"),
                        accessRule = null,
                    ),
                )
                field("tenant_id") { types(QueryValueType.STRING) }
                field("aggregate_id") { types(QueryValueType.STRING) }
                field("amount") { types(QueryValueType.INTEGER) }
            }
            val rows = gatewayFor(maskedFlat, policies = orderAccessPolicies())
                .list(
                    ListQuery(MatchAllFilter, sort = listOf(Sort(QueryField("aggregate_id"), Sort.Direction.ASC))),
                    alice,
                )
                .toList()
            rows.map { it["aggregate_id"].asString() }.assert().containsExactly("o1", "o2", "o3")
            rows.forEach { it["amount"].isNull.assert().isTrue() }
        }
    }
}
