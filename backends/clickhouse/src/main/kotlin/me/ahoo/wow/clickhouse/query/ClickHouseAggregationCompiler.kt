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

import me.ahoo.wow.api.query.AggregationDatePart
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.clickhouse.ClickHouseSql
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.exactHavingOperand
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.QueryViolation
import java.math.BigDecimal
import java.time.Duration

/**
 * Translates an admitted aggregation into one statement:
 *
 * ```sql
 * SELECT __g0 AS `city`, __m0 AS `orders`, if(toFloat64(__m0) = 0, NULL, toFloat64(__m1) / toFloat64(__m0)) AS `aov`
 * FROM (SELECT <group> AS __g0, count() AS __m0, sumOrNull(...) AS __m1 FROM t WHERE ... GROUP BY __g0)
 * WHERE isNotNull(__g0) AND <having> ORDER BY `orders` DESC NULLS LAST, `city` ASC NULLS FIRST LIMIT 10
 * ```
 *
 * The inner query uses names of its own, so a metric alias that equals a column name never shadows the column in
 * `WHERE` or in another metric (ClickHouse resolves aliases before columns); the outer query renames, derives,
 * filters by HAVING, sorts and limits. Those own names (`__g0`, `__m0`) avoid every column of the table and every
 * alias of the query ([ClickHouseTable.ownName]): a column or an alias named like one is never replaced by it. HAVING
 * compares a metric as ClickHouse computed it (exactly or in doubles), and a NULL metric satisfies no comparison, as
 * the protocol says. A metric is its
 * exact value or the query fails: SUM and AVG of an integer column up to 128 bits and of a `Decimal` of up to 38 digits
 * never wrap (256-bit integer SUM is refused and AVG widens to `Float64`), and a metric computed in floating point
 * that left the double range fails the statement instead of reaching the result as `NULL`.
 * Windows and dense fill are the core's (`StorageSupport` RESIDUAL): they never arrive here.
 */
