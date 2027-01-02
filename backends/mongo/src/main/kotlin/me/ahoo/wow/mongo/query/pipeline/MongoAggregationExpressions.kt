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

import com.mongodb.client.model.Sorts
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.admission.AdmittedQuery
import org.bson.Document
import org.bson.conversions.Bson
import java.util.concurrent.TimeUnit

internal fun numericParticipation(
    expression: AggregationExpression,
    nullGuarded: Boolean,
    admitted: AdmittedQuery<*>,
): Pair<Any, Any> {
    if (expression is AggregationExpression.Field) {
        val value = numericInput("\$${admitted.path(expression.field)}")
        val isNumber = Document("\$isNumber", value)
        val input = if (nullGuarded) Document("\$cond", listOf(isNumber, value, null)) else value
        return input to isNumber
    }
    val input = expression.toMongoExpression(admitted)
    return input to Document("\$ne", listOf(input, null))
}

internal fun distinctCountInput(expression: AggregationExpression, admitted: AdmittedQuery<*>): Any =
    if (expression is AggregationExpression.Field) {
        "\$${admitted.path(expression.field)}"
    } else {
        expression.toMongoExpression(admitted)
    }

/** This expression as a MongoDB aggregation expression: a finite double, or `null` when it has no value. */
internal fun AggregationExpression.toMongoExpression(admitted: AdmittedQuery<*>): Any = when (this) {
    is AggregationExpression.Field -> {
        val fieldReference = "\$${admitted.path(field)}"
        // Stored numbers already non-finite or beyond Double's range must refuse the query rather than silently
        // dropping the record (StorageSupport.omitsComputedOverflow); in-range Decimal128 underflows become 0.0.
        convertDouble(
            numericInput(fieldReference),
            onOutOfRange = Document(
                "\$toDouble",
                Document("\$concat", listOf("non-finite:", Document("\$type", "\$\$value"))),
            ),
        )
    }

    is AggregationExpression.Constant -> value
    is AggregationExpression.DateDiff -> toMongoDateDiff(admitted)
    is AggregationExpression.Binary ->
        nullSafeBinary(operator, left.toMongoExpression(admitted), right.toMongoExpression(admitted))
}

/**
 * Converts [input] to a double in the same space as core's `nearestDouble()` / `computedOrNull()`:
 * non-numbers become `null`; numbers in `[-Double.MAX_VALUE, Double.MAX_VALUE]` convert with `onError: 0.0`
 * (so Decimal128 underflows such as `1e-330` become `0.0`); numbers beyond Double's range or non-finite evaluate
 * [onOutOfRange] (which may reference `$$value`).
 */
internal fun convertDouble(input: Any, onOutOfRange: Any?): Document = Document(
    "\$let",
    Document("vars", Document("value", input)).append(
        "in",
        Document(
            "\$cond",
            listOf(
                Document("\$isNumber", "\$\$value"),
                Document(
                    "\$cond",
                    listOf(
                        inDoubleRange("\$\$value"),
                        Document(
                            "\$convert",
                            Document("input", "\$\$value")
                                .append("to", "double")
                                .append("onError", 0.0)
                                .append("onNull", null),
                        ),
                        onOutOfRange,
                    ),
                ),
                null,
            ),
        ),
    ),
)

/** Whether [expression] is a finite number within IEEE-754 double bounds. */
internal fun inDoubleRange(expression: Any): Document = Document(
    "\$and",
    listOf(
        Document("\$gte", listOf(expression, -Double.MAX_VALUE)),
        Document("\$lte", listOf(expression, Double.MAX_VALUE)),
    ),
)

/** Maps an out-of-double-range or non-finite numeric [expression] to signed `±Infinity` or `NaN`. */
internal fun signedNonFinite(expression: Any): Document = Document(
    "\$cond",
    listOf(
        Document("\$eq", listOf(expression, expression)),
        Document(
            "\$cond",
            listOf(
                Document("\$lt", listOf(expression, 0)),
                Double.NEGATIVE_INFINITY,
                Double.POSITIVE_INFINITY,
            ),
        ),
        Double.NaN,
    ),
)

/**
 * `to − from` in [AggregationExpression.DateDiff.unit]: the difference of the two dates is in milliseconds, so the
 * unit is a fixed divisor; either date absent yields `null`.
 */
private fun AggregationExpression.DateDiff.toMongoDateDiff(admitted: AdmittedQuery<*>): Document = finiteDouble(
    Document(
        "\$let",
        Document("vars", Document("from", from.dateInput(admitted)).append("to", to.dateInput(admitted)))
            .append(
                "in",
                Document(
                    "\$cond",
                    listOf(
                        Document(
                            "\$and",
                            listOf(
                                Document("\$ne", listOf("\$\$from", null)),
                                Document("\$ne", listOf("\$\$to", null)),
                            ),
                        ),
                        Document(
                            "\$divide",
                            listOf(Document("\$subtract", listOf("\$\$to", "\$\$from")), unit.millis.toDouble()),
                        ),
                        null,
                    ),
                ),
            ),
    ),
)

/**
 * [operator] applied to [left] and [right] as a finite double: either operand `null`, or a zero divisor of
 * [AggregationExpressionOperator.DIVIDE], yields `null`. Record-level [AggregationExpression] and post-group
 * [me.ahoo.wow.api.query.DerivedExpression] arithmetic share this one guard.
 */
