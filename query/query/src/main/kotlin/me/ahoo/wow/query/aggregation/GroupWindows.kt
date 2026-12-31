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

package me.ahoo.wow.query.aggregation

import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.RunningFunction
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.backend.computedOrNull
import me.ahoo.wow.query.backend.exactSum
import me.ahoo.wow.query.backend.meanOf
import me.ahoo.wow.query.backend.nearestDouble
import me.ahoo.wow.query.backend.sortOrderOf
import me.ahoo.wow.query.backend.valueKey
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal

/*
 * The residual window operator: the core computes the derived metrics that read a
 * window over every group the storage returned, before HAVING, sort and limit.
 */

/** The windows of this expression, in tree order. */
internal fun DerivedExpression.windows(): List<DerivedExpression.Window> = when (this) {
    is DerivedExpression.Window -> listOf(this)
    is DerivedExpression.Binary -> left.windows() + right.windows()
    is DerivedExpression.MetricRef, is DerivedExpression.Constant -> emptyList()
}

/** The windows of every derived metric of this query. */
internal val AggregationQuery.windows: List<DerivedExpression.Window>
    get() = metrics.filterIsInstance<AggregationMetric.Derived>().flatMap { it.expression.windows() }

/**
 * The derived metrics of [query] that read a window, directly or through an earlier derived metric that does: the
 * core computes them, so the storage never sees them.
 */
internal fun windowedMetrics(query: AggregationQuery): Set<String> {
    val windowed = linkedSetOf<String>()
    query.metrics.filterIsInstance<AggregationMetric.Derived>().forEach { metric ->
        if (metric.expression.readsWindow(windowed)) windowed += metric.alias
    }
    return windowed
}

private fun DerivedExpression.readsWindow(windowed: Set<String>): Boolean = when (this) {
    is DerivedExpression.Window -> true
    is DerivedExpression.MetricRef -> metric in windowed
    is DerivedExpression.Constant -> false
    is DerivedExpression.Binary -> left.readsWindow(windowed) || right.readsWindow(windowed)
}

/**
 * Computes the [windowed] derived metrics of [query] over the complete [rows][apply], in declaration order, and
 * writes each row's metrics back in declaration order. A group key partitions, pairs and orders by its value read as
 * [readings] says ([valueKey], [sortOrderOf]): `1` and `1.0` are one key, and a date is its instant.
 */
