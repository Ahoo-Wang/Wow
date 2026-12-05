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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.backend.compareScalars
import me.ahoo.wow.query.backend.orderKey
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneId
import java.util.PriorityQueue

/*
 * Residual aggregation operators: shared pure functions the core applies after a backend that declares HAVING, top-N
 * or dense fill RESIDUAL. They work on the rows the backend emits, in its effective group order, so every backend
 * that delegates an operator gets the same result.
 */

/**
 * Evaluates HAVING against one produced row. Null fails: a missing or JSON-null metric makes every comparison false;
 * [HavingExpression.IsNull] captures exactly those rows.
 *
 * A metric is compared as its store computed it (#7590): a double in doubles, an integer or a decimal exactly, against
 * the operand's shortest decimal text, so a sum of 2^53 + 1 is past 2^53 and an exact average of 1/3 is not the double
 * 0.3333333333333333.
 */
internal fun ObjectNode.matchesHaving(having: HavingExpression): Boolean = when (having) {
    is HavingExpression.And -> having.operands.all { matchesHaving(it) }
    is HavingExpression.Or -> having.operands.any { matchesHaving(it) }
    is HavingExpression.IsNull -> isNullMetric(having.metric) != having.negated
    is HavingExpression.Condition -> metric(having.metric)
        ?.let { compare(it.orderTo(having.value), having.operator) } == true

    is HavingExpression.Between -> metric(having.metric)?.let { value ->
        compare(value.orderTo(having.lower), ComparisonOperator.GTE) &&
            compare(value.orderTo(having.upper), ComparisonOperator.LTE)
    } == true

    is HavingExpression.In -> metric(having.metric)
        ?.let { value -> having.values.any { compare(value.orderTo(it), ComparisonOperator.EQ) } } == true
}

private fun ObjectNode.isNullMetric(metric: String): Boolean {
    val value = get(metric)
    return value == null || value.isNull
}

private fun ObjectNode.metric(metric: String): JsonNode? = get(metric)?.takeUnless(JsonNode::isNull)

/**
 * The order of this metric and [operand]: in doubles for a double, else exactly against the operand's shortest decimal
 * text. Null where they have none: a NaN on either side.
 */
private fun JsonNode.orderTo(operand: Double): Int? = when {
    isFloatingPointNumber && !isBigDecimal -> asDouble().let { value ->
        if (value.isNaN() || operand.isNaN()) null else if (value == operand) 0 else value.compareTo(operand)
    }
    operand.isNaN() -> null
    // Every exact value is below +Infinity and above -Infinity.
    operand.isInfinite() -> if (operand > 0) -1 else 1
    else -> decimalValue().compareTo(BigDecimal.valueOf(operand))
}

/** Whether [order] satisfies [operator]; with no order (a NaN), only NE holds, as in doubles. */
private fun compare(order: Int?, operator: ComparisonOperator): Boolean = when (operator) {
    ComparisonOperator.EQ -> order == 0
    ComparisonOperator.NE -> order != 0
    ComparisonOperator.GT -> order != null && order > 0
    ComparisonOperator.GTE -> order != null && order >= 0
    ComparisonOperator.LT -> order != null && order < 0
    ComparisonOperator.LTE -> order != null && order <= 0
}

/** Fills the empty buckets of a sole dense group; fill rows carry each metric's empty value ([EmptyAggregationValues]). */
internal sealed interface DenseFill {
    fun fill(rows: Flow<ObjectNode>): Flow<ObjectNode>
}

private fun emptyRow(alias: String, key: Any, emptyMetrics: Map<String, Any?>): ObjectNode {
    val values = LinkedHashMap<String, Any?>(emptyMetrics.size + 1)
    values[alias] = key
    values.putAll(emptyMetrics)
    return WowJson.mapper.valueToTree(values)
}

/**
 * Fills the empty buckets of a sole dense date histogram between consecutive rows, in stream direction. Fill rows
 * are generated on demand, because one gap (two SECOND buckets a year apart) can span more buckets than the heap
 * holds.
 */
internal class DateHistogramFill(private val group: AggregationGroup.DateHistogram, metrics: List<AggregationMetric>) :
    DenseFill {
    private val buckets = DateBuckets(group.unit, ZoneId.of(group.effectiveTimeZone()))
    private val emptyMetrics = EmptyAggregationValues.values(metrics)

    override fun fill(rows: Flow<ObjectNode>): Flow<ObjectNode> = flow {
        var previous: Long? = null
        rows.collect { row ->
            val key = row.get(group.alias)?.takeIf(JsonNode::isIntegralNumber)?.longValue()
            val from = previous
            if (from != null && key != null) {
                // The gap is walked as it is emitted, bucket by bucket: it can hold more buckets than the heap.
                gap(from, key).forEach { emit(emptyRow(group.alias, it, emptyMetrics)) }
            }
            if (key != null) previous = key
            emit(row)
        }
    }

    /** The bucket keys strictly between the buckets [from] and [to], in stream direction. */
    private fun gap(from: Long, to: Long): Sequence<Long> {
        val step: (Instant) -> Instant = if (from < to) buckets::next else buckets::previous
        val inside: (Long) -> Boolean = if (from < to) { key -> key < to } else { key -> key > to }
        // A step that does not move would fill forever: it is a defect of the buckets, not an empty gap.
        val moved: (Instant) -> Instant = { at ->
            step(at).also { check(if (from < to) it > at else it < at) { "$buckets does not move past $at." } }
        }
        return generateSequence(moved(Instant.ofEpochMilli(from)), moved)
            .map { it.toEpochMilli() }
            .takeWhile(inside)
    }
}

