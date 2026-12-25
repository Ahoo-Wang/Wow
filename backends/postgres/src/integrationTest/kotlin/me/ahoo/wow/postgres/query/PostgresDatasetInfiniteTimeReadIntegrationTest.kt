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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationDatePart
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.DateDiffUnit
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.Pagination
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.chunks
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.backend.paged
import me.ahoo.wow.query.backend.single
import me.ahoo.wow.query.dataset.DatasetAccess
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.DefaultDatasetQueryGateway
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.policy.QueryPolicy
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QueryModelSchemaProvider
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.util.UUID

/**
 * Verifies PostgreSQL dataset temporal output alignment across `date`, `timestamp`, and `timestamptz` (tables and views,
 * text and binary pgjdbc transfer): infinite times return `"infinity"` / `"-infinity"` across all five read forms,
 * masked/hidden infinite rows never leak or fail, BC leap days fail with a named [QueryExecutionException], and
 * temporal array columns are refused at schema compilation (#11163).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresDatasetInfiniteTimeReadIntegrationTest {
    private val schema: String = "ds_tread_" + UUID.randomUUID().toString().replace("-", "").take(12)
    private val bindings by lazy { PostgresDatasetBindings(PostgresFixture.dataSource, PostgresDatasetOptions(schema)) }

    @BeforeAll
    fun createTables() {
        PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("CREATE SCHEMA \"$schema\"")
                CASES.forEach { case ->
                    val backing = if (case.viaView) "${case.relation}_src" else case.relation
                    val nullability = if (case.viaView) "" else " NOT NULL"
                    statement.execute(
                        "CREATE TABLE \"$schema\".\"$backing\" " +
                            "(id text NOT NULL, tenant_id text NOT NULL, valid_to ${case.sqlType}$nullability)",
                    )
                    val rows = buildList {
                        add("('r1', 't1', '-infinity')")
                        add("('r2', 't1', '${case.finiteLiteral}')")
                        add("('r3', 't1', 'infinity')")
                        if (case.viaView) {
                            add("('r4', 't1', NULL)")
                        }
                    }
                    statement.execute(
                        "INSERT INTO \"$schema\".\"$backing\" (id, tenant_id, valid_to) VALUES " +
                            rows.joinToString(", "),
                    )
                    if (case.viaView) {
                        statement.execute(
                            "CREATE VIEW \"$schema\".\"${case.relation}\" AS " +
                                "SELECT id, tenant_id, valid_to FROM \"$schema\".\"$backing\"",
                        )
                    }
                }
            }
        }
    }

    private fun dataset(case: ColumnCase): QueryDataset = QueryDataset.of(AggregateType(CONTEXT, case.relation)) {
        tenant("tenant_id")
        identity("id")
        storage(WowJson.mapper.createObjectNode().put("table", "$schema.${case.relation}"))
        field("id") { types(QueryValueType.STRING) }
        field("tenant_id") { types(QueryValueType.STRING) }
        field("valid_to") {
            types(QueryValueType.STRING)
            semantic(Temporal.Date)
            nullable(case.viaView)
        }
    }

    private suspend fun schemaOf(dataset: QueryDataset): QueryModelSchema {
        val datasets = QueryDatasets(listOf(dataset))
        return QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = bindings, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        ).schema(dataset.name, QueryModel.DATASET)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    fun `infinite date, timestamp and timestamptz values return infinity and -infinity in text and binary transfer`(
        case: ColumnCase,
    ): Unit = runBlocking {
        val ds = dataset(case)
        val modelSchema = schemaOf(ds)
        val backend = checkNotNull(bindings.binding(ds)).backend
        val byId = listOf(Sort(QueryField("id"), Sort.Direction.ASC))
        val expected = buildList<String?> {
            add("-infinity")
            add(case.expectedFinite)
            add("infinity")
            if (case.viaView) add(null)
        }

        // Repeat 7 times so pgjdbc crosses prepareThreshold=5 into binary transfer.
        repeat(7) { round ->
            val listValues = backend.list(
                QueryAdmission.Trusted.list(ListQuery(MatchAllFilter, sort = byId), modelSchema)
            )
                .toList().map { it.path("valid_to").takeIf { n -> !n.isNull }?.stringValue() }
            listValues.assert().describedAs("${case.relation} list round=$round").isEqualTo(expected)

            val pageValues = backend.paged(
                QueryAdmission.Trusted.paged(
                    PagedQuery(MatchAllFilter, sort = byId, pagination = Pagination(1, 10)),
                    modelSchema,
                ),
            ).list.map { it.path("valid_to").takeIf { n -> !n.isNull }?.stringValue() }
            pageValues.assert().describedAs("${case.relation} page round=$round").isEqualTo(expected)

            val cursorValues = backend.cursor(
                QueryAdmission.Trusted.cursor(CursorQuery(MatchAllFilter, sort = byId, size = 10), modelSchema),
            ).list.map { it.path("valid_to").takeIf { n -> !n.isNull }?.stringValue() }
            cursorValues.assert().describedAs("${case.relation} cursor round=$round").isEqualTo(expected)

            val streamValues = backend.chunks(
                QueryAdmission.Trusted.cursor(CursorQuery(MatchAllFilter, sort = byId, size = 10), modelSchema),
                limit = 10,
            ).toList().map { it.record.path("valid_to").takeIf { n -> !n.isNull }?.stringValue() }
            streamValues.assert().describedAs("${case.relation} stream round=$round").isEqualTo(expected)

            val singleInf = backend.single(
                QueryAdmission.Trusted.single(SingleQuery(EqualFilter(QueryField("id"), "r3")), modelSchema),
            )?.path("valid_to")?.stringValue()
            singleInf.assert().describedAs("${case.relation} single round=$round").isEqualTo("infinity")
        }

        // Projecting valid_to out succeeds cleanly.
        val projected = backend.list(
            QueryAdmission.Trusted.list(
                ListQuery(
                    MatchAllFilter,
                    projection = Projection(include = listOf(QueryField("id"))),
                    sort = byId,
                ),
                modelSchema,
            ),
        ).toList().map { it.path("id").stringValue() }
        projected.assert().isEqualTo(if (case.viaView) listOf("r1", "r2", "r3", "r4") else listOf("r1", "r2", "r3"))
        assertDateGroupGuardsFail(backend, modelSchema)
    }

    private suspend fun assertDateGroupGuardsFail(
        backend: me.ahoo.wow.query.backend.QueryBackend,
        modelSchema: QueryModelSchema,
    ) {
        val hist = AggregationQuery(
            groupBy = listOf(AggregationGroup.DateHistogram(QueryField("valid_to"), "bucket", AggregationDateUnit.DAY)),
            metrics = listOf(AggregationMetric.Count("count")),
        )
        assertThrows<QueryExecutionException> {
            backend.aggregate(QueryAdmission.Trusted.aggregate(hist, modelSchema)).toList()
        }.message.assert().isEqualTo("Aggregation group [bucket] must be finite.")
        val part = AggregationQuery(
            groupBy = listOf(
                AggregationGroup.DatePart(QueryField("valid_to"), "part", AggregationDatePart.MONTH_OF_YEAR),
            ),
            metrics = listOf(AggregationMetric.Count("count")),
        )
        assertThrows<QueryExecutionException> {
            backend.aggregate(QueryAdmission.Trusted.aggregate(part, modelSchema)).toList()
        }.message.assert().isEqualTo("Aggregation group [part] must be finite.")
        val span = AggregationExpression.DateDiff(QueryField("valid_to"), QueryField("valid_to"), DateDiffUnit.DAY)
        val diffAgg = AggregationQuery(
            metrics = listOf(AggregationMetric.Numeric(AggregationFunction.MIN, span, "span")),
        )
        assertThrows<QueryExecutionException> {
            backend.aggregate(QueryAdmission.Trusted.aggregate(diffAgg, modelSchema)).toList()
        }.message.assert().isEqualTo("Aggregation metric [span] must be finite.")
        assertThrows<QueryExecutionException> {
            backend.list(
                QueryAdmission.Trusted.list(
                    ListQuery(ExpressionFilter(span, ComparisonOperator.GT, -1.0)),
                    modelSchema,
                ),
            ).toList()
        }.message.assert().isEqualTo("Query expression over [valid_to] must be finite.")
    }

    private fun seedMaskedTimesTable(relation: String): QueryDataset {
        PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    "CREATE TABLE \"$schema\".\"$relation\" (" +
                        "id text NOT NULL, tenant_id text NOT NULL, " +
                        "started_at timestamptz NOT NULL, right_valid_to timestamptz, " +
                        "__access_ord_dept text, __access_ord__raw text, " +
                        "__access_cust_region text, __access_cust__raw text)",
                )
                statement.execute(
                    "INSERT INTO \"$schema\".\"$relation\" VALUES " +
                        "('visible_masked', 't1', '2025-01-01 00:00:00+00', 'infinity', " +
                        "'sales', '{\"department\":\"sales\"}', 'west', '{\"region\":\"west\"}'), " +
                        "('visible_unmasked', 't1', '2025-01-01 00:00:00+00', '2025-06-01 00:00:00+00', " +
                        "'sales', '{\"department\":\"sales\"}', 'east', '{\"region\":\"east\"}'), " +
                        "('hidden_row', 't1', '2025-01-01 00:00:00+00', 'infinity', " +
                        "'hr', '{\"department\":\"hr\"}', 'east', '{\"region\":\"east\"}')",
                )
            }
        }
        return QueryDataset.of(AggregateType(CONTEXT, relation)) {
            tenant("tenant_id")
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", "$schema.$relation"))
            accessSource(
                QueryDatasetAccessSource(
                    alias = "ord",
                    aggregate = AggregateType("shop", "order"),
                    role = DatasetAccessSourceRole.PRIMARY,
                    mode = DatasetJoinAccessMode.RESTRICT,
                    accessColumnPrefix = "__access_ord_",
                    rawAccessColumn = "__access_ord__raw",
                ),
            )
            accessSource(
                QueryDatasetAccessSource(
                    alias = "cust",
                    aggregate = AggregateType("crm", "customer"),
                    role = DatasetAccessSourceRole.LEFT,
                    mode = DatasetJoinAccessMode.MASK_COLUMNS,
                    accessColumnPrefix = "__access_cust_",
                    rawAccessColumn = "__access_cust__raw",
                    dependentColumns = setOf("right_valid_to"),
                ),
            )
            field("id") { types(QueryValueType.STRING) }
            field("tenant_id") { types(QueryValueType.STRING) }
            field("started_at") {
                types(QueryValueType.STRING)
                semantic(Temporal.Date)
            }
            field("right_valid_to") {
                types(QueryValueType.STRING)
                semantic(Temporal.Date)
                nullable(true)
            }
        }
    }

    private fun gatewayFor(
        ds: QueryDataset,
        modelSchema: QueryModelSchema,
        dept: String,
        region: String,
    ): DefaultDatasetQueryGateway = DefaultDatasetQueryGateway(
        dataset = ds,
        backend = checkNotNull(bindings.binding(ds)).backend,
        schemaProvider = object : QueryModelSchemaProvider {
            override suspend fun schema(): QueryModelSchema = modelSchema
        },
        policies = listOf(
            QueryPolicy { _, _ ->
                AndFilter(
                    listOf(
                        DatasetAccess.sourceRestriction("ord", EqualFilter(QueryField("dept"), dept)),
                        DatasetAccess.sourceRestriction("cust", EqualFilter(QueryField("region"), region)),
                    ),
                )
            },
        ),
    )

    @Test
    fun `masked and hidden infinite temporal rows do not fail computations while visible ones do`(): Unit = runBlocking {
        val ds = seedMaskedTimesTable("masked_times")
        val modelSchema = schemaOf(ds)
        val gateway = gatewayFor(ds, modelSchema, dept = "sales", region = "east")
        val caller = QueryCaller.of(Caller.of(subject = "alice", tenantId = "t1"))

        val rows = gateway.list(
            ListQuery(MatchAllFilter, sort = listOf(Sort(QueryField("id"), Sort.Direction.ASC))),
            caller,
        ).toList()
        rows.map { it.path("id").stringValue() to it.path("right_valid_to").takeIf { n -> !n.isNull }?.stringValue() }
            .assert().containsExactly("visible_masked" to null, "visible_unmasked" to "2025-06-01T00:00:00Z")

        val span = AggregationExpression.DateDiff(
            QueryField("started_at"),
            QueryField("right_valid_to"),
            DateDiffUnit.DAY
        )
        val agg = gateway.aggregate(
            AggregationQuery(
                groupBy = listOf(
                    AggregationGroup.DatePart(QueryField("right_valid_to"), "part", AggregationDatePart.MONTH_OF_YEAR),
                ),
                metrics = listOf(AggregationMetric.Numeric(AggregationFunction.MIN, span, "span")),
            ),
            caller,
        ).toList()
        agg.single().path("part").intValue().assert().isEqualTo(6)
        agg.single().path("span").doubleValue().assert().isEqualTo(151.0)
        gateway.list(ListQuery(ExpressionFilter(span, ComparisonOperator.GT, 100.0)), caller)
            .toList().map { it.path("id").stringValue() }.assert().containsExactly("visible_unmasked")
        gateway.aggregate(
            AggregationQuery(
                groupBy = listOf(
                    AggregationGroup.DateHistogram(QueryField("right_valid_to"), "bucket", AggregationDateUnit.MONTH),
                ),
                metrics = listOf(AggregationMetric.Count("count")),
            ),
            caller,
        ).toList().single().path("count").longValue().assert().isEqualTo(1L)

        // A caller whose mask reveals the infinite row fails with named errors across all four computations (#11163).
        val bob = QueryCaller.of(Caller.of(subject = "bob", tenantId = "t1"))
        assertVisibleInfiniteComputationsFail(gatewayFor(ds, modelSchema, dept = "sales", region = "west"), bob, span)
    }

    private suspend fun assertVisibleInfiniteComputationsFail(
        gateway: DefaultDatasetQueryGateway,
        caller: QueryCaller,
        span: AggregationExpression.DateDiff,
    ) {
        assertThrows<QueryExecutionException> {
            gateway.aggregate(
                AggregationQuery(
                    groupBy = listOf(
                        AggregationGroup.DateHistogram(
                            QueryField("right_valid_to"),
                            "bucket",
                            AggregationDateUnit.MONTH,
                        ),
                    ),
                    metrics = listOf(AggregationMetric.Count("count")),
                ),
                caller,
            ).toList()
        }.message.assert().isEqualTo("Aggregation group [bucket] must be finite.")
        assertThrows<QueryExecutionException> {
            gateway.aggregate(
                AggregationQuery(
                    groupBy = listOf(
                        AggregationGroup.DatePart(
                            QueryField("right_valid_to"),
                            "part",
                            AggregationDatePart.MONTH_OF_YEAR,
                        ),
                    ),
                    metrics = listOf(AggregationMetric.Count("count")),
                ),
                caller,
            ).toList()
        }.message.assert().isEqualTo("Aggregation group [part] must be finite.")
        assertThrows<QueryExecutionException> {
            gateway.aggregate(
                AggregationQuery(
                    metrics = listOf(AggregationMetric.Numeric(AggregationFunction.MIN, span, "span")),
                ),
                caller,
            ).toList()
        }.message.assert().isEqualTo("Aggregation metric [span] must be finite.")
        assertThrows<QueryExecutionException> {
            gateway.list(ListQuery(ExpressionFilter(span, ComparisonOperator.GT, 100.0)), caller).toList()
        }.message.assert().isEqualTo("Query expression over [right_valid_to] must be finite.")
    }

    private fun seedContractViews() {
        PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    "CREATE TABLE \"$schema\".\"contracts\" (id text NOT NULL, tenant_id text NOT NULL, " +
                        "started_at timestamptz NOT NULL, valid_to timestamptz NOT NULL, raw_amount text NOT NULL)",
                )
                statement.execute("CREATE TABLE \"$schema\".\"invoices\" (id text NOT NULL, contract_id text NOT NULL)")
                statement.execute(
                    "INSERT INTO \"$schema\".\"contracts\" VALUES " +
                        "('c1', 't1', '2025-01-01 00:00:00+00', '2025-06-01 00:00:00+00', '10'), " +
                        "('c2', 't1', '2025-01-01 00:00:00+00', 'infinity', '20'), " +
                        "('c3', 't2', '2025-01-01 00:00:00+00', '2025-06-01 00:00:00+00', 'n/a'), " +
                        "('c4', 't1', '2025-01-01 00:00:00+00', 'infinity', '30')",
                )
                statement.execute(
                    "INSERT INTO \"$schema\".\"invoices\" VALUES ('inv1', 'c1'), ('inv3', 'c3')",
                )
                statement.execute(
                    "CREATE VIEW \"$schema\".\"joined_contracts\" AS " +
                        "SELECT c.id, c.tenant_id, c.started_at, c.valid_to, (c.raw_amount)::numeric AS amount " +
                        "FROM \"$schema\".\"contracts\" c INNER JOIN \"$schema\".\"invoices\" i ON i.contract_id = c.id",
                )
                statement.execute(
                    "CREATE VIEW \"$schema\".\"filtered_contracts\" AS " +
                        "SELECT id, tenant_id, started_at, valid_to, (raw_amount)::numeric AS amount " +
                        "FROM \"$schema\".\"contracts\" WHERE id IN ('c1', 'c3')",
                )
                statement.execute(
                    "CREATE VIEW \"$schema\".\"visible_inf_contracts\" AS " +
                        "SELECT id, tenant_id, started_at, valid_to, (raw_amount)::numeric AS amount " +
                        "FROM \"$schema\".\"contracts\" WHERE id IN ('c1', 'c3', 'c4')",
                )
            }
        }
    }

    private fun contractViewDataset(viewName: String): QueryDataset = QueryDataset.of(
        AggregateType(CONTEXT, viewName)
    ) {
        tenant("tenant_id")
        identity("id")
        storage(WowJson.mapper.createObjectNode().put("table", "$schema.$viewName"))
        field("id") { types(QueryValueType.STRING) }
        field("tenant_id") { types(QueryValueType.STRING) }
        field("started_at") {
            types(QueryValueType.STRING)
            semantic(Temporal.Date)
        }
        field("valid_to") {
            types(QueryValueType.STRING)
            semantic(Temporal.Date)
        }
        field("amount") { types(QueryValueType.DECIMAL) }
    }

    @Test
    fun `view fence pushes tenant filter into view while blocking guard pushdown onto excluded rows`(): Unit =
        runBlocking {
            seedContractViews()
            val span = AggregationExpression.DateDiff(
                QueryField("started_at"),
                QueryField("valid_to"),
                DateDiffUnit.DAY
            )
            val tenantFilter = TenantIdFilter("t1")
            listOf("joined_contracts", "filtered_contracts").forEach { viewName ->
                val ds = contractViewDataset(viewName)
                val modelSchema = schemaOf(ds)
                val backend = checkNotNull(bindings.binding(ds)).backend
                val agg = AggregationQuery(
                    filter = tenantFilter,
                    groupBy = listOf(
                        AggregationGroup.DateHistogram(QueryField("valid_to"), "bucket", AggregationDateUnit.MONTH),
                    ),
                    metrics = listOf(
                        AggregationMetric.Numeric(
                            AggregationFunction.SUM,
                            AggregationExpression.Field(QueryField("amount")),
                            "total",
                        ),
                        AggregationMetric.Numeric(AggregationFunction.MIN, span, "span"),
                    ),
                )
                val row = backend.aggregate(QueryAdmission.Trusted.aggregate(agg, modelSchema)).toList().single()
                row.path("total").decimalValue().compareTo(java.math.BigDecimal.TEN).assert().isEqualTo(0)
                row.path("span").doubleValue().assert().isEqualTo(151.0)
                val listFilter = AndFilter(listOf(tenantFilter, ExpressionFilter(span, ComparisonOperator.GT, 100.0)))
                backend.list(QueryAdmission.Trusted.list(ListQuery(listFilter), modelSchema))
                    .toList().map { it.path("id").stringValue() }.assert().containsExactly("c1")
            }
            val visibleDs = contractViewDataset("visible_inf_contracts")
            val visibleSchema = schemaOf(visibleDs)
            val visibleBackend = checkNotNull(bindings.binding(visibleDs)).backend
            val visibleAgg = AggregationQuery(
                filter = tenantFilter,
                groupBy = listOf(
                    AggregationGroup.DateHistogram(QueryField("valid_to"), "bucket", AggregationDateUnit.MONTH),
                ),
                metrics = listOf(AggregationMetric.Count("count")),
            )
            assertThrows<QueryExecutionException> {
                visibleBackend.aggregate(QueryAdmission.Trusted.aggregate(visibleAgg, visibleSchema)).toList()
            }.message.assert().isEqualTo("Aggregation group [bucket] must be finite.")
        }

    private fun seedMaskedTimesView(): QueryDataset {
        seedMaskedTimesTable("masked_view_base")
        PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    "ALTER TABLE \"$schema\".\"masked_view_base\" ADD COLUMN raw_amount text NOT NULL DEFAULT '10'",
                )
                statement.execute(
                    "INSERT INTO \"$schema\".\"masked_view_base\" VALUES " +
                        "('other_tenant', 't2', '2025-01-01 00:00:00+00', '2025-06-01 00:00:00+00', " +
                        "'sales', '{\"department\":\"sales\"}', 'east', '{\"region\":\"east\"}', 'n/a')",
                )
                statement.execute(
                    "CREATE VIEW \"$schema\".\"masked_times_view\" AS " +
                        "SELECT id, tenant_id, started_at, right_valid_to, (raw_amount)::numeric AS amount, " +
                        "__access_cust_region, __access_cust__raw " +
                        "FROM \"$schema\".\"masked_view_base\" WHERE id <> 'hidden_row'",
                )
            }
        }
        return QueryDataset.of(AggregateType(CONTEXT, "masked_times_view")) {
            tenant("tenant_id")
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", "$schema.masked_times_view"))
            accessSource(
                QueryDatasetAccessSource(
                    alias = "cust",
                    aggregate = AggregateType("crm", "customer"),
                    role = DatasetAccessSourceRole.LEFT,
                    mode = DatasetJoinAccessMode.MASK_COLUMNS,
                    accessColumnPrefix = "__access_cust_",
                    rawAccessColumn = "__access_cust__raw",
                    dependentColumns = setOf("right_valid_to"),
                ),
            )
            field("id") { types(QueryValueType.STRING) }
            field("tenant_id") { types(QueryValueType.STRING) }
            field("started_at") {
                types(QueryValueType.STRING)
                semantic(Temporal.Date)
            }
            field("right_valid_to") {
                types(QueryValueType.STRING)
                semantic(Temporal.Date)
                nullable(true)
            }
            field("amount") { types(QueryValueType.DECIMAL) }
        }
    }

    @Test
    fun `masked ordinary view without row restrictions pushes tenant filter and fences masked infinity`(): Unit =
        runBlocking {
            val viewDs = seedMaskedTimesView()
            val modelSchema = schemaOf(viewDs)
            val span = AggregationExpression.DateDiff(
                QueryField("started_at"),
                QueryField("right_valid_to"),
                DateDiffUnit.DAY,
            )
            fun maskGateway(region: String) = DefaultDatasetQueryGateway(
                dataset = viewDs,
                backend = checkNotNull(bindings.binding(viewDs)).backend,
                schemaProvider = object : QueryModelSchemaProvider {
                    override suspend fun schema(): QueryModelSchema = modelSchema
                },
                policies = listOf(
                    QueryPolicy { caller, _ ->
                        AndFilter(
                            listOf(
                                TenantIdFilter(checkNotNull(caller.tenantId)),
                                DatasetAccess.sourceRestriction("cust", EqualFilter(QueryField("region"), region)),
                            ),
                        )
                    },
                ),
            )
            val alice = QueryCaller.of(Caller.of(subject = "alice", tenantId = "t1"))
            val agg = maskGateway("east").aggregate(
                AggregationQuery(
                    groupBy = listOf(
                        AggregationGroup.DateHistogram(
                            QueryField("right_valid_to"),
                            "bucket",
                            AggregationDateUnit.MONTH,
                        ),
                    ),
                    metrics = listOf(
                        AggregationMetric.Numeric(
                            AggregationFunction.SUM,
                            AggregationExpression.Field(QueryField("amount")),
                            "total",
                        ),
                        AggregationMetric.Numeric(AggregationFunction.MIN, span, "span"),
                    ),
                ),
                alice,
            ).toList()
            agg.single().path("total").decimalValue().compareTo(java.math.BigDecimal.TEN).assert().isEqualTo(0)
            agg.single().path("span").doubleValue().assert().isEqualTo(151.0)
            val bob = QueryCaller.of(Caller.of(subject = "bob", tenantId = "t1"))
            assertVisibleInfiniteComputationsFail(maskGateway("west"), bob, span)
        }

    @Test
    fun `BC leap day read fails with named QueryExecutionException and temporal arrays are refused at schema compile`(): Unit =
        runBlocking {
            PostgresFixture.dataSource.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute(
                        "CREATE TABLE \"$schema\".\"bc_leap\" " +
                            "(id text NOT NULL, tenant_id text NOT NULL, valid_to date NOT NULL)",
                    )
                    statement.execute(
                        "INSERT INTO \"$schema\".\"bc_leap\" VALUES ('b1', 't1', '0005-02-29 BC')",
                    )
                    statement.execute(
                        "CREATE TABLE \"$schema\".\"date_arr\" " +
                            "(id text NOT NULL, tenant_id text NOT NULL, days date[])",
                    )
                }
            }
            val leapCase =
                ColumnCase("bc_leap", "date", viaView = false, finiteLiteral = "2025-06-15", expectedFinite = "")
            val leapDs = dataset(leapCase)
            val leapSchema = schemaOf(leapDs)
            val leapBackend = checkNotNull(bindings.binding(leapDs)).backend
            assertThrows<QueryExecutionException> {
                leapBackend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), leapSchema)).toList()
            }.message.assert().isEqualTo("Query result [valid_to] holds a time the PostgreSQL driver cannot read.")

            val arrDs = QueryDataset.of(AggregateType(CONTEXT, "date_arr")) {
                tenant("tenant_id")
                identity("id")
                storage(WowJson.mapper.createObjectNode().put("table", "$schema.date_arr"))
                field("id") { types(QueryValueType.STRING) }
                field("tenant_id") { types(QueryValueType.STRING) }
                field("days") { types(QueryValueType.STRING) }
            }
            assertThrows<QuerySchemaValidationException> {
                schemaOf(arrDs)
            }
        }

    fun cases(): List<ColumnCase> = CASES

    data class ColumnCase(
        val relation: String,
        val sqlType: String,
        val viaView: Boolean,
        val finiteLiteral: String,
        val expectedFinite: String,
    ) {
        override fun toString(): String = "$sqlType (${if (viaView) "view with NULLs" else "NOT NULL"})"
    }

    private companion object {
        const val CONTEXT = "tread"
        val CASES = listOf(
            ColumnCase(
                "t_date",
                "date",
                viaView = false,
                finiteLiteral = "2025-06-15",
                expectedFinite = "2025-06-15T00:00:00Z"
            ),
            ColumnCase(
                "v_date",
                "date",
                viaView = true,
                finiteLiteral = "2025-06-15",
                expectedFinite = "2025-06-15T00:00:00Z"
            ),
            ColumnCase(
                "t_ts",
                "timestamp",
                viaView = false,
                finiteLiteral = "2025-06-15 12:34:56.123456",
                expectedFinite = "2025-06-15T12:34:56.123456Z"
            ),
            ColumnCase(
                "v_ts",
                "timestamp",
                viaView = true,
                finiteLiteral = "2025-06-15 12:34:56.123456",
                expectedFinite = "2025-06-15T12:34:56.123456Z"
            ),
            ColumnCase(
                "t_tstz",
                "timestamptz",
                viaView = false,
                finiteLiteral = "2025-06-15 12:34:56.123456+00",
                expectedFinite = "2025-06-15T12:34:56.123456Z"
            ),
            ColumnCase(
                "v_tstz",
                "timestamptz",
                viaView = true,
                finiteLiteral = "2025-06-15 12:34:56.123456+00",
                expectedFinite = "2025-06-15T12:34:56.123456Z"
            ),
        )
    }
}
