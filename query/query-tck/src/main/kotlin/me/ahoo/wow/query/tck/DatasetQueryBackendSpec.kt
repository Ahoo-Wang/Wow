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

package me.ahoo.wow.query.tck

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.flow.toList
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CountResult
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.IdsFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.backend.paged
import me.ahoo.wow.query.backend.single
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasetSource
import me.ahoo.wow.query.dataset.QueryDatasetSources
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.error.QueryTimeoutException
import me.ahoo.wow.query.policy.OwnerRestrictions
import me.ahoo.wow.query.policy.QueryOwnership
import me.ahoo.wow.query.policy.ScopeQueryPolicy
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QuerySchemaException
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QuerySensitivityPolicy
import me.ahoo.wow.query.schema.QueryValueType
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import kotlin.math.sqrt

/**
 * The dataset backend contract (the 9.x `DatasetQueryBackendSpec` of wow-tck): every dataset query
 * backend passes it over a flat table: the filter semantics matrix, records (sort, projection, offset and keyset
 * pages, counts), aggregation, the dataset's tenant column, and the gateway's scope over it. A backend's test supplies
 * its bindings ([createDatasetBindings]) and loads each table in [createTable].
 *
 * Queries run through trusted admission against the schema the Catalog compiles from the dataset's declaration and
 * the storage's facts, as a gateway would but without governance, except the gateway test.
 *
 * The cases come in families, each a parent class of this one ([DatasetQueryFixtures] lists them); this class
 * holds the gateway case and the tables.
 */
@WowSpi
abstract class DatasetQueryBackendSpec : DatasetKeyCases() {
    @Test
    fun `the gateway restricts every query to the caller's tenant column`() = blocking {
        val datasets = QueryDatasets(listOf(orders.dataset))
        val gateways = DatasetQueryGateways.of(
            datasets,
            catalog(datasets),
            bindings,
            policies = listOf(
                ScopeQueryPolicy(ownerships = QueryOwnership.OWNERS, restrictions = OwnerRestrictions.BY_OWNERSHIP)
            )
        )
        val gateway = checkNotNull(gateways[orders.dataset.name])
        val t2 = QueryCaller(Caller(tenantId = "t2", tenantLevel = true), entry = QueryEntry.HTTP)
        gateway.count(CountQuery(MatchAllFilter), t2).assert().isEqualTo(CountResult(1, exact = true))
        gateway.list(ListQuery(MatchAllFilter, limit = 10), t2).toList().map { it.path(ID).stringValue() }
            .assert().containsExactly("o6")
        gateway.single(SingleQuery(IdsFilter(listOf("o1"))), t2).assert().isNull()
        gateway.count(
            CountQuery(MatchAllFilter),
            QueryCaller.IN_PROCESS
        ).assert().isEqualTo(CountResult(6, exact = true))
        Unit
    }

    @Test
    fun `variance, stddev and percentile aggregate values and return null on empty input`() = blocking {
        val spread = target(SPREAD)
        val value = QueryField("value")
        val summary = spread.aggregate(
            AggregationQuery(
                metrics = listOf(
                    numeric(AggregationFunction.VARIANCE, value, "variance"),
                    numeric(AggregationFunction.STDDEV, value, "stddev"),
                    AggregationMetric.Percentile(AggregationExpression.Field(value), 50.0, "p50"),
                    AggregationMetric.Percentile(AggregationExpression.Field(value), 90.0, "p90"),
                ),
            ),
        ).single()
        // Values: 10, 20, 30, 40, 50 -> mean=30, population variance=200, population stddev=sqrt(200).
        // Exact nearest-rank: p50 = 30.0, p90 = 50.0; backends that estimate percentiles must declare PERCENTILE approximate.
        (summary.path("variance").doubleValue() - 200.0).assert().isBetween(-EPSILON, EPSILON)
        (summary.path("stddev").doubleValue() - sqrt(200.0)).assert().isBetween(-EPSILON, EPSILON)
        RoundingContract.assertApproximateMetric(
            spread.schema,
            "PERCENTILE",
            "percentile",
            summary.path("p50").decimalValue(),
            BigDecimal("30.0"),
            25.0..35.0,
        )
        RoundingContract.assertApproximateMetric(
            spread.schema,
            "PERCENTILE",
            "percentile",
            summary.path("p90").decimalValue(),
            BigDecimal("50.0"),
            40.0..50.0,
        )
        val empty = spread.aggregate(
            AggregationQuery(
                filter = EqualFilter(TENANT_COLUMN, "missing"),
                metrics = listOf(
                    numeric(AggregationFunction.VARIANCE, value, "variance"),
                    numeric(AggregationFunction.STDDEV, value, "stddev"),
                    AggregationMetric.Percentile(AggregationExpression.Field(value), 50.0, "p50"),
                ),
            ),
        ).single()
        empty.path("variance").isNull.assert().isTrue()
        empty.path("stddev").isNull.assert().isTrue()
        empty.path("p50").isNull.assert().isTrue()
        Unit
    }

