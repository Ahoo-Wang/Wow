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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationElement
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.error.QueryBusyException
import me.ahoo.wow.query.error.QueryError
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.error.QueryOutOfRangeException
import me.ahoo.wow.query.error.QueryStorageUnavailableException
import me.ahoo.wow.query.error.QueryTimeoutException
import me.ahoo.wow.query.schema.NumericArithmetic
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.SupportMode
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.NullNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.math.MathContext

/**
 * The [QueryError] [block] fails with, or `null` when it answers. Any other failure (a cancellation, a broken
 * connection, a bug, or a store out of reach, out of time or busy) is no semantic answer of the backend's to judge, and
 * is thrown as it is: an assertion made of it would pass for a declared divergence ([standard]). So is a query error
 * with a cause, as the core reports a storage's fault, but for [QueryOutOfRangeException]: a storage that refuses a
 * value by its range keeps the error its driver raised.
 */
internal inline fun catchQueryError(block: () -> Unit): Throwable? =
    runCatching { block() }.exceptionOrNull()?.also {
        val notRun = it is QueryStorageUnavailableException || it is QueryTimeoutException || it is QueryBusyException
        val wrapsFault = it.cause != null && it !is QueryOutOfRangeException
        if (it !is QueryError || notRun || wrapsFault) throw it
    }

/**
 * The records of [boundary] where a model's spec stored them, and what its row of [QueryBoundaries] asks of them: the
 * checks are written once, over the queries every model answers.
 */
