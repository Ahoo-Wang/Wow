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

package me.ahoo.wow.query.schema

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.error.QueryRequestException

/**
 * The error catalog: every rule a query can break, as structured facts. Each violation names its
 * stable [code], renders its [message] from its facts, and belongs to a [Kind] that decides the error it becomes
 * ([rejection]): the one place a rejection is rendered. Codes are a contract (added, never renamed); texts are not.
 *
 * Both kinds are answered as `wow.query.invalid`, each violation carrying its code, but [TooManyGroups], which is
 * `wow.query.too-many-groups`. Server faults (a
 * result that breaks integrity, a storage that failed or timed out) are not violations: they are
 * [me.ahoo.wow.query.error.QueryExecutionException]s.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
@WowSpi
sealed interface QueryViolation {
    val message: String

    /** A stable, machine-readable code; a contract: codes are added, never renamed. */
    val code: String

    /** The logical field the violation is about, or `null` for model-level violations. */
    val field: QueryField<*>?
        get() = null

    /** What the binding error names: the absolute logical field (or `""`) for a model rule, a request part otherwise. */
    val location: String
        get() = this.field?.path.orEmpty()

    val kind: Kind
        get() = Kind.MODEL

    /**
     * Which error a violation renders as.
     *
     * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
     */
    enum class Kind {
        /** The request asks for more than its entry allows: a [QueryRequestException]. */
        REQUEST,

        /** The request does not fit the query model or its storage: a [QuerySchemaValidationException]. */
        MODEL,
    }

    /** The error this violation is rejected with; the one place a violation is rendered. */
    fun rejection(): RuntimeException = when (kind) {
        Kind.REQUEST -> QueryRequestException(this)
        Kind.MODEL -> QuerySchemaValidationException(this)
    }

    @Poko
    class UnknownField @InternalWowApi constructor(override val field: QueryField<*>) : QueryViolation {
        override val code: String
            get() = QueryErrorCodes.UNKNOWN_FIELD

        override val message: String
            get() = "Unknown logical field [${this.field}]."
    }

    /** The field grants none of [capabilities]. */
    @Poko
    class UnsupportedCapability @InternalWowApi constructor(
        override val field: QueryField<*>,
        val capabilities: Set<QueryCapability>
    ) : QueryViolation {
        override val code: String
            get() = QueryErrorCodes.UNSUPPORTED_CAPABILITY

        override val message: String
            get() = "Field [${this.field}] does not support [${capabilities.joinToString(" or ")}]."
    }

    @Poko
    class ElementScopeRequired @InternalWowApi constructor(override val field: QueryField<*>) : QueryViolation {
        override val code: String
            get() = QueryErrorCodes.ELEMENT_SCOPE_REQUIRED

        override val message: String
            get() =
                "Field [${this.field}] requires its declared element scope: reach it through ELEMENT_MATCH in a " +
                    "filter, or expand it with the aggregation's elements."
    }

    /** A filter value falls outside the field's declared domain; [field] is the name as the request wrote it. */
    @Poko
    class ValueMismatch @InternalWowApi constructor(override val field: QueryField<*>) : QueryViolation {
        override val code: String
            get() = QueryErrorCodes.VALUE_MISMATCH

        override val message: String
            get() = "Filter value does not match [${this.field}]."
    }

    @Poko
    class NotCollection @InternalWowApi constructor(override val field: QueryField<*>) : QueryViolation {
        override val code: String
            get() = QueryErrorCodes.NOT_COLLECTION

        override val message: String
            get() = "Field [${this.field}] is not a known collection."
    }

    @Poko
    class NotSingleString @InternalWowApi constructor(override val field: QueryField<*>) : QueryViolation {
        override val code: String
            get() = QueryErrorCodes.NOT_SINGLE_STRING

        override val message: String
            get() = "Field [${this.field}] is not a single string."
    }

    data object ModelSearchUnsupported : QueryViolation {
        override val code: String
            get() = QueryErrorCodes.MODEL_SEARCH_UNSUPPORTED

        override val message: String
            get() = "Model search is unsupported."
    }

    @Poko
    class CursorNotAllowed @InternalWowApi constructor(override val field: QueryField<*>) : QueryViolation {
        override val code: String
            get() = QueryErrorCodes.CURSOR_NOT_ALLOWED

        override val message: String
            get() = "Field [${this.field}] cannot be used for a cursor."

        companion object {
            /** A [CursorNotAllowed] of the given values. */
            @JvmStatic
            fun of(field: QueryField<*>): CursorNotAllowed = CursorNotAllowed(field)
        }
    }

    @Poko
    class ProtectedAggregation @InternalWowApi constructor(override val field: QueryField<*>) : QueryViolation {
        override val code: String
            get() = QueryErrorCodes.PROTECTED_AGGREGATION

        override val message: String
            get() = "Protected field [${this.field}] cannot be aggregated."
    }

    /** A filter or sort compares a sensitive field whose raw value must not be compared. */
    @Poko
    class ProtectedComparison @InternalWowApi constructor(override val field: QueryField<*>) : QueryViolation {
        override val code: String
            get() = QueryErrorCodes.PROTECTED_COMPARISON

        override val message: String
            get() = "Protected field [${this.field}] cannot be filtered or sorted."
    }

    @Poko
    class MissingKeyRequiresString @InternalWowApi constructor(override val field: QueryField<*>) : QueryViolation {
        override val code: String
            get() = QueryErrorCodes.MISSING_KEY_REQUIRES_STRING

        override val message: String
            get() = "Field [${this.field}] must be a single-valued string field to declare missingKey."
    }

    data object AnyRequiresSingleValue : QueryViolation {
        override val code: String
            get() = QueryErrorCodes.ANY_REQUIRES_SINGLE_VALUE

        override val message: String
            get() = "ANY requires a single value."
    }

    data object IncompleteProjection : QueryViolation {
        override val code: String
            get() = QueryErrorCodes.INCOMPLETE_PROJECTION

        override val message: String
            get() = "Native storage cannot deliver a complete source projection; select available fields explicitly."
    }

    data object MetricFilterSearch : QueryViolation {
        override val code: String
            get() = QueryErrorCodes.METRIC_FILTER_SEARCH

        override val message: String
            get() = "Aggregation metric filters do not support search filters."
    }

    data object MetricFilterElementMatch : QueryViolation {
        override val code: String
            get() = QueryErrorCodes.METRIC_FILTER_ELEMENT_MATCH

        override val message: String
            get() = "Aggregation metric filters do not support [ELEMENT_MATCH]."
    }

    @Poko
    class MetricFilterArrayField @InternalWowApi constructor(override val field: QueryField<*>) : QueryViolation {
        override val code: String
            get() = QueryErrorCodes.METRIC_FILTER_ARRAY_FIELD

        override val message: String
            get() = "Aggregation metric filter field [${this.field}] must be scalar; array fields are not supported in " +
                "metric filters."
    }

    @Poko
    class NotProjectable @InternalWowApi constructor(override val field: QueryField<*>) : QueryViolation {
        override val code: String
            get() = QueryErrorCodes.NOT_PROJECTABLE

        override val message: String
            get() = "Field [${this.field}] cannot be projected."
    }

    @Poko
    class TemporalRepresentationRequired @InternalWowApi constructor(
        override val field: QueryField<*>
    ) : QueryViolation {
        override val code: String
            get() = QueryErrorCodes.TEMPORAL_REPRESENTATION_REQUIRED

        override val message: String
            get() = "Relative-time field requires a known temporal representation."
    }

    /**
     * A date group or date difference names a field whose values do not store instants as a date or an epoch, so
     * no backend can read them as instants.
     */
    @Poko
    class TemporalAggregationUnsupported @InternalWowApi constructor(
        override val field: QueryField<*>
    ) : QueryViolation {
        override val code: String
            get() = QueryErrorCodes.TEMPORAL_AGGREGATION_UNSUPPORTED

        override val message: String
            get() = "Field [${this.field}] must store a date or an epoch to be aggregated by time."
    }

    /** FIRST / LAST need a single value per record, both for the value and for its ordering field. */
    @Poko
    class FirstLastRequiresSingleValue @InternalWowApi constructor(override val field: QueryField<*>) : QueryViolation {
        override val code: String
            get() = QueryErrorCodes.FIRST_LAST_REQUIRES_SINGLE_VALUE

        override val message: String
            get() = "FIRST and LAST require a single-valued field, but [${this.field}] may hold several values."
    }

    /** A FIRST / LAST metric inside an element, or on a model without an event time, names no `orderBy`. */
    @Poko
    class FirstLastRequiresOrderBy @InternalWowApi constructor(override val field: QueryField<*>) : QueryViolation {
        override val code: String
            get() = QueryErrorCodes.FIRST_LAST_REQUIRES_ORDER_BY

        override val message: String
            get() = "Metric [${this.field}] must name orderBy: there is no event time to order by in its scope."
    }

    /** [field] and [other] are independent arrays, and the storage cannot sort by both. */
    @Poko
    class ParallelArraySort @InternalWowApi constructor(
        override val field: QueryField<*>,
        val other: QueryField<*>
    ) : QueryViolation {
        override val code: String
            get() = QueryErrorCodes.PARALLEL_ARRAY_SORT

        override val message: String
            get() = "Sort fields [${this.other}] and [${this.field}] are independent arrays; the storage cannot sort by both."
    }

    /** `EQ` / `NE` on [field] names an array operand, and the storage cannot compare a whole array. */
    @Poko
    class ArrayEquality @InternalWowApi constructor(override val field: QueryField<*>) : QueryViolation {
        override val code: String
            get() = QueryErrorCodes.ARRAY_EQUALITY

        override val message: String
            get() = "Field [${this.field}] cannot be compared to an array; the storage supports only scalar operands."
    }

    /** A sort names more fields than any storage supports. */
    @Poko
    class SortTooMany @InternalWowApi constructor(val max: Int) : QueryViolation {
        override val code: String
            get() = QueryErrorCodes.SORT_TOO_MANY

        override val message: String
            get() = "Sort must contain at most $max fields."
    }

    /** Two sort fields ([field] is the later one) are bound to the same physical field, so one of them sorts nothing. */
    @Poko
    class DuplicateSortField @InternalWowApi constructor(override val field: QueryField<*>) : QueryViolation {
        override val code: String
            get() = QueryErrorCodes.SORT_FIELD_DUPLICATE

        override val message: String
            get() = "Sort field [${this.field}] maps to the same physical field as an earlier sort field."
    }

    /** An identity filter or a cursor (whose tie-breaker is the identity) on a [model] that defines no identity. */
    @Poko
    class IdentityUndefined @InternalWowApi constructor(val model: QueryModel) : QueryViolation {
        override val code: String
            get() = QueryErrorCodes.IDENTITY_UNDEFINED

        override val message: String
            get() = "Record identity is not defined for model [${model.value}]."
    }

    /**
     * The storage cannot run [feature]: it declares the feature unsupported, or its native language cannot express
     * the query (a backend's native check). [field] is the field involved, when there is one.
     */
    @Poko
    class StorageUnsupported @InternalWowApi constructor(
        val feature: String,
        override val field: QueryField<*>? = null
    ) : QueryViolation {
        override val code: String
            get() = QueryErrorCodes.STORAGE_UNSUPPORTED

        override val message: String
            get() = "Storage does not support $feature."

        companion object {
            /** A [StorageUnsupported] of the given values. */
            @JvmStatic
            @JvmOverloads
            fun of(feature: String, field: QueryField<*>? = null): StorageUnsupported =
                StorageUnsupported(feature, field)
        }
    }

    /**
     * A PREVIOUS window steps along the date group on [field], but a filter it shifts, the root's or that of a metric it
     * reads, conditions the field outside its top-level AND, by no instant, or so that the earlier period lacks a part:
     * moved back, a bound lands between two counts, a range's ends meet, or all a group compares with is left out.
     */
    @Poko
    class PreviousUnshiftable @InternalWowApi constructor(override val field: QueryField<*>) : QueryViolation {
        override val code: String
            get() = QueryErrorCodes.PREVIOUS_UNSHIFTABLE

        override val message: String
            get() = "PREVIOUS shifts the range of [${this.field}] in the filter and in that of each metric it reads: " +
                "condition it only in their top-level AND, by instants, not in an element's filter or element match. " +
                "Each bound and range needs a counterpart in the earlier period, and together the conditions may not " +
                "leave out there all that a group compares with: widen them, or drop what they exclude. Where a " +
                "bound falls between two counts of the field's unit, use a relative-time filter in the group's zone, " +
                "or a zone without offset changes, such as UTC."
    }

    /*
     * Request violations: the entry budget and gates of step 0 (QueryBudget, QueryEntryPolicy) and the cursor token.
     * [label] names the entry and opens the text, e.g. `HTTP page size[0] ...`.
     */

    /**
     * A size the entry bounds ([subject]: a list or aggregation limit, a page index, size, window or offset, a cursor
     * size) is [value], outside [min]..[max]; a `null` bound is open.
     */
    @Poko
    class SizeOutOfRange @InternalWowApi constructor(
        val label: String,
        val subject: String,
        val value: Long,
        val min: Long?,
        val max: Long?,
        override val location: String,
    ) : QueryViolation {
        override val kind: Kind
            get() = Kind.REQUEST

        override val code: String
            get() = QueryErrorCodes.SIZE_OUT_OF_RANGE

        override val message: String
            get() = "$label $subject[$value] " + when {
                min != null && max != null -> "must be between $min and $max."
                min != null -> "must be greater than or equal to $min."
                else -> "must not exceed $max."
            }

        companion object {
            /** A [SizeOutOfRange] of the given values. */
            @JvmStatic
            fun of(
                label: String,
                subject: String,
                value: Long,
                min: Long?,
                max: Long?,
                location: String,
            ): SizeOutOfRange = SizeOutOfRange(label, subject, value, min, max, location)
        }
    }

    /** The filter (and HAVING) of a query has more nodes or values ([subject]) than the entry allows. */
    @Poko
    class FilterTooLarge @InternalWowApi constructor(
        val label: String,
        val subject: String,
        val value: Int,
        val max: Int,
        override val location: String,
    ) : QueryViolation {
        override val kind: Kind
            get() = Kind.REQUEST

        override val code: String
            get() = QueryErrorCodes.FILTER_TOO_LARGE

        override val message: String
            get() = "$label $subject[$value] must not exceed $max."
    }

    /** [construct] (e.g. `query operator[CONTAINS]`) is expensive, and the entry does not allow expensive operators. */
    @Poko
    class ExpensiveOperatorDisabled @InternalWowApi constructor(
        val label: String,
        val construct: String,
        val plural: Boolean = false,
        override val location: String,
    ) : QueryViolation {
        override val kind: Kind
            get() = Kind.REQUEST

        override val code: String
            get() = QueryErrorCodes.EXPENSIVE_OPERATOR_DISABLED

        override val message: String
            get() = "$label $construct ${if (plural) "are" else "is"} disabled because expensive operators are not " +
                "allowed."
    }

    /**
     * A paged query asks for an [EXACT][me.ahoo.wow.api.query.TotalMode.EXACT] total, and the entry counts only up to
     * its bound. An expensive operation the entry disables, so it shares that code.
     */
    @Poko
    class ExactCountDisabled @InternalWowApi constructor(val label: String) : QueryViolation {
        override val kind: Kind
            get() = Kind.REQUEST

        override val location: String
            get() = "total"

        override val code: String
            get() = QueryErrorCodes.EXPENSIVE_OPERATOR_DISABLED

        override val message: String
            get() = "$label exact total is disabled: ask for a BOUNDED total, or count with a limit."
    }

    /** A counting query (count, paged total) matches every record, and the entry does not allow expensive operators. */
    @Poko
    class CountRequiresFilter @InternalWowApi constructor(val label: String) : QueryViolation {
        override val kind: Kind
            get() = Kind.REQUEST

        override val location: String
            get() = FILTER

        override val code: String
            get() = QueryErrorCodes.COUNT_REQUIRES_FILTER

        override val message: String
            get() = "$label counting query must not match all documents."
    }

    /**
     * An aggregation whose HAVING, metric sort or windows the core computes read more than [max] groups, dense fill
     * rows included. Metered while the rows arrive, so it can fail after the response started streaming.
     */
    @Poko
    class ResidualGroupsExceeded @InternalWowApi constructor(val label: String, val max: Int) : QueryViolation {
        override val kind: Kind
            get() = Kind.REQUEST

        override val location: String
            get() = QueryRequestException.BODY

        override val code: String
            get() = QueryErrorCodes.RESIDUAL_GROUPS_EXCEEDED

        override val message: String
            get() = "$label aggregation processes more than [$max] groups, dense fill included, to compute HAVING, " +
                "a metric sort or a window in the query service; narrow the filter or the period."
    }

    /**
     * An aggregation that does not name both a sort and a limit, so asks for no top-N, found more than [limit] groups:
     * its limit, or the default when it names none. The first [limit] of them would be a cut nobody asked for.
     */
    @Poko
    class TooManyGroups @InternalWowApi constructor(val limit: Int) : QueryViolation {
        override val kind: Kind
            get() = Kind.REQUEST

        override val location: String
            get() = "limit"

        override val code: String
            get() = QueryErrorCodes.TOO_MANY_GROUPS

        override val message: String
            get() = "Aggregation has more than [$limit] groups: name a sort and a limit for a top-N, or raise the limit."

        /** Its own problem, not the generic invalid query: the query is well-formed, its answer too large. */
        override fun rejection(): RuntimeException =
            QueryRequestException(this, QueryErrors.TOO_MANY_GROUPS)
    }

    /** A cursor token that does not decode for this model and effective sort. */
    data object InvalidCursor : QueryViolation {
        override val kind: Kind
            get() = Kind.REQUEST

        override val location: String
            get() = "cursor"

        override val code: String
            get() = QueryErrorCodes.INVALID_CURSOR

        override val message: String
            get() = "Invalid cursor."
    }

    /**
     * A stream its store cannot resume (no keyset of its sort, so no positions) that names no limit: it would read a
     * list's default number of rows and stop, which a reader takes for every match.
     */
    data object StreamNotResumable : QueryViolation {
        override val kind: Kind
            get() = Kind.REQUEST

        override val location: String
            get() = "limit"

        override val code: String
            get() = QueryErrorCodes.STREAM_NOT_RESUMABLE

        override val message: String
            get() = "This stream cannot be resumed, its sort having no keyset in its store: name a limit, or sort " +
                "by fields its store keeps a keyset of."
    }

    /**
     * A cursor sort names [field] twice once the identity tie-breaker is appended. Shares
     * [QueryErrorCodes.SORT_FIELD_DUPLICATE] with [DuplicateSortField].
     */
    @Poko
    class CursorSortDuplicate @InternalWowApi constructor(override val field: QueryField<*>) : QueryViolation {
        override val kind: Kind
            get() = Kind.REQUEST

        override val code: String
            get() = QueryErrorCodes.SORT_FIELD_DUPLICATE

        override val message: String
            get() = "Cursor sort fields must be unique."
    }

    /**
     * A cursor sort has more than [max] fields once the identity tie-breaker is appended. Shares
     * [QueryErrorCodes.SORT_TOO_MANY] with [SortTooMany].
     */
    @Poko
    class CursorSortTooMany @InternalWowApi constructor(val max: Int) : QueryViolation {
        override val kind: Kind
            get() = Kind.REQUEST

        override val location: String
            get() = "sort"

        override val code: String
            get() = QueryErrorCodes.SORT_TOO_MANY

        override val message: String
            get() = "Effective cursor sort must contain at most $max fields."
    }

    companion object {
        /** The request part a filter-wide rule names. */
        const val FILTER: String = "filter"
    }
}

internal inline fun requireValid(accepted: Boolean, violation: () -> QueryViolation) {
    if (!accepted) throw violation().rejection()
}
