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
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.DateDiffUnit
import me.ahoo.wow.api.query.DeletionState
import me.ahoo.wow.api.query.FilterOperator
import me.ahoo.wow.api.query.PagingMode
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.SearchMode
import me.ahoo.wow.api.query.WindowFunction
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.openapi.Json.array
import me.ahoo.wow.openapi.Json.constString
import me.ahoo.wow.openapi.Json.enumString
import me.ahoo.wow.openapi.Json.obj
import me.ahoo.wow.openapi.Json.objectSchema
import me.ahoo.wow.openapi.Json.open
import me.ahoo.wow.openapi.Json.schemaRef
import me.ahoo.wow.openapi.Json.type
import java.util.concurrent.TimeUnit

/**
 * The JSON Schemas of `GET /{context}/{aggregate}/{model}/query` and `GET /wow/dataset/{context}/{dataset}/query`:
 * [WowSchemas.QUERY_DESCRIPTOR] (`QueryModelDescriptor`) and its nested descriptors, keeping open vocabularies
 * extensible for later minor releases ([Json.open]).
 */
internal object QueryDescriptorSchemas {
    private const val RECORD_DESCRIPTOR = "wow.RecordDescriptor"
    private const val STREAM_DESCRIPTOR = "wow.StreamDescriptor"
    private const val SEARCH_DESCRIPTOR = "wow.SearchDescriptor"
    private const val LIMITS_DESCRIPTOR = "wow.LimitsDescriptor"
    private const val AGGREGATION_LIMITS_DESCRIPTOR = "wow.AggregationLimitsDescriptor"
    private const val ANALYSIS_DESCRIPTOR = "wow.AnalysisDescriptor"
    private const val HAVING_DESCRIPTOR = "wow.HavingDescriptor"
    private const val ANALYSIS_SORT_DESCRIPTOR = "wow.AnalysisSortDescriptor"
    private const val NUMERIC_ROUNDING_DESCRIPTOR = "wow.NumericRoundingDescriptor"
    private const val FIELD_DESCRIPTOR = "wow.FieldDescriptor"
    private const val ENUM_VALUE_DESCRIPTOR = "wow.EnumValueDescriptor"
    private const val SENSITIVITY_DESCRIPTOR = "wow.SensitivityDescriptor"
    private const val FIELD_FILTER_DESCRIPTOR = "wow.FieldFilterDescriptor"
    private const val FIELD_SORT_DESCRIPTOR = "wow.FieldSortDescriptor"
    private const val FIELD_AGGREGATE_DESCRIPTOR = "wow.FieldAggregateDescriptor"
    private const val ELEMENT_DESCRIPTOR = "wow.ElementDescriptor"
    private const val DYNAMIC_FIELD_DESCRIPTOR = "wow.DynamicFieldDescriptor"
    private const val CONSTRAINT_DESCRIPTOR = "wow.ConstraintDescriptor"
    private const val SEMANTIC_METRIC_DESCRIPTOR = "wow.SemanticMetricDescriptor"
    private const val DATASET_ACCESS_DESCRIPTOR = "wow.DatasetAccessDescriptor"
    private const val QUERY_SEMANTIC_TYPE = "wow.QuerySemanticType"
    private const val QUERY_DEPRECATION = "wow.QueryDeprecation"

    private const val MAX_NUMERIC_SCALE = 34

    private val STRING: Map<String, Any?> get() = type("string")
    private val INTEGER: Map<String, Any?> get() = type("integer")
    private val NULLABLE_INTEGER: Map<String, Any?> get() = type("integer", nullable = true)
    private val BOOLEAN: Map<String, Any?> get() = type("boolean")

    private val PAGING_MODES = WireNames.namesOf<PagingMode>()
    private val SEARCH_MODES = WireNames.namesOf<SearchMode>()
    private val AGGREGATION_FUNCTIONS = WireNames.namesOf<AggregationFunction>()
    private val DATE_UNITS = WireNames.namesOf<AggregationDateUnit>()
    private val DATE_PARTS = WireNames.namesOf<AggregationDatePart>()
    private val DATE_DIFF_UNITS = WireNames.namesOf<DateDiffUnit>()
    private val WINDOW_FUNCTIONS = WireNames.namesOf<WindowFunction>()
    private val VALUE_KINDS = WireNames.namesOf<QueryValueKind>()
    private val SENSITIVITY_LEVELS = WireNames.namesOf<SensitivityLevel>()
    private val TIME_UNITS = WireNames.namesOf<TimeUnit>()
    private val FILTER_OPERATORS = WireNames.namesOf<FilterOperator>()

