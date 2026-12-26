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

package me.ahoo.wow.query.dataset

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryStorageAdapter
import me.ahoo.wow.query.schema.QueryStorageFacts
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.StorageSupport
import me.ahoo.wow.query.schema.SupportMode
import me.ahoo.wow.query.schema.Temporal
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal

class DatasetPlanningTest {
    private val orderType = AggregateType("shop", "order")
    private val customerType = AggregateType("crm", "customer")
    private val refType = AggregateType("ref", "country")

    private fun sampleDataset(vararg sources: QueryDatasetAccessSource): QueryDataset =
        QueryDataset.of(DatasetName.of("bi", "orders")) {
            tenant("tenant_id")
            identity("id")
            sources.forEach(::accessSource)
            field("tenant_id") { types(QueryValueType.STRING) }
            field("id") { types(QueryValueType.STRING) }
            field("score") { types(QueryValueType.DECIMAL) }
            field("tier") { types(QueryValueType.STRING) }
            field("tags") {
                kind(QueryValueKind.ARRAY)
                items { types(QueryValueType.STRING) }
            }
            field("created_at") {
                types(QueryValueType.STRING)
                semantic(Temporal.Date)
            }
        }

    private fun compileSchema(dataset: QueryDataset, specs: Map<String, DatasetColumnSpec>) = runBlocking {
        val adapter = object : QueryStorageAdapter {
            override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts = QueryStorageFacts(
                bindings = DatasetSchemaBinding.bind(dataset, logicalSchema, "table [orders]", specs::get),
                storage = StorageSupport.of(datasetSources = SupportMode.NATIVE),
            )
        }
        QueryModelCompiler.of(datasets = QueryDatasets(listOf(dataset)))
            .compile(QuerySchemaContext(QueryModelRef.Dataset(dataset.name)), adapter)
            .schema()
    }

    private fun defaultSpecs(): Map<String, DatasetColumnSpec> = mapOf(
        "tenant_id" to spec("tenant_id", "text", QueryValueType.STRING),
        "id" to spec("id", "text", QueryValueType.STRING),
        "score" to spec("score", "float4", QueryValueType.DECIMAL),
        "tier" to spec("tier", "text", QueryValueType.STRING),
        "tags" to DatasetColumnSpec(
            name = "tags",
            typeName = "text[]",
            storageType = "STRING_ARRAY",
            scalarValueType = null,
            array = true,
            supported = true,
            temporal = false,
            declaredNullable = false,
            capabilities = setOf(QueryCapability.EXACT_MATCH, QueryCapability.PRESENCE),
        ),
        "created_at" to spec("created_at", "timestamptz", QueryValueType.STRING, temporal = true),
    )

    private fun spec(
        name: String,
        typeName: String,
        valueType: QueryValueType,
        temporal: Boolean = false,
        nullable: Boolean = false,
        supported: Boolean = true,
    ): DatasetColumnSpec = DatasetColumnSpec(
        name = name,
        typeName = typeName,
        storageType = valueType.value.uppercase(),
        scalarValueType = valueType,
        array = false,
        supported = supported,
        temporal = temporal,
        declaredNullable = nullable,
        capabilities = setOf(
            QueryCapability.EXACT_MATCH,
            QueryCapability.RANGE,
            QueryCapability.SORT,
            QueryCapability.CURSOR_SORT,
        ),
    )

    @Test
    fun `SourceGrant models explicit decisions`() {
        val dept = EqualFilter(QueryField("department"), "sales")
        SourceGrant.of(MatchAllFilter).assert().isSameAs(SourceGrant.Trusted)
        SourceGrant.of(MatchNoneFilter).assert().isSameAs(SourceGrant.Denied)
        val restricted = SourceGrant.of(dept)
        restricted.assert().isEqualTo(SourceGrant.Restricted(dept))
        restricted.hashCode().assert().isEqualTo(SourceGrant.Restricted(dept).hashCode())
        restricted.toString().assert().contains("Restricted")

        assertThrows<IllegalArgumentException> { SourceGrant.Restricted(MatchAllFilter) }
        assertThrows<IllegalArgumentException> { SourceGrant.Restricted(MatchNoneFilter) }
    }

