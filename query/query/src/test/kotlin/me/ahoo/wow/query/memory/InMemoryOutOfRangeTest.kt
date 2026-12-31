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

package me.ahoo.wow.query.memory

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.RunningFunction
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.DefaultQueryGateway
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.backend.computedOrNull
import me.ahoo.wow.query.backend.nearestDouble
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.FixedQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.math.BigInteger

/**
 * A stored number beyond a double's range is a value like any other where it is kept exactly, and is refused by name
 * where it is computed with in doubles: never a storage fault, and never a record or a group left out unsaid.
 */
class InMemoryOutOfRangeTest {
    private val nodes = JsonNodeFactory.instance
    private val grp = AggregationGroup.Terms(QueryField("grp"), "grp")
    private val byGrp = Sort(QueryField("grp"), Sort.Direction.ASC)
    private val total = AggregationMetric.Numeric(
        AggregationFunction.SUM,
        AggregationExpression.Field(QueryField("amount")),
        "total",
    )
    private val positiveScore = GreaterThanFilter(QueryField("score"), 0)

    /** A group for each of [amounts], a day apart. */
    private suspend fun gateway(vararg amounts: String): DefaultQueryGateway {
        val storage = InMemoryDatasetStorage()
        val rows = amounts.mapIndexed { index, amount ->
            WowJson.mapper.createObjectNode().put("id", "r$index").put("tenant", "t1").put("grp", "g$index")
                .put("at", index * DAY).put("amount", BigDecimal(amount))
        }
        val dataset = QueryDataset.of(DatasetName.of("query", "out_of_range")) {
            tenant("tenant")
            identity("id")
            storage(storage.put("out_of_range", rows))
            listOf("id", "tenant", "grp").forEach { field(it) { types(QueryValueType.STRING) } }
            field("amount") { types(QueryValueType.DECIMAL) }
            field("at") {
                types(QueryValueType.INTEGER)
                temporalEpoch()
            }
        }
        return gateway(dataset, storage)
    }

    private suspend fun gateway(dataset: QueryDataset, storage: InMemoryDatasetStorage): DefaultQueryGateway {
        val datasets = QueryDatasets(listOf(dataset))
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        return DefaultQueryGateway(
            QueryModelRef.Dataset(dataset.name),
            checkNotNull(storage.binding(dataset)).backend,
            FixedQueryModelSchemaProvider(catalog.schema(QueryModelRef.Dataset(dataset.name))),
        )
    }

    private suspend fun DefaultQueryGateway.rows(query: AggregationQuery): List<ObjectNode> =
        aggregate(query, QueryCaller.IN_PROCESS).toList()

    private fun windowed(expression: DerivedExpression) =
        AggregationQuery(groupBy = listOf(grp), metrics = listOf(total, derived(expression)), sort = listOf(byGrp))

    private fun derived(expression: DerivedExpression) = AggregationMetric.Derived("w", expression)

    private fun divided(left: DerivedExpression, right: DerivedExpression) =
        DerivedExpression.Binary(AggregationExpressionOperator.DIVIDE, left, right)

    private fun refused(message: String, block: suspend () -> Unit) = runTest {
        assertThrows<QueryExecutionException> { block() }.message.assert().isEqualTo(message)
    }

    @Test
    fun `a number narrows to its nearest double, and to no computed value beyond a double's range`() {
        val huge = BigDecimal("1e400")
        nodes.numberNode(huge).nearestDouble().assert().isEqualTo(Double.POSITIVE_INFINITY)
        nodes.numberNode(huge.negate()).nearestDouble().assert().isEqualTo(Double.NEGATIVE_INFINITY)
        nodes.numberNode(huge.toBigInteger()).nearestDouble().assert().isEqualTo(Double.POSITIVE_INFINITY)
        nodes.numberNode(1.5).nearestDouble().assert().isEqualTo(1.5)

        listOf(
            nodes.numberNode(huge),
            nodes.numberNode(huge.toBigInteger()),
            nodes.numberNode(Double.NaN),
            nodes.numberNode(Double.NEGATIVE_INFINITY),
            nodes.stringNode("1"),
            nodes.nullNode(),
        ).forEach { it.computedOrNull().assert().describedAs("$it").isNull() }
        nodes.numberNode(BigDecimal("10.5")).computedOrNull().assert().isEqualTo(10.5)
        nodes.numberNode(BigInteger.TEN).computedOrNull().assert().isEqualTo(10.0)
        nodes.numberNode(7L).computedOrNull().assert().isEqualTo(7.0)

        nodes.arrayNode().add(huge).numberOrNull().assert().isEqualTo(Double.POSITIVE_INFINITY)
    }