    // No wire enum in :manifest / :query-api (QueryModel lives in :query).
    private val QUERY_MODELS = listOf("snapshot", "events", "dataset")

    // No wire enum in :manifest / :query-api (MetricSpec lives in :query).
    private val METRIC_TYPES = listOf(
        "count",
        "numeric",
        "any",
        "distinct-count",
        "percentile",
        "derived",
        "first",
        "last",
    )

    // No wire enum in :manifest / :query-api (GroupSpec lives in :query).
    private val GROUP_TYPES = listOf("terms", "histogram", "date-histogram", "date-part")

    // No wire enum in :manifest / :query-api (QueryValueType lives in :query).
    private val VALUE_TYPES = listOf("string", "integer", "decimal", "boolean", "object")

    // No wire enum in :manifest / :query-api (SystemField and FieldDescriptor constants live in :query).
    private val FIELD_ROLES = listOf(
        "identity",
        "aggregate-id",
        "tenant-id",
        "owner-id",
        "space-id",
        "deleted",
        "event-time",
        "first-event-time",
    )

    // No wire enum in :manifest / :query-api (ConstraintDescriptor and UnpinnedEventsPolicy constants live in :query).
    private val CONSTRAINT_TYPES = listOf(
        "cursor-unique-sort",
        "count-requires-filter",
        "starts-with-requires-prefix",
        "nor-refused",
        "sort-starts-indexed",
        "parallel-array-sort",
        "null-or-empty-as-missing",
        "array-equality",
        "overlong-keyword-skipped",
        "computed-overflow-omitted",
        "aggregate-required",
    )

    // No wire enum in :manifest / :query-api (NumericArithmetic lives in :query).
    private val NUMERIC_ARITHMETICS = listOf("double", "decimal128")

    // No wire enum in :manifest / :query-api (QuerySemanticType sealed hierarchy lives in :query).
    private val SEMANTIC_TYPES = listOf(
        "temporal-date",
        "temporal-epoch",
        "temporal-formatted",
        "decimal",
        "money",
        "duration",
        "reference",
    )

    /** Every capability descriptor schema component, in declaration order. */
    fun all(): Map<String, Any?> = linkedMapOf(
        WowSchemas.QUERY_DESCRIPTOR to queryDescriptor(),
        RECORD_DESCRIPTOR to recordDescriptor(),
        STREAM_DESCRIPTOR to streamDescriptor(),
        SEARCH_DESCRIPTOR to searchDescriptor(),
        LIMITS_DESCRIPTOR to limitsDescriptor(),
        AGGREGATION_LIMITS_DESCRIPTOR to aggregationLimitsDescriptor(),
        ANALYSIS_DESCRIPTOR to analysisDescriptor(),
        HAVING_DESCRIPTOR to havingDescriptor(),
        ANALYSIS_SORT_DESCRIPTOR to analysisSortDescriptor(),
        NUMERIC_ROUNDING_DESCRIPTOR to numericRoundingDescriptor(),
        FIELD_DESCRIPTOR to fieldDescriptor(),
        ENUM_VALUE_DESCRIPTOR to enumValueDescriptor(),
        SENSITIVITY_DESCRIPTOR to sensitivityDescriptor(),
        FIELD_FILTER_DESCRIPTOR to fieldFilterDescriptor(),
        FIELD_SORT_DESCRIPTOR to fieldSortDescriptor(),
        FIELD_AGGREGATE_DESCRIPTOR to fieldAggregateDescriptor(),
        ELEMENT_DESCRIPTOR to elementDescriptor(),
        DYNAMIC_FIELD_DESCRIPTOR to dynamicFieldDescriptor(),
        CONSTRAINT_DESCRIPTOR to constraintDescriptor(),
        SEMANTIC_METRIC_DESCRIPTOR to semanticMetricDescriptor(),
        DATASET_ACCESS_DESCRIPTOR to datasetAccessDescriptor(),
        QUERY_SEMANTIC_TYPE to querySemanticType(),
        QUERY_DEPRECATION to queryDeprecation(),
    )

