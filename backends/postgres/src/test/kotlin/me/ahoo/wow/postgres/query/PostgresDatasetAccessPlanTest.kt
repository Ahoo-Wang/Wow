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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.IsEmptyFilter
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.postgres.query.PostgresDatasetNullability.NOT_NULL
import me.ahoo.wow.postgres.query.PostgresDatasetNullability.NULLABLE
import me.ahoo.wow.postgres.query.PostgresDatasetNullability.UNPROVEN
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.backend.BackendPage
import me.ahoo.wow.query.backend.CursorPositionCodec
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.dataset.DatasetAccess
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.DefaultDatasetQueryGateway
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.policy.QueryPolicy
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QueryModelSchemaProvider
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.SupportMode
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode
import java.time.Duration

class PostgresDatasetAccessPlanTest {
    private val orderType = AggregateType("shop", "order")
    private val customerType = AggregateType("crm", "customer")
    private val storeType = AggregateType("org", "store")
    private val wideTable = PostgresDatasetTable(
        schema = "bi",
        name = "ds_order_customer",
        columns = listOf(
            PostgresDatasetColumn("tenant_id", "text", NOT_NULL),
            PostgresDatasetColumn("order_id", "text", NOT_NULL),
            PostgresDatasetColumn("amount", "int8", NOT_NULL),
            PostgresDatasetColumn("vip_level", "text", NOT_NULL),
            PostgresDatasetColumn("tags", "_text", NOT_NULL),
            PostgresDatasetColumn("store_name", "text", NULLABLE),
            PostgresDatasetColumn("__access_o__raw", "text", NOT_NULL),
            PostgresDatasetColumn("__access_o_department", "text", NULLABLE),
            PostgresDatasetColumn("__access_o_groups", "_text", NULLABLE),
            PostgresDatasetColumn("__access_o_level", "int8", NULLABLE),
            PostgresDatasetColumn("__access_o_active", "bool", NULLABLE),
            PostgresDatasetColumn("__access_c__raw", "text", NULLABLE),
            PostgresDatasetColumn("__access_c_region", "text", NULLABLE),
        ),
    )

    private fun wideDataset(vararg sources: QueryDatasetAccessSource): QueryDataset =
        QueryDataset.of(AggregateType("bi", "order_customer")) {
            tenant("tenant_id")
            identity("order_id")
            storage(WowJson.mapper.createObjectNode().put("table", "bi.ds_order_customer"))
            sources.forEach(::accessSource)
            field("tenant_id") { types(QueryValueType.STRING) }
            field("order_id") { types(QueryValueType.STRING) }
            field("amount") { types(QueryValueType.INTEGER) }
            field("vip_level") { types(QueryValueType.STRING) }
            field("tags") {
                kind(QueryValueKind.ARRAY)
                items { types(QueryValueType.STRING) }
            }
            field("store_name") {
                types(QueryValueType.STRING)
                nullable(true)
            }
        }

    private fun schemaOf(dataset: QueryDataset, table: PostgresDatasetTable = wideTable): QueryModelSchema {
        val adapter = PostgresDatasetSchemaAdapter(dataset, PostgresDatasetTableMetadata(Duration.ZERO) { table })
        val compiler = QueryModelCompiler.of(datasets = QueryDatasets(listOf(dataset)))
        return runBlocking { compiler.compile(QuerySchemaContext(dataset.name, QueryModel.DATASET), adapter).schema() }
    }

    private fun admitList(
        dataset: QueryDataset,
        schema: QueryModelSchema,
        policyFilter: FilterExpression,
    ): AdmittedQuery<ListQuery> {
        var captured: AdmittedQuery<ListQuery>? = null
        val backend = object : QueryBackend {
            override val aggregateType: AggregateType = dataset.name
            override val cursorPositions: CursorPositionCodec = CursorPositionCodec.EXACT
            override fun stream(query: AdmittedQuery<ListQuery>): Flow<ObjectNode> {
                captured = query
                return emptyFlow()
            }
            override suspend fun page(query: AdmittedQuery<Queryable<*>>, window: PageWindow): BackendPage =
                error("unused")
            override suspend fun count(query: AdmittedQuery<CountQuery>): Long = error("unused")
            override fun aggregate(query: AdmittedQuery<AggregationQuery>, window: GroupWindow): Flow<ObjectNode> =
                error("unused")
        }
        val gw = DefaultDatasetQueryGateway(
            dataset = dataset,
            backend = backend,
            schemaProvider = object : QueryModelSchemaProvider {
                override suspend fun schema(): QueryModelSchema = schema
            },
            policies = listOf(QueryPolicy { _, _ -> policyFilter }),
        )
        runBlocking {
            gw.list(ListQuery(MatchAllFilter), QueryCaller.of(Caller.of(subject = "alice", tenantId = "t1"))).toList()
        }
        return checkNotNull(captured)
    }