    @Test
    fun `a window over a group beyond a double's range fails by its name, and never leaves the group out`() {
        val running = { function: RunningFunction, frame: Int? ->
            DerivedExpression.Running("total", byGrp, frame = frame, function = function)
        }
        listOf(
            DerivedExpression.Total("total"),
            running(RunningFunction.SUM, null),
            running(RunningFunction.SUM, 1),
            DerivedExpression.Rank("total", direction = Sort.Direction.DESC),
        ).forEach { window ->
            listOf("1e400", "-1e400").forEach { huge ->
                refused("Aggregation metric [w] must be finite.") {
                    // Left out, the group would leave a total of 5 and a rank of 1 to the others.
                    gateway("2", huge, "3").rows(windowed(window))
                }
            }
        }
    }

    @Test
    fun `a running average over a group beyond a double's range is no value until the group leaves its frame`() = runTest {
        suspend fun averages(huge: String, frame: Int?): List<Double?> = gateway("2", huge, "3")
            .rows(windowed(DerivedExpression.Running("total", byGrp, frame = frame, function = RunningFunction.AVG)))
            .map { row -> row.path("w").takeUnless { it.isNull }?.doubleValue() }

        listOf("1e400", "-1e400").forEach { huge ->
            // Left out, the group would leave an average of 2.5 to the last.
            averages(huge, frame = null).assert().describedAs(huge).containsExactly(2.0, null, null)
            averages(huge, frame = 1).assert().describedAs(huge).containsExactly(2.0, null, 3.0)
        }
    }

    @Test
    fun `arithmetic over a window beyond a double's range is no value, and never 0`() = runTest {
        val gateway = gateway("2", "1e400", "3")
        listOf(DerivedExpression.Total("total"), DerivedExpression.Rank("total")).forEach { window ->
            gateway.rows(windowed(divided(DerivedExpression.Constant(1.0), window))).forEach { row ->
                row.path("w").isNull.assert().describedAs("$window: $row").isTrue()
            }
        }
        // The exact sum itself is answered whole beside it.
        gateway.rows(windowed(divided(DerivedExpression.MetricRef("total"), DerivedExpression.Constant(2.0))))
            .map { it.path("total").decimalValue().stripTrailingZeros() to it.path("w").isNull }.assert()
            .containsExactly(BigDecimal("2") to false, BigDecimal("1e400") to true, BigDecimal("3") to false)
    }

    @Test
    fun `an earlier group beyond a double's range is not read as a group that is not there`() {
        fun previous(expression: DerivedExpression) = AggregationQuery(
            groupBy = listOf(AggregationGroup.DateHistogram(QueryField("at"), "day", AggregationDateUnit.DAY)),
            metrics = listOf(total, derived(expression)),
        )
        val before = DerivedExpression.Previous("total", along = "day")
        refused("Aggregation metric [w] must be finite.") { gateway("1e400", "2").rows(previous(before)) }
        runTest {
            gateway("4", "2").rows(previous(before)).last().path("w").doubleValue().assert().isEqualTo(4.0)
        }
    }

