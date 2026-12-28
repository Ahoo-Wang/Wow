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

package me.ahoo.wow.query.descriptor

import com.fasterxml.jackson.annotation.JsonInclude
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.query.AggregationDatePart
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.DateDiffUnit
import me.ahoo.wow.api.query.DeletionState
import me.ahoo.wow.api.query.FilterOperator
import me.ahoo.wow.api.query.PagingMode
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.SearchMode
import me.ahoo.wow.api.query.WindowFunction
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.schema.QueryDeprecation
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QuerySemanticType
import me.ahoo.wow.query.schema.QueryValueType
import tools.jackson.databind.JsonNode

/**
 * How a query model can be queried on one entry: the answer the `GET` of the query route gives to
 * agents and the view engine; [QueryJson][me.ahoo.wow.query.json.QueryJson] writes and reads it.
 *
 * It publishes conclusions, never storage vocabulary: every listed operator, sort, group and function is admitted when
 * used on its own, anything unlisted is rejected; combination rules are in [constraints]. Values, scopes and policy
 * conditions may still reject a query at run time, with a structured violation. It exposes no physical names and does
 * not depend on the caller, so it is cacheable; [version] is a hash of its content and doubles as the ETag.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@InternalWowApi
data class QueryModelDescriptor(
    val model: QueryModel,
    val version: String,
    /** The zone a request that names none is read in: UTC. */
    val timeZone: String,
    val record: RecordDescriptor,
    val limits: LimitsDescriptor,
    val analysis: AnalysisDescriptor,
    /** Every queryable field by logical path, fields inside elements included (see [FieldDescriptor.scope]). */
    val fields: List<FieldDescriptor>,
    val elements: List<ElementDescriptor>,
    /** Fields under dynamic map keys, written with `{key}` in place of the key. */
    val dynamic: List<DynamicFieldDescriptor>,
    val constraints: List<ConstraintDescriptor>,
    /**
     * Predefined business metrics (KPIs) declared on a dataset, kept at the top level so they never collide with
     * `analysis.metrics` (`AggregationMetricType` wire names). Absent when none are declared.
     */
    val metrics: List<SemanticMetricDescriptor>? = null,
    /** Caller-scoped row/column access summary for a dataset when access scoping or column masking is active. */
    val access: DatasetAccessDescriptor? = null,
)

/**
 * A predefined semantic business metric (KPI) declared on a dataset, published at the top level of
 * [QueryModelDescriptor.metrics] so it stays distinct from `analysis.metrics`.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@Poko
class SemanticMetricDescriptor @InternalWowApi constructor(
    val name: String,
    val metric: AggregationMetric,
    val title: String? = null,
    val description: String? = null,
    val semantic: QuerySemanticType? = null,
    val group: String? = null,
) {
    init {
        require(name.isNotBlank()) { "Semantic metric name must not be blank." }
        require(group == null || group.isNotBlank()) { "Semantic metric group must not be blank." }
    }

    companion object {
        /** A [SemanticMetricDescriptor] of the given values. */
        @JvmStatic
        @JvmOverloads
        fun of(
            name: String,
            metric: AggregationMetric,
            title: String? = null,
            description: String? = null,
            semantic: QuerySemanticType? = null,
            group: String? = null,
        ): SemanticMetricDescriptor = SemanticMetricDescriptor(name, metric, title, description, semantic, group)
    }
}