    @Test
    fun `masking protects display and confidential fields and refuses confidential comparisons and aggregations`() =
        blocking {
            val storage = createTable(CONTACTS)
            val dataset = QueryDataset.of(DatasetName.of(CONTEXT, "contacts_masked")) {
                tenant(TENANT_COLUMN.path)
                identity(ID)
                storage(storage)
                listOf(ID, TENANT_COLUMN.path, "phone", "secret").forEach { field(it) { types(QueryValueType.STRING) } }
                sensitive("phone", SensitivityLevel.DISPLAY, QueryMask.Keep.of(suffix = 4))
                sensitive("secret", SensitivityLevel.CONFIDENTIAL, QueryMask.FULL)
            }
            val datasets = QueryDatasets(listOf(dataset))
            val gateways = DatasetQueryGateways.of(datasets, catalog(datasets), bindings)
            val gateway = checkNotNull(gateways[dataset.name])
            val rows = gateway.list(ListQuery(MatchAllFilter, limit = 10), QueryCaller.IN_PROCESS).toList()
            rows.assert().hasSize(1)
            rows.single().path("phone").stringValue().assert().isEqualTo("*******8000")
            rows.single().path("secret").stringValue().assert().isEqualTo("**********")
            // Under displayComparable = true, DISPLAY fields can be filtered (still masked in responses),
            // while CONFIDENTIAL fields remain refused for comparisons and aggregations.
            val displayComparableCatalog = QuerySchemaCatalog(
                storages = me.ahoo.wow.query.backend.QueryBackendStorages(
                    datasetBindings = bindings,
                    datasets = datasets,
                ),
                compiler = QueryModelCompiler.of(
                    datasets = datasets,
                    sensitivity = QuerySensitivityPolicy.of(displayComparable = true),
                ),
                datasets = datasets,
            )
            val displayComparableGateways = DatasetQueryGateways.of(datasets, displayComparableCatalog, bindings)
            val displayComparableGateway = checkNotNull(displayComparableGateways[dataset.name])
            val matched = displayComparableGateway.list(
                ListQuery(EqualFilter(QueryField("phone"), "13800138000"), limit = 10),
                QueryCaller.IN_PROCESS,
            ).toList()
            matched.assert().hasSize(1)
            matched.single().path("phone").stringValue().assert().isEqualTo("*******8000")
            val compared = runCatching {
                displayComparableGateway.count(
                    CountQuery(EqualFilter(QueryField("secret"), "top-secret")),
                    QueryCaller.IN_PROCESS,
                )
            }.exceptionOrNull()
            (compared as? QuerySchemaValidationException)?.violation?.code.assert()
                .describedAs("$compared").isEqualTo(QueryErrorCodes.PROTECTED_COMPARISON)
            val aggregated = runCatching {
                displayComparableGateway.aggregate(
                    AggregationQuery(
                        groupBy = listOf(AggregationGroup.Terms(QueryField("secret"), "secret")),
                        metrics = listOf(AggregationMetric.Count("n")),
                    ),
                    QueryCaller.IN_PROCESS,
                ).toList()
            }.exceptionOrNull()
            (aggregated as? QuerySchemaValidationException)?.violation?.code.assert()
                .describedAs("$aggregated").isEqualTo(QueryErrorCodes.PROTECTED_AGGREGATION)
            Unit
        }

