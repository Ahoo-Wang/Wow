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

import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.MatchAllFilter

/**
 * Exact per-group overflow guards for `SUM` over ClickHouse 256-bit integer columns (`Int256`, `UInt256`), where no
 * wider native integer type exists. Each matched non-null value is split into 128-bit high and low limbs whose sums
 * cannot overflow 256 bits for any table row count (< 2^64); any group whose exact total leaves the column's 256-bit
 * range fails the statement via `throwIf` in the inner `HAVING` before outer `HAVING`, `ORDER BY`, or `LIMIT` sees the
 * wrapped sum.
 */
internal object ClickHouseWideSumGuards {
    private const val INT256 = "Int256"
    private const val UINT256 = "UInt256"
    private const val TWO_POW_128 = "340282366920938463463374607431768211456"
    private const val INT256_HI_MIN = "-170141183460469231731687303715884105728"
    private const val INT256_HI_MAX = "170141183460469231731687303715884105727"

    fun havingGuards(query: AggregationQuery, compiler: ClickHouseFilterCompiler): List<String> =
        query.metrics.mapNotNull { metric ->
            if (metric !is AggregationMetric.Numeric || metric.function != AggregationFunction.SUM) {
                return@mapNotNull null
            }
            val input = metric.expression as? AggregationExpression.Field ?: return@mapNotNull null
            val typed = compiler.columnOf(input.field)
            if (typed.baseType != INT256 && typed.baseType != UINT256) return@mapNotNull null
            val condition = metric.filter.takeUnless { it === MatchAllFilter }?.let(compiler::compile)
            val overflow = overflowPredicate(compiler.column(input.field), typed.baseType == UINT256, condition)
            val message = "Aggregation metric [${metric.alias}] overflowed 256-bit integer SUM."
            "${ClickHouseExecutor.guardedThrowIf(overflow, message)} = 0"
        }

    private fun overflowPredicate(column: String, unsigned: Boolean, condition: String?): String {
        val type = if (unsigned) UINT256 else "Int256"
        val zero = "to$type(0)"
        val base = "to$type('$TWO_POW_128')"
        val nonNull = "ifNull($column, $zero)"
        val value = if (condition == null) nonNull else "if(ifNull(($condition), 0), $nonNull, $zero)"
        val sumHi = "sum(intDiv($value, $base))"
        val sumLo = "sum(modulo($value, $base))"
        return if (unsigned) {
            "($sumHi + intDiv($sumLo, $base)) >= $base"
        } else {
            val normHi = "($sumHi + intDiv($sumLo, $base) - toInt256(modulo($sumLo, $base) < toInt256(0)))"
            "($normHi < toInt256('$INT256_HI_MIN') OR $normHi > toInt256('$INT256_HI_MAX'))"
        }
    }
}