    @Test
    fun `DatasetAccessPlan compiles only when every governed source has a grant`() {
        val primary = QueryDatasetAccessSource.of(
            "o",
            orderType,
            DatasetAccessSourceRole.PRIMARY,
            DatasetJoinAccessMode.RESTRICT,
            accessColumnPrefix = "__access_o_",
            rawAccessColumn = "__access_o__raw",
        )
        val masked = QueryDatasetAccessSource.of(
            "c",
            customerType,
            DatasetAccessSourceRole.LEFT,
            DatasetJoinAccessMode.MASK_COLUMNS,
            accessColumnPrefix = "__access_c_",
            rawAccessColumn = "__access_c__raw",
            dependentColumns = setOf("tier"),
        )
        val ref = QueryDatasetAccessSource.of(
            "r",
            refType,
            DatasetAccessSourceRole.LEFT,
            DatasetJoinAccessMode.REFERENCE_ONLY,
        )
        val dataset = sampleDataset(primary, masked, ref)
        val schema = compileSchema(dataset, defaultSpecs())

        // Trusted admission populates SourceGrant.Trusted for every non-REFERENCE_ONLY source.
        val trusted = QueryAdmission.Trusted.list(ListQuery(EqualFilter(QueryField("tier"), "gold")), schema)
        val trustedPlan = DatasetAccessPlan.of(dataset, trusted)
        trustedPlan.isEmpty.assert().isFalse()
        trustedPlan.masks.assert().containsExactly(masked to SourceGrant.Trusted)
        trustedPlan.rows.assert().containsExactly(primary to SourceGrant.Trusted)
        trustedPlan.residual.assert().isEqualTo(EqualFilter(QueryField("tier"), "gold"))

        // Governed admission with only one of two active sources fails closed on the missing source.
        val partial = QueryAdmission.Trusted.list(
            ListQuery(MatchAllFilter),
            schema,
            QueryEntry.HTTP,
            listOf(DatasetAccess.sourceRestriction("o", MatchAllFilter)),
        )
        assertThrows<QueryExecutionException> { DatasetAccessPlan.of(dataset, partial) }
            .message.assert().contains("Source [c] has no access decision.")

        // Governed admission simplified to MatchNoneFilter assigns SourceGrant.Denied to all active sources.
        val deniedAll = QueryAdmission.Trusted.list(
            ListQuery(MatchAllFilter),
            schema,
            QueryEntry.HTTP,
            listOf(MatchNoneFilter),
        )
        val deniedPlan = DatasetAccessPlan.of(dataset, deniedAll)
        deniedPlan.masks.assert().containsExactly(masked to SourceGrant.Denied)
        deniedPlan.rows.assert().containsExactly(primary to SourceGrant.Denied)
    }

    @Test
    fun `AdmittedQuery requiredTenants handles single, OR, AND, nested AND and contradictory tenants`() {
        val dataset = sampleDataset()
        val schema = compileSchema(dataset, defaultSpecs())
        fun admitted(filter: FilterExpression) = QueryAdmission.Trusted.list(ListQuery(filter), schema)

        admitted(MatchAllFilter).requiredTenants.assert().isNull()
        admitted(TenantIdFilter("t1")).requiredTenants.assert().containsExactly("t1")
        admitted(TenantIdFilter("t1")).pinnedTenant.assert().isEqualTo("t1")
        admitted(OrFilter(listOf(TenantIdFilter("t1"), TenantIdFilter("t2")))).let { q ->
            q.requiredTenants.assert().containsExactly("t1", "t2")
            q.pinnedTenant.assert().isNull()
        }
        admitted(
            AndFilter(
                listOf(
                    OrFilter(listOf(TenantIdFilter("t1"), TenantIdFilter("t2"))),
                    TenantIdFilter("t2"),
                ),
            ),
        ).let { q ->
            q.requiredTenants.assert().containsExactly("t2")
            q.pinnedTenant.assert().isEqualTo("t2")
        }
        admitted(AndFilter(listOf(TenantIdFilter("t1"), TenantIdFilter("t2")))).let { q ->
            q.requiredTenants.assert().isEmpty()
            q.pinnedTenant.assert().isNull()
        }
        admitted(OrFilter(listOf(TenantIdFilter("t1"), EqualFilter(QueryField("tier"), "gold"))))
            .requiredTenants.assert().isNull()
    }