    private fun admitAggregate(
        dataset: QueryDataset,
        schema: QueryModelSchema,
        policyFilter: FilterExpression,
        query: AggregationQuery,
    ): AdmittedQuery<AggregationQuery> {
        var captured: AdmittedQuery<AggregationQuery>? = null
        val backend = object : QueryBackend {
            override val aggregateType: AggregateType = dataset.name
            override val cursorPositions: CursorPositionCodec = CursorPositionCodec.EXACT
            override fun stream(query: AdmittedQuery<ListQuery>): Flow<ObjectNode> = error("unused")
            override suspend fun page(query: AdmittedQuery<Queryable<*>>, window: PageWindow): BackendPage =
                error("unused")
            override suspend fun count(query: AdmittedQuery<CountQuery>): Long = error("unused")
            override fun aggregate(query: AdmittedQuery<AggregationQuery>, window: GroupWindow): Flow<ObjectNode> {
                captured = query
                return emptyFlow()
            }
        }
        val gw = DefaultDatasetQueryGateway(
            dataset = dataset,
            backend = backend,
            schemaProvider = object : QueryModelSchemaProvider {
                override suspend fun schema(): QueryModelSchema = schema
            },
            policies = listOf(QueryPolicy { _, _ -> policyFilter }),
        )
        runBlocking { gw.aggregate(query, QueryCaller.of(Caller.of(subject = "alice", tenantId = "t1"))).toList() }
        return checkNotNull(captured)
    }

    @Test
    @Suppress("LongMethod")
    fun `PostgresDatasetAccessPlan compiles MASK_COLUMNS with GMV preservation and anti-probing subquery`() {
        val dataset = wideDataset(
            QueryDatasetAccessSource.of(
                "o",
                orderType,
                DatasetAccessSourceRole.PRIMARY,
                DatasetJoinAccessMode.RESTRICT,
                false,
                "__access_o_",
                "__access_o__raw",
                setOf("order_id", "amount"),
            ),
            QueryDatasetAccessSource.of(
                "c",
                customerType,
                DatasetAccessSourceRole.LEFT,
                DatasetJoinAccessMode.MASK_COLUMNS,
                true,
                "__access_c_",
                "__access_c__raw",
                setOf("vip_level", "tags"),
            ),
            QueryDatasetAccessSource.of(
                "s",
                storeType,
                DatasetAccessSourceRole.LEFT,
                DatasetJoinAccessMode.REFERENCE_ONLY,
                true,
                dependentColumns = setOf("store_name"),
            ),
        )
        val schema = schemaOf(dataset)
        schema.storage.datasetSources.assert().isEqualTo(SupportMode.NATIVE)
        // The current access record of an aggregate the rows are bound to is not read.
        schema.storage.datasetAccess.assert().isEqualTo(SupportMode.NONE)
        schema.field(QueryField("vip_level"))!!.capabilities.assert()
            .doesNotContain(QueryCapability.CURSOR_SORT)
            .contains(QueryCapability.PRESENCE)

        val policyFilter: FilterExpression = AndFilter(
            listOf(
                TenantIdFilter("t1"),
                DatasetAccess.sourceRestriction("o", EqualFilter(QueryField("department"), "sales")),
                DatasetAccess.sourceRestriction("c", InFilter(QueryField("region"), listOf("east"))),
            ),
        )
        val admitted = admitAggregate(
            dataset = dataset,
            schema = schema,
            policyFilter = policyFilter,
            query = AggregationQuery(
                filter = EqualFilter(QueryField("vip_level"), "S"),
                metrics = listOf(
                    AggregationMetric.Numeric(
                        AggregationFunction.SUM,
                        AggregationExpression.Field(QueryField("amount")),
                        "gmv",
                    ),
                ),
            ),
        )
        val stmt = PostgresDatasetAggregationCompiler(dataset, wideTable).compile(admitted, GroupWindow.All)
        stmt.sql.assert()
            .contains("\"__access_o_department\"")
            .contains("CASE WHEN COALESCE(")
            .contains("THEN \"vip_level\" ELSE NULL END AS \"vip_level\"")
            .contains("THEN \"tags\" ELSE ARRAY[]::text[] END AS \"tags\"")
    }

