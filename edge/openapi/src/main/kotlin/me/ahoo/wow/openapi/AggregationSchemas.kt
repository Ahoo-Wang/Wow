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

package me.ahoo.wow.openapi

import me.ahoo.wow.api.query.AggregationDatePart
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroupScope
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.DateDiffUnit
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.RunningFunction
import me.ahoo.wow.api.query.WindowFunction
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.openapi.Json.array
import me.ahoo.wow.openapi.Json.closedObject
import me.ahoo.wow.openapi.Json.constString
import me.ahoo.wow.openapi.Json.enumString
import me.ahoo.wow.openapi.Json.nullable
import me.ahoo.wow.openapi.Json.obj
import me.ahoo.wow.openapi.Json.schemaRef
import me.ahoo.wow.openapi.Json.type

/**
 * The JSON Schemas of the aggregation query protocol: elements, arithmetic expressions, groups, metrics,
 * derived expressions and windows, and `having` clauses, matching `AggregationJson`.
 */
internal object AggregationSchemas {
    const val AGGREGATION_ELEMENT: String = "wow.AggregationElement"
    const val AGGREGATION_EXPRESSION: String = "wow.AggregationExpression"
    const val AGGREGATION_GROUP: String = "wow.AggregationGroup"
    const val AGGREGATION_METRIC: String = "wow.AggregationMetric"
    const val DERIVED_EXPRESSION: String = "wow.DerivedExpression"
    const val HAVING_EXPRESSION: String = "wow.HavingExpression"

    private val STRING: Map<String, Any?> get() = type("string")
    private val NULLABLE_STRING: Map<String, Any?> get() = type("string", nullable = true)
    private val NUMBER: Map<String, Any?> get() = type("number")
    private val BOOLEAN: Map<String, Any?> get() = type("boolean")

    private val ARITHMETIC_OPERATORS = WireNames.namesOf<AggregationExpressionOperator>()
    private val DATE_UNITS = WireNames.namesOf<AggregationDateUnit>()
    private val DATE_PARTS = WireNames.namesOf<AggregationDatePart>()
    private val DATE_DIFF_UNITS = WireNames.namesOf<DateDiffUnit>()
    private val GROUP_SCOPES = WireNames.namesOf<AggregationGroupScope>()
    private val AGGREGATION_FUNCTIONS = WireNames.namesOf<AggregationFunction>()

    /** Every aggregation schema component, in declaration order. */
    fun all(): Map<String, Any?> = linkedMapOf(
        AGGREGATION_ELEMENT to aggregationElement(),
        AGGREGATION_EXPRESSION to aggregationExpression(),
        AGGREGATION_GROUP to aggregationGroup(),
        AGGREGATION_METRIC to aggregationMetric(),
        DERIVED_EXPRESSION to derivedExpression(),
        HAVING_EXPRESSION to havingExpression(),
    )

    private fun aggregationElement(): Map<String, Any?> = closedObject(
        linkedMapOf("path" to STRING, "filter" to schemaRef(QueryRequestSchemas.FILTER_EXPRESSION)),
        listOf("path"),
        "An array field whose elements an aggregation expands instead of the root records.",
    )

    private fun aggregationExpression(): Map<String, Any?> = obj(
        "description" to "Per-row arithmetic over fields, constants and time differences (`type` defaults to " +
            "`field`; at most ${AggregationQuery.MAX_EXPRESSION_DEPTH} levels deep and " +
            "${AggregationQuery.MAX_EXPRESSION_NODES} nodes).",
        "oneOf" to listOf(
            closedObject(
                linkedMapOf("type" to constString("field"), "field" to STRING),
                listOf("field"),
            ),
            closedObject(
                linkedMapOf("type" to constString("constant"), "value" to NUMBER),
                listOf("type", "value"),
            ),
            closedObject(
                linkedMapOf(
                    "type" to constString("binary"),
                    "operator" to enumString(ARITHMETIC_OPERATORS),
                    "left" to schemaRef(AGGREGATION_EXPRESSION),
                    "right" to schemaRef(AGGREGATION_EXPRESSION),
                ),
                listOf("type", "operator", "left", "right"),
            ),
            closedObject(
                linkedMapOf(
                    "type" to constString("date-diff"),
                    "from" to STRING,
                    "to" to STRING,
                    "unit" to enumString(DATE_DIFF_UNITS),
                ),
                listOf("type", "from", "to", "unit"),
            ),
        ),
    )

