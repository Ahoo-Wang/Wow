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

import me.ahoo.wow.api.query.AggregationDatePart
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationGroupScope
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.aggregation.DateBuckets
import me.ahoo.wow.query.aggregation.outputReadings
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.computedOrNull
import me.ahoo.wow.query.backend.exactSum
import me.ahoo.wow.query.backend.meanOf
import me.ahoo.wow.query.backend.orderOf
import me.ahoo.wow.query.backend.sortOrderOf
import me.ahoo.wow.query.backend.valueKey
import me.ahoo.wow.query.error.QueryExecutionException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * Runs an admitted aggregation over records in memory: the elements expanded, the groups keyed, the metrics computed
 * per group, the groups ordered by the query's effective sort and the window applied. HAVING, top-N by a metric, dense
 * fill and windows are declared RESIDUAL by the in-memory storage, so the core computes them and they never arrive
 * here.
 */
internal class InMemoryAggregation(
    private val admitted: AdmittedQuery<AggregationQuery>,
    access: RowAccess? = null,
) {
    private val query = admitted.query
    private val filters = InMemoryFilters(admitted, access)
    private val buckets = HashMap<AggregationGroup.DateHistogram, DateBuckets>()

    /** The tie key's fields, each with how it reads, so members tie-break as a list orders the same records. */
    private val tieKey = admitted.aggregationTieKey.map { it to admitted.tieTemporal(it) }

    /** How each output column reads, so a date group or metric is its instant when keyed or sorted. */
    private val readings = admitted.outputReadings()
    private val keyReadings = query.groupBy.map { readings[it.alias] }

    fun run(records: List<ObjectNode>, window: GroupWindow, filter: FilterExpression): List<ObjectNode> {
        val scopes = records.map(::RecordScope).filter { filters.matches(filter, it) }.flatMap(::expand)
        // Each group under the exact values of its keys, so `1` and `1L` are one group, as are two texts of one instant
        // for a date; it shows its first record's keys. Rows lacking a required date-group instant drop before reading
        // any sibling group keys or metrics, matching SQL's inner `IS NOT NULL` filter (#10747).
        val dateGroups = query.groupBy.filter { it is AggregationGroup.DateHistogram || it is AggregationGroup.DatePart }
        val groups = LinkedHashMap<List<Any?>, Pair<List<JsonNode?>, MutableList<RecordScope>>>()
        scopes.forEach { scope ->
            if (dateGroups.any { key(it, scope) == UNGROUPED }) return@forEach
            // A record joins the group of each combination of its keys: a terms field gives one key per value.
            val combinations = query.groupBy.fold(listOf(emptyList<JsonNode?>())) { prefixes, group ->
                val keys = keys(group, scope)
                prefixes.flatMap { prefix -> keys.map { prefix + it } }
            }
            combinations.filterNot { keys -> keys.any { it == UNGROUPED } }.forEach { keys ->
                val key = keys.mapIndexed { index, value -> value.valueKey(keyReadings[index]) }
                groups.getOrPut(key) { keys to mutableListOf() }.second.add(scope)
            }
        }
        // Without groups and without a match there is no row: the core emits the empty summary, as with MongoDB.
        if (groups.isEmpty()) return emptyList()
        val rows = groups.values.map { (keys, members) -> row(keys, members) }
        val sorted = rows.sortedWith(comparator(query.effectiveSort()))
        return when (window) {
            GroupWindow.All -> sorted
            is GroupWindow.First -> sorted.take(window.limit)
        }
    }

    /** The scopes [scope] expands to: one per innermost element that passes every element filter. */
    private fun expand(scope: RecordScope): List<RecordScope> = query.elements.fold(listOf(scope)) { current, element ->
        val container = admitted.field(element.path)
        current.flatMap { outer ->
            outer.values(container).flattened().filter { it.isObject }
                .map { outer.enter(container.physicalField, it) }
                .filter { filters.matches(element.filter, it) }
        }
    }

    private fun groupScope(group: AggregationGroup, scope: RecordScope): RecordScope =
        if (group.scope == AggregationGroupScope.ROOT) RecordScope(scope.record) else scope

    /**
     * The keys of [group] for [scope]: a terms field's distinct values, each a group the scope joins, or the `null`
     * group (or the missing key) without one; one key for every other group, [UNGROUPED] when the scope has none.
     */
    private fun keys(group: AggregationGroup, scope: RecordScope): List<JsonNode?> {
        if (group !is AggregationGroup.Terms || group.expression != null) return listOf(key(group, scope))
        val raw = groupScope(group, scope).values(admitted.field(checkNotNull(group.field))).flattened()
            .filterNot { it.isNull }
        if (raw.any(JsonNode::isNonFiniteNumber)) {
            throw QueryExecutionException(groupNonFiniteMessage(group.alias))
        }
        val values = raw.distinctBy { it.valueKey(readings[group.alias]) }
        return values.ifEmpty { listOf(group.missingKey?.let(nodes::stringNode) ?: nodes.nullNode()) }
    }

    /** The key of [group] for [scope]; [UNGROUPED] when the scope has no key, so it joins no group. */
    @Suppress("CyclomaticComplexMethod") // One exhaustive table: a branch per kind of group.
    private fun key(group: AggregationGroup, scope: RecordScope): JsonNode? {
        val at = groupScope(group, scope)
        val groupNonFinite: (String) -> String = { groupNonFiniteMessage(group.alias) }
        return when (group) {
            is AggregationGroup.Terms ->
                filters.expression(checkNotNull(group.expression), at, groupNonFinite)
                    ?.let { nodes.numberNode(it.canonicalZero()) }
                    ?: nodes.nullNode()
            is AggregationGroup.Histogram -> {
                // The group reads its expression or its field, whichever it names; either may hold no value. A plain
                // field is bucketed in its stored decimals, as PostgreSQL's `numeric`, MongoDB's `Decimal128` and a
                // ClickHouse `Decimal` bucket it (#7586): 10.50 at 0.07 is 10.50, not 10.43; a computed value in
                // doubles, as every store computes it. Stored non-finite floats are refused, while finite values whose
                // bucket computation overflows still collapse to null (#9312, #10747).
                val expression = group.expression
                if (expression != null) {
                    filters.expression(expression, at, groupNonFinite)
                        ?.let { (floor(it / group.interval) * group.interval).takeIf(Double::isFinite) }
                        ?.let { nodes.numberNode(it.canonicalZero()) } ?: nodes.nullNode()
                } else {
                    val value = at.values(admitted.field(checkNotNull(group.field))).singleOrNull()
                    if (value != null && value.hasNonFiniteNumber()) {
                        throw QueryExecutionException(groupNonFiniteMessage(group.alias))
                    }
                    value?.finiteDecimalOrNull()
                        ?.let { nodes.numberNode(decimalBucket(it, group.interval)) } ?: nodes.nullNode()
                }
            }
            is AggregationGroup.DateHistogram -> filters.instant(group.field, at)
                ?.let { nodes.numberNode(bucket(it, group)) } ?: UNGROUPED
            is AggregationGroup.DatePart -> filters.instant(group.field, at)
                ?.let { nodes.numberNode(part(it, group.part, ZoneId.of(group.effectiveTimeZone()))) } ?: UNGROUPED
        }
    }

    /** The bucket of [epochMillis] in [group], by the one rule every backend's buckets follow ([DateBuckets]). */
    private fun bucket(epochMillis: Long, group: AggregationGroup.DateHistogram): Long =
        buckets.getOrPut(group) { DateBuckets(group.unit, ZoneId.of(group.effectiveTimeZone())) }.keyOf(epochMillis)

    private fun part(epochMillis: Long, part: AggregationDatePart, zone: ZoneId): Int {
        val time = Instant.ofEpochMilli(epochMillis).atZone(zone)
        return when (part) {
            AggregationDatePart.DAY_OF_WEEK -> time.dayOfWeek.value
            AggregationDatePart.DAY_OF_MONTH -> time.dayOfMonth
            AggregationDatePart.HOUR_OF_DAY -> time.hour
            AggregationDatePart.MONTH_OF_YEAR -> time.monthValue
        }
    }

    /** One group's row: its keys under their aliases, then each metric in declaration order. */
    private fun row(keys: List<JsonNode?>, members: List<RecordScope>): ObjectNode {
        val row = nodes.objectNode()
        query.groupBy.forEachIndexed { index, group -> row.set(group.alias, keys[index] ?: nodes.nullNode()) }
        val values = LinkedHashMap<String, Double?>()
        query.metrics.forEach { metric ->
            val metricNonFinite: (String) -> String = { metricNonFiniteMessage(metric.alias) }
            val selected = if (metric.filter === MatchAllFilter) {
                members
            } else {
                members.filter { filters.matches(metric.filter, it, metricNonFinite) }
            }
            val value = metric(metric, selected, values)
            row.set(metric.alias, value)
            // The row keeps the exact value; a derived metric reads its double, and nothing beyond a double's range.
            values[metric.alias] = value.computedOrNull()
        }
        return row
    }

    @Suppress("CyclomaticComplexMethod")
    private fun metric(metric: AggregationMetric, members: List<RecordScope>, values: Map<String, Double?>): JsonNode {
        val metricNonFinite: (String) -> String = { metricNonFiniteMessage(metric.alias) }
        return when (metric) {
            is AggregationMetric.Count -> nodes.numberNode(members.size.toLong())
            is AggregationMetric.Numeric -> exact(metric, members) ?: numeric(
                metric.alias,
                metric.function,
                members.mapNotNull { filters.expression(metric.expression, it, metricNonFinite) },
            )
            is AggregationMetric.AnyValue -> any(metric, members)
            is AggregationMetric.DistinctCount -> nodes.numberNode(distinct(metric, members).toLong())
            is AggregationMetric.Percentile -> {
                val sorted = members.mapNotNull { filters.expression(metric.expression, it, metricNonFinite) }.sorted()
                if (sorted.isEmpty()) {
                    nodes.nullNode()
                } else {
                    nodes.numberNode(sorted[nearestRank(metric.percentile, sorted.size) - 1])
                }
            }
            is AggregationMetric.Derived -> derived(metric.expression, values)?.let(nodes::numberNode) ?: nodes.nullNode()
            is AggregationMetric.Edge -> edge(metric, members)
        }
    }

    private fun distinct(metric: AggregationMetric.DistinctCount, members: List<RecordScope>): Int {
        val expression = metric.expression
        if (expression !is me.ahoo.wow.api.query.AggregationExpression.Field) {
            val metricNonFinite: (String) -> String = { metricNonFiniteMessage(metric.alias) }
            return members.mapNotNull { filters.expression(expression, it, metricNonFinite)?.canonicalZero() }
                .distinct().size
        }
        val field = admitted.field(expression.field)
        val raw = members.flatMap { it.values(field).flattened() }.filterNot { it.isNull }
        if (raw.any(JsonNode::isNonFiniteNumber)) {
            throw QueryExecutionException(metricNonFiniteMessage(metric.alias))
        }
        return raw.distinctBy { it.valueKey(field.temporal) }.size
    }

    /**
     * The SUM, AVG, MIN or MAX of a plain field, in its stored decimals, as PostgreSQL's `numeric` computes it:
     * 0.1 + 0.2 is 0.3. An average keeps full integer precision and divides with at least 34 fractional digits
     * (matching PostgreSQL's `exactAverage` widening instead of capping total significant digits at 34). Null for any
     * other metric, which [numeric] computes in doubles, as a computed value is.
     */
    private fun exact(metric: AggregationMetric.Numeric, members: List<RecordScope>): JsonNode? {
        val expression = metric.expression
        if (expression !is AggregationExpression.Field || metric.function !in EXACT) return null
        val field = admitted.field(expression.field)
        val values = members.mapNotNull { scope ->
            val value = scope.values(field).singleOrNull() ?: return@mapNotNull null
            if (value.hasNonFiniteNumber()) {
                throw QueryExecutionException(metricNonFiniteMessage(metric.alias))
            }
            value.decimalOrNull()
        }
        if (values.isEmpty()) return nodes.nullNode()
        val result = when (metric.function) {
            AggregationFunction.SUM -> values.reduce(BigDecimal::add)
            AggregationFunction.AVG -> exactAverage(values.reduce(BigDecimal::add), values.size)
            AggregationFunction.MIN -> values.minWith(Comparator.naturalOrder())
            else -> values.maxWith(Comparator.naturalOrder())
        }
        return nodes.numberNode(result)
    }

    private fun exactAverage(sum: BigDecimal, count: Int): BigDecimal {
        val scale = maxOf(sum.scale(), 0) + EXACT_AVERAGE_FRACTIONAL_DIGITS
        val quotient = sum.divide(BigDecimal.valueOf(count.toLong()), scale, RoundingMode.HALF_EVEN)
            .stripTrailingZeros()
        return when {
            quotient.compareTo(BigDecimal.ZERO) == 0 -> BigDecimal.ZERO
            quotient.scale() < 0 -> quotient.setScale(0)
            else -> quotient
        }
    }

    private fun numeric(alias: String, function: AggregationFunction, values: List<Double>): JsonNode {
        if (values.isEmpty()) return nodes.nullNode()
        val result = when (function) {
            AggregationFunction.SUM -> total(values)
            AggregationFunction.AVG -> mean(values)
            AggregationFunction.MIN -> values.min()
            AggregationFunction.MAX -> values.max()
            AggregationFunction.VARIANCE -> spread(values, mean(values), stddev = false)
            AggregationFunction.STDDEV -> spread(values, mean(values), stddev = true)
        }
        if (!result.isFinite()) throw QueryExecutionException(metricNonFiniteMessage(alias))
        return nodes.numberNode(result)
    }

    /** The sum of [values], the same in any order ([exactSum]); an infinity when it is beyond a double's range. */
    private fun total(values: List<Double>): Double = exactSum(values).toDouble()

    /** The mean of [values], the same in any order, and finite though their sum may not be. */
    private fun mean(values: List<Double>): Double = exactSum(values).meanOf(values.size)

    /**
     * Population standard deviation (when [stddev] is true) or variance of [values] around [mean]. Scaling deviations by
     * their largest magnitude prevents intermediate squaring overflow on wide ranges (for example `[1e200, -1e200]` has
     * finite standard deviation `1e200` and `[1e154, -1e154]` has finite variance `1e308`); when `x - mean` itself
     * leaves the double range, halving before subtracting keeps the deviations finite. The squares are summed exactly,
     * so neither depends on the order of [values], and the variance is scaled back before it is rounded.
     */
    private fun spread(values: List<Double>, mean: Double, stddev: Boolean): Double {
        val maxAbs = values.maxOf { abs(it - mean) }
        if (maxAbs == 0.0) return 0.0
        if (maxAbs.isFinite()) {
            val squares = squares(values) { (it - mean) / maxAbs }
            if (stddev) return maxAbs * sqrt(squares.meanOf(values.size))
            return BigDecimal(maxAbs).pow(2).multiply(squares).meanOf(values.size)
        }
        val halfMean = mean / 2.0
        val maxHalf = values.maxOf { abs(it / 2.0 - halfMean) }
        val scaled = squares(values) { (it / 2.0 - halfMean) / maxHalf }.meanOf(values.size)
        val fullStddev = (maxHalf * sqrt(scaled)) * 2.0
        return if (stddev) fullStddev else fullStddev * fullStddev
    }

    /** The exact sum of the squares of each [deviation] of [values], the same in any order ([exactSum]). */
    private fun squares(values: List<Double>, deviation: (Double) -> Double): BigDecimal =
        exactSum(values.map(deviation).map { it * it })

    private fun derived(expression: DerivedExpression, values: Map<String, Double?>): Double? = when (expression) {
        is DerivedExpression.MetricRef -> values[expression.metric]
        is DerivedExpression.Constant -> expression.value
        is DerivedExpression.Binary -> {
            val left = derived(expression.left, values)
            val right = derived(expression.right, values)
            if (left == null || right == null) {
                null
            } else {
                when (expression.operator) {
                    AggregationExpressionOperator.ADD -> left + right
                    AggregationExpressionOperator.SUBTRACT -> left - right
                    AggregationExpressionOperator.MULTIPLY -> left * right
                    AggregationExpressionOperator.DIVIDE -> if (right == 0.0) null else left / right
                }?.takeIf { it.isFinite() }
            }
        }
        is DerivedExpression.Window -> throw QueryExecutionException("Windows are computed by the core.")
    }

    /**
     * ANY: the value of the first member by the tie key ([AdmittedQuery.aggregationTieKey]) among those that hold one,
     * a FIRST by the record's key (#7899). Members of one record (its elements) keep their order.
     */
    private fun any(metric: AggregationMetric.AnyValue, members: List<RecordScope>): JsonNode {
        val field = admitted.field(metric.field)
        val candidates = members.mapNotNull { scope ->
            scope.values(field).firstOrNull()?.takeUnless(JsonNode::isNull)?.also { value ->
                if (value.isNonFiniteNumber()) throw QueryExecutionException(metricNonFiniteMessage(metric.alias))
            }?.let { scope to it }
        }
        return candidates.minWithOrNull { left, right -> tieOrder(left.first, right.first) }?.second ?: nodes.nullNode()
    }

    /**
     * FIRST / LAST: the value on the member with the least / greatest order value, among the members that hold both a
     * value and an order value. Members tied on it are ordered by the tie key ([AdmittedQuery.aggregationTieKey]),
     * ascending for FIRST and descending for LAST (#7933). Members tied on the key too, the elements of one record or
     * the records of a model without one, answer the first of them for either, as PostgreSQL's and MongoDB's sorts
     * keep them on small inputs; no store promises that order. Elasticsearch inside `elements` orders no tie by the
     * key (#8007).
     */
    private fun edge(metric: AggregationMetric.Edge, members: List<RecordScope>): JsonNode {
        val field = admitted.field(metric.field)
        val orderBy = admitted.field(checkNotNull(metric.orderBy) { "Admission names every FIRST / LAST orderBy." })
        val candidates = members.mapNotNull { scope ->
            val position = scope.values(orderBy).singleOrNull()?.takeUnless(JsonNode::isNull)
            val value = scope.values(field).singleOrNull()?.takeUnless(JsonNode::isNull)
            if (position == null || value == null) {
                null
            } else {
                if (position.isNonFiniteNumber() || value.isNonFiniteNumber()) {
                    throw QueryExecutionException(metricNonFiniteMessage(metric.alias))
                }
                Triple(scope, position, value)
            }
        }
        val order = Comparator<Triple<RecordScope, JsonNode, JsonNode>> { left, right ->
            orderOf(left.second, right.second, orderBy.temporal).takeIf { it != 0 } ?: tieOrder(left.first, right.first)
        }
        val chosen = if (metric is AggregationMetric.First) {
            candidates.minWithOrNull(order)
        } else {
            candidates.maxWithOrNull(order)
        }
        return chosen?.third ?: nodes.nullNode()
    }

    /** The order of two members' records by the tie key, a date of it by its instant; 0 for two members of one record. */
    private fun tieOrder(
        left: RecordScope,
        right: RecordScope,
    ): Int = tieKey.firstNotNullOfOrNull { (field, temporal) ->
        orderOf(left.record.valuesAt(field).firstOrNull(), right.record.valuesAt(field).firstOrNull(), temporal)
            .takeIf { it != 0 }
    } ?: 0

    private fun comparator(sort: List<Sort>): Comparator<ObjectNode> = Comparator { left, right ->
        sort.firstNotNullOfOrNull { order ->
            val path = order.field.path
            sortOrderOf(left.get(path), right.get(path), order.direction == Sort.Direction.ASC, readings[path])
                .takeIf { it != 0 }
        } ?: 0
    }

    private companion object {
        val HUNDRED: BigDecimal = BigDecimal.valueOf(100)
        const val EXACT_AVERAGE_FRACTIONAL_DIGITS = 34

        /** The metrics of a plain field computed in its stored decimals ([exact]). */
        val EXACT = setOf(
            AggregationFunction.SUM,
            AggregationFunction.AVG,
            AggregationFunction.MIN,
            AggregationFunction.MAX,
        )

        /** The key of a scope that joins no group: a date group of a record without the instant. */
        val UNGROUPED: JsonNode = nodes.missingNode()

        fun metricNonFiniteMessage(alias: String): String = "Aggregation metric [$alias] must be finite."

        fun groupNonFiniteMessage(alias: String): String = "Aggregation group [$alias] must be finite."

        /**
         * The nearest rank of [percentile] among [size] values, from 1: the least value with at least the percentile of
         * the values at or below it. In decimals, since `7.0 / 100.0 * 100` is past 7 in doubles and would answer the
         * 8th of 100 values.
         */
        fun nearestRank(percentile: Double, size: Int): Int = BigDecimal.valueOf(percentile)
            .multiply(BigDecimal.valueOf(size.toLong()))
            .divide(HUNDRED, 0, RoundingMode.CEILING)
            .toInt()
            .coerceIn(1, size)

        /**
         * The bucket of [value] at [interval], exactly: the greatest multiple of the interval's decimal (its shortest
         * text, as PostgreSQL binds it) at or below the value.
         */
        fun decimalBucket(value: BigDecimal, interval: Double): BigDecimal {
            val step = BigDecimal.valueOf(interval)
            return value.divide(step, 0, RoundingMode.FLOOR).multiply(step)
        }
    }
}

private fun Double.canonicalZero(): Double = if (this == 0.0) 0.0 else this