    private fun queryDescriptor(): Map<String, Any?> = objectSchema(
        linkedMapOf(
            "model" to open(QUERY_MODELS, "The query model this descriptor describes."),
            "version" to STRING,
            "timeZone" to STRING,
            "record" to schemaRef(RECORD_DESCRIPTOR),
            "limits" to schemaRef(LIMITS_DESCRIPTOR),
            "analysis" to schemaRef(ANALYSIS_DESCRIPTOR),
            "fields" to array(schemaRef(FIELD_DESCRIPTOR)),
            "elements" to array(schemaRef(ELEMENT_DESCRIPTOR)),
            "dynamic" to array(schemaRef(DYNAMIC_FIELD_DESCRIPTOR)),
            "constraints" to array(schemaRef(CONSTRAINT_DESCRIPTOR)),
            "metrics" to array(schemaRef(SEMANTIC_METRIC_DESCRIPTOR)),
            "access" to schemaRef(DATASET_ACCESS_DESCRIPTOR),
        ),
        listOf(
            "model",
            "version",
            "timeZone",
            "record",
            "limits",
            "analysis",
            "fields",
            "elements",
            "dynamic",
            "constraints",
        ),
        "What the query model can do on the backend the node runs: operations, fields and limits.",
    )

    private fun recordDescriptor(): Map<String, Any?> = objectSchema(
        linkedMapOf(
            "identity" to STRING,
            "paging" to array(open(PAGING_MODES, "A paging mode the model supports.")),
            "defaultScope" to enumString(WireNames.namesOf<DeletionState>()),
            "rootOperators" to array(open(FILTER_OPERATORS, "A root-level filter operator.")),
            "search" to schemaRef(SEARCH_DESCRIPTOR),
            "stream" to schemaRef(STREAM_DESCRIPTOR),
        ),
        listOf("identity", "paging", "rootOperators", "stream"),
        "What holds for the model's records as a whole.",
    )

    private fun streamDescriptor(): Map<String, Any?> = objectSchema(
        linkedMapOf("resumable" to BOOLEAN),
        listOf("resumable"),
        "How a streamed `list` behaves on this backend.",
    )

    private fun searchDescriptor(): Map<String, Any?> = objectSchema(
        linkedMapOf(
            "modes" to array(open(SEARCH_MODES, "A full-text search mode.")),
            "fields" to array(STRING),
        ),
        listOf("modes", "fields"),
        "Full-text search capabilities in one scope.",
    )

    private fun limitsDescriptor(): Map<String, Any?> = objectSchema(
        linkedMapOf(
            "maxListSize" to NULLABLE_INTEGER,
            "defaultListSize" to NULLABLE_INTEGER,
            "maxPageSize" to NULLABLE_INTEGER,
            "maxPageWindow" to (NULLABLE_INTEGER + obj("format" to "int64")),
            "maxFilterNodes" to NULLABLE_INTEGER,
            "maxFilterValues" to NULLABLE_INTEGER,
            "maxSortFields" to INTEGER,
            "aggregation" to schemaRef(AGGREGATION_LIMITS_DESCRIPTOR),
        ),
        listOf(
            "maxListSize",
            "defaultListSize",
            "maxPageSize",
            "maxPageWindow",
            "maxFilterNodes",
            "maxFilterValues",
            "maxSortFields",
            "aggregation",
        ),
        "Effective query limits for this entry; `null` means unlimited.",
    )

    private fun aggregationLimitsDescriptor(): Map<String, Any?> = objectSchema(
        linkedMapOf(
            "maxGroups" to INTEGER,
            "maxMetrics" to INTEGER,
            "maxElements" to INTEGER,
            "maxLimit" to INTEGER,
            "maxExpressionDepth" to INTEGER,
            "maxExpressionNodes" to INTEGER,
            "maxResidualGroups" to NULLABLE_INTEGER,
        ),
        listOf(
            "maxGroups",
            "maxMetrics",
            "maxElements",
            "maxLimit",
            "maxExpressionDepth",
            "maxExpressionNodes",
            "maxResidualGroups",
        ),
        "Fixed limits of an aggregation query.",
    )