    @Test
    fun `DatasetFloatPlan coerces Float32 and validates offset window`() {
        val score = QueryField("score")

        // Float32 coercion: exact rounding, zero, subnormal Float.MIN_VALUE, out-of-range and underflow refusals.
        DatasetFloatPlan.coerceFloat32(0.1, score).assert().isEqualTo(0.1f)
        DatasetFloatPlan.coerceFloat32(0.0, score).assert().isEqualTo(0.0f)
        DatasetFloatPlan.coerceFloat32(Float.MIN_VALUE, score).assert().isEqualTo(Float.MIN_VALUE)
        DatasetFloatPlan.coerceFloat32(Float.MAX_VALUE, score).assert().isEqualTo(Float.MAX_VALUE)
        DatasetFloatPlan.coerceFloat32("0.7", score).assert().isEqualTo(0.7f)
        assertThrows<QuerySchemaValidationException> { DatasetFloatPlan.coerceFloat32(1e39, score) }
        assertThrows<QuerySchemaValidationException> { DatasetFloatPlan.coerceFloat32(-1e39, score) }
        assertThrows<QuerySchemaValidationException> { DatasetFloatPlan.coerceFloat32(BigDecimal("1e-50"), score) }
        assertThrows<QuerySchemaValidationException> { DatasetFloatPlan.coerceFloat32(Double.NaN, score) }

        // Offset window validation without Long overflow.
        DatasetFloatPlan.requireOffsetWindow(PageWindow.Offset(0, 10, false), 10)
        DatasetFloatPlan.requireOffsetWindow(PageWindow.Offset(100, 10, false), null)
        assertThrows<QueryRequestException> {
            DatasetFloatPlan.requireOffsetWindow(PageWindow.Offset(Long.MAX_VALUE, 10, false), 100)
        }
    }

    @Test
    fun `DatasetFloatPlan splits conjuncts and collects filter and sort float guards`() {
        val score = QueryField("score")
        val tier = QueryField("tier")
        val isFloat = { col: String -> col == "score" }
        val expr = AggregationExpression.Binary(
            AggregationExpressionOperator.ADD,
            AggregationExpression.Field(score),
            AggregationExpression.Constant(1.0),
        )
        val filter = AndFilter(
            listOf(
                EqualFilter(tier, "gold"),
                GreaterThanFilter(score, 1.0),
                OrFilter(
                    listOf(
                        BetweenFilter(score, 0.0, 2.0),
                        NorFilter(listOf(ExpressionFilter(expr, ComparisonOperator.GT, 0.0))),
                    ),
                ),
            ),
        )
        val (nonFloat, floatSide) = DatasetFloatPlan.splitFloatConjuncts(filter, QueryField<*>::path, isFloat, { it })
        nonFloat.assert().isEqualTo(EqualFilter(tier, "gold"))
        DatasetFloatPlan.floatColumnsIn(floatSide, QueryField<*>::path, isFloat, { it })
            .assert().containsExactly("score")

        DatasetFloatPlan.sortFloatGuards(
            listOf(
                Sort(tier, Sort.Direction.ASC),
                Sort(score, Sort.Direction.DESC),
                Sort(score, Sort.Direction.ASC),
            ),
            QueryField<*>::path,
            isFloat,
        ) { it }.assert().containsExactly("score" to "Query result [score] must be finite.")
    }

    @Test
    fun `DatasetFloatPlan collects aggregation group and metric float guards`() {
        val score = QueryField("score")
        val id = QueryField("id")
        val isFloat = { col: String -> col == "score" }
        val aggQuery = AggregationQuery(
            groupBy = listOf(
                AggregationGroup.Terms(score, "g_score"),
                AggregationGroup.Histogram(score, "h_score", 1.0),
            ),
            metrics = listOf(
                AggregationMetric.Numeric(AggregationFunction.SUM, AggregationExpression.Field(score), "m_sum"),
                AggregationMetric.DistinctCount(AggregationExpression.Field(score), "m_dc"),
                AggregationMetric.Percentile(AggregationExpression.Field(score), 50.0, "m_p50"),
                AggregationMetric.Any(score, "m_any"),
                AggregationMetric.First(id, "m_first", orderBy = score),
                AggregationMetric.Last(score, "m_last", orderBy = id),
                AggregationMetric.Count("m_count"),
            ),
        )
        DatasetFloatPlan.groupFloatGuards(aggQuery, QueryField<*>::path, isFloat, { it })
            .assert().containsExactly(
                "score" to "Aggregation group [g_score] must be finite.",
                "score" to "Aggregation group [h_score] must be finite.",
            )
        DatasetFloatPlan.metricFloatInputs(aggQuery.metrics[4], QueryField<*>::path, isFloat, { it })
            .assert().containsExactly("score" to id)
        DatasetFloatPlan.metricFloatInputs(aggQuery.metrics[5], QueryField<*>::path, isFloat, { it })
            .assert().containsExactly("score" to id)
        DatasetFloatPlan.metricFloatInputs(aggQuery.metrics[6], QueryField<*>::path, isFloat, { it })
            .assert().isEmpty()
    }