    @Test
    fun `a masked column is known to hold NULL, over a table and over a view alike`() {
        val dataset = wideDataset(
            QueryDatasetAccessSource.of(
                "c",
                customerType,
                DatasetAccessSourceRole.LEFT,
                DatasetJoinAccessMode.MASK_COLUMNS,
                true,
                "__access_c_",
                "__access_c__raw",
                setOf("vip_level"),
            ),
        )
        val view = PostgresDatasetTable(
            wideTable.schema,
            wideTable.name,
            wideTable.columns.values.map { it.copy(nullability = UNPROVEN) },
        )
        listOf(wideTable, view).forEach { table ->
            val schema = schemaOf(dataset, table)
            val admitted = admitList(
                dataset,
                schema,
                DatasetAccess.sourceRestriction("c", EqualFilter(QueryField("region"), "east")),
            )
            val planned = PostgresDatasetAccessPlan.of(dataset, admitted, table, SqlParameters()).effectiveTable
            listOf(PostgresDatasetAccessPlan.effectiveTable(dataset, table), planned).forEach { effective ->
                val masked = effective.column("vip_level")
                masked.nullability.assert().isEqualTo(NULLABLE)
                effective.column("order_id").assert().isEqualTo(table.column("order_id"))
                with(PostgresDatasetSchemaAdapter) { masked.capabilities() }.assert()
                    .contains(QueryCapability.PRESENCE)
                    .doesNotContain(QueryCapability.CURSOR_SORT)
            }
            checkNotNull(schema.field(QueryField("vip_level"))).capabilities.assert()
                .contains(QueryCapability.PRESENCE)
                .doesNotContain(QueryCapability.CURSOR_SORT)
        }
    }

    @Test
    fun `an access source's raw column is tested for NULL unless the catalog proves it NOT NULL`() {
        val dataset = wideDataset(
            QueryDatasetAccessSource.of(
                "o",
                orderType,
                DatasetAccessSourceRole.PRIMARY,
                DatasetJoinAccessMode.RESTRICT,
                false,
                "__access_o_",
                "__access_o__raw",
            ),
        )
        val admitted = admitList(
            dataset,
            schemaOf(dataset),
            DatasetAccess.sourceRestriction("o", EqualFilter(QueryField("department"), "sales")),
        )
        fun where(nullability: PostgresDatasetNullability): String {
            val table = PostgresDatasetTable(
                wideTable.schema,
                wideTable.name,
                wideTable.columns.values.map {
                    if (it.name == "__access_o__raw") it.copy(nullability = nullability) else it
                },
            )
            return PostgresDatasetAccessPlan.of(dataset, admitted, table, SqlParameters()).where
        }
        val tested = "\"__access_o__raw\" IS NOT NULL AND \"__access_o__raw\" <> ''"
        where(NOT_NULL).assert().contains("(\"__access_o__raw\" <> '' AND").doesNotContain(tested)
        where(NULLABLE).assert().contains(tested)
        where(UNPROVEN).assert().contains(tested)
    }

    @Test
    fun `PostgresDatasetAccessPlan compiles LEFT JOIN RESTRICT with allowUnmatched true vs false`() {
        fun compileWhere(allowUnmatched: Boolean, rightPredicate: FilterExpression): String {
            val dataset = wideDataset(
                QueryDatasetAccessSource.of(
                    "c",
                    customerType,
                    DatasetAccessSourceRole.LEFT,
                    DatasetJoinAccessMode.RESTRICT,
                    allowUnmatched,
                    "__access_c_",
                    "__access_c__raw",
                    setOf("vip_level"),
                ),
            )
            val admitted = admitList(
                dataset,
                schemaOf(dataset),
                DatasetAccess.sourceRestriction("c", rightPredicate),
            )
            return PostgresDatasetAccessPlan.of(dataset, admitted, wideTable, SqlParameters()).where
        }

        compileWhere(true, EqualFilter(QueryField("region"), "east")).assert()
            .contains("\"__access_c__raw\" IS NULL OR")
            .contains("\"__access_c_region\"")
        compileWhere(true, MatchNoneFilter).assert().contains("\"__access_c__raw\" IS NULL")
        compileWhere(true, MatchAllFilter).assert().isEqualTo("TRUE")
        compileWhere(false, EqualFilter(QueryField("region"), "east")).assert()
            .contains("\"__access_c__raw\" IS NOT NULL")
            .doesNotContain("\"__access_c__raw\" IS NULL OR")
        compileWhere(false, MatchAllFilter).assert().contains("\"__access_c__raw\" IS NOT NULL")
        compileWhere(false, MatchNoneFilter).assert().isEqualTo("FALSE")
    }