    private fun fieldOrExpression(): List<Map<String, Any?>> = listOf(
        obj(
            "required" to listOf("field"),
            "properties" to linkedMapOf("field" to STRING, "expression" to type("null")),
        ),
        obj(
            "required" to listOf("expression"),
            "properties" to linkedMapOf("expression" to type("object"), "field" to type("null")),
        ),
    )

    private fun aggregationGroup(): Map<String, Any?> = obj(
        "description" to "One dimension of an aggregation's `groupBy`, discriminated by `type`.",
        "oneOf" to listOf(termsGroup(), histogramGroup(), dateHistogramGroup(), datePartGroup()),
    )

    private fun termsGroup(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "type" to constString("terms"),
            "field" to NULLABLE_STRING,
            "expression" to nullable(schemaRef(AGGREGATION_EXPRESSION)),
            "alias" to STRING,
            "missingKey" to NULLABLE_STRING,
            "scope" to nullable(enumString(GROUP_SCOPES)),
        ),
        listOf("type", "alias"),
    ) + ("oneOf" to fieldOrExpression())

    private fun histogramGroup(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "type" to constString("histogram"),
            "field" to NULLABLE_STRING,
            "expression" to nullable(schemaRef(AGGREGATION_EXPRESSION)),
            "interval" to obj("type" to "number", "exclusiveMinimum" to 0),
            "alias" to STRING,
            "scope" to nullable(enumString(GROUP_SCOPES)),
        ),
        listOf("type", "interval", "alias"),
    ) + ("oneOf" to fieldOrExpression())

    private fun dateHistogramGroup(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "type" to constString("date-histogram"),
            "field" to STRING,
            "unit" to enumString(DATE_UNITS),
            "alias" to STRING,
            "timeZone" to NULLABLE_STRING,
            "dense" to BOOLEAN,
            "scope" to nullable(enumString(GROUP_SCOPES)),
        ),
        listOf("type", "field", "unit", "alias"),
    )

    private fun datePartGroup(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "type" to constString("date-part"),
            "field" to STRING,
            "part" to enumString(DATE_PARTS),
            "alias" to STRING,
            "timeZone" to NULLABLE_STRING,
            "dense" to BOOLEAN,
            "scope" to nullable(enumString(GROUP_SCOPES)),
        ),
        listOf("type", "field", "part", "alias"),
    )

    private fun aggregationMetric(): Map<String, Any?> = obj(
        "description" to "One column computed per group in an aggregation, discriminated by `type`.",
        "oneOf" to listOf(
            countMetric(),
            numericMetric(),
            anyMetric(),
            distinctCountMetric(),
            percentileMetric(),
            derivedMetric(),
            edgeMetric(),
        ),
    )

    private fun countMetric(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "type" to constString("count"),
            "alias" to STRING,
            "filter" to schemaRef(QueryRequestSchemas.FILTER_EXPRESSION),
        ),
        listOf("type", "alias"),
    )

    private fun numericMetric(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "type" to constString("numeric"),
            "function" to enumString(AGGREGATION_FUNCTIONS),
            "expression" to schemaRef(AGGREGATION_EXPRESSION),
            "alias" to STRING,
            "filter" to schemaRef(QueryRequestSchemas.FILTER_EXPRESSION),
        ),
        listOf("type", "function", "expression", "alias"),
    )

    private fun anyMetric(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "type" to constString("any"),
            "field" to STRING,
            "alias" to STRING,
            "filter" to schemaRef(QueryRequestSchemas.FILTER_EXPRESSION),
        ),
        listOf("type", "field", "alias"),
    )

    private fun distinctCountMetric(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "type" to constString("distinct-count"),
            "expression" to schemaRef(AGGREGATION_EXPRESSION),
            "alias" to STRING,
            "filter" to schemaRef(QueryRequestSchemas.FILTER_EXPRESSION),
        ),
        listOf("type", "expression", "alias"),
    )

    private fun percentileMetric(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "type" to constString("percentile"),
            "expression" to schemaRef(AGGREGATION_EXPRESSION),
            "percentile" to obj("type" to "number", "exclusiveMinimum" to 0, "exclusiveMaximum" to 100),
            "alias" to STRING,
            "filter" to schemaRef(QueryRequestSchemas.FILTER_EXPRESSION),
        ),
        listOf("type", "expression", "percentile", "alias"),
    )

    private fun derivedMetric(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "type" to constString("derived"),
            "alias" to STRING,
            "expression" to schemaRef(DERIVED_EXPRESSION),
        ),
        listOf("type", "alias", "expression"),
    )

    private fun edgeMetric(): Map<String, Any?> = closedObject(
        linkedMapOf(
            // No wire enum: sealed subtypes AggregationMetric.First and AggregationMetric.Last.
            "type" to enumString(listOf("first", "last")),
            "field" to STRING,
            "orderBy" to NULLABLE_STRING,
            "alias" to STRING,
            "filter" to schemaRef(QueryRequestSchemas.FILTER_EXPRESSION),
        ),
        listOf("type", "field", "alias"),
    )

    private fun derivedExpression(): Map<String, Any?> = obj(
        "description" to "Post-aggregation arithmetic and window functions over earlier metrics, discriminated by " +
            "`type` (at most ${AggregationQuery.MAX_EXPRESSION_DEPTH} levels deep, " +
            "${AggregationQuery.MAX_EXPRESSION_NODES} nodes and ${DerivedExpression.MAX_WINDOWS} windows per " +
            "aggregation).",
        "oneOf" to listOf(
            closedObject(
                linkedMapOf("type" to constString("metric-ref"), "metric" to STRING),
                listOf("type", "metric"),
            ),
            closedObject(
                linkedMapOf("type" to constString("constant"), "value" to NUMBER),
                listOf("type", "value"),
            ),
            closedObject(
                linkedMapOf(
                    "type" to constString("binary"),
                    "operator" to enumString(ARITHMETIC_OPERATORS),
                    "left" to schemaRef(DERIVED_EXPRESSION),
                    "right" to schemaRef(DERIVED_EXPRESSION),
                ),
                listOf("type", "operator", "left", "right"),
            ),
            totalWindow(),
            runningWindow(),
            previousWindow(),
            rankWindow(),
        ),
    )

    private fun totalWindow(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "type" to constString(WireNames.of(WindowFunction.TOTAL)),
            "metric" to STRING,
            "within" to array(STRING),
        ),
        listOf("type", "metric"),
    )

    private fun runningWindow(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "type" to constString(WireNames.of(WindowFunction.RUNNING)),
            "metric" to STRING,
            "order" to schemaRef(QueryRequestSchemas.SORT),
            "within" to array(STRING),
            "frame" to obj(
                "type" to listOf("integer", "null"),
                "minimum" to 1,
                "maximum" to DerivedExpression.MAX_FRAME,
            ),
            "function" to enumString(WireNames.namesOf<RunningFunction>()),
        ),
        listOf("type", "metric", "order"),
    )

    private fun previousWindow(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "type" to constString(WireNames.of(WindowFunction.PREVIOUS)),
            "metric" to STRING,
            "along" to STRING,
            "shift" to obj("type" to "integer", "minimum" to 1, "maximum" to DerivedExpression.MAX_SHIFT),
            "period" to nullable(enumString(DATE_UNITS)),
        ),
        listOf("type", "metric", "along"),
    )

    private fun rankWindow(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "type" to constString(WireNames.of(WindowFunction.RANK)),
            "metric" to STRING,
            "within" to array(STRING),
            "direction" to enumString(QueryRequestSchemas.SORT_DIRECTIONS),
        ),
        listOf("type", "metric"),
    )

    private fun havingExpression(): Map<String, Any?> = obj(
        "description" to "Filters grouped aggregation rows by their metric aliases, discriminated by `type`.",
        "oneOf" to listOf(
            closedObject(
                linkedMapOf(
                    "type" to constString("condition"),
                    "metric" to STRING,
                    "operator" to enumString(QueryRequestSchemas.COMPARISON_OPERATORS),
                    "value" to NUMBER,
                ),
                listOf("type", "metric", "operator", "value"),
            ),
            closedObject(
                linkedMapOf(
                    "type" to constString("between"),
                    "metric" to STRING,
                    "lower" to NUMBER,
                    "upper" to NUMBER,
                ),
                listOf("type", "metric", "lower", "upper"),
            ),
            closedObject(
                linkedMapOf(
                    "type" to constString("in"),
                    "metric" to STRING,
                    "values" to array(NUMBER) + obj("minItems" to 1),
                ),
                listOf("type", "metric", "values"),
            ),
            closedObject(
                linkedMapOf("type" to constString("is-null"), "metric" to STRING, "negated" to BOOLEAN),
                listOf("type", "metric"),
            ),
            closedObject(
                linkedMapOf(
                    // No wire enum: sealed subtypes HavingExpression.And and HavingExpression.Or.
                    "type" to enumString(listOf("and", "or")),
                    "operands" to array(schemaRef(HAVING_EXPRESSION)) + obj("minItems" to 1),
                ),
                listOf("type", "operands"),
            ),
        ),
    )
}