    @Test
    fun `DatasetFloatPlan guards computed date columns only when holdsInfiniteTimes is enabled`() {
        val started = QueryField("started_at")
        val validTo = QueryField("valid_to")
        val id = QueryField("id")
        val isFloat = { _: String -> false }
        val holdsInfinite = { col: String -> col == "started_at" || col == "valid_to" }
        val span = me.ahoo.wow.api.query.AggregationExpression.DateDiff(
            started,
            validTo,
            me.ahoo.wow.api.query.DateDiffUnit.DAY,
        )
        val filter = AndFilter(
            listOf(
                GreaterThanFilter(validTo, "2025-01-01T00:00:00Z"),
                ExpressionFilter(span, ComparisonOperator.GT, 30.0),
            ),
        )
        DatasetFloatPlan.floatColumnsIn(filter, QueryField<*>::path, isFloat, { it }).assert().isEmpty()
        val (gate, guarded) = DatasetFloatPlan.splitFloatConjuncts(
            filter,
            QueryField<*>::path,
            isFloat,
            { it },
            holdsInfinite,
        )
        gate.assert().isEqualTo(GreaterThanFilter(validTo, "2025-01-01T00:00:00Z"))
        DatasetFloatPlan.floatColumnsIn(guarded, QueryField<*>::path, isFloat, { it }, holdsInfinite)
            .assert().containsExactly("started_at", "valid_to")

        val agg = AggregationQuery(
            groupBy = listOf(
                AggregationGroup.DateHistogram(validTo, "bucket", me.ahoo.wow.api.query.AggregationDateUnit.DAY),
                AggregationGroup.DatePart(validTo, "part", me.ahoo.wow.api.query.AggregationDatePart.MONTH_OF_YEAR),
            ),
            metrics = listOf(
                AggregationMetric.Numeric(AggregationFunction.MIN, span, "span"),
                AggregationMetric.First(id, "earliest", orderBy = validTo),
            ),
        )
        DatasetFloatPlan.groupFloatGuards(agg, QueryField<*>::path, isFloat, { it }).assert().isEmpty()
        DatasetFloatPlan.groupFloatGuards(agg, QueryField<*>::path, isFloat, { it }, holdsInfinite)
            .assert().containsExactly(
                "valid_to" to "Aggregation group [bucket] must be finite.",
                "valid_to" to "Aggregation group [part] must be finite.",
            )
        DatasetFloatPlan.metricFloatInputs(agg.metrics[0], QueryField<*>::path, isFloat, { it }, holdsInfinite)
            .assert().containsExactly("started_at" to null, "valid_to" to null)
        DatasetFloatPlan.metricFloatInputs(agg.metrics[1], QueryField<*>::path, isFloat, { it }, holdsInfinite)
            .assert().isEmpty()
    }

    @Test
    fun `DatasetSchemaBinding validates column types, nullability, keys and masked capabilities`() {
        val masked = QueryDatasetAccessSource.of(
            "c",
            customerType,
            DatasetAccessSourceRole.LEFT,
            DatasetJoinAccessMode.MASK_COLUMNS,
            accessColumnPrefix = "__access_c_",
            rawAccessColumn = "__access_c__raw",
            dependentColumns = setOf("tier", "tags"),
        )
        val dataset = sampleDataset(masked)
        val schema = compileSchema(dataset, defaultSpecs())
        schema.field(QueryField("tier"))!!.capabilities.assert()
            .doesNotContain(QueryCapability.CURSOR_SORT)
            .contains(QueryCapability.PRESENCE)
        schema.field(QueryField("tags"))!!.capabilities.assert()
            .contains(QueryCapability.EXACT_MATCH, QueryCapability.PRESENCE)

        // Unsupported type, nullable key, mismatched type, and missing column fail closed.
        val unsupported = defaultSpecs().toMutableMap().apply {
            this["tier"] = spec("tier", "jsonb", QueryValueType.STRING, supported = false)
        }
        assertThrows<QuerySchemaValidationException> { compileSchema(dataset, unsupported) }
            .message.assert().contains("unsupported type")

        val nullableKey = defaultSpecs().toMutableMap().apply {
            this["id"] = spec("id", "text", QueryValueType.STRING, nullable = true)
        }
        assertThrows<QuerySchemaValidationException> { compileSchema(dataset, nullableKey) }
            .message.assert().contains("nullable")

        val missingCol = defaultSpecs() - "tier"
        assertThrows<QuerySchemaValidationException> { compileSchema(dataset, missingCol) }
            .message.assert().contains("has no column for")
    }
}
