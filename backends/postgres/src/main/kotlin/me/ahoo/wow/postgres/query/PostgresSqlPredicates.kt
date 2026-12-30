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

package me.ahoo.wow.postgres.query

import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.CaseFolding
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.ContainsFilter
import me.ahoo.wow.api.query.EndsWithFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FieldPredicate
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.StringComparison
import me.ahoo.wow.postgres.query.PostgresFilterCompiler.Companion.FALSE
import me.ahoo.wow.postgres.query.PostgresFilterCompiler.Companion.MAX_PATTERN_BYTES
import me.ahoo.wow.postgres.query.PostgresFilterCompiler.Companion.TRUE
import me.ahoo.wow.postgres.query.PostgresFilterCompiler.Companion.comparison
import me.ahoo.wow.postgres.query.PostgresFilterCompiler.Companion.escapeLike
import me.ahoo.wow.postgres.query.PostgresFilterCompiler.Companion.holdsNul
import me.ahoo.wow.query.backend.KeysetPlan
import me.ahoo.wow.query.schema.QueryViolation
import java.util.concurrent.TimeUnit

/** The NUL character that PostgreSQL `text` and `jsonb` refuse (`22P05`, #7594). */
internal const val POSTGRES_NUL: Char = '\u0000'

private const val NANOS_PER_MILLI: Long = 1_000_000L

/** Null-safe `NOR` predicate matching rows where none of [operands] evaluates to true. */
internal fun norSql(operands: List<FilterExpression>, compile: (FilterExpression) -> String): String =
    "NOT coalesce(" + operands.joinToString(" OR ", "(", ")", transform = compile) + ", false)"

/** Comparison of a computed `float8` expression against a bound `float8` constant. */
internal fun expressionFilterSql(
    computed: String,
    operator: ComparisonOperator,
    value: Double,
    parameters: SqlParameters,
): String = "($computed ${comparison(operator)} ${parameters.bind(SqlParameter.Float8(value))}::float8)"

/**
 * Compiles an [AggregationExpression] to a `float8` SQL expression, shared by snapshot and dataset PostgreSQL
 * compilers.
 */
internal fun compileComputedExpression(
    parameters: SqlParameters,
    expression: AggregationExpression,
    fieldAsFloat8: (QueryField<*>) -> String,
    epochMillis: (QueryField<*>) -> String,
): String = when (expression) {
    is AggregationExpression.Field -> fieldAsFloat8(expression.field)
    is AggregationExpression.Constant -> "${parameters.bind(SqlParameter.Float8(expression.value))}::float8"
    is AggregationExpression.Binary -> {
        val left = compileComputedExpression(parameters, expression.left, fieldAsFloat8, epochMillis)
        val right = compileComputedExpression(parameters, expression.right, fieldAsFloat8, epochMillis)
        when (expression.operator) {
            AggregationExpressionOperator.ADD -> "($left + $right)"
            AggregationExpressionOperator.SUBTRACT -> "($left - $right)"
            AggregationExpressionOperator.MULTIPLY -> "($left * $right)"
            AggregationExpressionOperator.DIVIDE -> "($left / NULLIF($right, 0))"
        }
    }
    is AggregationExpression.DateDiff -> {
        val from = epochMillis(expression.from)
        val to = epochMillis(expression.to)
        "((($to - $from))::float8 / ${expression.unit.millis})"
    }
}

/**
 * The rows after a cursor position as [plan] has them, an `OR` of its branches, `FALSE` when it has none: [column] is
 * a sort key's SQL expression, [direction] its order, and [bind] binds the position's value of the key, called as the
 * value is printed (a branch's ties, then its step), so the statement's values keep the order of its text.
 */
internal fun keysetSql(
    plan: KeysetPlan,
    direction: (Int) -> Sort.Direction,
    column: (Int) -> String,
    bind: (Int) -> String,
): String {
    if (plan.branches.isEmpty()) return FALSE
    return plan.branches.joinToString(" OR ") { branch ->
        val ties = branch.ties.map { tie ->
            if (tie.isNull) "${column(tie.key)} IS NULL" else "${column(tie.key)} = ${bind(tie.key)}"
        }
        val past = when (val step = branch.step) {
            is KeysetPlan.Step.NotNull -> "${column(step.key)} IS NOT NULL"
            is KeysetPlan.Step.After -> {
                val operator = if (direction(step.key) == Sort.Direction.ASC) ">" else "<"
                val comparison = "${column(step.key)} $operator ${bind(step.key)}"
                if (step.orNull) "($comparison OR ${column(step.key)} IS NULL)" else comparison
            }
        }
        (ties + past).joinToString(" AND ", "(", ")")
    }
}

/** Converts an epoch column/expression in [unit] to epoch milliseconds. */
internal fun epochMillisSql(rawExpr: String, unit: TimeUnit): String {
    val perUnit = unit.toNanos(1)
    return when {
        unit == TimeUnit.MILLISECONDS -> rawExpr
        // As bigint: the seconds of an integer column in milliseconds are past its range.
        perUnit > NANOS_PER_MILLI -> "($rawExpr * ${perUnit / NANOS_PER_MILLI}::bigint)"
        else -> "floor($rawExpr / ${NANOS_PER_MILLI / perUnit}.0)"
    }
}