/**
 * Completes a sole dense DATE_PART group to its whole fixed domain, in [direction] order: a key with no row gets a
 * fill row. The domain has at most 31 keys, so the rows are collected before they are merged.
 */
internal class DatePartFill(
    private val group: AggregationGroup.DatePart,
    private val direction: Sort.Direction,
    metrics: List<AggregationMetric>,
) : DenseFill {
    private val emptyMetrics = EmptyAggregationValues.values(metrics)

    override fun fill(rows: Flow<ObjectNode>): Flow<ObjectNode> = flow {
        val present = rows.toList()
        val byKey = present.associateBy { row -> row.get(group.alias)?.takeIf(JsonNode::isIntegralNumber)?.intValue() }
        val keys = if (direction == Sort.Direction.ASC) group.part.domain else group.part.domain.reversed()
        keys.forEach { key -> emit(byKey[key] ?: emptyRow(group.alias, key, emptyMetrics)) }
    }
}

/**
 * Keeps the first [limit] rows under [sort] while rows stream in, holding at most [limit] of them. Sort fields that
 * are [groupAliases] keep the order the backend emitted the groups in, since the storage's group order (dates,
 * keywords) is not necessarily the JSON order of the keys; metric fields compare by value, nulls first: a number
 * exactly, whatever its width, and a value [readings] reads as a date by its instant.
 */
internal class BoundedTopRows(
    sort: List<Sort>,
    private val limit: Int,
    private val groupAliases: List<String> = emptyList(),
    readings: Map<String, Temporal>,
) {
    private val groupIndexes = groupAliases.withIndex().associate { (index, alias) -> alias to index }
    private val currentGroupOrder = LongArray(groupAliases.size)
    private var previous: ObjectNode? = null
    private var sequence = 0L
    private val comparator = rankedRowComparator(sort, groupIndexes, readings)
    private val rows = PriorityQueue(comparator.reversed())

    fun add(row: ObjectNode) {
        previous?.let { previous ->
            val firstDifference = groupAliases.indexOfFirst { previous[it] != row[it] }
            if (firstDifference >= 0) {
                currentGroupOrder.fill(sequence, firstDifference)
            }
        }
        previous = row
        val rankedRow = RankedRow(row, currentGroupOrder.copyOf())
        sequence++
        if (rows.size < limit) {
            rows += rankedRow
        } else if (comparator.compare(rankedRow, rows.peek()) < 0) {
            rows.poll()
            rows += rankedRow
        }
    }

    fun result(): List<ObjectNode> = rows.sortedWith(comparator).map(RankedRow::row)
}

private class RankedRow(
    val row: ObjectNode,
    val groupOrder: LongArray,
)

private fun rankedRowComparator(
    sort: List<Sort>,
    groupIndexes: Map<String, Int>,
    readings: Map<String, Temporal>,
): Comparator<RankedRow> = Comparator { left, right ->
    sort.firstNotNullOfOrNull { field ->
        val path = field.field.path
        val comparison = groupIndexes[path]?.let { index ->
            left.groupOrder[index].compareTo(right.groupOrder[index])
        } ?: compareValues(left.row[path], right.row[path], readings[path])
            .let { if (field.direction == Sort.Direction.ASC) it else -it }
        comparison.takeIf { it != 0 }
    } ?: 0
}

/** Two metric values by value ([compareScalars] of their [orderKey]s), `null` first; values of two kinds fail. */
private fun compareValues(left: JsonNode?, right: JsonNode?, temporal: Temporal?): Int {
    val leftValue = left?.takeUnless(JsonNode::isNull)?.orderKey(temporal)
    val rightValue = right?.takeUnless(JsonNode::isNull)?.orderKey(temporal)
    return when {
        leftValue == null && rightValue == null -> 0
        leftValue == null -> -1
        rightValue == null -> 1
        else -> compareScalars(leftValue, rightValue) ?: incomparableValues(left, right)
    }
}

private fun incomparableValues(left: JsonNode?, right: JsonNode?): Nothing =
    error(
        "Aggregation sort values must have comparable types, " +
            "but were [${left?.nodeType}] and [${right?.nodeType}].",
    )