    @Test
    fun `PostgresAccessPredicates supports string, array, int, bool, startsWith, containsAll, boolean ops, and rejects missing hidden columns`() {
        val dataset = wideDataset(
            QueryDatasetAccessSource.of(
                "o",
                orderType,
                DatasetAccessSourceRole.PRIMARY,
                DatasetJoinAccessMode.RESTRICT,
                false,
                "__access_o_",
                "__access_o__raw",
            ),
        )
        val combined = AndFilter(
            listOf(
                EqualFilter(QueryField("department"), "sales"),
                StartsWithFilter(QueryField("department"), "sa"),
                EqualFilter(QueryField("level"), 3L),
                EqualFilter(QueryField("active"), true),
                InFilter(QueryField("groups"), listOf("g1", "g2")),
                ContainsAllFilter(QueryField("groups"), listOf("g1")),
                StartsWithFilter(QueryField("groups"), "org/"),
                IsEmptyFilter(QueryField("groups")),
                OrFilter(listOf(IsNullFilter(QueryField("department")), IsNotNullFilter(QueryField("department")))),
                NorFilter(listOf(ExistsFilter(QueryField("department")))),
            ),
        )
        val admitted = admitList(
            dataset,
            schemaOf(dataset),
            AndFilter(
                listOf(
                    DatasetAccess.sourceRestriction("o", combined),
                    DatasetAccess.sourceRestriction("o", EqualFilter(QueryField("department"), "ops")),
                ),
            ),
        )
        val plan = PostgresDatasetAccessPlan.of(dataset, admitted, wideTable, SqlParameters())
        plan.hasMaskedColumns.assert().isFalse()
        plan.where.assert()
            .contains("LIKE ? ESCAPE")
            .contains("\"__access_o_groups\" && ?")
            .contains("\"__access_o_groups\" @> ?")
            .contains("unnest(\"__access_o_groups\")")
            .contains("cardinality(\"__access_o_groups\") = 0")
            .contains("jsonb_exists(\"__access_o__raw\"::jsonb, ?)")
            .contains("NOT COALESCE(")

        val brokenTable = PostgresDatasetTable(
            "bi",
            "ds_broken",
            listOf(
                PostgresDatasetColumn("tenant_id", "text", NOT_NULL),
                PostgresDatasetColumn("order_id", "text", NOT_NULL),
            ),
        )
        assertThrows<RuntimeException> {
            PostgresDatasetAccessPlan.of(dataset, admitted, brokenTable, SqlParameters())
        }.message.assert().contains("__access_o__raw")
    }