/**
 * Compiles a literal string match (`CONTAINS`, `STARTS_WITH`, `ENDS_WITH`) against [target]: case-sensitive uses
 * `LIKE ... ESCAPE '\\'`, case-insensitive uses a Unicode case-folding regex (`~`) bounded by [MAX_PATTERN_BYTES].
 */
internal fun literalMatchSql(
    target: String,
    field: QueryField<*>,
    operand: String,
    comparison: StringComparison,
    leading: Boolean,
    trailing: Boolean,
    parameters: SqlParameters,
): String = if (comparison == StringComparison.CASE_INSENSITIVE) {
    val pattern = (if (leading) "" else "^") + CaseFolding.pattern(operand) + (if (trailing) "" else "$")
    val bytes = pattern.toByteArray(Charsets.UTF_8).size
    if (bytes > MAX_PATTERN_BYTES) {
        throw QueryViolation.StorageUnsupported(
            "an ignore-case match of a ${operand.length}-character operand, whose regular expression of " +
                "$bytes bytes passes the $MAX_PATTERN_BYTES PostgreSQL is sent",
            field,
        ).rejection()
    }
    "$target ~ ${parameters.bind(SqlParameter.Text(pattern))}"
} else {
    val pattern = (if (leading) "%" else "") + operand.escapeLike() + (if (trailing) "%" else "")
    "$target LIKE ${parameters.bind(SqlParameter.Text(pattern))} ESCAPE '\\'"
}

/**
 * Resolves [filter] when an operand holds a NUL character (`\u0000`) so PostgreSQL never receives a NUL in `text` or
 * `jsonb` (#7594), or returns `null` when no operand contains a NUL.
 */
@Suppress("CyclomaticComplexMethod")
internal fun <T> compileNulPredicate(
    filter: FieldPredicate,
    toOperand: (Any?) -> T,
    hasNul: (T) -> Boolean,
    nulTextPrefix: (T) -> String?,
    compileIn: (List<T>) -> String,
    compileRange: (String, T) -> String,
    compilePrefixRange: (String, String) -> String,
): String? = when (filter) {
    is EqualFilter -> FALSE.takeIf { hasNul(toOperand(filter.value)) }
    is NotEqualFilter -> TRUE.takeIf { hasNul(toOperand(filter.value)) }
    is InFilter -> filterNulMembers(filter.values, toOperand, hasNul)?.let { held ->
        if (held.isEmpty()) FALSE else compileIn(held)
    }
    is NotInFilter -> filterNulMembers(filter.values, toOperand, hasNul)?.let { held ->
        if (held.isEmpty()) TRUE else "(${compileIn(held)}) IS NOT TRUE"
    }
    is ContainsAllFilter -> FALSE.takeIf { filter.values.any { hasNul(toOperand(it)) } }
    is GreaterThanFilter, is GreaterThanOrEqualFilter -> {
        val value = if (filter is GreaterThanFilter) filter.value else (filter as GreaterThanOrEqualFilter).value
        nulTextPrefix(toOperand(value))?.let { compilePrefixRange(">", it) }
    }
    is LessThanFilter, is LessThanOrEqualFilter -> {
        val value = if (filter is LessThanFilter) filter.value else (filter as LessThanOrEqualFilter).value
        nulTextPrefix(toOperand(value))?.let { compilePrefixRange("<=", it) }
    }
    is BetweenFilter -> compileNulBetween(
        lower = toOperand(filter.lowerBound),
        upper = toOperand(filter.upperBound),
        hasNul = hasNul,
        nulTextPrefix = nulTextPrefix,
        compileRange = compileRange,
        compilePrefixRange = compilePrefixRange,
    )
    is ContainsFilter -> FALSE.takeIf { filter.value.holdsNul() }
    is StartsWithFilter -> FALSE.takeIf { filter.value.holdsNul() }
    is EndsWithFilter -> FALSE.takeIf { filter.value.holdsNul() }
    else -> null
}

private fun <T> filterNulMembers(
    values: List<Any?>,
    toOperand: (Any?) -> T,
    hasNul: (T) -> Boolean,
): List<T>? {
    val operands = values.map(toOperand)
    return operands.filterNot(hasNul).takeIf { it.size != operands.size }
}

private fun <T> compileNulBetween(
    lower: T,
    upper: T,
    hasNul: (T) -> Boolean,
    nulTextPrefix: (T) -> String?,
    compileRange: (String, T) -> String,
    compilePrefixRange: (String, String) -> String,
): String? {
    if (!hasNul(lower) && !hasNul(upper)) return null
    val low = nulTextPrefix(lower)?.let { compilePrefixRange(">", it) } ?: compileRange(">=", lower)
    val high = nulTextPrefix(upper)?.let { compilePrefixRange("<=", it) } ?: compileRange("<=", upper)
    return "($low AND $high)"
}