/** Caller-scoped row and column access summary attached to [QueryModelDescriptor.access]. */
@JsonInclude(JsonInclude.Include.NON_NULL)
@InternalWowApi
data class DatasetAccessDescriptor(
    val scoped: Boolean,
    val maskedColumns: List<String>? = null,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
@InternalWowApi
data class RecordDescriptor(
    val identity: String,
    val paging: List<PagingMode>,
    /** The deletion scope applied when a query states none; `null` when the model has none. */
    val defaultScope: DeletionState?,
    /**
     * Operators that name no field of their own: the system-field operators, and `EXPRESSION` (whose expression names
     * its fields) when computed expressions are allowed.
     */
    val rootOperators: List<FilterOperator>,
    /** Model-wide full-text search, or `null` when the model offers none. */
    val search: SearchDescriptor?,
    /** How a `list` streamed as server-sent events behaves. */
    val stream: StreamDescriptor,
)

/**
 * A streamed `list`. When [resumable], the storage pages by keyset: a list whose sort orders a cursor
 * (every sort field's [FieldSortDescriptor.cursor]) streams with each record's position as its event `id`, resumable
 * with `Last-Event-ID`; any other list, and every list when not [resumable], streams without positions, and its `end`
 * event, the hold time's included, says `"resumable": false`.
 */
@InternalWowApi
data class StreamDescriptor(val resumable: Boolean)

/**
 * Full-text search in one scope. For the record, [modes] are those of a model-wide `SEARCH` (without fields) and
 * [fields] the record-level fields a `SEARCH` may name. For an element, `SEARCH` goes inside an `ELEMENT_MATCH` on it
 * and must name fields: [fields] are its searchable fields, by full logical path (written relative to the element in
 * the query), and [modes] those every listed field accepts.
 */
@InternalWowApi
data class SearchDescriptor(val modes: List<SearchMode>, val fields: List<String>)

/** Effective limits of this entry: protocol limits and the entry's budget, whichever is smaller; `null` is unlimited. */
@InternalWowApi
data class LimitsDescriptor(
    val maxListSize: Int?,
    val defaultListSize: Int?,
    val maxPageSize: Int?,
    val maxPageWindow: Long?,
    val maxFilterNodes: Int?,
    val maxFilterValues: Int?,
    val maxSortFields: Int,
    val aggregation: AggregationLimitsDescriptor,
)

@InternalWowApi
data class AggregationLimitsDescriptor(
    val maxGroups: Int,
    /**
     * The most metrics one aggregation may declare. Under a dataset policy's minimum group count (`minGroupCount > 1`),
     * this is reduced by one for the group's count and shrinks further by one per distinct metric filter or nullable
     * metric input set unless the query declares those counts itself.
     */
    val maxMetrics: Int,
    val maxElements: Int,
    val maxLimit: Int,
    /**
     * The deepest expression tree allowed. Under a dataset policy's minimum group count (`minGroupCount > 1`), this is
     * reduced by one for the wrapping `AND` predicate enforced on `HAVING`.
     */
    val maxExpressionDepth: Int,
    val maxExpressionNodes: Int,
    /**
     * The most groups an aggregation may read when the core computes part of it (HAVING, top-N by a metric, dense
     * fill or windows the storage declares RESIDUAL), beyond which the query fails; `null` is unlimited.
     */
    val maxResidualGroups: Int? = null,
)

@InternalWowApi
data class AnalysisDescriptor(
    val metrics: List<String>,
    /** The [metrics] whose results this backend estimates rather than computes exactly. */
    val approximate: List<String>,
    /**
     * Whether computed expressions (arithmetic and `DATE_DIFF`) may feed metrics and TERMS / HISTOGRAM groups, and be
     * compared by an `EXPRESSION` filter. A `DATE_DIFF` operand is any field whose `aggregate.groups` lists
     * `DATE_HISTOGRAM`.
     */
    val expressions: Boolean,
    val having: HavingDescriptor,
    val sort: AnalysisSortDescriptor,
    /**
     * Whether a `DATE_HISTOGRAM` group may be `dense`, every bucket of its range returned. A `DATE_PART` group may be
     * dense wherever a field's `aggregate.groups` lists `DATE_PART`, whatever this says: the engine fills its fixed
     * domain itself, on every storage.
     */
    val dense: Boolean,
    /** The calendar units a `DATE_HISTOGRAM` group may bucket by. */
    val dateUnits: List<AggregationDateUnit>,
    /** The calendar parts a `DATE_PART` group may group by. */
    val dateParts: List<AggregationDatePart>,
    /** The units a `DATE_DIFF` expression may measure in; empty when [expressions] is `false`. */
    val dateDiffUnits: List<DateDiffUnit>,
    /**
     * The field FIRST and LAST order by when they name no `orderBy`, at the record level; `null` when the model has
     * no event time or the storage offers no FIRST / LAST. An explicit `orderBy` is any single-valued field whose
     * `sort.paged` is `true` at the record level, or a single-valued sortable field in the metric's element scope.
     */
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val firstLastOrderBy: String? = null,
    /**
     * The window functions a derived metric may compute over the groups; empty when DERIVED is not offered, and for a
     * caller from whom the dataset's policy hides small groups.
     */
    val windows: List<WindowFunction> = emptyList(),
    /**
     * Whether a group of a query that expands elements may read a root field (`scope: ROOT`); `false` where the
     * storage cannot group elements by their record's fields.
     */
    val rootGroups: Boolean = false,
    /**
     * Whether a dataset policy's minimum group count (`minGroupCount > 1`) leaves the groups of few records out of this
     * caller's answers. A group that an answer lacks is then not known to have no records, and neither is a bucket that
     * [dense] would fill: a hidden group and an empty one are both left out. Written only when `true`.
     */
    @get:JsonInclude(JsonInclude.Include.NON_DEFAULT)
    val hidesGroups: Boolean = false,
    /**
     * Aggregations and computed analyses that run in a finite-precision arithmetic (`double` or `decimal128`) whose
     * result can differ from exact arithmetic over the stored values, and whose `having` comparisons run in the same
     * arithmetic.
     *
     * Lists per-field and dynamic-pattern entries for backend-rounded plain-field aggregations (`sum`, `avg`, `min`,
     * `max`) alongside the statistical aggregations computed in `double` on every backend (`stddev`, `variance`,
     * `percentile`) whenever offered, plus a model-level entry (`fields = emptyList()`) for `expression` (when
     * [expressions] is `true`) and `derived` (when `"derived"` is in [metrics]). Absent when no rounded aggregation
     * or computed analysis is offered.
     */
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val rounding: List<NumericRoundingDescriptor>? = null,
)

/**
 * One group of aggregation functions or computed analyses run in finite-precision [arithmetic] (`"double"` or
 * `"decimal128"`): a `having` comparison on a listed metric runs in the same arithmetic. [fields] lists the logical
 * field paths (or dynamic `{key}` patterns) affected, or is empty for model-level entries (`expression`, `derived`).
 */
@InternalWowApi
data class NumericRoundingDescriptor(
    val arithmetic: String,
    val functions: List<String>,
    val fields: List<String>,
)

@InternalWowApi
data class HavingDescriptor(val metrics: List<String>)

@InternalWowApi
data class AnalysisSortDescriptor(val groups: Boolean, val metrics: Boolean)

@JsonInclude(JsonInclude.Include.NON_NULL)
@InternalWowApi
data class FieldDescriptor(
    val path: String,
    /**
     * The system role of a system field: a system-field filter target (`SystemField` by its wire name, e.g. `tenant-id`), or one of the
     * model's times ([EVENT_TIME], [FIRST_EVENT_TIME]); `null` for ordinary fields.
     */
    val role: String?,
    val types: Set<QueryValueType>,
    val kind: QueryValueKind,
    val nullable: Boolean,
    val semantic: QuerySemanticType?,
    /** Declared values; never listed for protected fields. */
    val enum: List<EnumValueDescriptor>?,
    /**
     * The field's name for a reader, its schema's `title`: the property's own (`@Summary` on the state's property),
     * else its type's; `null` when neither declares one.
     */
    val title: String?,
    /** What the field holds, its schema's `description`: the property's own, else its type's. */
    val description: String?,
    val sensitivity: SensitivityDescriptor?,
    val project: Boolean,
    val filter: FieldFilterDescriptor,
    val sort: FieldSortDescriptor,
    /** `null` when the field cannot be aggregated at all. */
    val aggregate: FieldAggregateDescriptor?,
    /** The element this field lives in, or `null` at the record level. */
    val scope: String?,
    /** Set when the field is deprecated: still queryable, but new queries should avoid it. */
    val deprecated: QueryDeprecation? = null,
    /** Other paths a query may use for this field; admission replaces them with [path]. */
    val aliases: List<String> = emptyList(),
    /**
     * Explicit exact-number text contract for numeric fields: `true` keeps every value as exact JSON text, `false`
     * opts out, and `null` defers to client overflow-only fidelity.
     */
    val exactNumber: Boolean? = null,
    /** Logical column group name (such as a source entity or domain section) for organizing wide-table columns. */
    val group: String? = null,
) {
    @InternalWowApi
    companion object {
        /**
         * When the record's events happened: a snapshot's last event (`lastEventTime`). FIRST and LAST order by it
         * when they name no `orderBy`.
         */
        const val EVENT_TIME = "event-time"

        /** When a snapshot's aggregate got its first event, i.e. was created (`firstEventTime`). */
        const val FIRST_EVENT_TIME = "first-event-time"
    }
}

@JsonInclude(JsonInclude.Include.NON_NULL)
@InternalWowApi
data class EnumValueDescriptor(val value: JsonNode, val description: String? = null)

/**
 * A sensitive field's protection: its [level], whether filters and paged sorts may still compare its raw value
 * ([comparable]), whether aggregation filters (root, element, or metric) may compare its raw value
 * ([aggregationFilterable], which implies [comparable]), whether aggregations may inspect its raw value
 * ([aggregatable]), and how query results mask it ([mask]).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@InternalWowApi
data class SensitivityDescriptor(
    val level: SensitivityLevel,
    val comparable: Boolean,
    val aggregationFilterable: Boolean,
    val aggregatable: Boolean? = null,
    val mask: String? = null,
) {
    init {
        require(!aggregationFilterable || comparable) {
            "aggregationFilterable requires comparable."
        }
    }
}

@InternalWowApi
data class FieldFilterDescriptor(val operators: List<FilterOperator>)

/**
 * Whether the field orders a paged query and a cursor. [indexed] is the storage's fact that an index backs the
 * field's sort ([me.ahoo.wow.query.schema.QueryFieldBinding.indexed]): `false` marks a sort the storage runs without
 * one, which may be slow on a large model; `null` when the storage does not say.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@InternalWowApi
data class FieldSortDescriptor(val paged: Boolean, val cursor: Boolean, val indexed: Boolean? = null)

@InternalWowApi
data class FieldAggregateDescriptor(
    val groups: List<String>,
    val missingKey: Boolean,
    val functions: List<String>,
    val distinctCount: Boolean,
    val percentile: Boolean,
    val any: Boolean,
    /** Whether FIRST / LAST may read this field's value. */
    val firstLast: Boolean,
    val expressionInput: Boolean,
    val inMetricFilter: Boolean,
)

