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

import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.DeletionState
import me.ahoo.wow.api.query.FilterOperator
import me.ahoo.wow.api.query.SearchMode
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.StringComparison
import me.ahoo.wow.api.query.TotalMode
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
 * The JSON Schemas of `POST /{context}/{aggregate}/{model}/query` and dataset queries: the discriminated
 * [WowSchemas.QUERY_REQUEST] union (`list`, `paged`, `cursor`, `single`, `count`, `aggregate`), its filter expression
 * tree, projection, sort and pagination types, matching `QueryBodies` and `QueryProtocolJson`.
 */
internal object QueryRequestSchemas {
    const val LIST_QUERY_REQUEST: String = "wow.ListQueryRequest"
    const val PAGED_QUERY_REQUEST: String = "wow.PagedQueryRequest"
    const val CURSOR_QUERY_REQUEST: String = "wow.CursorQueryRequest"
    const val SINGLE_QUERY_REQUEST: String = "wow.SingleQueryRequest"
    const val COUNT_QUERY_REQUEST: String = "wow.CountQueryRequest"
    const val AGGREGATION_QUERY_REQUEST: String = "wow.AggregationQueryRequest"
    const val FILTER_EXPRESSION: String = "wow.FilterExpression"
    const val PROJECTION: String = "wow.Projection"
    const val SORT: String = "wow.Sort"
    const val PAGINATION: String = "wow.Pagination"

    internal val COMPARISON_OPERATORS = WireNames.namesOf<ComparisonOperator>()
    internal val SORT_DIRECTIONS = WireNames.namesOf<Sort.Direction>()
    internal val POSITIVE_INT: Map<String, Any?> get() = obj("type" to "integer", "minimum" to 1)
    internal val NULLABLE_POSITIVE_INT: Map<String, Any?>
        get() = obj("type" to listOf("integer", "null"), "minimum" to 1)

    private val STRING: Map<String, Any?> get() = type("string")
    private val NULLABLE_STRING: Map<String, Any?> get() = type("string", nullable = true)
    private val NUMBER: Map<String, Any?> get() = type("number")
    private val NON_NULL_SCALAR: Map<String, Any?> get() = obj("type" to listOf("string", "number", "boolean"))
    private val SCALAR: Map<String, Any?> get() = obj("type" to listOf("string", "number", "boolean", "null"))

    /** Every query request schema component, in declaration order. */
    fun all(): Map<String, Any?> = linkedMapOf(
        WowSchemas.QUERY_REQUEST to queryRequest(),
        LIST_QUERY_REQUEST to listQuery(),
        PAGED_QUERY_REQUEST to pagedQuery(),
        CURSOR_QUERY_REQUEST to cursorQuery(),
        SINGLE_QUERY_REQUEST to singleQuery(),
        COUNT_QUERY_REQUEST to countQuery(),
        AGGREGATION_QUERY_REQUEST to aggregationQuery(),
        FILTER_EXPRESSION to filterExpression(),
        PROJECTION to projection(),
        SORT to sort(),
        PAGINATION to pagination(),
    ) + AggregationSchemas.all()

    private fun queryRequest(): Map<String, Any?> = obj(
        "description" to "A query request discriminated by `kind`: `list`, `paged`, `cursor`, `single`, `count` or " +
            "`aggregate`.",
        "oneOf" to listOf(
            schemaRef(LIST_QUERY_REQUEST),
            schemaRef(PAGED_QUERY_REQUEST),
            schemaRef(CURSOR_QUERY_REQUEST),
            schemaRef(SINGLE_QUERY_REQUEST),
            schemaRef(COUNT_QUERY_REQUEST),
            schemaRef(AGGREGATION_QUERY_REQUEST),
        ),
        "discriminator" to obj(
            "propertyName" to "kind",
            "mapping" to linkedMapOf(
                "list" to schemaRef(LIST_QUERY_REQUEST).getValue(Json.REF),
                "paged" to schemaRef(PAGED_QUERY_REQUEST).getValue(Json.REF),
                "cursor" to schemaRef(CURSOR_QUERY_REQUEST).getValue(Json.REF),
                "single" to schemaRef(SINGLE_QUERY_REQUEST).getValue(Json.REF),
                "count" to schemaRef(COUNT_QUERY_REQUEST).getValue(Json.REF),
                "aggregate" to schemaRef(AGGREGATION_QUERY_REQUEST).getValue(Json.REF),
            ),
        ),
    )

    private fun sortArray(): Map<String, Any?> = array(schemaRef(SORT)) + obj("maxItems" to Sort.MAX_FIELDS)