internal class BoundaryTarget(
    private val boundary: QueryBoundary,
    private val schema: QueryModelSchema,
    /** The field [boundary]'s values are stored in. */
    private val field: QueryField<*>,
    /** The field that holds [boundary]'s id in each of its records, and in no other's. */
    private val group: QueryField<*>,
    private val aggregate: suspend (AggregationQuery) -> List<ObjectNode>,
) {
    private val records: FilterExpression = EqualFilter(group, boundary.id)

    /**
     * Runs the check of [boundary] over records, a snapshot's or a dataset's: [key] tells them apart, [nothing] selects
     * none of them, and [count] counts what a filter matches. A boundary that asks a cursor, or events, is its spec's
     * to check.
     */
    @Suppress("CyclomaticComplexMethod") // One exhaustive table: a branch per boundary.
    suspend fun check(key: QueryField<*>, nothing: FilterExpression, count: suspend (FilterExpression) -> Long) {
        when (boundary.id) {
            QueryBoundaries.EMPTY_SUMMARY -> emptySummary(nothing)
            QueryBoundaries.ALL_NULL_GROUP -> allNullGroup()
            QueryBoundaries.FILTERED_EMPTY -> filteredEmpty()
            QueryBoundaries.WIDE_INTEGER ->
                plainAggregates(RoundingContract.WIDE_INTEGER_EXACT, NumericArithmetic.DOUBLE)
            QueryBoundaries.WIDE_DECIMAL ->
                plainAggregates(RoundingContract.WIDE_DECIMAL_EXACT, NumericArithmetic.DOUBLE)
            QueryBoundaries.SUM_BEYOND_DOUBLE ->
                plainAggregates(BEYOND_DOUBLE_EXACT, NumericArithmetic.DECIMAL128)
            QueryBoundaries.DERIVED_BEYOND_DOUBLE -> derivedBeyondDouble()
            QueryBoundaries.WINDOW_SHARE_OVERFLOW -> windowShareOverflow(key)
            QueryBoundaries.PERCENTILE_RANK -> percentileRank()
            QueryBoundaries.NULL_COUNT, QueryBoundaries.NULL_PRESENCE_ONLY_FIELD ->
                nullParity(scoped = { AndFilter(listOf(records, it)) }, count = count)
            else -> error("Boundary [$boundary] has no check over records.")
        }
    }

    /** The summary of no record: those [nothing] selects, expanded by [elements] when the field is in one. */
    suspend fun emptySummary(nothing: FilterExpression, elements: List<AggregationElement> = emptyList()) {
        val metrics = everyMetric()
        val row = aggregate(AggregationQuery(nothing, elements = elements, metrics = metrics)).single()
        assertNoValue(row, metrics)
    }

    private suspend fun allNullGroup() {
        val (counts, values) = everyMetric().partition { it is AggregationMetric.Count }
        val held = AggregationMetric.Count("held", IsNotNullFilter(field))
        val row = grouped(counts + values + held).single()
        counts.forEach { count ->
            row.path(count.alias).longValue().assert().describedAs("${boundary.id}: $row")
                .isEqualTo(boundary.values.size.toLong())
        }
        assertNoValue(row, values + held)
    }

    private suspend fun filteredEmpty() {
        val metrics = everyMetric(EqualFilter(group, "none"))
        assertNoValue(grouped(metrics).single(), metrics)
    }

    /**
     * The sum, average, least and greatest of the field are [exact], or rounded in the arithmetic the schema declares:
     * [separates] is the one whose answer over these values is another than the exact one ([RoundingContract]).
     */
    private suspend fun plainAggregates(exact: Map<AggregationFunction, BigDecimal>, separates: NumericArithmetic) {
        val metrics = RoundingContract.PLAIN_FUNCTIONS.map {
            AggregationMetric.Numeric(it, AggregationExpression.Field(field), it.name.lowercase())
        }
        val row = aggregate(AggregationQuery(records, metrics = metrics)).single()
        RoundingContract.assertRounding(schema, field, row, exact, setOf(separates))
    }

    /** No value where the storage omits a computed overflow, and else the refusal that names it, no other failure. */
    private suspend fun derivedBeyondDouble() {
        val total = DerivedExpression.MetricRef(TOTAL)
        val derived = listOf(
            AggregationMetric.Derived("copy", total),
            // An infinity in a double's place would answer 0 here.
            AggregationMetric.Derived("inverse", divided(DerivedExpression.Constant(1.0), total)),
        )
        val sum = AggregationMetric.Numeric(AggregationFunction.SUM, AggregationExpression.Field(field), TOTAL)
        val query = AggregationQuery(records, metrics = listOf(sum) + derived)
        if (schema.storage.omitsComputedOverflow) {
            val row = aggregate(query).single()
            assertNoValue(row, derived)
            // Nor has an empty summary any: the sum they read is there, to the 34 digits a declared rounding keeps.
            val rounded = schema.field(field)?.rounding.orEmpty().containsKey(AggregationFunction.SUM)
            val digits = if (rounded) MathContext.DECIMAL128 else MathContext.UNLIMITED
            row.path(TOTAL).isNumber.assert().describedAs("${boundary.id}: $row").isTrue()
            row.path(TOTAL).decimalValue().round(digits).assert().describedAs("${boundary.id}: $row")
                .isEqualByComparingTo(boundary.numbers.reduce(BigDecimal::add).round(digits))
        } else {
            val refused = catchQueryError { aggregate(query) }
            (refused as? QueryError)?.errorCode.assert().describedAs("${boundary.id}: $refused")
                .isEqualTo(QueryErrors.OUT_OF_RANGE)
        }
    }

    /** [key] tells the records apart, so each is a group of its own. */
    private suspend fun windowShareOverflow(key: QueryField<*>) {
        val sum = AggregationMetric.Numeric(AggregationFunction.SUM, AggregationExpression.Field(field), "amount")
        val total = DerivedExpression.Total("amount")
        fun query(window: DerivedExpression, alias: String) = AggregationQuery(
            records,
            groupBy = listOf(AggregationGroup.Terms(key, "key")),
            metrics = listOf(sum, AggregationMetric.Derived(alias, window)),
        )
        val shares = aggregate(query(divided(DerivedExpression.MetricRef("amount"), total), "share"))
        shares.assert().describedAs(boundary.id).hasSize(boundary.values.size)
        shares.forEach { row ->
            row.path("share").isNull.assert().describedAs("${boundary.id}: $row").isTrue()
        }
        val failure = catchQueryError { aggregate(query(total, TOTAL)) }
        failure.refusesTotal().assert()
            .describedAs("${boundary.id}: a total beyond a double's range is refused as one: $failure")
            .isTrue()
    }

    /** Whether this is the refusal of the metric [TOTAL], by its range or by its name, and no unrelated failure. */
    private fun Throwable?.refusesTotal(): Boolean = this is QueryError && when (errorCode) {
        QueryErrors.OUT_OF_RANGE -> true
        QueryErrors.FAILED -> (this as QueryError).message.let { "[$TOTAL]" in it && "finite" in it }
        else -> false
    }

    private suspend fun percentileRank() {
        assumeSupported(schema.storage.aggregation.percentile, "storage.aggregation.percentile", "percentiles")
        val row = aggregate(
            AggregationQuery(
                records,
                metrics = RANKS.map { rank ->
                    AggregationMetric.Percentile(AggregationExpression.Field(field), rank.toDouble(), "p$rank")
                },
            ),
        ).single()
        RANKS.forEach { rank ->
            RoundingContract.assertPercentile(
                schema,
                row.path("p$rank").decimalValue(),
                BigDecimal(rank),
                (rank - RANK_TOLERANCE)..(rank + RANK_TOLERANCE),
            )
        }
    }

    /**
     * Each form of equality with `null` of the field, as [scoped] places it in a query, matches the records without a
     * value and [undeclared] more, whose event does not declare the field; each form of inequality matches the rest.
     */
    suspend fun nullParity(
        undeclared: Int = 0,
        scoped: (FilterExpression) -> FilterExpression = { it },
        count: suspend (FilterExpression) -> Long,
    ) {
        val absent = boundary.withoutValue + undeclared
        val present = boundary.values.size - boundary.withoutValue
        listOf(
            Triple("IS_NULL", IsNullFilter(field), absent),
            Triple("EQ null", EqualFilter(field, null), absent),
            Triple("EQ a JSON null", EqualFilter.of(field, NullNode.instance), absent),
            Triple("IS_NOT_NULL", IsNotNullFilter(field), present),
            Triple("NE null", NotEqualFilter(field, null), present),
            Triple("NE a JSON null", NotEqualFilter.of(field, NullNode.instance), present),
        ).forEach { (name, filter, matches) ->
            count(scoped(filter)).assert().describedAs("${boundary.id}: $name").isEqualTo(matches.toLong())
        }
    }

    private suspend fun grouped(metrics: List<AggregationMetric>): List<ObjectNode> = aggregate(
        AggregationQuery(records, groupBy = listOf(AggregationGroup.Terms(group, "group")), metrics = metrics),
    )

    /** One metric of each kind over the field that the storage computes, each of the records its [filter] lets through. */
    private fun everyMetric(filter: FilterExpression = MatchAllFilter): List<AggregationMetric> = buildList {
        val value = AggregationExpression.Field(field)
        val support = schema.storage.aggregation
        add(AggregationMetric.Count("count", filter))
        if (support.distinctCount != SupportMode.NONE) add(AggregationMetric.DistinctCount(value, "distinct", filter))
        AggregationFunction.entries.forEach { function ->
            add(AggregationMetric.Numeric(function, value, function.name.lowercase(), filter))
        }
        if (support.percentile != SupportMode.NONE) {
            add(AggregationMetric.Percentile(value, MEDIAN, "percentile", filter))
        }
    }

    private fun divided(left: DerivedExpression, right: DerivedExpression) =
        DerivedExpression.Binary(AggregationExpressionOperator.DIVIDE, left, right)

    /** [row] answers each of [metrics] as over no value: a count 0, any other metric `null`. */
    private fun assertNoValue(row: JsonNode, metrics: List<AggregationMetric>) = metrics.forEach { metric ->
        val answered = row.path(metric.alias)
        val label = "${boundary.id}: ${metric.alias} of $row"
        if (metric is AggregationMetric.Count || metric is AggregationMetric.DistinctCount) {
            answered.isIntegralNumber.assert().describedAs(label).isTrue()
            answered.longValue().assert().describedAs(label).isEqualTo(0L)
        } else {
            answered.isNull.assert().describedAs(label).isTrue()
        }
    }

    private companion object {
        const val TOTAL = "total"
        const val MEDIAN = 50.0

        /** Percentiles whose rank among 100 values a double computes one too high: 0.07 × 100 and 0.55 × 100. */
        val RANKS = listOf(7, 55)

        /** How far an estimate may be off, on a backend that declares its percentiles approximate. */
        const val RANK_TOLERANCE = 2.0

        /** What [QueryBoundaries.SUM_BEYOND_DOUBLE] answers exactly. */
        val BEYOND_DOUBLE_EXACT: Map<AggregationFunction, BigDecimal> = mapOf(
            AggregationFunction.SUM to BigDecimal("1e400").add(BigDecimal("10.5")),
            AggregationFunction.AVG to BigDecimal("5e399").add(BigDecimal("5.25")),
            AggregationFunction.MIN to BigDecimal("10.5"),
            AggregationFunction.MAX to BigDecimal("1e400"),
        )
    }
}