    @Test
    fun `an expression that reads a number beyond a double's range is refused by what computes it`() {
        val amount = AggregationExpression.Field(QueryField("amount"))
        val doubled = AggregationExpression.Binary(
            AggregationExpressionOperator.MULTIPLY,
            amount,
            AggregationExpression.Constant(2.0),
        )
        refused("Aggregation metric [m] must be finite.") {
            gateway("1", "1e400").rows(
                AggregationQuery(metrics = listOf(AggregationMetric.Numeric(AggregationFunction.MAX, doubled, "m"))),
            )
        }
        refused("Aggregation group [g] must be finite.") {
            gateway("1", "-1e400").rows(
                AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(alias = "g", expression = doubled)),
                    metrics = listOf(AggregationMetric.Count("n")),
                ),
            )
        }
        refused("Query result [amount] must be finite.") {
            gateway("1", "1e400")
                .count(CountQuery(ExpressionFilter(doubled, ComparisonOperator.GT, 0.0)), QueryCaller.IN_PROCESS)
        }
    }

    @Test
    fun `an expression over another tenant's integer beyond a double's range fails no query of this one`() = runTest {
        // An integer field holds no float, yet the number its expression reads is as far beyond a double's range.
        val storage = InMemoryDatasetStorage()
        val huge = BigInteger.TEN.pow(400)
        val rows = listOf("t1" to BigInteger.TWO, "t2" to huge).map { (tenant, count) ->
            WowJson.mapper.createObjectNode().put("id", "of-$tenant").put("tenant", tenant).put("count", count)
        }
        val dataset = QueryDataset.of(DatasetName.of("query", "two_tenants")) {
            tenant("tenant")
            identity("id")
            storage(storage.put("two_tenants", rows))
            listOf("id", "tenant").forEach { field(it) { types(QueryValueType.STRING) } }
            field("count") { types(QueryValueType.INTEGER) }
        }
        val gateway = gateway(dataset, storage)
        val doubled = AggregationExpression.Binary(
            AggregationExpressionOperator.MULTIPLY,
            AggregationExpression.Field(QueryField("count")),
            AggregationExpression.Constant(2.0),
        )
        val computed = ExpressionFilter(doubled, ComparisonOperator.GT, 0.0)
        suspend fun count(filter: FilterExpression) = gateway.count(CountQuery(filter), QueryCaller.IN_PROCESS).count

        val ofTenant = EqualFilter(QueryField("tenant"), "t1")
        val none = EqualFilter(QueryField("id"), "none")
        listOf(
            computed,
            OrFilter(listOf(none, computed)),
            NorFilter(listOf(none, NorFilter(listOf(computed)))),
        ).forEach { filter ->
            listOf(listOf(filter, ofTenant), listOf(ofTenant, filter)).forEach { operands ->
                count(AndFilter(operands)).assert().describedAs("$operands").isEqualTo(1L)
            }
            // The tenant that holds it is still told, and not answered without the record.
            assertThrows<QueryExecutionException>("$filter") {
                count(AndFilter(listOf(filter, EqualFilter(QueryField("tenant"), "t2"))))
            }.message.assert().isEqualTo("Query result [count] must be finite.")
        }
    }

    /** What a query of a table of two tenants lists by its id: numbers that are no double, in its rows and their items. */
    private suspend fun listed(vararg operands: FilterExpression): List<String> {
        fun row(tenant: String, id: String, qty: Int, score: Double) =
            WowJson.mapper.createObjectNode().put("id", id).put("tenant", tenant).put("qty", qty).put("score", score)

        val storage = InMemoryDatasetStorage()
        val rows = listOf(
            row("t1", "mine", 2, 1.5).also { it.putArray("items").addObject().put("qty", 2).put("score", 4.5) },
            row("t1", "unsold", 0, Double.NaN).also { it.putArray("items") },
            row("t2", "huge", 1, 1.5).also {
                it.putArray("items").addObject().put("qty", BigInteger.TEN.pow(400)).put("score", 1.0)
            },
            row("t2", "unscored", 1, 1.5).also {
                it.putArray("items").addObject().put("qty", 1).put("score", Double.NaN)
            },
        )
        val dataset = QueryDataset.of(DatasetName.of("query", "tenant_items")) {
            tenant("tenant")
            identity("id")
            storage(storage.put("tenant_items", rows))
            listOf("id", "tenant").forEach { field(it) { types(QueryValueType.STRING) } }
            field("qty") { types(QueryValueType.INTEGER) }
            field("score") { types(QueryValueType.DECIMAL) }
            field("items") {
                kind(QueryValueKind.ARRAY)
                items {
                    kind(QueryValueKind.OBJECT)
                    property("qty") { types(QueryValueType.INTEGER) }
                    property("score") { types(QueryValueType.DECIMAL) }
                }
            }
        }
        return gateway(dataset, storage).list(ListQuery(AndFilter(operands.toList())), QueryCaller.IN_PROCESS).toList()
            .map { it.path("id").stringValue() }
    }

    @Test
    fun `an element filter over another tenant's number that is no double fails no query of this one`() = runTest {
        // An element filter computes nothing: one that holds an expression is refused when it is written.
        val scored = ElementMatchFilter(QueryField("items"), positiveScore)
        val sold = ElementMatchFilter(QueryField("items"), GreaterThanFilter(QueryField("qty"), 0))
        val none = EqualFilter(QueryField("id"), "none")
        val ofTenant = EqualFilter(QueryField("tenant"), "t1")
        listOf(
            scored,
            sold,
            AndFilter(listOf(sold, scored)),
            OrFilter(listOf(none, scored)),
            NorFilter(listOf(none, NorFilter(listOf(scored)))),
        ).forEach { filter ->
            listed(filter, ofTenant).assert().describedAs("$filter").containsExactly("mine")
            listed(ofTenant, filter).assert().describedAs("$filter").containsExactly("mine")
        }
        // The tenant that holds it is still told.
        assertThrows<QueryExecutionException> { listed(scored, EqualFilter(QueryField("tenant"), "t2")) }
            .message.assert().contains("score] must be finite")
    }

    @Test
    fun `a row an integer expression leaves out has no float checked, whichever is written first`() = runTest {
        fun qty(comparison: ComparisonOperator) =
            ExpressionFilter(AggregationExpression.Field(QueryField("qty")), comparison, 0.0)

        val ofTenant = EqualFilter(QueryField("tenant"), "t1")
        listed(ofTenant, qty(ComparisonOperator.GT), positiveScore).assert().containsExactly("mine")
        listed(positiveScore, qty(ComparisonOperator.GT), ofTenant).assert().containsExactly("mine")
        // A row it keeps has its float checked.
        assertThrows<QueryExecutionException> { listed(ofTenant, qty(ComparisonOperator.GTE), positiveScore) }
            .message.assert().isEqualTo("Query result [score] must be finite.")
    }

    /**
     * How many rows of tenant `t1` [filter] matches: of one, whose score is 1 and whose items, [scored], are a kind and
     * a score each. Another tenant's row beside it holds a book whose score is no double.
     */
    private suspend fun counted(filter: FilterExpression, vararg scored: Pair<String, Double>): Long {
        fun row(tenant: String, held: List<Pair<String, Double>>): ObjectNode {
            val row = WowJson.mapper.createObjectNode().put("id", "of-$tenant").put("tenant", tenant).put("score", 1.0)
            val array = row.putArray("items")
            held.forEach { (kind, score) -> array.addObject().put("kind", kind).put("score", score) }
            return row
        }

        val storage = InMemoryDatasetStorage()
        val rows = listOf(row("t1", scored.toList()), row("t2", listOf("book" to Double.NaN)))
        val dataset = QueryDataset.of(DatasetName.of("query", "scored_items")) {
            tenant("tenant")
            identity("id")
            storage(storage.put("scored_items", rows))
            listOf("id", "tenant").forEach { field(it) { types(QueryValueType.STRING) } }
            field("score") { types(QueryValueType.DECIMAL) }
            field("items") {
                kind(QueryValueKind.ARRAY)
                items {
                    kind(QueryValueKind.OBJECT)
                    property("kind") { types(QueryValueType.STRING) }
                    property("score") { types(QueryValueType.DECIMAL) }
                }
            }
        }
        val ofTenant = AndFilter(listOf(filter, EqualFilter(QueryField("tenant"), "t1")))
        return gateway(dataset, storage).count(CountQuery(ofTenant), QueryCaller.IN_PROCESS).count
    }

    private suspend fun refusesScore(filter: FilterExpression, vararg scored: Pair<String, Double>) {
        assertThrows<QueryExecutionException>("$filter of ${scored.toList()}") { counted(filter, *scored) }
            .message.assert().contains("score] must be finite")
    }

    @Test
    fun `an item's float is checked beside the row's own, whichever operand is written first or decides`() = runTest {
        val anyScored = ElementMatchFilter(QueryField("items"), positiveScore)
        // The row's score is 1: either operand may decide the answer without the other.
        listOf(2, 0).map { GreaterThanFilter(QueryField("score"), it) }.forEach { ofRow ->
            listOf(listOf(ofRow, anyScored), listOf(anyScored, ofRow)).forEach { operands ->
                val passes = ofRow == positiveScore
                listOf(
                    AndFilter(operands) to if (passes) 1L else 0L,
                    OrFilter(operands) to 1L,
                    NorFilter(operands) to 0L,
                ).forEach { (filter, matched) ->
                    refusesScore(filter, "book" to Double.NaN)
                    counted(filter, "book" to 5.0).assert().describedAs("$filter").isEqualTo(matched)
                }
            }
        }
    }

    @Test
    fun `every item's float is checked, wherever in the array the one that matches is`() = runTest {
        val anyScored = ElementMatchFilter(QueryField("items"), positiveScore)
        val missing = "book" to Double.NaN
        val scored = "book" to 5.0
        refusesScore(anyScored, missing, scored)
        refusesScore(anyScored, scored, missing)
        refusesScore(anyScored, scored, missing, scored)
        counted(anyScored, scored, scored).assert().isEqualTo(1L)
    }

    @Test
    fun `an item its own predicate leaves out has no float checked, whichever is written first`() = runTest {
        val book = EqualFilter(QueryField("kind"), "book")
        listOf(listOf(book, positiveScore), listOf(positiveScore, book)).forEach { operands ->
            val scoredBook = ElementMatchFilter(QueryField("items"), AndFilter(operands))
            val pen = "pen" to Double.NaN
            counted(scoredBook, pen).assert().describedAs("$operands").isEqualTo(0L)
            counted(scoredBook, pen, "book" to 5.0).assert().describedAs("$operands").isEqualTo(1L)
            counted(scoredBook, "book" to 5.0, pen).assert().describedAs("$operands").isEqualTo(1L)
            // Nor beside the row's own score.
            counted(OrFilter(listOf(positiveScore, scoredBook)), pen).assert().describedAs("$operands").isEqualTo(1L)
            // An item it leaves in has its float checked, after one that matches too.
            refusesScore(scoredBook, pen, "book" to 5.0, "book" to Double.NaN)
        }
    }

    @Test
    fun `a stored number beyond a double's range in an expression is refused in every operand order`() = runTest {
        val storage = InMemoryDatasetStorage()
        val rows = listOf(
            WowJson.mapper.createObjectNode()
                .put("id", "r1").put("tenant", "t1").put("score", 1.0)
                .put("amount", BigDecimal("1e400")).put("other", 1).put("count", BigInteger.TEN.pow(400)),
            WowJson.mapper.createObjectNode()
                .put("id", "r2").put("tenant", "t2").put("score", 1.0)
                .put("amount", BigDecimal("10")).put("other", 1).put("count", BigInteger.TWO),
        )
        val dataset = QueryDataset.of(DatasetName.of("query", "expr_order")) {
            tenant("tenant")
            identity("id")
            storage(storage.put("expr_order", rows))
            listOf("id", "tenant").forEach { field(it) { types(QueryValueType.STRING) } }
            listOf("score", "amount").forEach { field(it) { types(QueryValueType.DECIMAL) } }
            listOf("other", "count").forEach { field(it) { types(QueryValueType.INTEGER) } }
        }
        val gateway = gateway(dataset, storage)
        fun expr(field: String, bound: Double = 0.0) = ExpressionFilter(
            AggregationExpression.Binary(
                AggregationExpressionOperator.MULTIPLY,
                AggregationExpression.Field(QueryField(field)),
                AggregationExpression.Constant(2.0),
            ),
            ComparisonOperator.GT,
            bound,
        )
        suspend fun count(tenant: String, filter: FilterExpression) = gateway.count(
            CountQuery(AndFilter(listOf(EqualFilter(QueryField("tenant"), tenant), filter))),
            QueryCaller.IN_PROCESS,
        ).count

        val idMatch = EqualFilter(QueryField("id"), "r1")
        val scoreMiss = GreaterThanFilter(QueryField("score"), 2.0)
        val decimalExpr = expr("amount")
        val integerExpr = expr("count")
        val otherMiss = expr("other", 10.0)

        // Decimal 1e400 inside OR, NOR, and sibling AND beside a float predicate.
        listOf(
            OrFilter(listOf(idMatch, decimalExpr)),
            OrFilter(listOf(decimalExpr, idMatch)),
            NorFilter(listOf(idMatch, decimalExpr)),
            NorFilter(listOf(decimalExpr, idMatch)),
            AndFilter(listOf(scoreMiss, decimalExpr)),
            AndFilter(listOf(decimalExpr, scoreMiss)),
        ).forEach { filter ->
            assertThrows<QueryExecutionException>("decimal $filter") { count("t1", filter) }
                .message.assert().isEqualTo("Query result [amount] must be finite.")
        }
        // Integer 10^400 inside OR, NOR, and sibling AND beside another integer expression.
        listOf(
            OrFilter(listOf(idMatch, integerExpr)),
            OrFilter(listOf(integerExpr, idMatch)),
            NorFilter(listOf(idMatch, integerExpr)),
            NorFilter(listOf(integerExpr, idMatch)),
            AndFilter(listOf(otherMiss, integerExpr)),
            AndFilter(listOf(integerExpr, otherMiss)),
        ).forEach { filter ->
            assertThrows<QueryExecutionException>("integer $filter") { count("t1", filter) }
                .message.assert().isEqualTo("Query result [count] must be finite.")
        }
        // Other tenant's finite row still answers cleanly without failing on t1's out-of-range values.
        count("t2", OrFilter(listOf(EqualFilter(QueryField("id"), "r2"), decimalExpr))).assert().isEqualTo(1L)
        count("t2", OrFilter(listOf(EqualFilter(QueryField("id"), "r2"), integerExpr))).assert().isEqualTo(1L)
    }

    private companion object {
        const val DAY = 86_400_000L
    }
}