    private fun analysisDescriptor(): Map<String, Any?> = objectSchema(
        linkedMapOf(
            "metrics" to array(open(METRIC_TYPES, "An aggregation metric type.")),
            "approximate" to array(open(METRIC_TYPES, "An approximate aggregation metric type.")),
            "expressions" to BOOLEAN,
            "having" to schemaRef(HAVING_DESCRIPTOR),
            "sort" to schemaRef(ANALYSIS_SORT_DESCRIPTOR),
            "dense" to BOOLEAN,
            "dateUnits" to array(open(DATE_UNITS, "A calendar unit for `date-histogram`.")),
            "dateParts" to array(open(DATE_PARTS, "A calendar part for `date-part`.")),
            "dateDiffUnits" to array(open(DATE_DIFF_UNITS, "A unit for `date-diff`.")),
            "firstLastOrderBy" to STRING,
            "windows" to array(open(WINDOW_FUNCTIONS, "A derived window function.")),
            "rootGroups" to BOOLEAN,
            "hidesGroups" to type(
                "boolean",
                description = "`true` when a dataset policy leaves groups of few records out of this caller's " +
                    "answers, so a missing group is not known to have no records; omitted when it leaves none out.",
            ),
            "rounding" to array(schemaRef(NUMERIC_ROUNDING_DESCRIPTOR)),
        ),
        listOf(
            "metrics",
            "approximate",
            "expressions",
            "having",
            "sort",
            "dense",
            "dateUnits",
            "dateParts",
            "dateDiffUnits",
            "windows",
            "rootGroups",
        ),
        "The aggregation capabilities this model offers.",
    )

    private fun havingDescriptor(): Map<String, Any?> = objectSchema(
        linkedMapOf("metrics" to array(open(METRIC_TYPES, "A metric type allowed in `having`."))),
        listOf("metrics"),
    )

    private fun analysisSortDescriptor(): Map<String, Any?> = objectSchema(
        linkedMapOf("groups" to BOOLEAN, "metrics" to BOOLEAN),
        listOf("groups", "metrics"),
    )

    private fun numericRoundingDescriptor(): Map<String, Any?> = objectSchema(
        linkedMapOf(
            "arithmetic" to open(
                NUMERIC_ARITHMETICS,
                "The finite-precision arithmetic used to compute the listed metrics.",
            ),
            "functions" to array(
                open(
                    AGGREGATION_FUNCTIONS + listOf("percentile", "expression", "derived"),
                    "A numeric aggregation function or model-level computed analysis.",
                ),
            ),
            "fields" to array(STRING),
        ),
        listOf("arithmetic", "functions", "fields"),
        "Aggregations and computed analyses run in finite-precision arithmetic whose results can differ from " +
            "exact arithmetic over stored values; `having` comparisons on listed metrics use the same arithmetic. " +
            "Covers backend-rounded plain-field aggregations (`sum`, `avg`, `min`, `max`), per-field statistical " +
            "aggregations (`stddev`, `variance`, `percentile`), and model-level computed analyses (`expression`, " +
            "`derived`, with an empty `fields` array) whenever offered.",
    )

    private fun fieldDescriptor(): Map<String, Any?> = objectSchema(
        linkedMapOf(
            "path" to STRING,
            "role" to open(FIELD_ROLES, "The system role of a system field."),
            "types" to array(open(VALUE_TYPES, "A value type this field holds.")),
            "kind" to open(VALUE_KINDS, "The structural kind of this field's value."),
            "nullable" to BOOLEAN,
            "semantic" to schemaRef(QUERY_SEMANTIC_TYPE),
            "enum" to array(schemaRef(ENUM_VALUE_DESCRIPTOR)),
            "title" to STRING,
            "description" to STRING,
            "sensitivity" to schemaRef(SENSITIVITY_DESCRIPTOR),
            "project" to BOOLEAN,
            "filter" to schemaRef(FIELD_FILTER_DESCRIPTOR),
            "sort" to schemaRef(FIELD_SORT_DESCRIPTOR),
            "aggregate" to schemaRef(FIELD_AGGREGATE_DESCRIPTOR),
            "scope" to STRING,
            "deprecated" to schemaRef(QUERY_DEPRECATION),
            "aliases" to array(STRING),
            "exactNumber" to BOOLEAN,
            "group" to STRING,
        ),
        listOf("path", "types", "kind", "nullable", "project", "filter", "sort", "aliases"),
        "One queryable field by its canonical logical path.",
    )

