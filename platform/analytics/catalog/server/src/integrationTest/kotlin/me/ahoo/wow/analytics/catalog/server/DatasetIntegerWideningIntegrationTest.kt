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
import com.clickhouse.client.api.ServerException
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
import java.math.BigInteger
import java.util.concurrent.TimeUnit

/**
 * What a dataset computes with integers past 64 bits, on a ClickHouse server: a rollup's total and integer arithmetic
 * keep every digit, and beside a double, a decimal or a date each is of a type ClickHouse takes there (`DatasetSums`).
 * ClickHouse itself says which: what it takes as a definition writes it, it must take as that is compiled.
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
        listOf(FACTS, EXTREMES, EVENTS, PEOPLE, KINDS, WIDES).forEach { source ->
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
        execute("INSERT INTO $DATABASE.extremes VALUES ('t1', 'x1', 'paid', true, $NET_TICKS, $INT64_MAX, 1000)")
        execute(
            "INSERT INTO $DATABASE.events VALUES " +
                "('t1', 'e1', $INT64_MAX, $UINT64_MAX, 10000000000, 2), " +
                "('t1', 'e2', $INT64_MAX, $UINT64_MAX, 1, 3)",
        )
        execute("INSERT INTO $DATABASE.people VALUES ('t1', 'p1', true, 7), ('t1', 'p2', false, 70000)")
        execute(
            "INSERT INTO $DATABASE.kinds VALUES " +
                "('t1', 'k1', 7, 9, 5, 11, true, 2.5, 1.5, '2026-01-30', '2026-02-01', " +
                "'2026-01-30 10:00:00.000', '2026-01-30 10:00:01.500', 4, 1.5, 'paid', $INT64_MAX, 13, 17, 19, 23)",
        )
        execute(
            "INSERT INTO $DATABASE.wides VALUES " +
                "('t1', 'w1', 'paid', 'paid', 5, $INT64_MAX, $UINT64_MAX, '$PAST_INT256')",
        )
        execute(
            "INSERT INTO $DATABASE.shop__counter__state VALUES " +
                "('t1', 'c1', 1, '{\"count\":$INT64_MAX,\"items\":[1]}'), " +
                "('t1', 'c2', 1, '{\"count\":$INT64_MAX,\"items\":[1]}')",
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

    /**
     * The one row `f` of tenant `t1` in the source [facts] with the totals `r` of its events, joined by [kind], and one
     * column for each of [expressions].
     */
    private fun computed(
        name: String,
        expressions: Map<String, String>,
        facts: String,
        kind: DatasetJoinKind,
    ): DatasetArtifact = publish(
        name,
        DatasetDefinition(
            sources = listOf(DatasetSource("f", facts)),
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
                        DatasetRollupMetric("net", DatasetRollupFunction.SUM, expression = "r.i64 * r.days"),
                        // As it is: its type has the 64 bits of what is divided, and its value may need more.
                        DatasetRollupMetric("kept", DatasetRollupFunction.SUM, expression = KEPT),
                    ),
                ),
            ),
            joins = listOf(DatasetJoin("r", listOf(DatasetJoinKey("f.tenant", "r.tenant")), kind)),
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
     * Publishes a column for each key of [table], computed over the source [facts] by its expression, and expects the
     * text beside that; the type the view gives each.
     */
    private fun answers(
        name: String,
        table: Map<String, Pair<String, String>>,
        facts: String = FACTS_ID,
        kind: DatasetJoinKind = DatasetJoinKind.LEFT,
    ): Map<String, String> {
        val artifact = computed(name, table.mapValues { (_, case) -> case.first }, facts, kind)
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
                "kept_total" to ("r.kept" to "18446744073709551614"),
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
    fun `a time and a number of days should be computed as wide as they need before 64 bits take them`() {
        answers(
            "moved_days",
            mapOf(
                // 5 days of events, half as many again: 7.5, cut to 7.
                "by_product" to ("addDays(f.day, toInt32(r.total_days * 1.5))" to "2026-02-06"),
                "by_choice" to ("addDays(f.day, if(f.price * r.total > 100, 30, 0))" to "2026-03-01"),
                "added_choice" to ("f.day + if(f.price * r.total > 100, 30, 0)" to "2026-03-01"),
            ),
        )
        answers(
            "net_ticks",
            // The nanoseconds since the year 1 need more than 64 bits, and the seconds since 1970 do not.
            mapOf(
                "at" to ("toDateTime(intDiv(f.ticks * 100, 1000000000) - 62135596800)" to "2025-11-29 08:00:00"),
            ),
            facts = EXTREMES_ID,
        )
    }

    @Test
    fun `arithmetic that takes a flag should keep every digit past 64 bits`() {
        val types = answers(
            "flagged_numbers",
            mapOf(
                "paid" to ("(f.tag = 'paid') * f.qty * f.rate" to "9223372036854775807000"),
                "unpaid" to ("(f.tag != 'paid') * f.qty * f.rate" to "0"),
                "vip" to ("f.vip * f.qty * f.rate" to "9223372036854775807000"),
                "not_vip" to ("(not f.vip) * f.qty * f.rate" to "0"),
                "listed" to ("(f.tag in ('paid', 'open')) * f.qty * f.rate" to "9223372036854775807000"),
                "tagged" to ("(f.tag is not null) * f.qty * f.rate" to "9223372036854775807000"),
                "one_more" to ("f.qty + (f.tag = 'paid')" to "9223372036854775808"),
            ),
            facts = EXTREMES_ID,
        )
        types.forEach { (column, type) -> type.assert().describedAs(column).contains("Int256") }
    }

    @Test
    fun `what takes an integer past the greatest of 64 bits should compute with it, not with what it wraps around to`() {
        answers(
            "taken_integers",
            mapOf(
                // The quotient is a double, and 2^62 is one exactly.
                "half" to ("toInt64((f.qty + 1) / 2)" to "4611686018427387904"),
                "rest" to ("(f.qty + 1) % 7" to "1"),
                "whole_half" to ("intDiv(f.qty + 1, 2)" to "4611686018427387904"),
                "magnitude" to ("abs(-(f.qty))" to INT64_MAX),
                "rounded" to ("round(f.qty + 1)" to "9223372036854775808"),
            ),
            facts = EXTREMES_ID,
        )
        answers("small_half", mapOf("half" to ("(f.qty + 1) / 2" to "5.5")))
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

    /** ClickHouse gives a choice whose first value is never null that value's type, and the double after it is not read. */
    @Test
    fun `an integer past 64 bits that is never null should keep every digit before a double that would stand for it`() {
        val types = answers(
            "never_null_numbers",
            mapOf(
                "if_null" to ("ifNull(f.most * 1, 0.0)" to INT64_MAX),
                "first" to ("coalesce(f.most + 1, 0.0)" to "9223372036854775808"),
            ),
            facts = KINDS_ID,
        )
        types.forEach { (column, type) -> type.assert().describedAs(column).contains("Int256") }
    }

    /** A double holds none of these numbers, all odd and past 2^53. */
    @Test
    fun `a total, a flag and a choice that are never null should keep every digit before a double`() {
        val types = answers(
            "never_null_shapes",
            mapOf(
                "inner_total" to ("coalesce(r.net, 0.0)" to "46116860184273879035"),
                "listed_choice" to ("ifNull(if(f.tag in ('paid'), f.most * 1, 0), 0.0)" to INT64_MAX),
                "listed" to ("ifNull((f.tag in ('paid')) * f.most, 0.0)" to INT64_MAX),
                "listed_nullable" to ("ifNull((f.tag in (nullIf('paid', 'open'))) * f.most, 0.0)" to INT64_MAX),
                "between" to ("ifNull((f.whole between 1 and 10) * f.most, 0.0)" to INT64_MAX),
                "nullable_condition" to ("ifNull(if(f.n_tag = 'paid', f.most * 1, 0), 0.0)" to INT64_MAX),
                "not_null" to ("ifNull((f.n_tag != null) * f.most, 0.0)" to INT64_MAX),
                "computed_other" to ("ifNull((lower(f.n_tag) != 'open') * f.most, 0.0)" to INT64_MAX),
                "computed_unlisted" to ("ifNull((lower(f.n_tag) not in ('open')) * f.most, 0.0)" to INT64_MAX),
            ),
            facts = WIDES_ID,
            kind = DatasetJoinKind.INNER,
        )
        types.forEach { (column, type) -> type.assert().describedAs(column).contains("Int256") }
    }

    /** 2^53 + 1 for each element: a double holds only its even neighbours. */
    @Test
    fun `what a JSON array's length computes should keep every digit before a double`() {
        val product = "length(c.state.items) * 9007199254740993"
        val artifact = publish(
            "json_lengths",
            DatasetDefinition(
                sources = listOf(DatasetSource("c", COUNTERS_ID)),
                subject = "c",
                columns = listOf(
                    DatasetColumn("if_null", expression = "ifNull($product, 0.0)"),
                    DatasetColumn("first", expression = "coalesce($product, 0.0)"),
                ),
            ),
        )
        listOf("if_null", "first").forEach { column ->
            client.queryAll("SELECT toString(`$column`) AS text FROM ${artifact.database}.${artifact.view}")
                .map { it.getString("text") }
                .assert().describedAs(column).containsExactly("9007199254740993", "9007199254740993")
            artifact.columns.single { it.name == column }.type.assert().describedAs(column).contains("Int256")
        }
    }

    /** Of a nullable type ClickHouse takes an integer past 64 bits before a double as a double alone, a null or not. */
    @Test
    fun `an integer computed with a flag of a nullable type should be taken before a double`() {
        val types = answers(
            "nullable_flags",
            mapOf(
                "blank" to ("ifNull(empty(f.n_tag) * f.most, 0.0)" to "0"),
                "other" to ("ifNull((f.n_tag != 'paid') * f.most, 0.0)" to "0"),
                "unlisted" to ("ifNull((f.n_tag not in ('paid')) * f.most, 0.0)" to "0"),
            ),
            facts = WIDES_ID,
        )
        types.forEach { (column, type) -> type.assert().describedAs(column).contains("Float64") }
        // Why: an `OR` is of a nullable type where an operand is, though never null here, and an `ifNull` is not.
        val typed = mapOf(
            "empty(n_tag)" to "Nullable(UInt8)",
            "(n_tag != 'paid' OR isNull(n_tag))" to "Nullable(UInt8)",
            "(n_tag NOT IN ('paid') OR isNull(n_tag))" to "Nullable(UInt8)",
            "ifNull((lower(n_tag) != 'paid'), 1)" to "UInt8",
            "if(n_tag = 'paid', most, 0)" to "Int64",
            "multiIf(n_tag = 'paid', most, 0)" to "Int64",
            "tag IN (nullIf('a', 'b'))" to "UInt8",
            "greatest(CAST(most AS Nullable(Int64)), most)" to "Nullable(Int64)",
            "NOT ifNull(CAST(1 AS Dynamic), 0)" to "Nullable(UInt8)",
            "JSONLength(tag, 'items')" to "UInt64",
            "JSONLength(n_tag, 'items')" to "Nullable(UInt64)",
        )
        typed.keys.associateWith { text ->
            client.queryAll("SELECT toTypeName($text) AS type FROM $DATABASE.wides").single().getString("type")
        }.assert().isEqualTo(typed)
    }

    /** Why a length of an array that a `LEFT JOIN` may not find is never null (`DatasetValueTypes.isContainer`). */
    @Test
    fun `a left join should make no container nullable, as it does the text beside it`() {
        val typed = mapOf(
            "bytes" to "Array(UInt8)",
            "counts" to "Map(String, UInt8)",
            "pair" to "Tuple(UInt8)",
            "tag" to "Nullable(String)",
        )
        val row = client.queryAll(
            "SELECT ${typed.keys.joinToString(", ") { "toTypeName(r.$it) AS ${it}_type" }} " +
                "FROM (SELECT 1 AS k) AS l LEFT JOIN (SELECT 2 AS k, [toUInt8(1)] AS bytes, " +
                "map('a', toUInt8(1)) AS counts, tuple(toUInt8(1)) AS pair, 'a' AS tag) AS r ON l.k = r.k " +
                "SETTINGS join_use_nulls = 1",
        ).single()
        typed.keys.associateWith { row.getString("${it}_type") }.assert().isEqualTo(typed)
    }

    /** `toInt256(toUInt256(…))` of 2^255 is -2^255 to ClickHouse, without an error. */
    @Test
    fun `an unsigned integer past the greatest Int256 should keep its value and have no sign`() {
        val u256 = BigInteger(PAST_INT256)
        val u64 = BigInteger(UINT64_MAX)
        PAST_INT256.assert().isEqualTo("${BigInteger.TWO.pow(255)}")
        val types = answers(
            "unsigned_integers",
            mapOf(
                "next" to ("f.u256 + 1" to "${u256 + BigInteger.ONE}"),
                "same" to ("f.u256 * 1" to PAST_INT256),
                "added" to ("f.u256 + f.u64 * 2" to "${u256 + u64 * BigInteger.TWO}"),
                "before" to ("f.u256 - 1" to "${u256 - BigInteger.ONE}"),
                // The rest is 2^63, and ClickHouse gives it the 64 bits of its divisor.
                "rest_product" to ("f.u256 % f.u64 * f.u64" to "${u256.mod(u64) * u64}"),
                "quotient" to ("intDiv(f.u256, f.u64 * f.u64)" to "${u256 / (u64 * u64)}"),
            ),
            facts = WIDES_ID,
        )
        // Only what may be less than 0 has a sign.
        (types - "before").forEach { (column, type) -> type.assert().describedAs(column).contains("UInt256") }
        types.getValue("before").assert().isEqualTo("Int256")
    }

    /** What is computed in 256 bits has the sign that the definition's own text has, whatever it is chosen beside. */
    @Test
    fun `an integer past 64 bits should have its sign as written, in a choice, a rest, a quotient and a total`() {
        val u256 = BigInteger(PAST_INT256)
        val most = BigInteger(INT64_MAX)
        val total = "36893488147419103230"
        val table = mapOf(
            "signed_choice" to Triple("if(f.whole > 0, abs(-f.most - 2), f.whole)", "9223372036854775809", "Int256"),
            "quotient" to Triple("intDiv(f.u64, f.u64 * 0 + 1)", UINT64_MAX, "UInt64"),
            "rest" to Triple("(f.u64 * 2 + 9223372036854775809) % f.u64", "9223372036854775809", "UInt64"),
            "wide_rest" to
                Triple("f.u256 % (f.most * 3)", "${u256.mod(most * BigInteger.valueOf(3))}", "UInt256"),
            "total" to Triple("r.u64_total", total, "UInt128"),
            "unsigned_choice" to Triple("if(f.whole > 0, r.u64_total, f.u256)", total, "UInt256"),
            "signed_square" to
                Triple("if(f.whole > 0, r.u64_total * r.u64_total, -1)", "${BigInteger(total).pow(2)}", "Int256"),
        )
        answers(
            "signs",
            table.mapValues { (_, case) -> case.first to case.second },
            facts = WIDES_ID,
            kind = DatasetJoinKind.INNER,
        ).assert().isEqualTo(table.mapValues { (_, case) -> case.third })
    }

    /**
     * BI-11: beside an integer past 64 bits ClickHouse computes a decimal in its own 64, and cuts the integer to them
     * with no error; and what a flag, two times or `intDiv` make of decimals has a type of its own.
     */
    @Test
    fun `bi_11 a decimal and an integer past 64 bits should compute exactly, whatever makes the decimal`() {
        val types = answers(
            "bi_11",
            mapOf(
                "decimal_product" to ("f.money * (f.most * 2)" to "46116860184273879035"),
                "decimal_flagged" to ("(f.tag = 'paid') * f.money * (f.most * 2)" to "46116860184273879035"),
                "decimal_sum" to ("f.money + f.most * 2" to "18446744073709551616.5"),
                "decimal_quotient" to ("(f.most * 2) / f.money" to "7378697629483820645.6"),
                // ClickHouse computes `Int % Decimal(P, 2)` on the unscaled values: `(18446744073709551614 % 250) / 100 = 1.14`.
                "decimal_rest" to ("(f.most * 2) % f.money" to "1.14"),
                "decimal_seconds" to ("(f.at - f.since) * r.total" to "15000000001.5"),
                "whole_quotient" to ("intDiv(f.most * 2, f.money)" to "7378697629483820645"),
                "whole_days" to ("(f.due - f.day) * f.most" to "18446744073709551614"),
                // `intDiv` gives an integer, of 256 bits here, which ClickHouse multiplies with no double.
                "double_quotient" to ("intDiv(f.money, r.total_days) * f.price" to "0"),
                "double_product" to ("intDiv(f.money * r.total_days, 5) * f.price" to "3"),
            ),
            facts = KINDS_ID,
        )
        types.forEach { (column, type) ->
            val expected = when (column.substringBefore('_')) {
                "decimal" -> "Decimal(76, "
                "whole" -> "Int256"
                else -> "Float64"
            }
            type.assert().describedAs(column).contains(expected)
        }
    }

    @Test
    fun `a filter that is an integer past 64 bits should keep the rows where it is other than 0`() {
        fun daysOf(name: String, filter: String): List<String> {
            val artifact = publish(
                name,
                DatasetDefinition(
                    sources = listOf(DatasetSource("x", EXTREMES_ID)),
                    subject = "x",
                    rollups = listOf(
                        DatasetRollup(
                            alias = "r",
                            sourceId = EVENTS_ID,
                            groupBy = listOf(DatasetRollupKey("tenant", "r.tenant")),
                            metrics = listOf(DatasetRollupMetric("days", DatasetRollupFunction.SUM, "r.days")),
                            // 0 for the event of 2 days, 2 for that of 3.
                            filters = listOf("r.days * 2 - 4"),
                        ),
                    ),
                    joins = listOf(
                        DatasetJoin("r", listOf(DatasetJoinKey("x.tenant", "r.tenant")), DatasetJoinKind.LEFT),
                    ),
                    columns = listOf(DatasetColumn("days", from = "r.days")),
                    filters = listOf(filter),
                ),
            )
            return client.queryAll("SELECT toString(days) AS total FROM ${artifact.database}.${artifact.view}")
                .map { it.getString("total") }
        }
        daysOf("kept_rows", "x.qty * 2").assert().containsExactly("3")
        daysOf("dropped_rows", "x.qty * 2 - x.qty * 2").assert().isEmpty()
    }

    /** What ClickHouse answers: the text of a value, or why it [refused] to compute one. */
    private data class Answer(val text: String?, val refused: String? = null)

    /** The [expression] of the one row of [from]. Only ClickHouse's own error refuses it: any other fails the test. */
    private fun answerOf(expression: String, from: String): Answer = runCatching {
        Answer(client.queryAll("SELECT toString($expression) AS text FROM $from").single().getString("text"))
    }.getOrElse { error ->
        val refusal = generateSequence(error) { it.cause }
            .filterIsInstance<ServerException>()
            .firstOrNull { it.code != ServerException.CODE_UNKNOWN }
            ?: throw error
        Answer(text = null, refused = refusal.message.orEmpty().take(MAX_REFUSAL))
    }

    private fun asWritten(expression: String): Answer = answerOf(expression, "$DATABASE.kinds AS k")

    private fun asCompiled(expression: String): Answer {
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("k", KINDS_ID)),
            subject = "k",
            columns = listOf(DatasetColumn("value", expression = expression)),
        )
        return when (val compiled = DatasetCompiler.compile(definition, SOURCES, "shop", "kinds", 1)) {
            is DatasetCompilation.Compiled -> answerOf("`value`", "(${compiled.artifact.select})")
            is DatasetCompilation.Invalid -> Answer(text = null, refused = compiled.problems.toString())
        }
    }

    /**
     * ClickHouse is asked what each of [FORMS] makes of each two of [KIND_VALUES], and of [NESTED]: where it takes the
     * text of a definition, it must take what that compiles to and answer the same. The numbers are small, as past 64
     * bits what is written wraps around and what is compiled must not. A decimal of more than 38 digits is left out:
     * a definition reads it as a double.
     */
    @Test
    fun `whatever ClickHouse takes as written it should take as compiled, with the same value`() {
        val pairs = FORMS.flatMap { form ->
            KIND_VALUES.flatMap { left -> KIND_VALUES.map { right -> form.format(left, right) } }
        }
        val taken = (pairs + NESTED).associateWith(::asWritten).filterValues { it.refused == null }

        // Controls: ClickHouse is asked, not only refusing or only taking, and two answers that differ are told apart.
        taken.keys.assert().containsAll(NESTED).contains(
            "(k.i64 + 1) * (k.price)",
            "(k.money) * (k.i64 + 1)",
            "(k.i64 + 1) * (k.dyn_price)",
            "(k.at) + (k.i64 + 1)",
            "intDiv(k.i64 + 1, k.money)",
            "if(k.flag, k.money, k.i64 + 1)",
        ).doesNotContain("(k.i256) * (k.price)", "(k.day) * (k.i64)")
        taken.size.assert().isGreaterThan(MANY)
        val cut = "k.money * (k.most * 2)"
        asWritten(cut).assert().isEqualTo(Answer("-5"))
        asCompiled(cut).assert().isEqualTo(Answer("46116860184273879035"))

        taken.mapNotNull { (text, written) ->
            asCompiled(text).takeIf { it != written }?.let { "$text: $written as written, $it as compiled" }
        }.assert().isEmpty()
    }

    /** Whatever makes an integer of either sign, in every choice with every other. */
    @Test
    fun `integers of either sign and any width should be chosen among as ClickHouse does as written`() {
        val pairs = CHOICES.flatMap { form -> WHOLES.flatMap { a -> WHOLES.map { b -> form.format(a, b) } } }
        val triples = SIGNS.flatMap { a ->
            SIGNS.flatMap { b -> SIGNS.map { c -> "multiIf(k.flag, $a, k.flag, $b, $c)" } }
        }
        val taken = (pairs + triples).associateWith(::asWritten).filterValues { it.refused == null }
        taken.keys.assert().contains(
            "if(k.flag, abs(k.i64 - 1), k.i256)",
            "ifNull(k.n256, abs(k.i64 - 1))",
            "if(k.flag, k.u64 % (k.i64 + 1), k.i256)",
            "if(k.flag, (k.u64 * 2) % 5, k.u64)",
            "if(k.flag, intDiv(k.u64, k.u64 * 2), k.u64)",
            "if(k.flag, greatest(k.i64 + 1, k.u64), k.u256)",
            "if(k.flag, k.u128 * k.u128, -1)",
        ).doesNotContain("if(k.flag, k.u256, k.i256)")
        taken.mapNotNull { (text, written) ->
            asCompiled(text).takeIf { it != written }?.let { "$text: $written as written, $it as compiled" }
        }.assert().isEmpty()
    }

    /** What the widening takes ClickHouse to hold each in (`HeldTypes`), as its own test has it (`HeldTypesTest`). */
    @Test
    fun `an integer should be of the type that the widening takes what a definition writes for`() {
        HELD.keys.associateWith { text ->
            client.queryAll("SELECT toTypeName($text) AS type FROM $DATABASE.kinds AS k").single().getString("type")
        }.assert().isEqualTo(HELD)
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

        /** 2^255, one more than the greatest `Int256`. */
        const val PAST_INT256 = "57896044618658097711785492504343953926634992332820282019728792003956564819968"

        /** A time as .NET holds it, in steps of 100 nanoseconds since the year 1: 2025-11-29 08:00:00. */
        const val NET_TICKS = "639000000000000000"

        val DECIMAL_CHOICES = setOf(
            "decimal_of_next",
            "next_of_decimal",
            "decimal_of_total",
            "total_of_decimal",
            "total_of_many",
            "total_of_null",
            "total_if_null",
        )

        /** What is kept of ClickHouse's reason to refuse an expression. */
        const val MAX_REFUSAL = 200

        /** An event's `i64`, divided by 1. */
        const val KEPT = "intDiv(r.i64, r.u64 * r.u64 * r.u64 * 0 + 1)"

        /** Fewer than ClickHouse takes of [FORMS] over the numbers of [KIND_VALUES] alone. */
        const val MANY = 300

        /** A value of each kind: `k.i64 + 1` and `k.u64 * 2` have 64 bits as written and 256 as compiled. */
        val KIND_VALUES = listOf(
            "k.i64", "k.u64", "k.n64", "k.i256", "k.i64 + 1", "k.u64 * 2", "k.flag", "k.money", "k.price",
            "k.day", "k.at", "k.dyn", "k.dyn_price",
        )

        /** Whatever a definition makes of two values that ClickHouse computes in their common type. */
        val FORMS = listOf(
            "(%s) + (%s)",
            "(%s) - (%s)",
            "(%s) * (%s)",
            "(%s) / (%s)",
            "(%s) %% (%s)",
            "intDiv(%s, %s)",
            "if(k.flag, %s, %s)",
            "greatest(%s, %s)",
            "least(%s, %s)",
            "ifNull(%s, %s)",
            "coalesce(%s, %s)",
            "nullIf(%s, %s)",
            "if((%s) < (%s), 1, 0)",
            "if((%s) = (%s), 1, 0)",
            "if((%s) != (%s), 1, 0)",
        )

        /** Integers of either sign, of 64 bits, 128 and 256, and what computes in more bits than it has as written. */
        val WHOLES = listOf(
            "-1", "k.i64", "k.u64", "k.i128", "k.u128", "k.i256", "k.n256", "k.u256", "k.u64 + 1", "k.u256 + 1",
            "abs(k.i64 - 1)", "abs(k.i128 + 1)", "k.u64 % (k.i64 + 1)", "(k.u64 * 2) % 5", "intDiv(k.u64, k.u64 * 2)",
            "greatest(k.i64 + 1, k.u64)", "k.u64 * k.u64 * k.u64 * k.u64", "k.u128 * k.u128",
        )

        /** Those of [WHOLES] that differ in how they come to a sign, or to none, for each three of them. */
        val SIGNS = listOf(
            "-1",
            "k.u64",
            "k.i128",
            "k.u256",
            "k.n256",
            "abs(k.i64 - 1)",
            "(k.u64 * 2) % 5",
            "greatest(k.i64 + 1, k.u64)",
        )

        /**
         * Whatever takes two integers in one type. A rest is left out: as written, ClickHouse may read a divisor less
         * than 0 as one without a sign.
         */
        val CHOICES = listOf(
            "if(k.flag, %s, %s)",
            "greatest(%s, %s)",
            "least(%s, %s)",
            "ifNull(%s, %s)",
            "coalesce(%s, %s)",
            "if((%s) < (%s), 1, 0)",
            "if((%s) = (%s), 1, 0)",
        )

        /** What a definition writes, and the type ClickHouse gives it. */
        val HELD = mapOf(
            "k.i64 + 1" to "Int64",
            "k.u64 * 2" to "UInt64",
            "k.u64 - 1" to "Int64",
            "k.flag + 1" to "UInt16",
            "k.u64 % (k.i64 + 1)" to "UInt64",
            "k.i64 % k.u64" to "Int64",
            "k.i128 % 10" to "Int16",
            "k.u256 % k.u64" to "UInt64",
            "intDiv(k.i64, k.i256)" to "Int64",
            "intDiv(k.u256, k.i64)" to "Int256",
            "-(k.u64)" to "Int64",
            "-(k.u128)" to "Int128",
            "abs(k.i128)" to "UInt128",
            "abs(k.i256)" to "UInt256",
            "round(k.u64)" to "UInt64",
            "if(k.flag, k.u128, k.i64)" to "Int256",
            "if(k.flag, k.u64, k.i128)" to "Int128",
            "greatest(k.i64, k.u64)" to "UInt64",
            "least(k.i64, k.u64)" to "Int64",
            "greatest(k.u128, k.i256)" to "Int256",
            "k.due - k.day" to "Int32",
            "length(k.tag)" to "UInt64",
        )

        /** Whatever else a definition takes an integer in, or what is computed with one. */
        val NESTED = listOf(
            "-(k.i64 * 2) * k.price",
            "abs(k.i64 * 2) * k.price",
            "round(k.u64 * 2) * k.money",
            "nullIf(k.i64 * 2, 5) * k.price",
            "ifNull(k.n64 * 2, 0) * k.price",
            "coalesce(k.n64 * 2, k.money)",
            "ifNull(k.i64 * 2, k.price)",
            "coalesce(k.i64 * 2, k.price)",
            "coalesce(k.n64, k.i64 * 2, k.price)",
            "multiIf(k.flag, k.i64 * 2, k.flag, k.money, 0)",
            "if(k.flag, abs(k.i64 * 2), k.u64)",
            "k.flag * k.i64 * 2 * k.money",
            "k.money * (k.i64 * 2) * (k.i64 * 2)",
            "intDiv(k.i64 * 2, k.money) * k.price",
            "(k.due - k.day) * (k.i64 * 2)",
            "(k.at - k.since) * (k.i64 * 2)",
            "addDays(k.day, k.i64 * 2)",
            "substring(k.tag, k.i64 * 2 - 12)",
            "if((k.u64 * 2) % 5, 1, 0)",
            "if(k.i64 * 2 and k.flag, 1, 0)",
            "if(not (k.i64 * 2), 1, 0)",
            "if(k.i64 * 2 in (14, 15), 1, 0)",
            "if(k.i64 * 2 between k.money and k.u64 * 2, 1, 0)",
            "if(k.price < k.i64 * 2, 1, 0)",
            "abs(k.i64 * 2) * k.money",
            "round(abs(k.i64 - 1))",
            "floor(abs(k.i64 - 1))",
            "ceil(abs(k.i64 - 1))",
            "toString(k.i64 * 2)",
            "toBool(k.i64 * 2)",
            "toInt32(k.i64 * 2)",
            "toUInt64(k.i64 * 2)",
            "toFloat64(k.i64 * 2)",
            "toDecimal64(k.i64 * 2, 2)",
            "concat(k.i64 * 2, 'x')",
        )

        /** The access columns of a Sink's table, of rows no owner or space holds; an `INSERT` by position skips them. */
        const val ACCESS_DDL = "access String MATERIALIZED '{}', " +
            "access_owner Nullable(String) MATERIALIZED NULL, access_space Nullable(String) MATERIALIZED NULL"

        fun idOf(table: String): String = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, table)

        val FACTS_ID = idOf("facts")
        val EXTREMES_ID = idOf("extremes")
        val EVENTS_ID = idOf("events")
        val PEOPLE_ID = idOf("people")
        val KINDS_ID = idOf("kinds")
        val WIDES_ID = idOf("wides")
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

        /** One row whose numbers are at the end of 64 bits: one more of [INT64_MAX], or a product of it, wraps around. */
        val EXTREMES = analyst(
            "extremes",
            "tag" to "String",
            "vip" to "Bool",
            "ticks" to "Int64",
            "qty" to "Int64",
            "rate" to "Int64",
        )

        val EVENTS = analyst(
            "events",
            "i64" to "Int64",
            "u64" to "UInt64",
            "amount" to "Int64",
            "days" to "Int64",
        )

        val PEOPLE = analyst("people", "vip" to "Bool", "score" to "Int64", redacted = setOf("vip", "score"))

        /** One row with a small value of each kind ClickHouse computes with, and [INT64_MAX]. */
        val KINDS = analyst(
            "kinds",
            "i64" to "Int64",
            "u64" to "UInt64",
            "n64" to "Nullable(Int64)",
            "i256" to "Int256",
            "flag" to "Bool",
            "money" to "Decimal(18, 2)",
            "price" to "Float64",
            "day" to "Date",
            "due" to "Date",
            "since" to "DateTime64(3)",
            "at" to "DateTime64(3)",
            "dyn" to "Dynamic",
            "dyn_price" to "Dynamic",
            "tag" to "String",
            "most" to "Int64",
            "i128" to "Int128",
            "u128" to "UInt128",
            "u256" to "UInt256",
            "n256" to "Nullable(Int256)",
        )

        /** One row whose numbers are the greatest of 64 bits and [PAST_INT256], beside a text that may be null and is not. */
        val WIDES = analyst(
            "wides",
            "tag" to "String",
            "n_tag" to "Nullable(String)",
            "whole" to "Int64",
            "most" to "Int64",
            "u64" to "UInt64",
            "u256" to "UInt256",
        )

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
            val paths = listOf(
                SourcePathType("state.count", SourcePathType.SCALAR, "integer", "int64", 0),
                SourcePathType("state.items", SourcePathType.ARRAY, arrayDepth = 0),
            )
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

        val SOURCES = mapOf(
            FACTS_ID to FACTS,
            EXTREMES_ID to EXTREMES,
            EVENTS_ID to EVENTS,
            PEOPLE_ID to PEOPLE,
            KINDS_ID to KINDS,
            WIDES_ID to WIDES,
            COUNTERS_ID to COUNTERS,
        )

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