/**
 * An element (a nested array) that `ELEMENT_MATCH` can scope; [search] is full-text search on its fields, `null` when
 * storage can search none of them.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@InternalWowApi
data class ElementDescriptor(
    val path: String,
    val filter: Boolean,
    val aggregate: Boolean,
    val search: SearchDescriptor? = null,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
@InternalWowApi
data class DynamicFieldDescriptor(
    val pattern: String,
    val types: Set<QueryValueType>,
    val kind: QueryValueKind,
    /** Whether a concrete key's value may be `null`, as [FieldDescriptor.nullable] says of a field. */
    val nullable: Boolean,
    /** What a concrete key's value means beyond its type, as [FieldDescriptor.semantic] says of a field. */
    val semantic: QuerySemanticType?,
    /** How a concrete key's value is protected, as [FieldDescriptor.sensitivity] says of a field. */
    val sensitivity: SensitivityDescriptor? = null,
    val filter: FieldFilterDescriptor,
    /** How a concrete key sorts pages, as admission grants it. */
    val sort: FieldSortDescriptor,
    /** How a concrete key is aggregated, as admission grants it; `null` when it cannot be aggregated at all. */
    val aggregate: FieldAggregateDescriptor?,
    /**
     * Keys that are declared separately and therefore excluded from this pattern, one sorted list per `{key}` slot
     * in [pattern] order; `null` when no slot excludes any key (#9162).
     */
    val excludedKeys: List<List<String>>?,
)

