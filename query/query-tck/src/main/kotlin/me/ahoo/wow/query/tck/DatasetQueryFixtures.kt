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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.AggregationSupport
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.StorageSupport
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.query.tck.DatasetQueryBackendSpec.Companion.CONTEXT
import me.ahoo.wow.query.tck.DatasetQueryBackendSpec.Companion.ID
import me.ahoo.wow.query.tck.DatasetQueryBackendSpec.Companion.ORDERS
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DynamicTest
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.time.Duration
import java.time.Instant

/**
 * The fixtures and hooks of the dataset contract ([DatasetQueryBackendSpec], the class a backend's test extends): the
 * backend's hooks ([createDatasetBindings], [createTable], [semanticDivergences]), the [Target] a test queries, the
 * [orders] every test reads, and the dataset a table compiles to ([target]).
 *
 * The contract's cases come in families, one class each: [DatasetRecordCases], [DatasetAggregationCases],
 * [DatasetDateBucketCases] and [DatasetMatrixCases], then [DatasetQueryBackendSpec] with the gateway. They form one chain, in that order, each
 * extending the one before, because a class has one superclass and JUnit runs the cases a test class inherits. The
 * order means nothing: every family reads only this class's fixtures, hooks and constants, and the suite's public
 * constants on [DatasetQueryBackendSpec], never a member of the family it extends, so any order would run the same
 * cases.
 */
@WowSpi
abstract class DatasetQueryFixtures internal constructor() {
    internal lateinit var bindings: QueryBindings<QueryDataset>
        private set

    // `orders` and `walk` are protected, not internal, only because they name the protected [Target]; what the
    // families share among themselves is internal.
    protected lateinit var orders: Target
        private set

    protected abstract fun createDatasetBindings(): QueryBindings<QueryDataset>

    /**
     * Bindings with a specific table-metadata cache [metadataTtl], for the metadata refresh and schema change
     * contract tests; `null` when a backend does not cache metadata by TTL.
     */
    protected open fun createDatasetBindings(metadataTtl: Duration): QueryBindings<QueryDataset>? = null

    /** Creates [table] in the storage, replacing any earlier one, loads its rows and returns the dataset's binding. */
    protected abstract suspend fun createTable(table: DatasetTable): ObjectNode

    /**
     * Semantic cases ([FilterSemantics], or a case a test names, such as
     * [DatasetDateBucketCases.BEFORE_1970_PARTIAL_CHANGE]) this backend is known to diverge on, such as a table that
     * cannot tell a missing value from a null; each one is skipped and reported, never silently passed.
     */
    protected open val semanticDivergences: Set<String> = emptySet()

    /**
     * This backend's column in the backend matrix ([DatasetMatrixCases], #7612): the key Wow's tables of known differences
     * list a cell under, one of Wow's own columns. A backend outside Wow keeps its class name and lists none, so each
     * of its cells must give the row's expected answer: the same for every backend, or read from the backend's own
     * binding where the row's answer depends on what the store says (a sort no index leads is refused where the
     * field's `SORT` binding says `indexed == false`), or from what the backend declares in `semanticDivergences` (a
     * store that refuses before any request what it cannot run, such as a search under OR, #7592).
     */
    protected open val matrixColumn: String = javaClass.simpleName

    /**
     * Whether a date column can hold infinite times (`infinity` and `-infinity`): when `true`, [createTable] stores
     * [Instant.MAX] and [Instant.MIN] as them, and the infinite-time cursor, stream, read, and date-computation cases
     * run.
     */
    protected open val storesInfiniteTimes: Boolean = false

    /**
     * Whether a `DECIMAL` column can hold non-finite values (`NaN`, `Infinity`, `-Infinity`): when `true`,
     * [createTable] stores non-finite [Double] values in unconstrained decimal columns and the non-finite refusal cases
     * run over them alongside float columns.
     */
    protected open val storesNonFiniteDecimals: Boolean = false

    internal val notFiniteTables: List<DatasetTable>
        get() = if (storesNonFiniteDecimals) NOT_FINITE + NOT_FINITE_DECIMALS else NOT_FINITE