internal class ClickHouseAggregationCompiler(
    private val admitted: AdmittedQuery<AggregationQuery>,
    table: ClickHouseTable,
    private val source: String,
    access: ClickHouseDatasetAccess? = null,
    accessState: StateRead = StateRead.NotNeeded,
    private val dataset: QueryDataset? = null,
) {
    private val parameters = SqlParameters()
    private val query = admitted.query
    private val plan = ClickHouseAccessPlan.of(
        dataset,
        admitted,
        table,
        source,
        parameters,
        access,
        accessState,
        admitted.query.filter,
        postConditions = { compiler -> ClickHouseFloatGuards.datePresenceConditions(query, compiler) },
        postFloatGuards = { _, compiler -> ClickHouseFloatGuards.groupGuards(query, compiler) },
        postPredicateGuards = { _, compiler -> ClickHouseEpochBounds.dateGroupGuards(query, admitted, compiler) },
    )
    private val filters = ClickHouseFilterCompiler(
        admitted,
        plan.effectiveTable,
        parameters,
        access,
        accessState,
        allowInlinedAccess = !plan.hasMaskedColumns,
    )
    private val aliases: Set<String> = (query.groupBy.map { it.alias } + query.metrics.map { it.alias }).toSet()
    private val groupNames: List<String> = query.groupBy.indices.map { plan.effectiveTable.ownName("__g$it", aliases) }
    private val metricNames: List<String> = query.metrics.indices.map { plan.effectiveTable.ownName("__m$it", aliases) }

    /**
     * The columns that order an ANY, FIRST or LAST tie: the record's key ([AdmittedQuery.aggregationTieKey]), or none
     * for a dataset without an identity. Each as its field orders it ([TypedColumn.compared]): a UUID or an Enum by its
     * text, not by its native order.
     */
    private val tieKey: List<String> = admitted.aggregationTieKey.map { plan.effectiveTable.column(it.path).compared }

    /** The inner column counting a group's rows, when a narrow integer sum needs its bound ([bounded]). */
    private val rowsName: String? = plan.effectiveTable.ownName("__rows", aliases).takeIf {
        query.metrics.any { it is AggregationMetric.Numeric && it.narrowSum() }
    }

    fun compile(window: GroupWindow): ClickHouseStatement {
        if (query.elements.isNotEmpty()) throw QueryViolation.StorageUnsupported("element scopes").rejection()
        val inner = buildList {
            query.groupBy.forEachIndexed { index, group -> add("${group(group)} AS ${groupNames[index]}") }
            query.metrics.forEachIndexed { index, metric ->
                if (metric !is AggregationMetric.Derived) add("${metric(metric)} AS ${metricNames[index]}")
            }
            rowsName?.let { add("count() AS $it") }
            // Ungrouped derived-only summaries (e.g. Derived(Constant(7))) still need one aggregating inner column.
            if (isEmpty()) add("count() AS ${plan.effectiveTable.ownName("__rows", aliases)}")
        }
        val outer = buildList {
            query.groupBy.zip(groupNames) { group, name -> add("$name AS ${ClickHouseSql.identifier(group.alias)}") }
            query.metrics.forEachIndexed { index, metric ->
                val value = if (metric is AggregationMetric.Derived) derived(metric.expression) else metricNames[index]
                add("$value AS ${ClickHouseSql.identifier(metric.alias)}")
            }
        }
        val innerHaving = ClickHouseFloatGuards.metricHavingGuards(query, metricNames, filters)
        val conditions = query.groupBy.withIndex()
            .filter { (_, group) -> group.dropsMissingKeys() }
            .map { "isNotNull(${groupNames[it.index]})" } +
            listOfNotNull(query.having?.let(::having), bounded())
        val sql = buildString {
            append("SELECT ").append(outer.joinToString(", "))
            append(" FROM (SELECT ").append(inner.joinToString(", "))
            append(" FROM ").append(plan.fromSource)
            append(" WHERE ").append(plan.where)
            if (query.groupBy.isNotEmpty()) {
                append(" GROUP BY ").append(groupNames.joinToString(", "))
            }
            if (innerHaving.isNotEmpty()) {
                append(" HAVING ").append(innerHaving.joinToString(" AND "))
            }
            append(")")
            if (conditions.isNotEmpty()) append(" WHERE ").append(conditions.joinToString(" AND "))
            if (query.groupBy.isNotEmpty()) {
                append(" ORDER BY ").append(
                    query.effectiveSort().joinToString(
                        ", "
                    ) { ordered(ClickHouseSql.identifier(it.field.path), it.direction) },
                )
            }
            if (window is GroupWindow.First) append(" LIMIT ").append(window.limit)
        }
        return parameters.statement(sql, query.floats { filters.columnOf(it).family })
    }

    /**
     * A record whose instant has no value belongs to no date bucket; one without the input of a TERMS or a HISTOGRAM
     * group, a field or an expression, forms the NULL group, as the reference keeps it (#7547).
     */
    private fun AggregationGroup.dropsMissingKeys(): Boolean =
        this is AggregationGroup.DateHistogram || this is AggregationGroup.DatePart

    private fun group(group: AggregationGroup): String = when (group) {
        is AggregationGroup.Terms -> group.expression?.let { TypedColumn.canonicalFloat64(filters.expression(it)) } ?: run {
            val column = filters.columnOf(checkNotNull(group.field)).compared
            group.missingKey?.let { "ifNull($column, ${parameters.bind(it, "String")})" } ?: column
        }
        is AggregationGroup.Histogram -> group.expression?.let { histogram(filters.expression(it), group.interval) }
            ?: columnHistogram(checkNotNull(group.field), group.interval)
        is AggregationGroup.DateHistogram -> dateHistogram(group)
        is AggregationGroup.DatePart -> datePart(group)
    }

    /**
     * A double-valued histogram bucket: `floor(input / step) * step`, normalized to `NULL` when the bucket leaves
     * the double range (`+inf`, `-inf`, `nan`) so both overflow directions join the single `NULL` group (#9423),
     * with `-0.0` canonicalized to `+0.0` (#11281).
     */
    private fun histogram(input: String, interval: Double): String {
        val step = interval.sqlLiteral()
        return TypedColumn.canonicalFloat64("ifNotFinite(floor($input / $step) * $step, NULL)")
    }

    /**
     * The bucket of a column's value: a `Decimal` or an integer column's exactly, in the narrowest `Decimal` of the
     * column's and the interval's digits, as the value less its floored remainder (10.50 at 0.07 is 10.50, #7586); a float
     * column's in doubles, as the column holds it.
     */
    private fun columnHistogram(field: QueryField<*>, interval: Double): String {
        val column = filters.columnOf(field)
        val name = filters.column(field)
        // The digits of the column's whole part and of its fraction.
        val (whole, digits) = when (column.family) {
            ClickHouseTypeFamily.DECIMAL -> checkNotNull(
                column.decimal
            ).let { (precision, scale) -> precision - scale to scale }
            // 2^bits has bits * log10(2) digits, rounded up.
            ClickHouseTypeFamily.INTEGER -> (column.bits() * LOG10_2).toInt() + 1 to 0
            else -> return histogram("toFloat64($name)", interval)
        }
        val step = BigDecimal.valueOf(interval).stripTrailingZeros()
        val scale = maxOf(digits, step.scale(), 0)
        val precision = maxOf(whole, step.precision() - step.scale()) + scale
        // The narrowest Decimal that holds every value and the step; a 256-bit integer holds more than any.
        val width = DECIMAL_WIDTHS.firstOrNull { (_, digits) -> precision <= digits }?.first
            ?: throw QueryViolation.StorageUnsupported(
                "a histogram bucket of more than $DECIMAL256_DIGITS digits",
                field,
            ).rejection()
        val value = "toDecimal$width($name, $scale)"
        return "$value - positiveModulo($value, toDecimal$width('${step.setScale(scale).toPlainString()}', $scale))"
    }

    /**
     * The bucket of an instant: the start of its unit on the zone's wall clock (a week starts on Monday), in that
     * start's own offset, keyed as epoch milliseconds. The instant stays a signed `DateTime64` (or `Date32`)
     * throughout, which the executor's `enable_extended_results_for_datetime_functions` keeps: a `DateTime` would wrap
     * an instant before 1970 past 2106. `toStartOfSecond` floors it first, since the coarser functions truncate a
     * negative fraction of a second toward zero.
     */
    private fun dateHistogram(group: AggregationGroup.DateHistogram): String {
        val second = "toStartOfSecond(${filters.instant(group.field)})"
        return when (val zone = group.effectiveTimeZone().clickHouseTimeZone()) {
            is ClickHouseTimeZone.Named -> namedDateHistogram(group, second, zone.sqlLiteral)
            is ClickHouseTimeZone.FixedOffset -> fixedOffsetDateHistogram(group.unit, second, zone.totalSeconds)
        }
    }

    private fun namedDateHistogram(group: AggregationGroup.DateHistogram, second: String, zone: String): String {
        val start = when (group.unit) {
            AggregationDateUnit.YEAR -> "toStartOfYear($second, $zone)"
            AggregationDateUnit.QUARTER -> "toStartOfQuarter($second, $zone)"
            AggregationDateUnit.MONTH -> "toStartOfMonth($second, $zone)"
            AggregationDateUnit.WEEK -> "toMonday($second, $zone)"
            AggregationDateUnit.DAY -> "toStartOfDay($second, $zone)"
            AggregationDateUnit.HOUR -> if (group.effectiveTimeZone().shiftsByWhole(Duration.ofHours(1))) {
                "toStartOfHour($second, $zone)"
            } else {
                wallClockStart(second, zone, SECONDS_PER_HOUR)
            }
            AggregationDateUnit.MINUTE -> if (group.effectiveTimeZone().shiftsByWhole(Duration.ofMinutes(1))) {
                "toStartOfMinute($second, $zone)"
            } else {
                wallClockStart(second, zone, SECONDS_PER_MINUTE)
            }
            AggregationDateUnit.SECOND -> second
        }
        return "toUnixTimestamp64Milli(toDateTime64($start, 3, $zone))"
    }

    /**
     * Buckets [second] in a fixed offset of [offsetSeconds] by shifting into wall-clock UTC, truncating in `'UTC'`,
     * and shifting the resulting epoch milliseconds back by `offsetSeconds * 1000`.
     */
    private fun fixedOffsetDateHistogram(unit: AggregationDateUnit, second: String, offsetSeconds: Int): String {
        if (unit == AggregationDateUnit.SECOND) {
            return "toUnixTimestamp64Milli(toDateTime64($second, 3, 'UTC'))"
        }
        val shifted = "addSeconds($second, $offsetSeconds)"
        val truncated = when (unit) {
            AggregationDateUnit.YEAR -> "toStartOfYear($shifted, 'UTC')"
            AggregationDateUnit.QUARTER -> "toStartOfQuarter($shifted, 'UTC')"
            AggregationDateUnit.MONTH -> "toStartOfMonth($shifted, 'UTC')"
            AggregationDateUnit.WEEK -> "toMonday($shifted, 'UTC')"
            AggregationDateUnit.DAY -> "toStartOfDay($shifted, 'UTC')"
            AggregationDateUnit.HOUR -> "toStartOfHour($shifted, 'UTC')"
            AggregationDateUnit.MINUTE -> "toStartOfMinute($shifted, 'UTC')"
            AggregationDateUnit.SECOND -> shifted
        }
        val offsetMillis = offsetSeconds.toLong() * MILLIS_PER_SECOND
        return "(toUnixTimestamp64Milli(toDateTime64($truncated, 3, 'UTC')) - ($offsetMillis))"
    }

    /**
     * The start of the wall-clock unit of [unitSeconds] holding [instant], by the bucket rule, for a zone whose offset
     * can move by part of the unit ([shiftsByWhole]). The seconds [instant] is into its unit on the wall clock are its
     * epoch seconds plus its own offset, modulo the unit, the offset the comparison below reads anyway. [instant] less
     * them is the unit's start in [instant]'s own offset. When that start
     * holds another offset, a change fell between them: the unit's start is that wall-clock time in the start's own
     * offset, the instant the difference of the two offsets away. At Lord Howe's fall-back, 01:45 +10:30 is in the hour
     * that began at 01:00 +11:00.
     */
    private fun wallClockStart(instant: String, zone: String, unitSeconds: Int): String {
        fun offset(at: String) = "timeZoneOffset(toTimeZone($at, $zone))"
        val elapsed = "positiveModulo(intDiv(toUnixTimestamp64Milli($instant), 1000) + ${offset(
            instant
        )}, $unitSeconds)"
        val start = "subtractSeconds($instant, $elapsed)"
        return "if(${offset(start)} = ${offset(instant)}, $start, " +
            "addSeconds($start, ${offset(instant)} - ${offset(start)}))"
    }

    private fun datePart(group: AggregationGroup.DatePart): String {
        val instant = filters.instant(group.field)
        val local = when (val zone = group.effectiveTimeZone().clickHouseTimeZone()) {
            is ClickHouseTimeZone.Named -> "toTimeZone($instant, ${zone.sqlLiteral})"
            is ClickHouseTimeZone.FixedOffset -> "addSeconds(toTimeZone($instant, 'UTC'), ${zone.totalSeconds})"
        }
        return when (group.part) {
            AggregationDatePart.DAY_OF_WEEK -> "toDayOfWeek($local)"
            AggregationDatePart.DAY_OF_MONTH -> "toDayOfMonth($local)"
            AggregationDatePart.HOUR_OF_DAY -> "toHour($local)"
            AggregationDatePart.MONTH_OF_YEAR -> "toMonth($local)"
        }
    }

    private fun metric(metric: AggregationMetric): String {
        val condition = metric.filter.takeUnless { it == MatchAllFilter }?.let(filters::compile)
        return when (metric) {
            is AggregationMetric.Count -> condition?.let { "countIf($it)" } ?: "count()"
            is AggregationMetric.Numeric -> numeric(metric, condition)
            is AggregationMetric.DistinctCount -> {
                val input = distinctInput(metric.expression)
                condition?.let { "uniqExactIf($input, $it)" } ?: "uniqExact($input)"
            }
            is AggregationMetric.Percentile -> {
                val level = (metric.percentile / PERCENT).sqlLiteral()
                aggregate("quantileTDigest($level)", filters.expression(metric.expression), condition)
            }
            is AggregationMetric.Any -> any(metric, condition)
            is AggregationMetric.First -> positional("argMin", metric, condition)
            is AggregationMetric.Last -> positional("argMax", metric, condition)
            is AggregationMetric.Derived -> throw QueryExecutionException(
                "A derived metric is computed by the outer query."
            )
        }
    }

    /**
     * Whether ClickHouse accumulates this metric in a `Decimal256`, which it does not turn into its nearest double
     * ([TypedColumn.decimal256Double]): of a [TypedColumn.wideDecimal] its own, and of a column whose sum is widened
     * ([TypedColumn.widenedScale]) that of SUM and AVG alone.
     */
    private fun AggregationMetric.Numeric.inDecimal256(): Boolean {
        val column = (expression as? AggregationExpression.Field)?.let { filters.columnOf(it.field) } ?: return false
        return column.wideDecimal || (accumulates() && column.widenedScale != null)
    }

    /**
     * A Numeric [metric], as ClickHouse computes it; but an AVG accumulated in a `Decimal256` is the exact sum by the
     * count of values, and STDDEV and VARIANCE are of each value's double, by the functions that keep a running mean:
     * `stddevPop` and `varPop` subtract the squares of sums, which leaves nothing of the spread of values far from zero
     * (four within 12 of 10^9 have a variance of 22.5, and 0 or less by them).
     */
    private fun numeric(metric: AggregationMetric.Numeric, condition: String?): String {
        val function = metric.function
        return when {
            function == AggregationFunction.STDDEV || function == AggregationFunction.VARIANCE ->
                aggregate(function.native(), filters.expression(metric.expression), condition)
            function == AggregationFunction.AVG && metric.inDecimal256() -> {
                val input = metric.input()
                val values = condition?.let { "countIf(isNotNull($input) AND $it)" } ?: "count($input)"
                "${TypedColumn.decimal256Double(aggregate("sum", input, condition))} / $values"
            }
            else -> aggregate(function.native(), metric.input(), condition)
        }
    }

    /** `fnOrNull(x)` or `fnIfOrNull(x, cond)`: an empty set is NULL, as the protocol says for value metrics. */
    private fun aggregate(function: String, input: String, condition: String?): String {
        val parameterized = function.indexOf('(')
        val name = if (parameterized < 0) function else function.substring(0, parameterized)
        val levels = if (parameterized < 0) "" else function.substring(parameterized)
        return if (condition == null) "${name}OrNull$levels($input)" else "${name}IfOrNull$levels($input, $condition)"
    }

    /**
     * ANY: the value on the first record by the record's key (#7899), among the records with a value; the store's own
     * pick for a dataset without an identity, whose records have no stated order.
     */
    private fun any(metric: AggregationMetric.Any, condition: String?): String {
        val value = filters.column(metric.field)
        val key = tieKey.ifEmpty { return aggregate("any", value, condition) }
        val guard = listOfNotNull("isNotNull($value)", condition).joinToString(" AND ")
        return "argMinIfOrNull($value, ${ordered(key)}, $guard)"
    }

    /**
     * FIRST/LAST: only records with both a value and an `orderBy` position (admission fills it in) take part; records
     * tied on the position are ordered by the record's key, in the same direction (#7933).
     */
    private fun positional(function: String, metric: AggregationMetric.Edge, condition: String?): String {
        val value = filters.column(metric.field)
        val orderBy = checkNotNull(metric.orderBy) { "Admission names every FIRST / LAST orderBy." }
        val position = filters.column(orderBy)
        val guard = listOfNotNull("isNotNull($value)", "isNotNull($position)", condition).joinToString(" AND ")
        // The position as its field orders it: a UUID or an Enum by its text.
        val ordered = ordered(listOf(filters.columnOf(orderBy).compared) + tieKey)
        return "${function}IfOrNull($value, $ordered, $guard)"
    }

    /** One column, or a tuple of several, which ClickHouse orders column by column. */
    private fun ordered(columns: List<String>): String =
        columns.singleOrNull() ?: "tuple(${columns.joinToString(", ")})"

    /**
     * A Numeric metric's input: its [nativeInput], except that SUM and AVG of an integer column wider than
     * [NARROW_BITS] accumulate in a wider integer ([accumulated]), those of a `Decimal` that could wrap in a
     * `Decimal256` ([TypedColumn.widenedScale]), and a `Float32` column widens to `Float64` so native HAVING and
     * `JSONEachRow` residual decoding see the exact same double (#8015).
     */
    private fun AggregationMetric.Numeric.input(): String {
        val (field, column) = summed() ?: return floatWidened()
        val native = filters.column(field)
        val scale = column.widenedScale
        return when {
            scale != null -> "toDecimal256($native, $scale)"
            column.family == ClickHouseTypeFamily.INTEGER && column.bits() >= MAX_BITS -> when (function) {
                AggregationFunction.SUM -> throw QueryViolation.StorageUnsupported(
                    "SUM of a 256-bit integer column",
                    field,
                ).rejection()
                else -> "toFloat64($native)"
            }
            column.family == ClickHouseTypeFamily.INTEGER && column.bits() > NARROW_BITS -> accumulated(column, native)
            else -> floatWidened()
        }
    }

    private fun AggregationMetric.Numeric.floatWidened(): String {
        val input = expression
        if (input is AggregationExpression.Field && filters.columnOf(input.field).baseType == FLOAT32) {
            return "toFloat64(${filters.column(input.field)})"
        }
        return input.nativeInput()
    }

    /** Whether this adds its values up: SUM and AVG do. */
    private fun AggregationMetric.Numeric.accumulates(): Boolean =
        function == AggregationFunction.SUM || function == AggregationFunction.AVG

    /** The field and the column of a SUM or AVG of a column, or null. */
    private fun AggregationMetric.Numeric.summed(): Pair<QueryField<*>, TypedColumn>? {
        val input = expression
        if (input !is AggregationExpression.Field || !accumulates()) return null
        return input.field to filters.columnOf(input.field)
    }

    /** Whether this sums an integer column of [NARROW_BITS] or fewer natively, under the bound of [bounded]. */
    private fun AggregationMetric.Numeric.narrowSum(): Boolean = summed()?.let { (_, column) ->
        column.family == ClickHouseTypeFamily.INTEGER && column.bits() <= NARROW_BITS
    } == true

    /**
     * The bound of the native SUM and AVG of an integer column of [NARROW_BITS] or fewer, which ClickHouse
     * accumulates in 64 bits: n values of at most 2^31 in magnitude (2^32 - 1 unsigned) stay within `Int64`
     * (`UInt64`) while n is at most 2^32, since 2^32 * -2^31 = -2^63, 2^32 * (2^31 - 1) < 2^63 and
     * 2^32 * (2^32 - 1) < 2^64. A group the query keeps of more rows fails the statement (`throwIf`) instead of
     * widening every such sum for a group no table is likely to hold.
     */
    private fun bounded(): String? = rowsName?.let {
        "throwIf($it > $NARROW_ROWS, 'A group holds more rows than its integer sum is exact for.') = 0"
    }

    /**
     * A plain FIELD aggregates natively, so a Decimal sum keeps its exact value and a distinct count
     * of strings counts strings; any other expression is computed in Float64.
     */
    private fun AggregationExpression.nativeInput(): String =
        if (this is AggregationExpression.Field) filters.column(field) else filters.expression(this)

    /** Distinct-count input: canonicalizes `-0.0` to `+0.0` on float columns and computed float expressions (#11281). */
    private fun distinctInput(expression: AggregationExpression): String = when (expression) {
        is AggregationExpression.Field -> {
            val field = expression.field
            filters.columnOf(field).canonicalFloat(filters.column(field))
        }
        else -> TypedColumn.canonicalFloat64(filters.expression(expression))
    }

    /** Null propagates; a division by zero is NULL. */
    private fun derived(expression: DerivedExpression): String = when (expression) {
        is DerivedExpression.MetricRef -> {
            val index = query.metrics.indexOfFirst { it.alias == expression.metric }
            if (index < 0) throw QueryExecutionException("A derived metric names an unknown metric.")
            val metric = query.metrics[index]
            when {
                // A derived metric has no inner column: its arithmetic is inlined.
                metric is AggregationMetric.Derived -> derived(metric.expression)
                // A SUM, MIN or MAX keeps the Decimal256 it is taken in; an AVG is a double already.
                metric is AggregationMetric.Numeric && metric.function in EXACT_FUNCTIONS && metric.inDecimal256() ->
                    TypedColumn.decimal256Double(metricNames[index])
                else -> "toFloat64(${metricNames[index]})"
            }
        }
        is DerivedExpression.Constant -> expression.value.sqlLiteral()
        is DerivedExpression.Binary ->
            ClickHouseFilterCompiler.arithmetic(
                expression.operator,
                derived(expression.left),
                derived(expression.right)
            )
        is DerivedExpression.Window -> throw QueryExecutionException("Windows are computed by the core.")
    }

    /**
     * A HAVING condition over the outer query's metric aliases; NULL satisfies no comparison. A metric is compared as
     * ClickHouse computed it (#7590): an exact one exactly, so a sum of 2^53 + 1 is past 2^53, and a floating one in
     * doubles.
     */
    private fun having(expression: HavingExpression): String = when (expression) {
        is HavingExpression.Condition ->
            "ifNull(${compared(expression.metric, expression.operator, expression.value)}, 0)"
        is HavingExpression.Between -> "ifNull(${compared(expression.metric, ComparisonOperator.GTE, expression.lower)}" +
            " AND ${compared(expression.metric, ComparisonOperator.LTE, expression.upper)}, 0)"
        is HavingExpression.In -> expression.values.joinToString(" OR ", "ifNull(", ", 0)") {
            compared(expression.metric, ComparisonOperator.EQ, it)
        }
        is HavingExpression.IsNull ->
            "${if (expression.negated) "isNotNull" else "isNull"}(${ClickHouseSql.identifier(expression.metric)})"
        is HavingExpression.And -> expression.operands.joinToString(" AND ", "(", ")", transform = ::having)
        is HavingExpression.Or -> expression.operands.joinToString(" OR ", "(", ")", transform = ::having)
    }

    /**
     * The metric [alias] [operator] [text], the operand. A floating metric meets the operand's double. An exact metric
     * meets the number its text spells ([exactHavingOperand], #9037), rounded to the digits of its [ExactKind]
     * ([towards]), so with its own type and scale: a `UInt256` metric compares in `UInt256` rather than `Int256`, so
     * values at or above 2^255 stay exact (#8015).
     */
    private fun compared(alias: String, operator: ComparisonOperator, text: BigDecimal): String {
        val metric = ClickHouseSql.identifier(alias)
        val sign = ClickHouseFilterCompiler.comparison(operator)
        val double = text.toDouble()
        val kind = exactKind(alias) ?: return "$metric $sign ${double.sqlLiteral()}"
        val operand = text.exactHavingOperand().towards(operator, if (kind is ExactKind.Decimal) kind.scale else 0)
            ?: return answered(metric, operator, above = false)
        if (kind !is ExactKind.UnsignedInt256) return "$metric $sign ${operand.exactOperand(double)}"
        val beyond = operand.signum() < 0 || operand.unscaledValue().bitLength() > MAX_BITS
        return if (beyond) {
            answered(metric, operator, above = operand.signum() > 0)
        } else {
            "$metric $sign toUInt256('${operand.toPlainString()}')"
        }
    }

    /**
     * The exact type of the metric [alias] when ClickHouse computes it exactly: signed integer for counts or non-UInt256
     * integer SUM/MIN/MAX, [ExactKind.UnsignedInt256] for `UInt256` SUM/MIN/MAX, [ExactKind.Decimal] for Decimal
     * columns; null for floating metrics (average, spread, percentile, Float column, expression, derived metric).
     */
    private fun exactKind(alias: String): ExactKind? = when (val metric = query.metrics.first { it.alias == alias }) {
        is AggregationMetric.Count, is AggregationMetric.DistinctCount -> ExactKind.SignedInt
        is AggregationMetric.Numeric -> {
            val column = (metric.expression as? AggregationExpression.Field)?.field?.let(filters::columnOf)
            when {
                column == null || metric.function !in EXACT_FUNCTIONS -> null
                column.baseType == UINT256 -> ExactKind.UnsignedInt256
                column.family == ClickHouseTypeFamily.INTEGER -> ExactKind.SignedInt
                else -> column.decimal?.second?.let(ExactKind::Decimal)
            }
        }
        else -> null
    }

    private sealed interface ExactKind {
        data object SignedInt : ExactKind
        data object UnsignedInt256 : ExactKind
        data class Decimal(val scale: Int) : ExactKind
    }

    private companion object {
        const val PERCENT = 100.0
        const val SECONDS_PER_HOUR = 3600
        const val SECONDS_PER_MINUTE = 60
        const val MILLIS_PER_SECOND = 1000L
        const val NARROW_BITS = 32
        const val NATIVE_BITS = 64
        const val MAX_BITS = 256
        const val FLOAT32 = "Float32"
        const val UINT256 = "UInt256"

        /** The digits a `Decimal256` holds. */
        const val DECIMAL256_DIGITS = 76

        /** The functions ClickHouse computes in an integer or Decimal column's own type. */
        val EXACT_FUNCTIONS = setOf(AggregationFunction.SUM, AggregationFunction.MIN, AggregationFunction.MAX)
        val DECIMAL_WIDTHS = listOf(32 to 9, 64 to 18, 128 to 38, 256 to DECIMAL256_DIGITS)

        /** The digits of a power of two by its bits. */
        const val LOG10_2 = 0.30103

        /** The most rows a group may hold while a native sum of a column of [NARROW_BITS] or fewer is exact: 2^32. */
        const val NARROW_ROWS = 4_294_967_296L

        /** `Int64`, `UInt128`: the digits of an integer type are its bits. */
        fun TypedColumn.bits(): Int = baseType.filter(Char::isDigit).toInt()

        /** Widens an integer column of 64 or 128 bits to twice its width so SUM and AVG never wrap. */
        fun accumulated(column: TypedColumn, input: String): String =
            if (column.bits() <= NATIVE_BITS) "toInt128($input)" else "toInt256($input)"

        fun AggregationFunction.native(): String = when (this) {
            AggregationFunction.SUM -> "sum"
            AggregationFunction.AVG -> "avg"
            AggregationFunction.MIN -> "min"
            AggregationFunction.MAX -> "max"
            AggregationFunction.STDDEV -> "stddevPopStable"
            AggregationFunction.VARIANCE -> "varPopStable"
        }
    }
}