internal class GroupWindows(
    private val query: AggregationQuery,
    private val windowed: Set<String>,
    /** How each output column reads, by its alias ([outputReadings]); a column absent is read as it is. */
    private val readings: Map<String, Temporal>,
) {
    private val groupAliases = query.groupBy.map(AggregationGroup::alias)
    private val metricAliases = query.metrics.map(AggregationMetric::alias)

    /** The distinct steps of the PREVIOUS windows: [apply] needs each one's earlier groups. */
    val previousSteps: List<PreviousStep> = PreviousStep.of(query)

    /** Computes the windows over [rows]; [earlier] holds the groups each of [previousSteps] reads. */
    fun apply(rows: List<ObjectNode>, earlier: Map<PreviousStep, List<ObjectNode>> = emptyMap()): List<ObjectNode> {
        query.metrics.forEach { metric ->
            if (metric is AggregationMetric.Derived && metric.alias in windowed) {
                val values = metric.expression.windows().distinct().associateWith { window(it, rows, earlier) }
                rows.forEachIndexed { index, row ->
                    val value = metric.expression.evaluate(row) { values.getValue(it)[index] }
                    if (value == null) row.putNull(metric.alias) else row.put(metric.alias, value)
                }
            }
        }
        return rows.map(::ordered)
    }

    /** [row] with its groups first and its metrics in declaration order, as the storage would have written it. */
    private fun ordered(row: ObjectNode): ObjectNode {
        val ordered = WowJson.mapper.createObjectNode()
        row.properties().forEach { (name, value) -> if (name !in metricAliases) ordered.set(name, value) }
        metricAliases.forEach { alias -> row.get(alias)?.let { ordered.set(alias, it) } }
        return ordered
    }

    private fun window(
        window: DerivedExpression.Window,
        rows: List<ObjectNode>,
        earlier: Map<PreviousStep, List<ObjectNode>>,
    ): Array<Double?> = when (window) {
        is DerivedExpression.Total -> total(window, rows)
        is DerivedExpression.Running -> running(window, rows)
        is DerivedExpression.Rank -> rank(window, rows)
        is DerivedExpression.Previous -> previous(window, rows, earlier)
    }

    /** Each group's [DerivedExpression.Previous.metric] in the earlier group its step reaches, every other key equal. */
    private fun previous(
        window: DerivedExpression.Previous,
        rows: List<ObjectNode>,
        earlier: Map<PreviousStep, List<ObjectNode>>,
    ): Array<Double?> {
        val step = PreviousStep.of(query, window)
        val others = groupAliases.filter { it != window.along }
        fun key(row: ObjectNode, along: Long?): List<Any?> = others.map { row[it].valueKey(readings[it]) } + along
        val values = checkNotNull(earlier[step]) { "The earlier groups of [$step] were not read." }
            .associate { key(it, it.bucket(window.along)) to it.windowInput(window.metric) }
        return Array(rows.size) { index ->
            val row = rows[index]
            row.bucket(window.along)?.let { values[key(row, step.previousKey(it))] }
        }
    }

    private fun total(window: DerivedExpression.Total, rows: List<ObjectNode>): Array<Double?> {
        val result = arrayOfNulls<Double>(rows.size)
        partitions(rows, window.within).forEach { partition ->
            val total = partition.mapNotNull { rows[it].windowInput(window.metric) }.sumOrNull()
            partition.forEach { result[it] = total }
        }
        return result
    }

    private fun running(window: DerivedExpression.Running, rows: List<ObjectNode>): Array<Double?> {
        val result = arrayOfNulls<Double>(rows.size)
        val orderBy = window.order.field.path
        val tieBreak = groupAliases.filter { it != orderBy && it !in window.within }
        val comparator = Comparator<Int> { left, right ->
            sortOrderOf(
                rows[left][orderBy],
                rows[right][orderBy],
                window.order.direction == Sort.Direction.ASC,
                readings[orderBy],
            )
        }.thenComparator { left, right ->
            tieBreak.firstNotNullOfOrNull { alias ->
                sortOrderOf(rows[left][alias], rows[right][alias], ascending = true, readings[alias]).takeIf { it != 0 }
            } ?: 0
        }
        partitions(rows, window.within).forEach { partition ->
            val ordered = partition.sortedWith(comparator)
            val frame = window.frame
            if (frame == null || frame >= ordered.size) {
                var acc = RunningAccumulator.EMPTY
                ordered.forEach { index ->
                    acc += RunningAccumulator.of(rows[index].windowInput(window.metric))
                    result[index] = acc.value(window.function)
                }
            } else {
                val sliding = SlidingWindow(frame)
                ordered.forEach { index ->
                    result[index] = sliding.push(rows[index].windowInput(window.metric)).value(window.function)
                }
            }
        }
        return result
    }

    /**
     * Each group's place in its partition by [DerivedExpression.Rank.metric]. Values beyond a double's range are all one
     * infinity, so a partition that holds one has no ranks (NaN): two different values of it would share a place.
     */
    private fun rank(window: DerivedExpression.Rank, rows: List<ObjectNode>): Array<Double?> {
        val result = arrayOfNulls<Double>(rows.size)
        partitions(rows, window.within).forEach { partition ->
            val values = partition.map { rows[it].windowInput(window.metric)?.canonicalZero() }
            val distinct = values.filterNotNull().distinct()
            if (distinct.any { !it.isFinite() }) {
                partition.forEach { result[it] = Double.NaN }
                return@forEach
            }
            val ranked = if (window.direction == Sort.Direction.ASC) distinct.sorted() else distinct.sortedDescending()
            val ranks = ranked.withIndex().associate { (index, value) -> value to (index + 1).toDouble() }
            partition.forEachIndexed { position, index -> result[index] = values[position]?.let(ranks::getValue) }
        }
        return result
    }

    /** The row indexes of each partition: the rows that share their [within] keys. */
    private fun partitions(rows: List<ObjectNode>, within: List<String>): Collection<List<Int>> =
        rows.indices.groupBy { index -> within.map { rows[index][it].valueKey(readings[it]) } }.values
}

/** The sum of these values, the same in any order ([exactSum]); no finite number when one of them is none. */
private fun List<Double>.sumOrNull(): Double? {
    if (isEmpty()) return null
    val nonFinite = filterNot(Double::isFinite)
    return if (nonFinite.isEmpty()) exactSum(this).toDouble() else nonFinite.sum()
}

/**
 * Associative fold of non-null numeric values over a running window frame: the [count] of present values, the exact
 * [sum] of the finite ones, and the sum of the others, [nonFinite], when the frame holds any. So a frame answers alike
 * in any order. A [RunningFunction.SUM] beyond a double's range is no finite number, which fails the query; an average
 * is arithmetic over the window, so over a value beyond that range it is none, never the mean of the values left.
 */