    @Test
    fun `lineage inherits source masks and refuses loosening, opaque columns, none over protected sources and unknown sources`() =
        blocking {
            val storage = createTable(CONTACTS)
            fun dataset(
                name: String,
                lineage: QueryDatasetLineage = QueryDatasetLineage.SOURCE,
                fields: List<String> = listOf(ID, TENANT_COLUMN.path, "phone", "secret"),
                block: me.ahoo.wow.query.dataset.QueryDatasetBuilder.() -> Unit = {},
            ) = QueryDataset.of(DatasetName.of(CONTEXT, name)) {
                tenant(TENANT_COLUMN.path)
                identity(ID)
                storage(storage)
                lineage(lineage)
                fields.forEach { field(it) { types(QueryValueType.STRING) } }
                block()
            }
            fun engine(ds: QueryDataset, source: QueryDatasetSource?) = QueryEngine.Builder(Manifest())
                .datasets(
                    QueryDatasets(listOf(ds)),
                    object : QueryBindings<QueryDataset> by bindings, QueryDatasetSources {
                        override fun sourceOf(dataset: QueryDataset): QueryDatasetSource? = source
                    },
                ).build()
            val protectedSource = QueryDatasetSource.of(
                description = "tck contacts source",
                columns = mapOf(
                    "phone" to QueryDatasetSource.Masked.of(
                        "state.phone",
                        SensitivityLevel.CONFIDENTIAL,
                        QueryMask.Keep.of(suffix = 4),
                    ),
                    "secret" to QueryDatasetSource.Opaque.of(listOf("state.secret")),
                ),
                tenant = TENANT_COLUMN.path,
            )
            val safeFields = listOf(ID, TENANT_COLUMN.path, "phone")
            val inherited = dataset("contacts_inherited", fields = safeFields)
            val row = checkNotNull(engine(inherited, protectedSource).datasets[inherited.name])
                .list(ListQuery(MatchAllFilter, limit = 10), QueryCaller.IN_PROCESS).toList().single()
            row.path("phone").stringValue().assert().isEqualTo("*******8000")

            val looser = dataset("contacts_looser", fields = safeFields) {
                sensitive("phone", SensitivityLevel.DISPLAY, QueryMask.Keep.of(suffix = 4))
            }
            runCatching { engine(looser, protectedSource) }
                .exceptionOrNull().assert().isInstanceOf(IllegalArgumentException::class.java)
            runCatching { engine(dataset("contacts_opaque"), protectedSource) }
                .exceptionOrNull().assert().isInstanceOf(IllegalArgumentException::class.java)
            runCatching { engine(dataset("contacts_none", QueryDatasetLineage.NONE), protectedSource) }
                .exceptionOrNull().assert().isInstanceOf(IllegalArgumentException::class.java)
            val unknown = dataset("contacts_unknown")
            runCatching {
                checkNotNull(engine(unknown, null).datasets[unknown.name])
                    .count(CountQuery(MatchAllFilter), QueryCaller.IN_PROCESS)
            }.exceptionOrNull().assert().isInstanceOf(QueryDatasetUnavailableException::class.java)
            Unit
        }

