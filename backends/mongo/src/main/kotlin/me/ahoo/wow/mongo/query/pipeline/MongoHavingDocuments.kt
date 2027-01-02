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

package me.ahoo.wow.mongo.query.pipeline

import com.mongodb.client.model.Filters
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.mongo.ExactBson
import me.ahoo.wow.mongo.query.mongoOperator
import me.ahoo.wow.query.backend.exactHavingOperand
import org.bson.Document
import org.bson.conversions.Bson
import org.bson.types.Decimal128
import java.math.BigDecimal

/**
 * Compiles [HavingExpression] into the post-derivation `$match` filter over projected metric aliases. A metric is
 * compared as MongoDB computed it (#7590), as the core's residual HAVING compares it: a double against the operand as a
 * double, an integer or a Decimal128 exactly against the number the operand's text spells (#9037), so a sum of 2^53 + 1
 * is past 2^53, equals `9007199254740993`, and an exact average of 1/3 is not the double 0.3333333333333333. MongoDB
 * compares numbers of different BSON types by value, exactly. The BSON comparison total order still ranks `null` and
 * `NaN` below every number, so every numeric form conjoins `$ne: null` and `$ne: Decimal128.NaN` guards, and
 * [HavingExpression.IsNull] treats `NaN` as `null` too, matching [me.ahoo.wow.mongo.ExactBson] on the residual path.
 * The first `$project` and every derived stage carry ALL metric aliases forward, so the alias always exists.
 */
internal fun HavingExpression.toHavingDocument(): Bson = when (this) {
    is HavingExpression.And -> Filters.and(operands.map { it.toHavingDocument() })
    is HavingExpression.Or -> Filters.or(operands.map { it.toHavingDocument() })
    is HavingExpression.IsNull -> if (negated) {
        Filters.nin(metric, NULL_OR_NAN)
    } else {
        Filters.`in`(metric, NULL_OR_NAN)
    }
    is HavingExpression.Condition -> numericHavingMatch(metric) { value, operand ->
        Document(operator.mongoOperator, listOf(value, operand(this.value)))
    }
    is HavingExpression.Between -> numericHavingMatch(metric) { value, operand ->
        Document(
            "\$and",
            listOf(
                Document("\$gte", listOf(value, operand(lower))),
                Document("\$lte", listOf(value, operand(upper))),
            ),
        )
    }
    is HavingExpression.In -> numericHavingMatch(metric) { value, operand ->
        Document("\$in", listOf(value, values.map(operand)))
    }
}

/**
 * The `$expr` of a numeric condition on [metric]: [condition] of the metric and an operand, in doubles where the metric
 * is a double, else with the operand as a Decimal128 of the number its text spells.
 */
private fun numericHavingMatch(
    metric: String,
    condition: (value: String, operand: (BigDecimal) -> Any) -> Document,
): Bson =
    Document(
        "\$expr",
        Document(
            "\$and",
            listOf(
                Document("\$ne", listOf("\$$metric", null)),
                // BSON ranks NaN (double or Decimal128) below every number; treat it as null, matching ExactBson (#8015).
                Document("\$ne", listOf("\$$metric", Decimal128.NaN)),
                Document(
                    "\$cond",
                    listOf(
                        Document("\$eq", listOf(Document("\$type", "\$$metric"), "double")),
                        condition("\$$metric", BigDecimal::toDouble),
                        condition("\$$metric", ::exactOperand),
                    ),
                ),
            ),
        ),
    )

/**
 * An operand compared with an exact metric: the number its text spells ([exactHavingOperand], #9037), stripping
 * trailing zeros when needed so exact values with extra trailing fractional zeros (e.g. `9007199254740993` with 19
 * trailing zeros) still fit in `Decimal128` without downgrading to `Double`; only values genuinely past 34 significant
 * digits or `Decimal128`'s exponent range fall back to their double's shortest decimal text.
 */
private fun exactOperand(value: BigDecimal): Any {
    val exact = value.exactHavingOperand()
    return decimal128OrNull(exact)
        ?: decimal128OrNull(exact.stripTrailingZeros())
        ?: Decimal128(BigDecimal.valueOf(exact.toDouble()))
}

private fun decimal128OrNull(value: BigDecimal): Decimal128? = try {
    ExactBson.decimal128(value)
} catch (_: IllegalArgumentException) {
    null
}

/** Null or a legacy NaN (BSON matches both double and Decimal128 NaN against [Decimal128.NaN]). */
private val NULL_OR_NAN: List<Any?> = listOf(null, Decimal128.NaN)

/**
 * Aggregation expression that evaluates to `true` when any double-capable metric in [metrics] holds a non-finite
 * BSON `double` (`NaN`, `+Infinity`, or `-Infinity`), or `null` when no metric can produce a `double`.
 *
 * `Decimal128` `NaN`/`Infinity` values have BSON type `"decimal"` and remain treated as `null` to match
 * [ExactBson] (#8015).
 */
internal fun nonFiniteDoubleGuard(metrics: List<AggregationMetric>): Document? {
    val conditions = metrics
        .filter { it !is AggregationMetric.Count && it !is AggregationMetric.DistinctCount }
        .map { nonFiniteDoubleCondition(it.alias) }
    return when (conditions.size) {
        0 -> null
        1 -> conditions.single()
        else -> Document("\$or", conditions)
    }
}

/** Whether projected metric [metric] holds a non-finite BSON `double` (`NaN`, `+Infinity`, or `-Infinity`). */
internal fun nonFiniteDoubleCondition(metric: String): Document = Document(
    "\$and",
    listOf(
        Document("\$eq", listOf(Document("\$type", "\$$metric"), "double")),
        Document(
            "\$not",
            listOf(
                Document(
                    "\$and",
                    listOf(
                        Document("\$gte", listOf("\$$metric", -Double.MAX_VALUE)),
                        Document("\$lte", listOf("\$$metric", Double.MAX_VALUE)),
                    ),
                ),
            ),
        ),
    ),
)