    private fun listQuery(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "kind" to constString("list"),
            "filter" to schemaRef(FILTER_EXPRESSION),
            "projection" to schemaRef(PROJECTION),
            "sort" to sortArray(),
            "limit" to NULLABLE_POSITIVE_INT,
        ),
        listOf("kind"),
        "A `list` query: the matching records up to `limit` (the server's default when absent or null).",
    )

    private fun pagedQuery(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "kind" to constString("paged"),
            "filter" to schemaRef(FILTER_EXPRESSION),
            "projection" to schemaRef(PROJECTION),
            "sort" to sortArray(),
            "pagination" to schemaRef(PAGINATION),
            "total" to enumString(WireNames.namesOf<TotalMode>()),
        ),
        listOf("kind"),
        "A `paged` query: one numbered page and how its total is counted (`bounded` by default).",
    )

    private fun cursorQuery(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "kind" to constString("cursor"),
            "filter" to schemaRef(FILTER_EXPRESSION),
            "projection" to schemaRef(PROJECTION),
            "sort" to sortArray(),
            "size" to NULLABLE_POSITIVE_INT,
            "cursor" to NULLABLE_STRING,
        ),
        listOf("kind"),
        "A `cursor` query: one forward-only page after `cursor`.",
    )

    private fun singleQuery(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "kind" to constString("single"),
            "filter" to schemaRef(FILTER_EXPRESSION),
            "projection" to schemaRef(PROJECTION),
            "sort" to sortArray(),
        ),
        listOf("kind"),
        "A `single` query: the first matching record, or 404 `wow.query.not-found`.",
    )

    private fun countQuery(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "kind" to constString("count"),
            "filter" to schemaRef(FILTER_EXPRESSION),
            "limit" to NULLABLE_POSITIVE_INT,
        ),
        listOf("kind"),
        "A `count` query: how many records match, up to `limit`.",
    )

    private fun aggregationQuery(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "kind" to constString("aggregate"),
            "filter" to schemaRef(FILTER_EXPRESSION),
            "elements" to array(schemaRef(AggregationSchemas.AGGREGATION_ELEMENT)) +
                obj("maxItems" to AggregationQuery.MAX_ELEMENTS),
            "groupBy" to array(schemaRef(AggregationSchemas.AGGREGATION_GROUP)) +
                obj("maxItems" to AggregationQuery.MAX_GROUPS),
            "metrics" to array(schemaRef(AggregationSchemas.AGGREGATION_METRIC)) + obj(
                "minItems" to 1,
                "maxItems" to AggregationQuery.MAX_METRICS,
            ),
            "sort" to sortArray(),
            "limit" to obj("type" to "integer", "minimum" to 1, "maximum" to AggregationQuery.MAX_LIMIT),
            "having" to nullable(schemaRef(AggregationSchemas.HAVING_EXPRESSION)),
        ),
        listOf("kind", "metrics"),
        "An `aggregate` query: groups and metrics over matching records or expanded array elements.",
    )

    private fun projection(): Map<String, Any?> = closedObject(
        linkedMapOf("include" to array(STRING), "exclude" to array(STRING)),
        description = "Which field paths to include or leave out of each record.",
    )

    private fun sort(): Map<String, Any?> = closedObject(
        linkedMapOf("field" to STRING, "direction" to enumString(SORT_DIRECTIONS)),
        listOf("field", "direction"),
        "One ordering criterion: a field path (or group/metric alias in an aggregation) and its direction.",
    )

    private fun pagination(): Map<String, Any?> = closedObject(
        linkedMapOf("index" to POSITIVE_INT, "size" to POSITIVE_INT),
        description = "The 1-based page `index` and page `size` (defaults to index 1, size 10).",
    )

    private fun filterExpression(): Map<String, Any?> = obj(
        "description" to "A filter expression of the query protocol, discriminated by `op`.",
        "oneOf" to listOf(
            matchFilter(),
            metadataValueFilter(),
            metadataValuesFilter(),
            logicalFilter(),
            equalityFilter(),
            comparisonFilter(),
            stringFilter(),
            collectionFilter(),
            betweenFilter(),
            presenceFilter(),
            deletionFilter(),
            elementMatchFilter(),
            searchFilter(),
            calendarFilter(),
            beforeTodayFilter(),
            daysFilter(),
            nowFilter(),
            expressionFilter(),
        ),
    )

    private fun matchFilter(): Map<String, Any?> = closedObject(
        linkedMapOf("op" to ops(FilterOperator.MATCH_ALL, FilterOperator.MATCH_NONE)),
        listOf("op"),
    )

    private fun metadataValueFilter(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "op" to ops(
                FilterOperator.ID,
                FilterOperator.AGGREGATE_ID,
                FilterOperator.TENANT_ID,
                FilterOperator.OWNER_ID,
                FilterOperator.SPACE_ID,
            ),
            "value" to STRING,
        ),
        listOf("op", "value"),
    )

    private fun metadataValuesFilter(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "op" to ops(FilterOperator.IDS, FilterOperator.AGGREGATE_IDS),
            "values" to array(STRING) + obj("minItems" to 1),
        ),
        listOf("op", "values"),
    )

    private fun logicalFilter(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "op" to ops(FilterOperator.AND, FilterOperator.OR, FilterOperator.NOR),
            "operands" to array(schemaRef(FILTER_EXPRESSION)) + obj("minItems" to 1),
        ),
        listOf("op", "operands"),
    )

    private fun equalityFilter(): Map<String, Any?> = closedObject(
        linkedMapOf("op" to ops(FilterOperator.EQ, FilterOperator.NE), "field" to STRING, "value" to SCALAR),
        listOf("op", "field", "value"),
    )

    private fun comparisonFilter(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "op" to ops(FilterOperator.GT, FilterOperator.GTE, FilterOperator.LT, FilterOperator.LTE),
            "field" to STRING,
            "value" to NON_NULL_SCALAR,
        ),
        listOf("op", "field", "value"),
    )

    private fun stringFilter(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "op" to ops(FilterOperator.CONTAINS, FilterOperator.STARTS_WITH, FilterOperator.ENDS_WITH),
            "field" to STRING,
            "value" to STRING,
            "stringComparison" to enumString(WireNames.namesOf<StringComparison>()),
        ),
        listOf("op", "field", "value"),
    )

    private fun collectionFilter(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "op" to ops(FilterOperator.IN, FilterOperator.NOT_IN, FilterOperator.CONTAINS_ALL),
            "field" to STRING,
            "values" to array(NON_NULL_SCALAR) + obj("minItems" to 1),
        ),
        listOf("op", "field", "values"),
    )

    private fun betweenFilter(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "op" to constString(WireNames.of(FilterOperator.BETWEEN)),
            "field" to STRING,
            "lowerBound" to NON_NULL_SCALAR,
            "upperBound" to NON_NULL_SCALAR,
        ),
        listOf("op", "field", "lowerBound", "upperBound"),
    )

    private fun presenceFilter(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "op" to ops(
                FilterOperator.IS_EMPTY,
                FilterOperator.IS_EMPTY_STRING,
                FilterOperator.IS_NOT_EMPTY_STRING,
                FilterOperator.IS_NULL,
                FilterOperator.IS_NOT_NULL,
                FilterOperator.EXISTS,
                FilterOperator.NOT_EXISTS,
            ),
            "field" to STRING,
        ),
        listOf("op", "field"),
    )

    private fun deletionFilter(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "op" to constString(WireNames.of(FilterOperator.DELETION)),
            "state" to enumString(WireNames.namesOf<DeletionState>()),
        ),
        listOf("op", "state"),
    )

    private fun elementMatchFilter(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "op" to constString(WireNames.of(FilterOperator.ELEMENT_MATCH)),
            "field" to STRING,
            "predicate" to schemaRef(FILTER_EXPRESSION),
        ),
        listOf("op", "field", "predicate"),
    )

    private fun searchFilter(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "op" to constString(WireNames.of(FilterOperator.SEARCH)),
            "query" to STRING,
            "fields" to array(STRING),
            "mode" to enumString(WireNames.namesOf<SearchMode>()),
        ),
        listOf("op", "query"),
    )

    private fun calendarFilter(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "op" to ops(
                FilterOperator.TODAY,
                FilterOperator.YESTERDAY,
                FilterOperator.TOMORROW,
                FilterOperator.THIS_WEEK,
                FilterOperator.NEXT_WEEK,
                FilterOperator.LAST_WEEK,
                FilterOperator.THIS_MONTH,
                FilterOperator.NEXT_MONTH,
                FilterOperator.LAST_MONTH,
                FilterOperator.THIS_YEAR,
                FilterOperator.NEXT_YEAR,
                FilterOperator.LAST_YEAR,
            ),
            "field" to STRING,
            "timeZone" to NULLABLE_STRING,
        ),
        listOf("op", "field"),
    )

    private fun beforeTodayFilter(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "op" to constString(WireNames.of(FilterOperator.BEFORE_TODAY)),
            "field" to STRING,
            "time" to STRING,
            "timeZone" to NULLABLE_STRING,
        ),
        listOf("op", "field", "time"),
    )

    private fun daysFilter(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "op" to ops(FilterOperator.RECENT_DAYS, FilterOperator.EARLIER_DAYS),
            "field" to STRING,
            "days" to POSITIVE_INT,
            "timeZone" to NULLABLE_STRING,
        ),
        listOf("op", "field", "days"),
    )

    private fun nowFilter(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "op" to ops(FilterOperator.BEFORE_NOW, FilterOperator.AFTER_NOW),
            "field" to STRING,
            "offset" to STRING,
            "timeZone" to NULLABLE_STRING,
        ),
        listOf("op", "field"),
    )

    private fun expressionFilter(): Map<String, Any?> = closedObject(
        linkedMapOf(
            "op" to constString(WireNames.of(FilterOperator.EXPRESSION)),
            "expression" to schemaRef(AggregationSchemas.AGGREGATION_EXPRESSION),
            "comparison" to enumString(COMPARISON_OPERATORS),
            "value" to NUMBER,
        ),
        listOf("op", "expression", "comparison", "value"),
    )

    private fun ops(vararg operators: FilterOperator): Map<String, Any?> = enumString(operators.map(WireNames::of))
}