/** A combination rule that per-field listings cannot express. */
@JsonInclude(JsonInclude.Include.NON_NULL)
@InternalWowApi
data class ConstraintDescriptor(
    val type: String,
    val appended: String? = null,
    /** The fields the constraint is about, when it names several. */
    val fields: List<String>? = null,
) {
    @InternalWowApi
    companion object {
        /**
         * A cursor's sort always ends with the model's unique key, its [fields] appended when absent: the tenant,
         * then the identity, since an aggregate id is unique only within its tenant.
         */
        const val CURSOR_UNIQUE_SORT = "cursor-unique-sort"

        /** A count or paged query must not match every record. */
        const val COUNT_REQUIRES_FILTER = "count-requires-filter"

        /** STARTS_WITH needs a non-empty, case-sensitive prefix. */
        const val STARTS_WITH_REQUIRES_PREFIX = "starts-with-requires-prefix"

        /**
         * Model-wide, without `fields`: a filter (root, element, or metric filter) must not use `nor` (including
         * single-operand negation); the entry refuses it as `expensive-operator-disabled`.
         */
        const val NOR_REFUSED = "nor-refused"

        /**
         * Model-wide, without `fields`: when a query names a `sort` (`single`, `list`, `paged`, `cursor`, or streamed
         * `list`), its first written sort field must not have `sort.indexed == false`. An unindexed field may still
         * follow an indexed or unknown (`indexed == null`) leading field, and default order, appended tie-breakers,
         * and aggregation sorts are not judged. Adapter authors should give `SORT` and `CURSOR_SORT` the same
         * `indexed` flag.
         */
        const val SORT_STARTS_INDEXED = "sort-starts-indexed"

        /**
         * A sort names at most one of [fields]: they are array-valued and the storage cannot order by two independent
         * arrays. Fields on one array path (one nested in the other) may still combine.
         */
        const val PARALLEL_ARRAY_SORT = "parallel-array-sort"

        /**
         * On [fields], a stored `null` or empty array is indistinguishable from a missing field: `EXISTS` does not
         * match it, `NOT_EXISTS` and `IS_NULL` do, and `IS_EMPTY` also matches a missing or `null` field.
         */
        const val NULL_OR_EMPTY_AS_MISSING = "null-or-empty-as-missing"

        /** `EQ` and `NE` accept only a scalar operand: the storage cannot compare a whole array. */
        const val ARRAY_EQUALITY = "array-equality"

        /**
         * On [fields], the storage index leaves out string values past its keyword length limit (such as Elasticsearch's
         * 8,191-character `ignore_above`), so filters, sorts, and terms groups do not see overlong values.
         */
        const val OVERLONG_KEYWORD_SKIPPED = "overlong-keyword-skipped"

        /**
         * Model-wide, without `fields`: a computed expression (`expression` filter, expression group, expression
         * metric, or a derived metric without a window) whose value exceeds the finite range of a double is omitted as
         * "no value" rather than refusing the query (`wow.query.out-of-range`). Arithmetic over a window overflowing
         * turns non-finite values into `null` on every backend (a bare `TOTAL` or `RUNNING` `SUM` leaving double range
         * fails the query).
         */
        const val COMPUTED_OVERFLOW_OMITTED = "computed-overflow-omitted"
    }
}