    @Test
    @Suppress("LongMethod")
    fun `PostgresAccessPredicates handles null, NUL-byte, int and bool arrays, empty lists, MatchNone mask, and missing columns`() {
        val dataset = wideDataset(
            QueryDatasetAccessSource.of(
                "o",
                orderType,
                DatasetAccessSourceRole.PRIMARY,
                DatasetJoinAccessMode.RESTRICT,
                false,
                "__access_o_",
                "__access_o__raw",
            ),
            QueryDatasetAccessSource.of(
                "c",
                customerType,
                DatasetAccessSourceRole.LEFT,
                DatasetJoinAccessMode.MASK_COLUMNS,
                false,
                "__access_c_",
                "__access_c__raw",
                setOf("vip_level"),
            ),
        )
        val edgePredicates = AndFilter(
            listOf(
                EqualFilter(QueryField("department"), "bad\u0000val"),
                EqualFilter(QueryField("groups"), "g1"),
                InFilter(QueryField("department"), listOf("sales", "ops")),
                InFilter(QueryField("department"), listOf("bad\u0000")),
                InFilter(QueryField("level"), listOf(1L, 2L)),
                InFilter(QueryField("active"), listOf(true, false)),
                ContainsAllFilter(QueryField("groups"), listOf("bad\u0000")),
                ContainsAllFilter(QueryField("department"), listOf("sales")),
                StartsWithFilter(QueryField("department"), "bad\u0000"),
                IsEmptyFilter(QueryField("department")),
            ),
        )
        val admitted = admitList(
            dataset,
            schemaOf(dataset),
            AndFilter(
                listOf(
                    DatasetAccess.sourceRestriction("o", edgePredicates),
                    DatasetAccess.sourceRestriction("c", MatchNoneFilter),
                ),
            ),
        )
        val plan = PostgresDatasetAccessPlan.of(dataset, admitted, wideTable, SqlParameters())
        plan.hasMaskedColumns.assert().isTrue()
        plan.fromSource.assert()
            .contains("= ANY(\"__access_o_groups\")")
            .contains("= ANY(?)")
            .contains("FALSE AS _wow_g_0")
            .contains("CASE WHEN COALESCE(_wow_g._wow_g_0, FALSE) THEN \"vip_level\" ELSE NULL END")

        // Missing declared access attribute column fails closed with StorageUnsupported.
        val missingAttr = admitList(
            dataset,
            schemaOf(dataset),
            AndFilter(
                listOf(
                    DatasetAccess.sourceRestriction("o", EqualFilter(QueryField("nonexistent"), "x")),
                    DatasetAccess.sourceRestriction("c", MatchAllFilter),
                ),
            ),
        )
        assertThrows<RuntimeException> {
            PostgresDatasetAccessPlan.of(dataset, missingAttr, wideTable, SqlParameters())
        }.message.assert().contains("__access_o_nonexistent")

        // An access plan compiles only when every governed source has a grant.
        val missingGrant = admitList(
            dataset,
            schemaOf(dataset),
            DatasetAccess.sourceRestriction("o", MatchAllFilter),
        )
        assertThrows<me.ahoo.wow.query.error.QueryExecutionException> {
            PostgresDatasetAccessPlan.of(dataset, missingGrant, wideTable, SqlParameters())
        }.message.assert().contains("Source [c] has no access decision.")

        // MatchAllFilter on LEFT + MASK_COLUMNS produces zero mask overhead (hasMaskedColumns = false).
        val openAdmitted = admitList(
            dataset,
            schemaOf(dataset),
            AndFilter(
                listOf(
                    DatasetAccess.sourceRestriction("o", MatchAllFilter),
                    DatasetAccess.sourceRestriction("c", MatchAllFilter),
                ),
            ),
        )
        PostgresDatasetAccessPlan.of(dataset, openAdmitted, wideTable, SqlParameters())
            .hasMaskedColumns.assert().isFalse()

        // Direct PostgresAccessPredicates edge branches: MatchAll, MatchNone, null EQ, ExistsFilter, type safety.
        val rawCol = wideTable.column("__access_o__raw")
        val direct = PostgresAccessPredicates(SqlParameters(), wideTable, "__access_o_", rawCol)
        direct.compile(MatchAllFilter).assert().isEqualTo("TRUE")
        direct.compile(MatchNoneFilter).assert().isEqualTo("FALSE")
        val nullEq = direct.compile(EqualFilter(QueryField("department"), null))
        nullEq.assert().isEqualTo("\"__access_o_department\" IS NULL")
        direct.compile(ExistsFilter(QueryField("department"))).assert()
            .contains("CASE WHEN \"__access_o__raw\" IS NOT NULL AND \"__access_o__raw\" <> ''")
            .contains("jsonb_exists(\"__access_o__raw\"::jsonb, ?)")
        direct.compile(EqualFilter(QueryField("level"), "not-a-number")).assert().isEqualTo("FALSE")
        direct.compile(EqualFilter(QueryField("active"), "yes")).assert().isEqualTo("FALSE")
        direct.compile(InFilter(QueryField("level"), listOf("bad", true))).assert().isEqualTo("FALSE")
        direct.compile(StartsWithFilter(QueryField("level"), "1")).assert().isEqualTo("FALSE")
        direct.compile(ContainsAllFilter(QueryField("groups"), listOf("g1", "g2"))).assert()
            .contains("\"__access_o_groups\" @> ?")
        direct.compile(ContainsAllFilter(QueryField("groups"), listOf(1L))).assert().isEqualTo("FALSE")
        direct.compile(ContainsAllFilter(QueryField("department"), listOf("sales"))).assert()
            .contains("(\"__access_o_department\" COLLATE \"C\") = ?")
        assertThrows<RuntimeException> { direct.compile(TenantIdFilter("t1")) }
    }
}