    private fun enumValueDescriptor(): Map<String, Any?> = objectSchema(
        linkedMapOf("value" to obj("description" to "The declared enumeration value."), "description" to STRING),
        listOf("value"),
    )

    private fun sensitivityDescriptor(): Map<String, Any?> = objectSchema(
        linkedMapOf(
            "level" to open(SENSITIVITY_LEVELS, "How much a sensitive field's raw value is protected."),
            "comparable" to BOOLEAN,
            "aggregationFilterable" to BOOLEAN,
            "aggregatable" to BOOLEAN,
            "mask" to STRING,
        ),
        listOf("level", "comparable", "aggregationFilterable"),
    )

    private fun fieldFilterDescriptor(): Map<String, Any?> = objectSchema(
        linkedMapOf("operators" to array(open(FILTER_OPERATORS, "A filter operator admitted on this field."))),
        listOf("operators"),
    )

    private fun fieldSortDescriptor(): Map<String, Any?> = objectSchema(
        linkedMapOf("paged" to BOOLEAN, "cursor" to BOOLEAN, "indexed" to BOOLEAN),
        listOf("paged", "cursor"),
    )

    private fun fieldAggregateDescriptor(): Map<String, Any?> = objectSchema(
        linkedMapOf(
            "groups" to array(open(GROUP_TYPES, "An aggregation group type admitted on this field.")),
            "missingKey" to BOOLEAN,
            "functions" to array(open(AGGREGATION_FUNCTIONS, "A numeric aggregation function admitted on this field.")),
            "distinctCount" to BOOLEAN,
            "percentile" to BOOLEAN,
            "any" to BOOLEAN,
            "firstLast" to BOOLEAN,
            "expressionInput" to BOOLEAN,
            "inMetricFilter" to BOOLEAN,
        ),
        listOf(
            "groups",
            "missingKey",
            "functions",
            "distinctCount",
            "percentile",
            "any",
            "firstLast",
            "expressionInput",
            "inMetricFilter",
        ),
    )

    private fun elementDescriptor(): Map<String, Any?> = objectSchema(
        linkedMapOf(
            "path" to STRING,
            "filter" to BOOLEAN,
            "aggregate" to BOOLEAN,
            "search" to schemaRef(SEARCH_DESCRIPTOR),
        ),
        listOf("path", "filter", "aggregate"),
        "An array field whose elements can be filtered or aggregated.",
    )

    private fun dynamicFieldDescriptor(): Map<String, Any?> = objectSchema(
        linkedMapOf(
            "pattern" to STRING,
            "types" to array(open(VALUE_TYPES, "A value type held under this map pattern.")),
            "kind" to open(VALUE_KINDS, "The structural kind of values under this map pattern."),
            "nullable" to BOOLEAN,
            "semantic" to schemaRef(QUERY_SEMANTIC_TYPE),
            "sensitivity" to schemaRef(SENSITIVITY_DESCRIPTOR),
            "filter" to schemaRef(FIELD_FILTER_DESCRIPTOR),
            "sort" to schemaRef(FIELD_SORT_DESCRIPTOR),
            "aggregate" to schemaRef(FIELD_AGGREGATE_DESCRIPTOR),
            "excludedKeys" to array(array(STRING)) + obj(
                "description" to "Map keys declared as fields of their own and excluded from this pattern, one " +
                    "sorted list per `{key}` slot in `pattern` order; omitted when no slot excludes any key.",
            ),
        ),
        listOf("pattern", "types", "kind", "nullable", "filter", "sort"),
        "Fields under dynamic map keys, written with `{key}` placeholders.",
    )