    @Test
    fun `an expired timeout fails every primitive with the timeout error`() = blocking {
        val expired = Duration.ZERO
        suspend fun fails(block: suspend () -> Any?) {
            val error = runCatching { block() }.exceptionOrNull()
            (error is QueryTimeoutException).assert().describedAs("$error").isTrue()
            (error as QueryTimeoutException).errorCode.assert().isEqualTo(QueryErrors.TIMEOUT)
        }
        fails {
            orders.backend.list(
                QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), orders.schema).withTimeout(expired)
            ).toList()
        }
        fails {
            orders.backend.paged(
                QueryAdmission.Trusted.paged(PagedQuery(MatchAllFilter), orders.schema).withTimeout(expired)
            )
        }
        fails {
            orders.backend.countBounded(
                QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), orders.schema).withTimeout(expired)
            )
        }
        fails {
            val aggregation = AggregationQuery(MatchAllFilter, metrics = listOf(AggregationMetric.Count("count")))
            orders.backend.aggregate(
                QueryAdmission.Trusted.aggregate(aggregation, orders.schema).withTimeout(expired)
            ).toList()
        }
        val generous = QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), orders.schema)
            .withTimeout(Duration.ofSeconds(30))
        orders.backend.countBounded(generous).assert().isEqualTo(CountResult(6, exact = true))
        Unit
    }

    @Test
    fun `cancelling a dataset stream propagates CancellationException`() = blocking {
        val job = Job().apply { cancel(CancellationException("caller cancelled")) }
        val error = runCatching {
            kotlinx.coroutines.withContext(job) {
                orders.backend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), orders.schema)).toList()
            }
        }.exceptionOrNull()
        error.assert().isInstanceOf(CancellationException::class.java)
        Unit
    }

    @Test
    fun `metadataTtl refreshes schema changes when expired`() = blocking {
        val rereading = createDatasetBindings(Duration.ZERO)
        Assumptions.assumeTrue(rereading != null, "Backend does not expose metadataTtl bindings.")
        val bindingsWithZeroTtl = checkNotNull(rereading)
        val tableName = "evolving_schema"
        val initial = DatasetTable(
            name = tableName,
            columns = listOf(
                DatasetColumn(ID, DatasetColumn.Type.STRING),
                DatasetColumn(TENANT_COLUMN.path, DatasetColumn.Type.STRING),
            ),
            rows = listOf(mapOf(ID to "e1", TENANT_COLUMN.path to "t1")),
        )
        val storage = createTable(initial)
        val declared = QueryDataset.of(DatasetName.of(CONTEXT, tableName)) {
            tenant(TENANT_COLUMN.path)
            identity(ID)
            storage(storage)
            listOf(ID, TENANT_COLUMN.path, "extra").forEach { field(it) { types(QueryValueType.STRING) } }
        }
        val datasets = QueryDatasets(listOf(declared))
        val schemaCatalog = QuerySchemaCatalog(
            storages = me.ahoo.wow.query.backend.QueryBackendStorages(
                datasetBindings = bindingsWithZeroTtl,
                datasets = datasets,
            ),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        runCatching { schemaCatalog.schema(QueryModelRef.Dataset(declared.name)) }
            .exceptionOrNull().assert().isInstanceOf(QuerySchemaException::class.java)

        val evolved = DatasetTable(
            name = tableName,
            columns = initial.columns + DatasetColumn("extra", DatasetColumn.Type.STRING),
            rows = listOf(mapOf(ID to "e1", TENANT_COLUMN.path to "t1", "extra" to "added")),
        )
        createTable(evolved)
        val schema = schemaCatalog.schema(QueryModelRef.Dataset(declared.name))
        schema.field(QueryField("extra")).assert().isNotNull()
        val backend = checkNotNull(bindingsWithZeroTtl.binding(declared)).backend
        val rows = backend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), schema)).toList()
        rows.map { it.path("extra").stringValue() }.assert().containsExactly("added")
        Unit
    }

    companion object {
        const val CONTEXT: String = "tck"
        const val ID: String = "id"

        /** The column each semantic shape's probes are stored in. */
        val SEMANTIC_FIELDS: Map<SemanticShape, String> = mapOf(
            SemanticShape.STRING to "string_value",
            SemanticShape.NUMBER to "number_value",
            SemanticShape.STRING_ARRAY to "array_value",
        )

        /** The columns of [SEMANTIC]: its id and tenant, and one column for each shape's probes. */
        private val SEMANTIC_COLUMNS = listOf(
            DatasetColumn(ID, DatasetColumn.Type.STRING),
            DatasetColumn(TENANT_COLUMN.path, DatasetColumn.Type.STRING),
            DatasetColumn("string_value", DatasetColumn.Type.STRING, nullable = true),
            DatasetColumn("number_value", DatasetColumn.Type.INTEGER, nullable = true),
            DatasetColumn("array_value", DatasetColumn.Type.STRING_ARRAY, nullable = true),
        )

        /**
         * One row per probe of each shape, keyed by [QueryBackendSpec.probeId]: a missing probe leaves its column out
         * of the row, a null probe stores `null`.
         */
        val SEMANTIC = DatasetTable(
            name = "semantic",
            columns = SEMANTIC_COLUMNS,
            rows = SEMANTIC_FIELDS.flatMap { (shape, column) ->
                storedProbes(shape).map { probe ->
                    val row = mapOf(ID to QueryBackendSpec.probeId(probe), TENANT_COLUMN.path to "t1")
                    val json = probe.json ?: return@map row
                    row + (column to probeValue(json))
                }
            },
        )

        /**
         * The probes of [shape] the semantic table stores: those its column can hold as the dataset declares it
         * ([holds]), a missing one included. The matrix says which it left out.
         */
        internal fun storedProbes(shape: SemanticShape): List<SemanticProbe> {
            val column = SEMANTIC_COLUMNS.single { it.name == SEMANTIC_FIELDS.getValue(shape) }
            return checkNotNull(SemanticProbe.ALL[shape]).filter { probe ->
                val json = probe.json ?: return@filter true
                column.holds(me.ahoo.wow.spi.json.WowJson.mapper.readTree(json))
            }
        }

        private fun probeValue(json: String): Any? {
            val node = me.ahoo.wow.spi.json.WowJson.mapper.readTree(json)
            return when {
                node.isNull -> null
                node.isArray -> node.toList().map { it.stringValue() }
                node.isNumber -> node.longValue()
                else -> node.stringValue()
            }
        }

        val ORDERS = DatasetTable(
            name = "orders",
            columns = listOf(
                DatasetColumn(ID, DatasetColumn.Type.STRING),
                DatasetColumn(TENANT_COLUMN.path, DatasetColumn.Type.STRING),
                DatasetColumn("city", DatasetColumn.Type.STRING),
                DatasetColumn("amount", DatasetColumn.Type.DECIMAL),
                DatasetColumn("quantity", DatasetColumn.Type.INTEGER),
                DatasetColumn("discount", DatasetColumn.Type.DECIMAL, nullable = true),
                DatasetColumn("created_at", DatasetColumn.Type.DATE),
            ),
            rows = listOf(
                order("o1", "t1", "Hangzhou", "10.50", 1, null, "2025-01-01T01:00:00Z"),
                order("o2", "t1", "Hangzhou", "20.25", 2, "0.10", "2025-01-01T23:30:00Z"),
                order("o3", "t1", "Beijing", "30.00", 3, "0.20", "2025-01-02T10:00:00Z"),
                order("o4", "t1", "Beijing", "5.00", 1, null, "2025-02-01T00:00:00Z"),
                order("o5", "t1", "Shanghai", "7.75", 4, "0.05", "2025-02-15T12:00:00Z"),
                order("o6", "t2", "Hangzhou", "99.99", 9, null, "2025-01-01T05:00:00Z"),
            ),
        )

        /** Instants a microsecond apart, within one millisecond. */
        val MICROS = DatasetTable(
            name = "micros",
            columns = listOf(
                DatasetColumn(ID, DatasetColumn.Type.STRING),
                DatasetColumn(TENANT_COLUMN.path, DatasetColumn.Type.STRING),
                DatasetColumn("created_at", DatasetColumn.Type.DATE),
            ),
            rows = listOf(
                "u1" to "2026-01-01T00:00:00.000200Z",
                "u2" to "2026-01-01T00:00:00.000100Z",
                "u3" to "2026-01-01T00:00:00.000300Z",
            ).map { (id, at) -> mapOf(ID to id, TENANT_COLUMN.path to "t1", "created_at" to Instant.parse(at)) },
        )

        /** Two instants within one millisecond, and one in the next. */
        val MILLIS = DatasetTable(
            name = "millis",
            columns = listOf(
                DatasetColumn(ID, DatasetColumn.Type.STRING),
                DatasetColumn(TENANT_COLUMN.path, DatasetColumn.Type.STRING),
                DatasetColumn("created_at", DatasetColumn.Type.DATE),
            ),
            rows = listOf(
                "m1" to "2026-01-01T00:00:00.000200Z",
                "m2" to "2026-01-01T00:00:00.000700Z",
                "m3" to "2026-01-01T00:00:00.001100Z",
            ).map { (id, at) -> mapOf(ID to id, TENANT_COLUMN.path to "t1", "created_at" to Instant.parse(at)) },
        )

        /** Instants on either side of the epoch. */
        val HISTORY = DatasetTable(
            name = "history",
            columns = listOf(
                DatasetColumn(ID, DatasetColumn.Type.STRING),
                DatasetColumn(TENANT_COLUMN.path, DatasetColumn.Type.STRING),
                DatasetColumn("created_at", DatasetColumn.Type.DATE),
            ),
            rows = listOf(
                "h1" to "1969-12-31T12:34:56Z",
                "h2" to "1969-12-31T12:10:00Z",
                "h3" to "1970-01-01T00:30:00Z",
            ).map { (id, at) -> mapOf(ID to id, TENANT_COLUMN.path to "t1", "created_at" to Instant.parse(at)) },
        )

        /** Instants a millisecond apart, whose ISO texts order otherwise than their times. */
        val DATES = DatasetTable(
            name = "dates",
            columns = listOf(
                DatasetColumn(ID, DatasetColumn.Type.STRING),
                DatasetColumn(TENANT_COLUMN.path, DatasetColumn.Type.STRING),
                DatasetColumn("created_at", DatasetColumn.Type.DATE),
            ),
            rows = listOf(
                "d1" to "2025-03-01T00:00:00.001Z",
                "d2" to "2025-03-01T00:00:00Z",
                "d3" to "2025-03-01T00:00:00.010Z",
            ).map { (id, at) -> mapOf(ID to id, TENANT_COLUMN.path to "t1", "created_at" to Instant.parse(at)) },
        )

        /** Five evenly spaced integers for variance, stddev and percentile checks. */
        private val SPREAD = DatasetTable(
            name = "spread",
            columns = listOf(
                DatasetColumn(ID, DatasetColumn.Type.STRING),
                DatasetColumn(TENANT_COLUMN.path, DatasetColumn.Type.STRING),
                DatasetColumn("value", DatasetColumn.Type.INTEGER),
            ),
            rows = listOf(10L, 20L, 30L, 40L, 50L).mapIndexed { index, value ->
                mapOf(ID to "s${index + 1}", TENANT_COLUMN.path to "t1", "value" to value)
            },
        )

        /** One contact row for masking and lineage checks. */
        private val CONTACTS = DatasetTable(
            name = "contacts",
            columns = listOf(
                DatasetColumn(ID, DatasetColumn.Type.STRING),
                DatasetColumn(TENANT_COLUMN.path, DatasetColumn.Type.STRING),
                DatasetColumn("phone", DatasetColumn.Type.STRING),
                DatasetColumn("secret", DatasetColumn.Type.STRING),
            ),
            rows = listOf(
                mapOf(ID to "c1", TENANT_COLUMN.path to "t1", "phone" to "13800138000", "secret" to "top-secret"),
            ),
        )

        private fun order(
            id: String,
            tenant: String,
            city: String,
            amount: String,
            quantity: Long,
            discount: String?,
            createdAt: String,
        ): Map<String, Any?> = mapOf(
            ID to id,
            TENANT_COLUMN.path to tenant,
            "city" to city,
            "amount" to BigDecimal(amount),
            "quantity" to quantity,
            "discount" to discount?.let(::BigDecimal),
            "created_at" to Instant.parse(createdAt),
        )
    }
}