    /** A dataset's backend with the schema its Catalog compiled. */
    protected class Target @InternalWowApi constructor(
        val dataset: QueryDataset,
        val backend: QueryBackend,
        @property:InternalWowApi val schema: QueryModelSchema,
    ) {
        suspend fun list(query: ListQuery): List<ObjectNode> =
            backend.list(QueryAdmission.Trusted.list(query, schema)).toList()

        suspend fun count(filter: FilterExpression): Long =
            backend.countBounded(QueryAdmission.Trusted.count(CountQuery(filter), schema)).count

        /** [query]'s groups; with [residual], the core computes every window the storage would. */
        suspend fun aggregate(query: AggregationQuery, residual: Boolean = false): List<ObjectNode> =
            backend.aggregate(
                QueryAdmission.Trusted.aggregate(query, if (residual) schema.withResidualWindows() else schema),
            ).toList()
    }

    @BeforeEach
    open fun setup() {
        bindings = createDatasetBindings()
        orders = blocking { target(ORDERS) }
    }

    internal fun <T> blocking(block: suspend () -> T): T = runBlocking { block() }

    /** The dataset of [table], its backend, and the schema a Catalog over both compiles. */
    protected suspend fun target(table: DatasetTable): Target = target(table, owner = null, space = null)

    protected suspend fun target(table: DatasetTable, owner: String?, space: String?): Target {
        val dataset = dataset(table, owner, space)
        val datasets = QueryDatasets(listOf(dataset))
        val catalog = catalog(datasets)
        val binding = checkNotNull(bindings.binding(dataset)) { "The bindings serve no dataset [${dataset.name}]." }
        return Target(dataset, binding.backend, catalog.schema(dataset.name, QueryModel.DATASET))
    }

    internal fun catalog(datasets: QueryDatasets) = QuerySchemaCatalog(
        storages = QueryBackendStorages(datasetBindings = bindings, datasets = datasets),
        compiler = QueryModelCompiler.of(datasets = datasets),
        datasets = datasets,
    )

    protected suspend fun walk(sort: Sort, target: Target = orders, size: Int = 2): List<String> {
        val ids = mutableListOf<String>()
        var cursor: String? = null
        do {
            val query = CursorQuery(MatchAllFilter, sort = listOf(sort), size = size, cursor = cursor)
            val page = target.backend.cursor(QueryAdmission.Trusted.cursor(query, target.schema))
            ids += page.list.map { it.path(ID).stringValue() }
            cursor = page.nextCursor
        } while (cursor != null && ids.size <= MAX_LIST)
        return ids
    }

    /**
     * Each of [queries] over each table of [NOT_FINITE]: the query that reads the row whose `score` is no number fails
     * with [QueryExecutionException] naming the offending field, group, or metric, instead of answering a `null`, a
     * silent drop, or a store-specific rank; over the finite rows it satisfies [NonFiniteCase.expectFinite] (non-empty
     * list by default) (#10747).
     */
    internal fun refusesNotFinite(vararg queries: NonFiniteCase): List<DynamicTest> = notFiniteTables.flatMap { table ->
        queries.map { case ->
            DynamicTest.dynamicTest("${case.name} over ${table.name}") {
                val finite = blocking { case.run(table, NotEqualFilter(QueryField(ID), NOT_FINITE_ID)) }
                case.expectFinite(finite)
                val answered = runCatching { blocking { case.run(table, MatchAllFilter) } }
                val failure = answered.exceptionOrNull()
                failure.assert().describedAs("${case.name} over ${table.name}: $answered")
                    .isInstanceOf(QueryExecutionException::class.java)
                failure?.message.assert().describedAs("${case.name} over ${table.name}")
                    .isEqualTo(case.expectedMessage)
            }
        }
    }

    private suspend fun dataset(table: DatasetTable, owner: String? = null, space: String? = null): QueryDataset {
        val storage = createTable(table)
        return QueryDataset.of(AggregateType(CONTEXT, table.name)) {
            tenant(TENANT_COLUMN.path)
            owner?.let { owner(it) }
            space?.let { space(it) }
            identity(ID)
            storage(storage)
            table.columns.forEach { column ->
                field(column.name) {
                    when (column.type) {
                        DatasetColumn.Type.STRING -> types(QueryValueType.STRING)
                        DatasetColumn.Type.INTEGER -> types(QueryValueType.INTEGER)
                        DatasetColumn.Type.FLOAT, DatasetColumn.Type.FLOAT32, DatasetColumn.Type.DECIMAL ->
                            types(QueryValueType.DECIMAL)
                        DatasetColumn.Type.BOOLEAN -> types(QueryValueType.BOOLEAN)
                        DatasetColumn.Type.DATE -> {
                            types(QueryValueType.STRING)
                            semantic(Temporal.Date)
                        }
                        DatasetColumn.Type.STRING_ARRAY -> {
                            kind(QueryValueKind.ARRAY)
                            // Its items are never null: a warehouse's array of strings holds no null element.
                            items {
                                types(QueryValueType.STRING)
                                nullable(false)
                            }
                        }
                    }
                    nullable(column.nullable)
                }
            }
        }
    }

