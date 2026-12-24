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

import me.ahoo.wow.api.query.ComparisonOperator
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * This operand as [operator] compares it with an exact number of at most [scale] fraction digits: rounded to them toward
 * the operator's side, `> 1.5` of a count is `> 1` and `>= 1.5` is `>= 2`; null for the EQ and NE of one no such number
 * equals. ClickHouse would scale the number up to the operand's digits instead, which past 76 digits overflows and
 * answers wrong, without an error (#8015).
 */
internal fun BigDecimal.towards(operator: ComparisonOperator, scale: Int): BigDecimal? = when (operator) {
    ComparisonOperator.GT, ComparisonOperator.LTE -> setScale(scale, RoundingMode.FLOOR)
    ComparisonOperator.GTE, ComparisonOperator.LT -> setScale(scale, RoundingMode.CEILING)
    ComparisonOperator.EQ, ComparisonOperator.NE ->
        setScale(scale, RoundingMode.FLOOR).takeIf { it.compareTo(this) == 0 }
}

/**
 * [value] [operator] an operand that stands on one side of every number it can be, [above] them all or below, or that
 * none of them equals: the same answer for each number, and none for a NULL.
 */
internal fun answered(value: String, operator: ComparisonOperator, above: Boolean): String {
    val holds = when (operator) {
        ComparisonOperator.GT, ComparisonOperator.GTE -> !above
        ComparisonOperator.LT, ComparisonOperator.LTE -> above
        ComparisonOperator.EQ -> false
        ComparisonOperator.NE -> true
    }
    return if (holds) "isNotNull($value)" else "0"
}
