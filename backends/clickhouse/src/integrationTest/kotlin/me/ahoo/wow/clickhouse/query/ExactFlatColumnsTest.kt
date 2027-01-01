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
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkIntegrationTest
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkOptions
import me.ahoo.wow.clickhouse.sink.ClickHouseSinks
import me.ahoo.wow.clickhouse.sink.ClientStatements
import me.ahoo.wow.clickhouse.sink.ExactNumbers
import me.ahoo.wow.clickhouse.sink.SinkFixtures
import me.ahoo.wow.clickhouse.sink.StateSpellings
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import kotlin.math.sqrt

/**
 * The exact numbers of a state, written by the Sink to a ClickHouse server and read through a dataset over its
 * `_state_flat`: each is listed, compared and totalled with its every digit, as a snapshot query does, and computed
 * with as the double nearest it, as every backend computes (#10400).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ExactFlatColumnsTest {
    private val target = DatasetTarget(
        QueryDataset.of(DatasetName.of("shop", "wallets")) {
            tenant("tenant_id")
            identity("aggregate_id")
            storage(WowJson.mapper.createObjectNode().put("table", "$DATABASE.shop__wallet__state_flat"))
            listOf("tenant_id", "aggregate_id").forEach { name ->
                field(name) {
                    types(QueryValueType.STRING)
                    nullable(false)
                }
            }
            DECIMALS.forEach { field(it) { types(QueryValueType.DECIMAL) } }
            INTEGERS.forEach { field(it) { types(QueryValueType.INTEGER) } }
            field("status") { types(QueryValueType.STRING) }
        },
        ClickHouseDatasetBindings(ClickHouseContainers.client),
    )

    /** One tenant for each number of the table: four wallets that hold it, beside a text. */
    @BeforeAll
    fun write(): Unit = runBlocking {
        ClickHouseContainers.execute("DROP DATABASE IF EXISTS $DATABASE")
        ClickHouseContainers.execute("CREATE DATABASE $DATABASE")
        val sink = ClickHouseSinks(
            ClientStatements(ClickHouseSinkIntegrationTest.client),
            StateSpellings.inline(ExactNumbers.PROPERTIES),
            ClickHouseSinkOptions(database = DATABASE),
        ).sinkOf(StateSpellings.WALLET.context, StateSpellings.WALLET.name)
        val records = ExactNumbers.HELD.flatMapIndexed { at, (property, number) ->
            wallets("held-$at", List(COPIES) { """{"$property":$number,"status":"OPEN"}""" })
        } + (COMPUTED.mapValues { (_, numbers) -> numbers.map { """{"amount":$it,"maybeAmount":$it,"rate":$it}""" } })
            .flatMap { (tenant, states) -> wallets(tenant, states) } +
            wallets("partly", listOf("0.1", "null", "99.9").map { """{"maybeAmount":$it}""" }) +
            wallets(
                "compared",
                COMPARED.map { (it, count) -> """{"amount":$it,"maybeAmount":$it,"count":$count}""" } + "{}",
            )
        sink.write(records)
    }

    private fun wallets(tenant: String, states: List<String>) = states.mapIndexed { at, state ->
        SinkFixtures.recordOf(id = "w-$at", tenantId = tenant, state = state, type = StateSpellings.WALLET)
    }

    private suspend fun rows(filter: FilterExpression): List<ObjectNode> =
        target.backend.list(QueryAdmission.Trusted.list(ListQuery(filter), target.schema())).toList()

    private suspend fun metrics(tenant: String, vararg metrics: AggregationMetric): ObjectNode = target.backend.aggregate(
        QueryAdmission.Trusted.aggregate(
            AggregationQuery(filter = TenantIdFilter(tenant), metrics = metrics.toList()),
            target.schema(),
        ),
    ).toList().single()

    @TestFactory
    fun `a dataset should list, compare and total an exact number with its every digit`(): List<DynamicTest> =
        ExactNumbers.HELD.mapIndexed { at, (property, number, why) ->
            DynamicTest.dynamicTest("$property, $why") {
                runBlocking {
                    val exact = BigDecimal(number)
                    val operand: Any = if (property in INTEGERS) exact.toBigInteger() else exact
                    // Its digits alone: the column's scale adds no zeros.
                    val rows = rows(TenantIdFilter("held-$at"))
                    rows.map { it.path(property).asString() }.assert().isEqualTo(List(COPIES) { plain(exact) })
                    // Nor does the number take the state's other columns with it.
                    rows.map { it.path("status").asString() }.assert().isEqualTo(List(COPIES) { "OPEN" })
                    val field = AggregationExpression.Field(QueryField(property))
                    if (property in INTEGERS) {
                        // BigInteger flat columns are Int256: MAX stays exact while unprovable 256-bit SUM is refused.
                        val row = metrics(
                            "held-$at",
                            AggregationMetric.Numeric(AggregationFunction.MAX, field, "max"),
                        )
                        row.path("max").asString().assert().isEqualTo(plain(exact))
                        assertThrows<QuerySchemaValidationException> {
                            metrics("held-$at", AggregationMetric.Numeric(AggregationFunction.SUM, field, "sum"))
                        }.violation.assert().isInstanceOf(QueryViolation.StorageUnsupported::class.java)
                    } else {
                        val row = metrics(
                            "held-$at",
                            AggregationMetric.Numeric(AggregationFunction.SUM, field, "sum"),
                            AggregationMetric.Numeric(AggregationFunction.MAX, field, "max"),
                        )
                        row.path("sum").asString().assert().isEqualTo(plain(exact * COPIES.toBigDecimal()))
                        row.path("max").asString().assert().isEqualTo(plain(exact))
                    }
                    val equal = EqualFilter(QueryField(property), operand)
                    rows(AndFilter(listOf(TenantIdFilter("held-$at"), equal))).size.assert().isEqualTo(COPIES)
                }
            }
        }

    private fun plain(number: BigDecimal): String = number.stripTrailingZeros().toPlainString()

    @TestFactory
    fun `a value computed from an exact number should be the one computed from its nearest double`(): List<DynamicTest> {
        fun of(field: String, metric: (AggregationExpression) -> AggregationMetric) =
            metric(AggregationExpression.Field(QueryField(field)))
        fun numeric(function: AggregationFunction) = { input: AggregationExpression ->
            AggregationMetric.Numeric(function, input, "value")
        }
        val tripled = { input: AggregationExpression ->
            AggregationMetric.Numeric(
                AggregationFunction.MAX,
                AggregationExpression.Binary(
                    AggregationExpressionOperator.MULTIPLY,
                    input,
                    AggregationExpression.Constant(1.0),
                ),
                "value",
            )
        }
        return mapOf(
            "an expression" to tripled,
            "a percentile" to { input -> AggregationMetric.Percentile(input, 50.0, "value") },
            "a deviation" to numeric(AggregationFunction.STDDEV),
            "a variance" to numeric(AggregationFunction.VARIANCE),
        ).flatMap { (name, metric) ->
            val cases = COMPUTED.keys.flatMap { tenant -> listOf("amount", "maybeAmount").map { tenant to it } }
            cases.map { (tenant, property) ->
                DynamicTest.dynamicTest("$name of $property, $tenant") {
                    runBlocking {
                        val double = metrics(tenant, of("rate", metric)).path("value").doubleValue()
                        metrics(tenant, of(property, metric)).path("value").doubleValue().assert().isEqualTo(double)
                    }
                }
            }
        }
    }

    @Test
    fun `a mean and a derived metric should divide the exact total`(): Unit = runBlocking {
        listOf("amount", "maybeAmount").forEach { property ->
            val field = AggregationExpression.Field(QueryField(property))
            val row = metrics(
                "computed",
                AggregationMetric.Numeric(AggregationFunction.AVG, field, "mean"),
                AggregationMetric.Numeric(AggregationFunction.SUM, field, "sum"),
                AggregationMetric.Numeric(AggregationFunction.MIN, field, "min"),
                AggregationMetric.Count("count"),
                AggregationMetric.Derived(
                    "ratio",
                    DerivedExpression.Binary(
                        AggregationExpressionOperator.DIVIDE,
                        DerivedExpression.MetricRef("sum"),
                        DerivedExpression.MetricRef("count"),
                    ),
                ),
                AggregationMetric.Derived("least", DerivedExpression.MetricRef("min")),
            )
            row.path("sum").asString().assert().isEqualTo("100.3")
            listOf("mean", "ratio").forEach { row.path(it).doubleValue().assert().describedAs(it).isEqualTo(100.3 / 4) }
            row.path("least").doubleValue().assert().isEqualTo(0.1)
            val whole = metrics("whole", AggregationMetric.Numeric(AggregationFunction.AVG, field, "mean"))
            whole.path("mean").doubleValue().assert().isEqualTo(TWO_TO_65)
            // No rows have no mean, as before.
            val none: JsonNode = metrics("nobody", AggregationMetric.Numeric(AggregationFunction.AVG, field, "mean"))
            none.path("mean").isNull.assert().isTrue()
        }
    }

    @Test
    fun `a deviation and a variance should keep the spread of values far from zero`(): Unit = runBlocking {
        // 4, 7, 13 and 16 past 10^14: 6, 3, 3 and 6 from their mean, whichever type the column has.
        listOf("amount", "maybeAmount", "rate").forEach { property ->
            val field = AggregationExpression.Field(QueryField(property))
            val row = metrics(
                "offset",
                AggregationMetric.Numeric(AggregationFunction.VARIANCE, field, "variance"),
                AggregationMetric.Numeric(AggregationFunction.STDDEV, field, "deviation"),
            )
            row.path("variance").doubleValue().assert().describedAs(property)
                .isBetween(22.5 - ROUNDING, 22.5 + ROUNDING)
            val deviation = sqrt(22.5)
            row.path("deviation").doubleValue().assert().describedAs(property)
                .isBetween(deviation - ROUNDING, deviation + ROUNDING)
            val none = metrics("nobody", AggregationMetric.Numeric(AggregationFunction.VARIANCE, field, "variance"))
            none.path("variance").isNull.assert().describedAs(property).isTrue()
        }
    }

    @Test
    fun `a mean should count the values it is of, not the records`(): Unit = runBlocking {
        val field = QueryField("maybeAmount")
        fun mean(alias: String, filter: FilterExpression = MatchAllFilter) = AggregationMetric.Numeric(
            AggregationFunction.AVG,
            AggregationExpression.Field(field),
            alias,
            filter,
        )
        val row = metrics("partly", mean("all"), mean("great", GreaterThanFilter(field, 1)))
        row.path("all").doubleValue().assert().isEqualTo(50.0)
        row.path("great").doubleValue().assert().isEqualTo(99.9)
    }

    @Test
    fun `a filter on a computed value should compare its nearest double`(): Unit = runBlocking {
        // 0.1 * 3 is 0.30000000000000004 in doubles, on every backend: more than 0.3.
        listOf("amount", "maybeAmount", "rate").forEach { property ->
            val tripled = AggregationExpression.Binary(
                AggregationExpressionOperator.MULTIPLY,
                AggregationExpression.Field(QueryField(property)),
                AggregationExpression.Constant(3.0),
            )
            val above = AndFilter(
                listOf(TenantIdFilter("computed"), ExpressionFilter(tripled, ComparisonOperator.GT, 0.3)),
            )
            rows(above).size.assert().describedAs(property).isEqualTo(COMPUTED.getValue("computed").size)
        }
    }

    /** ClickHouse would scale the column up to the operand's digits, past 256 bits, and answer wrong without an error. */
    @TestFactory
    fun `a comparison should be exact with an operand of digits its column does not have`(): List<DynamicTest> {
        // What the column of a wallet that holds none reads.
        val absent = mapOf("amount" to BigDecimal.ZERO, "maybeAmount" to null, "count" to BigDecimal.ZERO)
        return absent.keys.flatMap { property -> OPERANDS.map { property to BigDecimal(it) } }
            // An integer field takes a whole operand.
            .filter { (property, operand) -> property !in INTEGERS || operand.stripTrailingZeros().scale() <= 0 }
            .map { (property, operand) ->
                DynamicTest.dynamicTest("$property and $operand") {
                    val held = COMPARED.map { BigDecimal(if (property in INTEGERS) it.second else it.first) } +
                        absent[property]
                    runBlocking { compare(property, operand, held) }
                }
            }
    }

    /** Asks each comparison of [property] with [operand], and holds its answer to the one [held], by wallet, gives. */
    private suspend fun compare(property: String, operand: BigDecimal, held: List<BigDecimal?>) {
        val field = QueryField(property)
        fun of(number: BigDecimal): Any = if (property in INTEGERS) number.toBigInteger() else number
        val value = of(operand)
        val nulls = held.indices.filter { held[it] == null }
        fun matching(test: (Int) -> Boolean) =
            held.indices.filter { at -> held[at]?.let { test(it.compareTo(operand)) } == true }
        mapOf(
            GreaterThanFilter(field, value) to matching { it > 0 },
            GreaterThanOrEqualFilter(field, value) to matching { it >= 0 },
            LessThanFilter(field, value) to matching { it < 0 },
            LessThanOrEqualFilter(field, value) to matching { it <= 0 },
            BetweenFilter(field, of(-GREAT), value) to matching { it <= 0 },
            BetweenFilter(field, value, of(GREAT)) to matching { it >= 0 },
            EqualFilter(field, value) to matching { it == 0 },
            InFilter(field, listOf(value, of(GREAT))) to matching { it == 0 },
            // A record without a value is not equal to one, and no comparison holds of it.
            NotEqualFilter(field, value) to matching { it != 0 } + nulls,
            NotInFilter(field, listOf(value, of(GREAT))) to matching { it != 0 } + nulls,
            NorFilter(listOf(LessThanFilter(field, value))) to matching { it >= 0 } + nulls,
        ).forEach { (filter, expected) ->
            rows(AndFilter(listOf(TenantIdFilter("compared"), filter))).map { it.path("aggregate_id").asString() }
                .assert().describedAs("$filter").containsExactlyInAnyOrderElementsOf(expected.map { "w-$it" })
        }
    }

    private companion object {
        const val DATABASE = "wow_exact"

        /** The amounts and the counts of the wallets that are compared. */
        val COMPARED = listOf("5.5" to "5", "12345678901234567890.5" to "12345678901234567890", "-7" to "-7")

        /** Past 38 whole digits, past the column's fraction digits, between two whole numbers, and one of the values. */
        val OPERANDS =
            listOf("1e39", "-1e39", "1e40", "1e-60", "-1e-60", "${"9".repeat(37)}.${"9".repeat(39)}", "5.5", "-7")
        val GREAT = BigDecimal("1e50")
        val DECIMALS = listOf("amount", "price", "ratio", "maybeAmount", "rate")
        val INTEGERS = listOf("supply", "maybeSupply", "count")

        const val COPIES = 4
        const val TWO_TO_65 = 36893488147419103232.0

        /** What a running mean may round by, the order the rows are read in deciding it. */
        const val ROUNDING = 1.0E-6

        /**
         * By their tenant, numbers a `Decimal(76, 38)` turns into another double than their nearest, 0.1 into
         * 0.09999999999999999, whole ones past 64 bits, which ClickHouse's JSON functions read as 0, and ones so far from
         * zero that the sum of their squares keeps nothing of their spread.
         */
        val COMPUTED = mapOf(
            "computed" to listOf("0.1", "0.1", "0.2", "99.9"),
            "whole" to listOf("36893488147419103231.5", "36893488147419103232.0", "36893488147419103232.5"),
            "offset" to listOf("100000000000004", "100000000000007", "100000000000013", "100000000000016"),
        )
    }
}