private class RunningAccumulator(val count: Int, val sum: BigDecimal, val nonFinite: Double?) {
    fun value(function: RunningFunction): Double? = when {
        count == 0 -> null
        function == RunningFunction.SUM -> nonFinite ?: sum.toDouble()
        nonFinite != null -> null
        else -> sum.meanOf(count)
    }

    operator fun plus(other: RunningAccumulator): RunningAccumulator = when {
        count == 0 -> other
        other.count == 0 -> this
        else -> RunningAccumulator(
            count + other.count,
            sum.add(other.sum),
            listOfNotNull(nonFinite, other.nonFinite).sumOrNull(),
        )
    }

    companion object {
        val EMPTY = RunningAccumulator(0, BigDecimal.ZERO, null)

        fun of(value: Double?): RunningAccumulator = when {
            value == null -> EMPTY
            value.isFinite() -> RunningAccumulator(1, BigDecimal(value), null)
            else -> RunningAccumulator(1, BigDecimal.ZERO, value)
        }
    }
}

/**
 * Fixed-capacity sliding window backed by a two-stack monoid queue: each [push] runs in amortized O(1) time without
 * subtraction, avoiding floating-point cancellation drift and overflow poisoning when large values leave the frame.
 * Null values occupy a frame slot (evicting older slots) while contributing [RunningAccumulator.EMPTY].
 */
private class SlidingWindow(private val capacity: Int) {
    private val incoming = ArrayList<RunningAccumulator>(capacity)
    private val outgoing = ArrayList<RunningAccumulator>(capacity)
    private var incomingFold = RunningAccumulator.EMPTY

    fun push(value: Double?): RunningAccumulator {
        if (incoming.size + outgoing.size == capacity) {
            evict()
        }
        val item = RunningAccumulator.of(value)
        incoming.add(item)
        incomingFold += item
        val front = if (outgoing.isEmpty()) RunningAccumulator.EMPTY else outgoing[outgoing.lastIndex]
        return front + incomingFold
    }

    private fun evict() {
        if (outgoing.isEmpty()) {
            var suffix = RunningAccumulator.EMPTY
            for (index in incoming.lastIndex downTo 0) {
                suffix = incoming[index] + suffix
                outgoing.add(suffix)
            }
            incoming.clear()
            incomingFold = RunningAccumulator.EMPTY
        }
        outgoing.removeAt(outgoing.lastIndex)
    }
}

/** What an expression reads of [metric]: its double, and no value beyond a double's range, as of any computed value. */
private fun ObjectNode.number(metric: String): Double? = get(metric)?.computedOrNull()

/**
 * What a window reads of [metric]: its double, an infinity beyond a double's range. A window over such a group is then
 * no finite number either, so it fails the query, or is no value, as a running average is and as it is to the
 * arithmetic that reads it ([evaluate]); left out like a group without a value, it would make a total that is short of
 * that group.
 */
private fun ObjectNode.windowInput(metric: String): Double? = get(metric)?.takeIf(JsonNode::isNumber)?.nearestDouble()

private fun Double.canonicalZero(): Double = if (this == 0.0) 0.0 else this

/** The DATE_HISTOGRAM key of [alias] in this row, or `null` when it has none. */
private fun ObjectNode.bucket(alias: String): Long? = get(alias)?.takeIf(JsonNode::isIntegralNumber)?.longValue()

/**
 * This expression over [row], each window read from [window]: null propagates and a division by zero is `null`. So is
 * arithmetic that leaves a double's range or reads a window that did: a share of an overflowed total is no value, where
 * dividing by its infinity would answer 0.
 */
private fun DerivedExpression.evaluate(row: ObjectNode, window: (DerivedExpression.Window) -> Double?): Double? =
    when (this) {
        is DerivedExpression.MetricRef -> row.number(metric)
        is DerivedExpression.Constant -> value
        is DerivedExpression.Window -> window(this)
        is DerivedExpression.Binary -> {
            val leftValue = left.evaluate(row, window)?.takeIf(Double::isFinite)
            val rightValue = right.evaluate(row, window)?.takeIf(Double::isFinite)
            if (leftValue == null || rightValue == null) {
                null
            } else {
                when (operator) {
                    AggregationExpressionOperator.ADD -> leftValue + rightValue
                    AggregationExpressionOperator.SUBTRACT -> leftValue - rightValue
                    AggregationExpressionOperator.MULTIPLY -> leftValue * rightValue
                    AggregationExpressionOperator.DIVIDE -> if (rightValue == 0.0) null else leftValue / rightValue
                }?.takeIf { it.isFinite() }
            }
        }
    }