    private fun constraintDescriptor(): Map<String, Any?> = objectSchema(
        linkedMapOf(
            "type" to open(CONSTRAINT_TYPES, "The combination rule."),
            "appended" to STRING,
            "fields" to array(STRING),
        ),
        listOf("type"),
        "A combination rule that per-field listings cannot express.",
    )

    private fun querySemanticType(): Map<String, Any?> = obj(
        "description" to "What a field's value means beyond its type, discriminated by `type`. A later minor may " +
            "add a `type`, which clients treat as having no semantic type.",
        "oneOf" to listOf(
            objectSchema(linkedMapOf("type" to constString("temporal-date")), listOf("type")),
            objectSchema(
                linkedMapOf("type" to constString("temporal-epoch"), "timeUnit" to enumString(TIME_UNITS)),
                listOf("type"),
            ),
            objectSchema(
                linkedMapOf("type" to constString("temporal-formatted"), "pattern" to STRING),
                listOf("type", "pattern"),
            ),
            objectSchema(
                linkedMapOf(
                    "type" to constString("decimal"),
                    "scale" to obj("type" to "integer", "minimum" to 0, "maximum" to MAX_NUMERIC_SCALE),
                ),
                listOf("type", "scale"),
            ),
            moneySemantic(),
            objectSchema(
                linkedMapOf("type" to constString("duration"), "timeUnit" to enumString(TIME_UNITS)),
                listOf("type", "timeUnit"),
            ),
            referenceSemantic(),
            objectSchema(
                linkedMapOf("type" to obj("type" to "string", "not" to obj("enum" to SEMANTIC_TYPES))),
                listOf("type"),
                "A semantic type added by a later minor release.",
            ),
        ),
    )

    private fun moneySemantic(): Map<String, Any?> = objectSchema(
        linkedMapOf(
            "type" to constString("money"),
            "scale" to obj("type" to "integer", "minimum" to 0, "maximum" to MAX_NUMERIC_SCALE),
            "currency" to STRING,
            "currencyField" to STRING,
        ),
        listOf("type", "scale"),
    ) + mapOf(
        "oneOf" to listOf(
            obj("required" to listOf("currency"), "not" to obj("required" to listOf("currencyField"))),
            obj("required" to listOf("currencyField"), "not" to obj("required" to listOf("currency"))),
        ),
    )

    private fun referenceSemantic(): Map<String, Any?> = objectSchema(
        linkedMapOf(
            "type" to constString("reference"),
            "contextName" to STRING,
            "aggregateName" to STRING,
            "contextNameField" to STRING,
            "aggregateNameField" to STRING,
            "tenantField" to STRING,
        ),
        listOf("type"),
    ) + mapOf(
        "oneOf" to listOf(
            obj(
                "required" to listOf("contextName", "aggregateName"),
                "not" to obj(
                    "anyOf" to listOf(
                        obj("required" to listOf("contextNameField")),
                        obj("required" to listOf("aggregateNameField")),
                    ),
                ),
            ),
            obj(
                "required" to listOf("contextNameField", "aggregateNameField"),
                "not" to obj(
                    "anyOf" to listOf(
                        obj("required" to listOf("contextName")),
                        obj("required" to listOf("aggregateName")),
                    ),
                ),
            ),
        ),
    )

    private fun queryDeprecation(): Map<String, Any?> = objectSchema(
        linkedMapOf("message" to STRING),
        description = "Marks a deprecated field; `message` says why or what to use instead when declared.",
    )

    private fun semanticMetricDescriptor(): Map<String, Any?> = objectSchema(
        linkedMapOf(
            "name" to STRING,
            "title" to STRING,
            "description" to STRING,
            "metric" to type("object"),
            "semantic" to schemaRef(QUERY_SEMANTIC_TYPE),
            "group" to STRING,
        ),
        listOf("name", "metric"),
        "A predefined business metric (KPI) declared on a dataset.",
    )

    private fun datasetAccessDescriptor(): Map<String, Any?> = objectSchema(
        linkedMapOf(
            "scoped" to BOOLEAN,
            "maskedColumns" to array(STRING),
        ),
        listOf("scoped"),
        "Caller-scoped row and column access summary for a dataset.",
    )
}
