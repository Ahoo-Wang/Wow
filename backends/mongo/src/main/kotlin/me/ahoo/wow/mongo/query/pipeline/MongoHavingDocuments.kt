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
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.mongo.query.mongoOperator
import org.bson.Document
import org.bson.conversions.Bson
import org.bson.types.Decimal128
import java.math.BigDecimal

/**
 * Compiles [HavingExpression] into the post-derivation `$match` filter over projected metric aliases. A metric is
 * compared as MongoDB computed it (#7590), as the core's residual HAVING compares it: a double against the operand as a
 * double, an integer or a Decimal128 exactly against the operand's shortest decimal text, so a sum of 2^53 + 1 is past
 * 2^53 and an exact average of 1/3 is not the double 0.3333333333333333. MongoDB compares numbers of different BSON
 * types by value, exactly. The BSON comparison total order still ranks `null` below every number, so every numeric
 * form conjoins a `$ne: null` guard. [HavingExpression.IsNull] is the only unguarded form: the first `$project` and
 * every derived stage carry ALL metric aliases forward, so the alias always exists and `Document(metric, null)` is IS
 * NULL while `Filters.ne(metric, null)` is NOT NULL.
 */
internal fun HavingExpression.toHavingDocument(): Bson = when (this) {
    is HavingExpression.And -> Filters.and(operands.map { it.toHavingDocument() })
    is HavingExpression.Or -> Filters.or(operands.map { it.toHavingDocument() })
    is HavingExpression.IsNull -> if (negated) {
        Filters.ne(metric, null)
    } else {
        Document(metric, null)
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
 * is a double, else with the operand as a Decimal128 of its shortest decimal text.
 */
private fun numericHavingMatch(metric: String, condition: (value: String, operand: (Double) -> Any) -> Document): Bson =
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
                        condition("\$$metric") { it },
                        condition("\$$metric", ::exactOperand),
                    ),
                ),
            ),
        ),
    )

/** An operand compared with an exact metric: its shortest decimal text (admission keeps every operand finite). */
private fun exactOperand(value: Double): Any = Decimal128(BigDecimal.valueOf(value))
