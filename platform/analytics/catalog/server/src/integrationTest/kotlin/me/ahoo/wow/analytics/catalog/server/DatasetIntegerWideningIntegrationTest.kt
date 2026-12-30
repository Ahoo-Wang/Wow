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

package me.ahoo.wow.analytics.catalog.server

import com.clickhouse.client.api.Client
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceDrafted
import me.ahoo.wow.analytics.catalog.api.source.SourcePathType
import me.ahoo.wow.analytics.catalog.api.source.SourceReviewed
import me.ahoo.wow.analytics.catalog.api.source.SourceRevised
import me.ahoo.wow.analytics.catalog.api.source.SourceSensitivityReviewed
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompilation
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompiler
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.clickhouse.query.ClickHouseDatasetBindings
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.dataset.RoutingDatasetBindings
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.concurrent.TimeUnit

/**
 * What a dataset computes with integers past 64 bits, on a ClickHouse server: a rollup's total and integer arithmetic
 * keep every digit, and beside a double, a decimal or a date each is of a type ClickHouse takes there (`DatasetSums`).
 * And what a redacted flag or number, which a view shows as text, answers a query with: nothing.
 */
@OptIn(ExperimentalWowApi::class, InternalWowApi::class, WowSpi::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatasetIntegerWideningIntegrationTest {
    private val container = WowContainers.clickHouse
    private val client: Client = Client.Builder()
        .addEndpoint(container.httpUrl)
        .setUsername(container.username)
        .setPassword(container.password)
        .build()
    private val warehouse = ClickHouseDatasetWarehouse(client)

    init {
        listOf(DATABASE, VIEWS).forEach {
            execute("DROP DATABASE IF EXISTS $it")
            execute("CREATE DATABASE $it")
        }
        listOf(FACTS, EVENTS, PEOPLE).forEach { source ->
            val columns = source.columns.joinToString(", ") { "`${it.name}` ${it.type}" }
            execute("CREATE TABLE $DATABASE.${source.table} ($columns) ENGINE = MergeTree ORDER BY (tenant, id)")
        }
        execute(
            "CREATE TABLE $DATABASE.shop__counter__state " +
                "(tenant_id String, aggregate_id String, version UInt32, state String, $ACCESS_DDL) " +
                "ENGINE = ReplacingMergeTree(version) ORDER BY (tenant_id, aggregate_id)",
        )
        execute(
            "INSERT INTO $DATABASE.facts VALUES " +
                "('t1', 'f1', 1084501, '9223372036854775808', 2.5, 10.50, NULL, 1.5, 10, 3, '2026-01-30')",
        )
        execute(
            "INSERT INTO $DATABASE.events VALUES " +
                "('t1', 'e1', $INT64_MAX, $UINT64_MAX, 10000000000, 2), " +
                "('t1', 'e2', $INT64_MAX, $UINT64_MAX, 1, 3)",
        )
        execute("INSERT INTO $DATABASE.people VALUES ('t1', 'p1', true, 7), ('t1', 'p2', false, 70000)")
        execute(
            "INSERT INTO $DATABASE.shop__counter__state VALUES " +
                "('t1', 'c1', 1, '{\"count\":$INT64_MAX}'), ('t1', 'c2', 1, '{\"count\":$INT64_MAX}')",
        )
    }

    @AfterAll
    fun close() {
        listOf(DATABASE, VIEWS).forEach { runCatching { execute("DROP DATABASE IF EXISTS $it") } }
        client.close()
    }

    private fun execute(sql: String) {
        client.execute(sql).get(1, TimeUnit.MINUTES).close()
    }

    private fun publish(name: String, definition: DatasetDefinition): DatasetArtifact {
        val compiled = DatasetCompiler.compile(definition, SOURCES, "shop", name, 1, database = VIEWS)
        compiled.assert().describedAs(compiled.toString()).isInstanceOf(DatasetCompilation.Compiled::class.java)
        val artifact = (compiled as DatasetCompilation.Compiled).artifact
        return artifact.copy(columns = runBlocking { warehouse.create(artifact) })
    }

    /** The fact of tenant `t1` with the totals `r` of its events, and one column for each of [expressions]. */
    private fun computed(name: String, expressions: Map<String, String>): DatasetArtifact = publish(
        name,
        DatasetDefinition(
            sources = listOf(DatasetSource("f", FACTS_ID)),
            subject = "f",
            rollups = listOf(
                DatasetRollup(
                    alias = "r",
                    sourceId = EVENTS_ID,
                    groupBy = listOf(DatasetRollupKey("tenant", "r.tenant")),
                    metrics = listOf(
                        DatasetRollupMetric("i64_total", DatasetRollupFunction.SUM, "r.i64"),
                        DatasetRollupMetric("u64_total", DatasetRollupFunction.SUM, "r.u64"),
                        DatasetRollupMetric("total", DatasetRollupFunction.SUM, "r.amount"),
                        DatasetRollupMetric("total_days", DatasetRollupFunction.SUM, "r.days"),
                    ),
                ),
            ),
            joins = listOf(
                DatasetJoin(
                    alias = "r",
                    on = listOf(DatasetJoinKey("f.tenant", "r.tenant")),
                    kind = DatasetJoinKind.LEFT,
                ),
            ),
            columns = expressions.map { (column, expression) -> DatasetColumn(column, expression = expression) },
        ),
    )

    /** The one row of [artifact]'s view, each of [columns] by its text: no client's type rounds it. */
    private fun textsOf(artifact: DatasetArtifact, columns: Collection<String>): Map<String, String?> {
        val shown = columns.joinToString(", ") { "toString(`$it`) AS `$it`" }
        val row = client.queryAll("SELECT $shown FROM ${artifact.database}.${artifact.view}").single()
        return columns.associateWith { row.getString(it) }
    }

    /**
     * Publishes a column for each key of [table], computed by its expression, and expects the text beside that; the
     * type the view gives each.
     */
    private fun answers(name: String, table: Map<String, Pair<String, String>>): Map<String, String> {
        val artifact = computed(name, table.mapValues { (_, case) -> case.first })
        textsOf(artifact, table.keys).assert().isEqualTo(table.mapValues { (_, case) -> case.second })
        return artifact.columns.filter { it.name in table }.associate { it.name to it.type }
    }

    @Test
    fun `a rollup's total of the greatest integers of 64 bits should not wrap around`() {
        answers(
            "totals",
            mapOf(
                "signed_total" to ("r.i64_total" to "18446744073709551614"),
                "unsigned_total" to ("r.u64_total" to "36893488147419103230"),
            ),
        )
        val counters = DatasetDefinition(
            sources = listOf(DatasetSource("c", COUNTERS_ID)),
            subject = "c",
            rollups = listOf(
                DatasetRollup(
                    alias = "r",
                    sourceId = COUNTERS_ID,
                    groupBy = listOf(DatasetRollupKey("tenant_id", "r.tenant_id")),
                    metrics = listOf(DatasetRollupMetric("total", DatasetRollupFunction.SUM, "r.state.count")),
                ),
            ),
            joins = listOf(
                DatasetJoin(
                    alias = "r",
                    on = listOf(DatasetJoinKey("c.tenant_id", "r.tenant_id")),
                    kind = DatasetJoinKind.LEFT,
                ),
            ),
            columns = listOf(
                DatasetColumn("counter_id", from = "c.aggregate_id"),
                DatasetColumn("total", from = "r.total"),
            ),
        )
        val artifact = publish("json_totals", counters)
        client.queryAll("SELECT toString(total) AS total FROM ${artifact.database}.${artifact.view}")
            .map { it.getString("total") }
            .assert().containsExactly("18446744073709551614", "18446744073709551614")
    }

    @Test
    fun `integer arithmetic should keep every digit past what a double holds`() {
        val types = answers(
            "exact_integers",
            mapOf(
                // Odd, and past 2^53: a double holds only its even neighbours.
                "product" to ("r.total * f.rate" to "10845010001084501"),
                "square" to ("r.total * r.total" to "100000000020000000001"),
                "next_supply" to ("f.supply + 1" to "9223372036854775809"),
                "cube" to ("f.rate * f.rate * f.rate" to "1275527629549003501"),
                "negated" to ("-f.supply" to "-9223372036854775808"),
            ),
        )
        types.forEach { (column, type) -> type.assert().describedAs(column).contains("Int256") }
    }

    @Test
    fun `an integer past 64 bits should compute beside a double, a decimal and a date`() {
        val types = answers(
            "mixed_numbers",
            mapOf(
                "double_difference" to ("f.price * (f.qty - f.returned)" to "17.5"),
                "double_total" to ("f.price * r.total" to "25000000002.5"),
                "decimal_next" to ("f.money * (f.qty + 1)" to "115.5"),
                "decimal_total" to ("f.money * r.total" to "105000000010.5"),
                "wide_decimal_next" to ("f.cost * (f.qty + 1)" to "16.5"),
                "moved" to ("addDays(f.day, r.total_days)" to "2026-02-04"),
                "added" to ("f.day + r.total_days" to "2026-02-04"),
                "subtracted" to ("f.day - r.total_days" to "2026-01-25"),
            ),
        )
        listOf("double_difference", "double_total", "wide_decimal_next").forEach {
            types.getValue(it).assert().describedAs(it).contains("Float64")
        }
        // A decimal stays one, exact, whatever the integer's width.
        listOf("decimal_next", "decimal_total").forEach {
            types.getValue(it).assert().describedAs(it).contains("Decimal(")
        }
    }

    @Test
    fun `a choice of an integer past 64 bits and a double or a decimal should give either`() {
        val types = answers(
            "chosen_numbers",
            mapOf(
                "decimal_of_next" to ("if(f.qty > 0, f.money, f.qty + 1)" to "10.5"),
                "next_of_decimal" to ("if(f.qty < 0, f.money, f.qty + 1)" to "11"),
                "decimal_of_total" to ("if(f.qty > 0, f.money, r.total)" to "10.5"),
                "total_of_decimal" to ("if(f.qty < 0, f.money, r.total)" to "10000000001"),
                "double_of_total" to ("if(f.qty > 0, f.price, r.total)" to "2.5"),
                "total_of_double" to ("if(f.qty < 0, f.price, r.total)" to "10000000001"),
                "total_of_many" to ("multiIf(f.qty < 0, f.money, f.qty < 5, f.discount, r.total)" to "10000000001"),
                "total_of_null" to ("coalesce(f.discount, r.total)" to "10000000001"),
                "total_if_null" to ("ifNull(f.discount, r.total)" to "10000000001"),
                "greatest_double" to ("greatest(f.price, r.total)" to "10000000001"),
                "least_decimal" to ("least(f.money, r.total)" to "10.5"),
            ),
        )
        types.forEach { (column, type) ->
            if (column.contains("double")) {
                type.assert().describedAs(column).contains("Float64")
            } else if (column in DECIMAL_CHOICES) {
                type.assert().describedAs(column).contains("Decimal(")
            }
        }
    }

    @Test
    fun `a redacted flag and a redacted number should answer a query with null, whatever they are`(): Unit = runBlocking {
        val artifact = publish(
            "redacted_people",
            DatasetDefinition(
                sources = listOf(DatasetSource("p", PEOPLE_ID)),
                subject = "p",
                columns = listOf(
                    DatasetColumn("person_id", from = "p.id"),
                    DatasetColumn("vip", from = "p.vip"),
                    DatasetColumn("score", from = "p.score"),
                ),
                identity = "person_id",
            ),
        )
        // The view holds the values: it is the query that shows nothing of them, not even their length.
        client.queryAll("SELECT vip, score FROM ${artifact.database}.${artifact.view} ORDER BY person_id")
            .map { it.getString("vip") to it.getString("score") }
            .assert().containsExactly("true" to "7", "false" to "70000")

        val dataset = DatasetPublicationWatcher.datasetOf(artifact)
        val bindings = RoutingDatasetBindings.of(mapOf("clickhouse" to ClickHouseDatasetBindings(client)))
        val gateway = QueryEngine.Builder(Manifest())
            .datasets(QueryDatasets(listOf(dataset)), bindings)
            .build()
            .datasets[dataset.name]!!
        val caller = QueryCaller.of(Caller.of(subject = "alice", tenantId = "t1", tenantLevel = true))
        val rows = gateway.list(ListQuery(MatchAllFilter), caller).toList()
        rows.map { it["person_id"].asString() }.assert().containsExactlyInAnyOrder("p1", "p2")
        rows.forEach { row ->
            listOf("vip", "score").forEach { field ->
                row.has(field).assert().describedAs("$field of $row").isTrue()
                row[field].isNull.assert().describedAs("$field of $row").isTrue()
            }
        }
    }

    private companion object {
        const val DATABASE = "dataset_integers_it"
        const val VIEWS = "dataset_integers_views_it"
        const val INT64_MAX = "9223372036854775807"
        const val UINT64_MAX = "18446744073709551615"

        val DECIMAL_CHOICES = setOf(
            "decimal_of_next",
            "next_of_decimal",
            "decimal_of_total",
            "total_of_decimal",
            "total_of_many",
            "total_of_null",
            "total_if_null",
        )

        /** The access columns of a Sink's table, of rows no owner or space holds; an `INSERT` by position skips them. */
        const val ACCESS_DDL = "access String MATERIALIZED '{}', " +
            "access_owner Nullable(String) MATERIALIZED NULL, access_space Nullable(String) MATERIALIZED NULL"

        fun idOf(table: String): String = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, table)

        val FACTS_ID = idOf("facts")
        val EVENTS_ID = idOf("events")
        val PEOPLE_ID = idOf("people")
        val COUNTERS_ID = idOf("shop__counter__state")

        val FACTS = analyst(
            "facts",
            "rate" to "Int64",
            "supply" to "Int256",
            "price" to "Float64",
            "money" to "Decimal(18, 2)",
            "discount" to "Nullable(Decimal(18, 4))",
            "cost" to "Decimal(76, 38)",
            "qty" to "Int64",
            "returned" to "Int64",
            "day" to "Date",
        )

        val EVENTS = analyst(
            "events",
            "i64" to "Int64",
            "u64" to "UInt64",
            "amount" to "Int64",
            "days" to "Int64",
        )

        val PEOPLE = analyst("people", "vip" to "Bool", "score" to "Int64", redacted = setOf("vip", "score"))

        val COUNTERS = SourceState().apply {
            val columns = listOf(
                SourceColumn("tenant_id", "String"),
                SourceColumn("aggregate_id", "String"),
                SourceColumn("version", "UInt32"),
                SourceColumn("state", "String"),
                SourceColumn("access", "String"),
                SourceColumn("access_owner", "Nullable(String)"),
                SourceColumn("access_space", "Nullable(String)"),
            )
            val paths = listOf(SourcePathType("state.count", SourcePathType.SCALAR, "integer", "int64", 0))
            onSourcing(
                WowEnrichmentAdopted(
                    connection = "warehouse",
                    engine = "clickhouse",
                    database = DATABASE,
                    table = "shop__counter__state",
                    tableUuid = "uuid-counter",
                    tableEngine = "ReplacingMergeTree",
                    columns = columns,
                    enrichment = WowEnrichment(
                        service = "shop-service",
                        context = "shop",
                        aggregate = "counter",
                        role = "state",
                        ownership = "TENANT",
                        fingerprint = "fp-counter",
                        writer = "wow_sink",
                        writtenAt = "t",
                        access = "default",
                    ),
                    tenantColumn = "tenant_id",
                    declaredPaths = paths.map { it.path },
                    describedColumns = columns,
                    pathTypes = paths,
                    tableReadMode = TableReadMode.FINAL,
                ),
            )
        }

        val SOURCES = mapOf(FACTS_ID to FACTS, EVENTS_ID to EVENTS, PEOPLE_ID to PEOPLE, COUNTERS_ID to COUNTERS)

        /** An analyst's table of the columns `tenant`, `id` and [values], reviewed, with [redacted] of them redacted. */
        fun analyst(
            table: String,
            vararg values: Pair<String, String>,
            redacted: Set<String> = emptySet(),
        ): SourceState = SourceState().apply {
            val columns = listOf(SourceColumn("tenant", "String"), SourceColumn("id", "String")) +
                values.map { (name, type) -> SourceColumn(name, type) }
            onSourcing(
                SourceDrafted(
                    "warehouse",
                    "clickhouse",
                    DATABASE,
                    table,
                    "uuid-$table",
                    "MergeTree",
                    columns,
                    TableReadMode.DIRECT,
                ),
            )
            onSourcing(SourceRevised(tenantColumn = "tenant"))
            onSourcing(
                SourceSensitivityReviewed(
                    columns.map {
                        if (it.name in redacted) {
                            FieldSensitivity(it.name, SensitivityLevel.DISPLAY, redact = true)
                        } else {
                            FieldSensitivity(it.name)
                        }
                    },
                ),
            )
            onSourcing(SourceReviewed)
        }
    }
}