internal fun nullSafeBinary(operator: AggregationExpressionOperator, left: Any, right: Any): Document {
    val conditions = mutableListOf<Any>(
        Document("\$ne", listOf("\$\$left", null)),
        Document("\$ne", listOf("\$\$right", null)),
        Document("\$gte", listOf("\$\$left", -Double.MAX_VALUE)),
        Document("\$lte", listOf("\$\$left", Double.MAX_VALUE)),
        Document("\$gte", listOf("\$\$right", -Double.MAX_VALUE)),
        Document("\$lte", listOf("\$\$right", Double.MAX_VALUE)),
    )
    if (operator == AggregationExpressionOperator.DIVIDE) {
        conditions += Document("\$ne", listOf("\$\$right", 0.0))
    }
    return finiteDouble(
        Document(
            "\$let",
            Document("vars", Document("left", left).append("right", right))
                .append(
                    "in",
                    Document(
                        "\$cond",
                        listOf(
                            Document("\$and", conditions),
                            Document(operator.mongoOperator, listOf("\$\$left", "\$\$right")),
                            null,
                        ),
                    ),
                ),
        ),
    )
}

internal val AggregationExpressionOperator.mongoOperator: String
    get() = when (this) {
        AggregationExpressionOperator.ADD -> "\$add"
        AggregationExpressionOperator.SUBTRACT -> "\$subtract"
        AggregationExpressionOperator.MULTIPLY -> "\$multiply"
        AggregationExpressionOperator.DIVIDE -> "\$divide"
    }

internal fun finiteDouble(input: Any): Document = Document(
    "\$let",
    Document("vars", Document("value", input))
        .append(
            "in",
            Document(
                "\$cond",
                listOf(
                    Document(
                        "\$and",
                        listOf(
                            Document("\$ne", listOf("\$\$value", null)),
                            Document("\$gte", listOf("\$\$value", -Double.MAX_VALUE)),
                            Document("\$lte", listOf("\$\$value", Double.MAX_VALUE)),
                        ),
                    ),
                    "\$\$value",
                    null,
                ),
            ),
        ),
)

internal fun epochDate(physicalPath: String, timeUnit: TimeUnit): Document {
    val value = scalarOrSingleton("\$$physicalPath")
    return Document(
        "\$let",
        Document("vars", Document("value", value)).append(
            "in",
            Document(
                "\$cond",
                listOf(
                    Document("\$isNumber", "\$\$value"),
                    Document(
                        "\$let",
                        Document("vars", Document("epoch", convert("\$\$value", "long"))).append(
                            "in",
                            Document(
                                "\$cond",
                                listOf(
                                    Document(
                                        "\$and",
                                        listOf(
                                            Document("\$ne", listOf("\$\$epoch", null)),
                                            Document("\$eq", listOf("\$\$epoch", "\$\$value")),
                                        ),
                                    ),
                                    convert(timeUnit.toEpochMillis("\$\$epoch"), "date"),
                                    null,
                                ),
                            ),
                        ),
                    ),
                    null,
                ),
            ),
        ),
    )
}

private fun TimeUnit.toEpochMillis(epoch: String): Any = when (this) {
    TimeUnit.NANOSECONDS -> floorDivide(epoch, 1_000_000L)
    TimeUnit.MICROSECONDS -> floorDivide(epoch, 1_000L)
    TimeUnit.MILLISECONDS -> epoch
    TimeUnit.SECONDS -> multiplyToLong(epoch, 1_000L)
    TimeUnit.MINUTES -> multiplyToLong(epoch, 60_000L)
    TimeUnit.HOURS -> multiplyToLong(epoch, 3_600_000L)
    TimeUnit.DAYS -> multiplyToLong(epoch, 86_400_000L)
}

private fun floorDivide(epoch: String, divisor: Long): Document = convert(
    Document("\$floor", Document("\$divide", listOf(convert(epoch, "decimal"), divisor))),
    "long",
)

private fun multiplyToLong(epoch: String, multiplier: Long): Document = convert(
    Document("\$multiply", listOf(epoch, multiplier)),
    "long",
)

private fun numericInput(fieldReference: String): Document = Document(
    "\$cond",
    listOf(
        Document("\$isArray", fieldReference),
        Document(
            "\$let",
            Document(
                "vars",
                Document(
                    "values",
                    Document(
                        "\$filter",
                        Document("input", fieldReference)
                            .append("cond", Document("\$ne", listOf("\$\$this", null)))
                    )
                ),
            ).append("in", scalarOrSingleton("\$\$values")),
        ),
        fieldReference,
    ),
)

internal fun scalarOrSingleton(fieldReference: String): Document {
    val isSingleton = Document("\$eq", listOf(Document("\$size", fieldReference), 1))
    val singleton = Document(
        "\$cond",
        listOf(isSingleton, Document("\$arrayElemAt", listOf(fieldReference, 0)), null),
    )
    return Document("\$cond", listOf(Document("\$isArray", fieldReference), singleton, fieldReference))
}

internal fun convert(input: Any, type: String): Document = Document(
    "\$convert",
    Document("input", input)
        .append("to", type)
        .append("onError", null)
        .append("onNull", null),
)

internal fun List<Sort>.toBson(): Bson = Sorts.orderBy(
    map {
        when (it.direction) {
            Sort.Direction.ASC -> Sorts.ascending(it.field.path)
            Sort.Direction.DESC -> Sorts.descending(it.field.path)
        }
    }
)

internal val AggregationMetric.countAlias: String
    get() = "__wow_value_count_$alias"
