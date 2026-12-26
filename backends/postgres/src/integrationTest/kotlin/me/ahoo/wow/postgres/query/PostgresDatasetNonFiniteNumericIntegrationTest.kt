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

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.testcontainers.postgresql.PostgreSQLContainer
import java.math.BigDecimal
import java.util.UUID

/**
 * Verifies PostgreSQL `numeric` non-finite guards (`(x) - (x) = 'NaN'::numeric`):
 * - rows excluded by tenant, non-numeric filters, or ordinary view `JOIN` / `WHERE` never fail;
 * - constrained `numeric(10, 2)` holding `'NaN'` still fails across filter, sort, group, and sum;
 * - finite values beyond `float8` range (`1e400`) filter, sort, and read cleanly without overflow;
 * - the guard runs on the stated minimum server version, PostgreSQL 15.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresDatasetNonFiniteNumericIntegrationTest {
    private val schema = "ds_num_nf_" + UUID.randomUUID().toString().replace("-", "").take(10)
    private val bindings by lazy { PostgresDatasetBindings(PostgresFixture.dataSource, PostgresDatasetOptions(schema)) }

    @BeforeAll
    @Suppress("LongMethod")
    fun createFixtureTables() {
        PostgresFixture.dataSource.connection.use { conn ->
            conn.createStatement().use { st ->
                st.execute("CREATE SCHEMA \"$schema\"")
                st.execute(
                    """
                    CREATE TABLE "$schema"."ledger" (
                        id text NOT NULL,
                        tenant_id text NOT NULL,
                        amount numeric NOT NULL
                    )
                    """.trimIndent(),
                )
                st.execute("CREATE TABLE \"$schema\".\"approved\" (ledger_id text NOT NULL)")
                st.execute(
                    """
                    INSERT INTO "$schema"."ledger" VALUES
                    ('ok1', 't1', 10.50),
                    ('ok2', 't1', 20.25),
                    ('nan_t1', 't1', 'NaN'::numeric),
                    ('inf_t2', 't2', 'Infinity'::numeric),
                    ('ninf_t2', 't2', '-Infinity'::numeric)
                    """.trimIndent(),
                )
                st.execute("INSERT INTO \"$schema\".\"approved\" VALUES ('ok1'), ('ok2')")
                st.execute(
                    """
                    CREATE VIEW "$schema"."approved_joined" AS
                    SELECT l.id, l.tenant_id, l.amount
                    FROM "$schema"."ledger" l
                    INNER JOIN "$schema"."approved" a ON a.ledger_id = l.id
                    """.trimIndent(),
                )
                st.execute(
                    """
                    CREATE VIEW "$schema"."approved_filtered" AS
                    SELECT id, tenant_id, amount
                    FROM "$schema"."ledger"
                    WHERE id IN ('ok1', 'ok2')
                    """.trimIndent(),
                )
                st.execute(
                    """
                    CREATE TABLE "$schema"."scaled_nan" (
                        id text NOT NULL,
                        tenant_id text NOT NULL,
                        amount numeric(10, 2) NOT NULL
                    )
                    """.trimIndent(),
                )
                st.execute(
                    """
                    INSERT INTO "$schema"."scaled_nan" VALUES
                    ('s1', 't1', 12.34),
                    ('s2', 't1', 'NaN'::numeric)
                    """.trimIndent(),
                )
                st.execute(
                    """
                    CREATE TABLE "$schema"."huge_finite" (
                        id text NOT NULL,
                        tenant_id text NOT NULL,
                        amount numeric NOT NULL
                    )
                    """.trimIndent(),
                )
                st.execute(
                    """
                    INSERT INTO "$schema"."huge_finite" VALUES
                    ('h1', 't1', 1e400),
                    ('h2', 't1', 100)
                    """.trimIndent(),
                )
                st.execute(
                    """
                    CREATE TABLE "$schema"."two_decimals" (
                        id text NOT NULL,
                        tenant_id text NOT NULL,
                        amount1 numeric NOT NULL,
                        amount2 numeric NOT NULL
                    )
                    """.trimIndent(),
                )
                st.execute(
                    """
                    INSERT INTO "$schema"."two_decimals" VALUES
                    ('d1', 't1', 200, 'NaN'::numeric)
                    """.trimIndent(),
                )
            }
        }
    }

    private fun dataset(relation: String, qualifiedSchema: String = schema): QueryDataset =
        QueryDataset.of(DatasetName.of("num_nf", relation)) {
            tenant("tenant_id")
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", "$qualifiedSchema.$relation"))
            field("id") { types(QueryValueType.STRING) }
            field("tenant_id") { types(QueryValueType.STRING) }
            field("amount") { types(QueryValueType.DECIMAL) }
        }

    private suspend fun schemaOf(
        ds: QueryDataset,
        dsBindings: PostgresDatasetBindings = bindings,
    ): QueryModelSchema {
        val datasets = QueryDatasets(listOf(ds))
        return QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = dsBindings, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        ).schema(QueryModelRef.Dataset(ds.name))
    }

    @Test
    @Suppress("LongMethod")
    fun `excluded non-finite numeric rows by tenant, non-numeric filter, or view do not fail`(): Unit = runBlocking {
        val ledgerDs = dataset("ledger")
        val ledgerSchema = schemaOf(ledgerDs)
        val ledgerBackend = checkNotNull(bindings.binding(ledgerDs)).backend

        val excludeFilter = AndFilter(
            listOf(
                TenantIdFilter("t1"),
                NotEqualFilter(QueryField("id"), "nan_t1"),
            ),
        )
        val byAmountDesc = listOf(Sort(QueryField("amount"), Sort.Direction.DESC))
        val rows = ledgerBackend.list(
            QueryAdmission.Trusted.list(
                ListQuery(
                    AndFilter(listOf(excludeFilter, LessThanFilter(QueryField("amount"), BigDecimal("100")))),
                    sort = byAmountDesc,
                ),
                ledgerSchema,
            ),
        ).toList()
        rows.map { it.path("id").stringValue() }.assert().containsExactly("ok2", "ok1")

        val agg = AggregationQuery(
            filter = excludeFilter,
            groupBy = listOf(AggregationGroup.Histogram(QueryField("amount"), "amt", 5.0)),
            metrics = listOf(
                AggregationMetric.Numeric(
                    AggregationFunction.SUM,
                    AggregationExpression.Field(QueryField("amount")),
                    "total",
                ),
            ),
        )
        val groups = ledgerBackend.aggregate(QueryAdmission.Trusted.aggregate(agg, ledgerSchema)).toList()
        groups.assert().hasSize(2)

        // Ordinary views excluding non-finite rows via INNER JOIN or WHERE never fail either.
        listOf("approved_joined", "approved_filtered").forEach { viewName ->
            val viewDs = dataset(viewName)
            val viewSchema = schemaOf(viewDs)
            val viewBackend = checkNotNull(bindings.binding(viewDs)).backend

            val viewRows = viewBackend.list(
                QueryAdmission.Trusted.list(
                    ListQuery(LessThanFilter(QueryField("amount"), BigDecimal("100")), sort = byAmountDesc),
                    viewSchema,
                ),
            ).toList()
            viewRows.map { it.path("id").stringValue() }.assert().containsExactly("ok2", "ok1")

            val sumRow = viewBackend.aggregate(
                QueryAdmission.Trusted.aggregate(
                    AggregationQuery(
                        metrics = listOf(
                            AggregationMetric.Numeric(
                                AggregationFunction.SUM,
                                AggregationExpression.Field(QueryField("amount")),
                                "total",
                            ),
                        ),
                    ),
                    viewSchema,
                ),
            ).toList().single()
            sumRow.path("total").decimalValue().compareTo(BigDecimal("30.75")).assert().isZero()
        }
    }

    @Test
    fun `constrained numeric(10, 2) holding NaN fails and finite 1e400 filters and sorts cleanly`(): Unit = runBlocking {
        val scaledDs = dataset("scaled_nan")
        val scaledSchema = schemaOf(scaledDs)
        val scaledBackend = checkNotNull(bindings.binding(scaledDs)).backend

        assertThrows<QueryExecutionException> {
            scaledBackend.list(
                QueryAdmission.Trusted.list(
                    ListQuery(LessThanFilter(QueryField("amount"), BigDecimal("100"))),
                    scaledSchema,
                ),
            ).toList()
        }.message.assert().isEqualTo("Query result [amount] must be finite.")

        assertThrows<QueryExecutionException> {
            scaledBackend.list(
                QueryAdmission.Trusted.list(
                    ListQuery(MatchAllFilter, sort = listOf(Sort(QueryField("amount"), Sort.Direction.ASC))),
                    scaledSchema,
                ),
            ).toList()
        }.message.assert().isEqualTo("Query result [amount] must be finite.")

        assertThrows<QueryExecutionException> {
            scaledBackend.aggregate(
                QueryAdmission.Trusted.aggregate(
                    AggregationQuery(
                        metrics = listOf(
                            AggregationMetric.Numeric(
                                AggregationFunction.SUM,
                                AggregationExpression.Field(QueryField("amount")),
                                "total",
                            ),
                        ),
                    ),
                    scaledSchema,
                ),
            ).toList()
        }.message.assert().isEqualTo("Aggregation metric [total] must be finite.")

        // Finite numeric 1e400 exceeds float8 max (~1.8e308) and must filter, sort, and read without overflow.
        val hugeDs = dataset("huge_finite")
        val hugeSchema = schemaOf(hugeDs)
        val hugeBackend = checkNotNull(bindings.binding(hugeDs)).backend

        val filtered = hugeBackend.list(
            QueryAdmission.Trusted.list(
                ListQuery(
                    GreaterThanFilter(QueryField("amount"), BigDecimal("1e399")),
                    sort = listOf(Sort(QueryField("amount"), Sort.Direction.DESC)),
                ),
                hugeSchema,
            ),
        ).toList()
        filtered.map { it.path("id").stringValue() }.assert().containsExactly("h1")

        val sorted = hugeBackend.list(
            QueryAdmission.Trusted.list(
                ListQuery(MatchAllFilter, sort = listOf(Sort(QueryField("amount"), Sort.Direction.DESC))),
                hugeSchema,
            ),
        ).toList()
        sorted.map { it.path("id").stringValue() }.assert().containsExactly("h1", "h2")
    }

    @Test
    fun `EQ, NE, IN, BETWEEN and two-column decimal sibling filters fail on stored NaN`(): Unit = runBlocking {
        val scaledDs = dataset("scaled_nan")
        val scaledSchema = schemaOf(scaledDs)
        val scaledBackend = checkNotNull(bindings.binding(scaledDs)).backend
        val amount = QueryField("amount")
        val onlyId = Projection(include = listOf(QueryField("id")))
        listOf(
            EqualFilter(amount, BigDecimal("12.34")),
            NotEqualFilter(amount, BigDecimal("99.99")),
            InFilter(amount, listOf(BigDecimal("12.34"), BigDecimal("20.00"))),
            BetweenFilter(amount, BigDecimal.ZERO, BigDecimal("100")),
        ).forEach { filter ->
            assertThrows<QueryExecutionException> {
                scaledBackend.list(QueryAdmission.Trusted.list(ListQuery(filter, onlyId), scaledSchema)).toList()
            }.message.assert().isEqualTo("Query result [amount] must be finite.")
        }

        // Two numeric sibling conjuncts: amount1 = 200 does not prevent checking sibling numeric amount2 = NaN.
        val twoDs = QueryDataset.of(DatasetName.of("num_nf", "two_decimals")) {
            tenant("tenant_id")
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", "$schema.two_decimals"))
            field("id") { types(QueryValueType.STRING) }
            field("tenant_id") { types(QueryValueType.STRING) }
            field("amount1") { types(QueryValueType.DECIMAL) }
            field("amount2") { types(QueryValueType.DECIMAL) }
        }
        val twoSchema = schemaOf(twoDs)
        val twoBackend = checkNotNull(bindings.binding(twoDs)).backend
        val siblingFilter = AndFilter(
            listOf(
                LessThanFilter(QueryField("amount1"), BigDecimal("100")),
                GreaterThanFilter(QueryField("amount2"), BigDecimal.ONE),
            ),
        )
        assertThrows<QueryExecutionException> {
            twoBackend.list(QueryAdmission.Trusted.list(ListQuery(siblingFilter), twoSchema)).toList()
        }.message.assert().isEqualTo("Query result [amount2] must be finite.")
    }

    @Test
    @Suppress("LongMethod")
    fun `numeric non-finite guards run on PostgreSQL 15 across filter, sort, and sum`(): Unit = runBlocking {
        PostgreSQLContainer(POSTGRES_15).use { pg15 ->
            pg15.start()
            HikariDataSource(
                HikariConfig().apply {
                    jdbcUrl = pg15.jdbcUrl
                    username = pg15.username
                    password = pg15.password
                    maximumPoolSize = 2
                },
            ).use { ds15 ->
                val pg15Schema = "pg15_num"
                ds15.connection.use { conn ->
                    conn.createStatement().use { st ->
                        st.execute("CREATE SCHEMA \"$pg15Schema\"")
                        st.execute(
                            """
                            CREATE TABLE "$pg15Schema"."amounts" (
                                id text NOT NULL,
                                tenant_id text NOT NULL,
                                amount numeric NOT NULL
                            )
                            """.trimIndent(),
                        )
                        st.execute(
                            """
                            INSERT INTO "$pg15Schema"."amounts" VALUES
                            ('a1', 't1', 10.50),
                            ('a2', 't1', 1e400),
                            ('a3', 't1', 'NaN'::numeric)
                            """.trimIndent(),
                        )
                    }
                }
                val pg15Bindings = PostgresDatasetBindings(ds15, PostgresDatasetOptions(pg15Schema))
                val ds = dataset("amounts", pg15Schema)
                val modelSchema = schemaOf(ds, pg15Bindings)
                val backend = checkNotNull(pg15Bindings.binding(ds)).backend

                // Finite rows excluding a3 pass filter, sort, sum, histogram group, distinct count, and percentile on PG 15.
                val finiteOnly = NotEqualFilter(QueryField("id"), "a3")
                val rows = backend.list(
                    QueryAdmission.Trusted.list(
                        ListQuery(
                            AndFilter(listOf(finiteOnly, GreaterThanFilter(QueryField("amount"), BigDecimal.ONE))),
                            sort = listOf(Sort(QueryField("amount"), Sort.Direction.DESC)),
                        ),
                        modelSchema,
                    ),
                ).toList()
                rows.map { it.path("id").stringValue() }.assert().containsExactly("a2", "a1")

                val sumRow = backend.aggregate(
                    QueryAdmission.Trusted.aggregate(
                        AggregationQuery(
                            filter = finiteOnly,
                            metrics = listOf(
                                AggregationMetric.Numeric(
                                    AggregationFunction.SUM,
                                    AggregationExpression.Field(QueryField("amount")),
                                    "total",
                                ),
                                AggregationMetric.DistinctCount(
                                    AggregationExpression.Field(QueryField("amount")),
                                    "distinct_amt",
                                ),
                            ),
                        ),
                        modelSchema,
                    ),
                ).toList().single()
                sumRow.path("total").decimalValue().compareTo(BigDecimal("1e400").add(BigDecimal("10.50")))
                    .assert().isZero()
                sumRow.path("distinct_amt").longValue().assert().isEqualTo(2L)

                val pg15Grouped = backend.aggregate(
                    QueryAdmission.Trusted.aggregate(
                        AggregationQuery(
                            filter = EqualFilter(QueryField("id"), "a1"),
                            groupBy = listOf(AggregationGroup.Histogram(QueryField("amount"), "bucket", 5.0)),
                            metrics = listOf(
                                AggregationMetric.Percentile(
                                    AggregationExpression.Field(QueryField("amount")),
                                    0.5,
                                    "p50",
                                ),
                            ),
                        ),
                        modelSchema,
                    ),
                ).toList().single()
                pg15Grouped.path("p50").doubleValue().assert().isEqualTo(10.5)

                // Visible NaN row fails filter, sort, sum, histogram group, distinct count, and percentile on PG 15.
                assertThrows<QueryExecutionException> {
                    backend.list(
                        QueryAdmission.Trusted.list(
                            ListQuery(GreaterThanFilter(QueryField("amount"), BigDecimal.ONE)),
                            modelSchema,
                        ),
                    ).toList()
                }.message.assert().isEqualTo("Query result [amount] must be finite.")

                assertThrows<QueryExecutionException> {
                    backend.list(
                        QueryAdmission.Trusted.list(
                            ListQuery(MatchAllFilter, sort = listOf(Sort(QueryField("amount"), Sort.Direction.ASC))),
                            modelSchema,
                        ),
                    ).toList()
                }.message.assert().isEqualTo("Query result [amount] must be finite.")

                assertThrows<QueryExecutionException> {
                    backend.aggregate(
                        QueryAdmission.Trusted.aggregate(
                            AggregationQuery(
                                metrics = listOf(
                                    AggregationMetric.Numeric(
                                        AggregationFunction.SUM,
                                        AggregationExpression.Field(QueryField("amount")),
                                        "total",
                                    ),
                                ),
                            ),
                            modelSchema,
                        ),
                    ).toList()
                }.message.assert().isEqualTo("Aggregation metric [total] must be finite.")

                assertThrows<QueryExecutionException> {
                    backend.aggregate(
                        QueryAdmission.Trusted.aggregate(
                            AggregationQuery(
                                groupBy = listOf(AggregationGroup.Histogram(QueryField("amount"), "bucket", 5.0)),
                                metrics = listOf(AggregationMetric.Count("n")),
                            ),
                            modelSchema,
                        ),
                    ).toList()
                }.message.assert().isEqualTo("Aggregation group [bucket] must be finite.")

                assertThrows<QueryExecutionException> {
                    backend.aggregate(
                        QueryAdmission.Trusted.aggregate(
                            AggregationQuery(
                                metrics = listOf(
                                    AggregationMetric.DistinctCount(
                                        AggregationExpression.Field(QueryField("amount")),
                                        "distinct_amt",
                                    ),
                                ),
                            ),
                            modelSchema,
                        ),
                    ).toList()
                }.message.assert().isEqualTo("Aggregation metric [distinct_amt] must be finite.")

                assertThrows<QueryExecutionException> {
                    backend.aggregate(
                        QueryAdmission.Trusted.aggregate(
                            AggregationQuery(
                                filter = NotEqualFilter(QueryField("id"), "a2"),
                                metrics = listOf(
                                    AggregationMetric.Percentile(
                                        AggregationExpression.Field(QueryField("amount")),
                                        0.5,
                                        "p50",
                                    ),
                                ),
                            ),
                            modelSchema,
                        ),
                    ).toList()
                }.message.assert().isEqualTo("Aggregation metric [p50] must be finite.")
            }
        }
    }

    private companion object {
        const val POSTGRES_15 = "postgres:15-alpine"
    }
}