    internal fun numeric(function: AggregationFunction, field: QueryField<*>, alias: String) =
        AggregationMetric.Numeric(function, AggregationExpression.Field(field), alias)

    internal companion object {
        const val MAX_LIST = 100
        const val EPSILON = 1e-9
        val TENANT_COLUMN = QueryField("tenant_id")
        val CITY = QueryField("city")
        val AMOUNT = QueryField("amount")
        val CREATED_AT = QueryField("created_at")
        val SCORE = QueryField("score")

        /** The row of a [NOT_FINITE] table whose `score` is no number: the first by its key. */
        const val NOT_FINITE_ID = "s1"

        /** A table for each float that is no number, held by one row beside two finite ones. */
        val NOT_FINITE: List<DatasetTable> = nonFiniteTablesOf(DatasetColumn.Type.FLOAT, suffix = "")

        /** A table for each non-finite decimal value, held by one row beside two finite ones. */
        val NOT_FINITE_DECIMALS: List<DatasetTable> = nonFiniteTablesOf(DatasetColumn.Type.DECIMAL, suffix = "_decimal")

        private fun nonFiniteTablesOf(scoreType: DatasetColumn.Type, suffix: String): List<DatasetTable> = listOf(
            "score_nan$suffix" to Double.NaN,
            "score_infinity$suffix" to Double.POSITIVE_INFINITY,
            "score_negative_infinity$suffix" to Double.NEGATIVE_INFINITY,
        ).map { (name, value) ->
            DatasetTable(
                name = name,
                columns = listOf(
                    DatasetColumn(ID, DatasetColumn.Type.STRING),
                    DatasetColumn(TENANT_COLUMN.path, DatasetColumn.Type.STRING),
                    DatasetColumn(SCORE.path, scoreType),
                    DatasetColumn(CREATED_AT.path, DatasetColumn.Type.DATE),
                ),
                rows = listOf(NOT_FINITE_ID to value, "s2" to 1.5, "s3" to 4.5).map { (id, score) ->
                    mapOf(
                        ID to id,
                        TENANT_COLUMN.path to "t1",
                        SCORE.path to score,
                        CREATED_AT.path to Instant.parse("2025-01-01T00:00:00Z"),
                    )
                },
            )
        }
    }
}

/**
 * One non-finite float refusal probe: [run] must satisfy [expectFinite] (non-empty list by default) when the bad row
 * is excluded, and fail with [QueryExecutionException] carrying [expectedMessage] when the bad row is included.
 */
internal class NonFiniteCase(
    val name: String,
    val expectedMessage: String,
    val expectFinite: (Any?) -> Unit = { (it as List<*>).assert().describedAs("finite rows of $name").isNotEmpty() },
    val run: suspend (DatasetTable, FilterExpression) -> Any?,
)

/**
 * Whether this column can hold [value], a JSON value of its type: a TCK dataset declares an array column's items never
 * `null` ([DatasetQueryFixtures]' declaration of a [DatasetColumn.Type.STRING_ARRAY], as ClickHouse's `Array(String)`
 * holds no `null` element), so such a column holds no array with a `null` element.
 */
internal fun DatasetColumn.holds(value: JsonNode): Boolean =
    type != DatasetColumn.Type.STRING_ARRAY || value.none { it.isNull }

private fun AggregationSupport.withResidualWindows() = AggregationSupport.of(
    having, topN, denseFill, percentile, distinctCount, firstLast, AggregationSupport.RESIDUAL_WINDOWS, rootGroups, termsTopN,
)

private fun StorageSupport.withAggregation(aggregation: AggregationSupport) = StorageSupport.of(
    paging,
    aggregation,
    parallelArraySort,
    absentValues,
    arrayEquality,
    datasetAccess,
    nullElementSort,
    datasetSources,
    omitsComputedOverflow,
)

/** This schema with every window computed by the core, so a spec can hold the storage's native windows to it. */
internal fun QueryModelSchema.withResidualWindows() = QueryModelSchema(
    model,
    capabilities,
    definition,
    bindings,
    fullProjectionAvailable,
    approximateMetrics,
    storage.withAggregation(storage.aggregation.withResidualWindows()),
    provisional,
    profile,
)
