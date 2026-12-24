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

package me.ahoo.wow.query.admission

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AggregationElement
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.query.TotalMode
import me.ahoo.wow.api.query.inputExpression
import me.ahoo.wow.query.filter.budgetedValueCount
import me.ahoo.wow.query.filter.hasArithmeticExpression
import me.ahoo.wow.query.filter.isExpensive
import me.ahoo.wow.query.filter.isMatchAll
import me.ahoo.wow.query.filter.valueCount
import me.ahoo.wow.query.filter.walkFilterNodes
import me.ahoo.wow.query.filter.walkHavingNodes
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.QueryViolation.Companion.FILTER
import me.ahoo.wow.query.schema.requireValid
import me.ahoo.wow.query.spec.GroupSpec
import me.ahoo.wow.query.spec.MetricSpec
import me.ahoo.wow.query.spec.OperatorCost
import me.ahoo.wow.query.spec.spec
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Size limits and expensive-operator gates for one [QueryEntry], checked at admission step 0: against the query as
 * the caller submitted it plus the caller's scope from the edge, before any extension rewrites it. A route's
 * selection (what a load route names in its URL), policy conditions, the model's default scope and cursor
 * tie-breakers therefore never count, and a policy may use a gated operator.
 *
 * A limit of `0` disables that limit. Every rejection is a request [QueryViolation] whose text [label] opens, e.g.
 * `HTTP page size[0] ...`. [maxFilterValues] bounds one filter node: each value of a list operator (`IN`, `NOT_IN`,
 * `CONTAINS_ALL`, `IDS`, `AGGREGATE_IDS`) and each element of an `EQ` or `NE` array operand counts as one; so does each
 * value of a HAVING condition.
 *
 * [maxResidualGroups] is metered during execution instead: when a storage cannot run an aggregation's HAVING or
 * metric sort natively, the core reads every group to compute it, and fails once more than this many groups arrive.
 *
 * Counting is bounded: [countLimit] is the default and the largest limit of a count and the bound of a
 * paged query's [BOUNDED][TotalMode.BOUNDED] total; [allowExactCount] lets the entry ask for an
 * [EXACT][TotalMode.EXACT] total. [timeout] is the execution timeout of every query of the entry, which the backend
 * receives and the core enforces; [Duration.ZERO] runs without one.
 *
 * [unindexedSortExpensive] treats a sort the storage runs without an index
 * ([QueryFieldBinding.indexed][me.ahoo.wow.query.schema.QueryFieldBinding.indexed] `false`) as an expensive operator,
 * so an entry that refuses expensive operators refuses it too. A sort is judged by the leading field the caller
 * wrote; the default order and the tie-breakers admission appends never count, and a storage that does not say
 * (`null`: Elasticsearch, the in-memory reference) is never refused. PostgreSQL and MongoDB say, from the indexes the
 * model declares and their own. It is checked once the schema is known, after the query is resolved. An aggregation's
 * sort names its groups' and metrics' aliases, no field of the record, so it is not judged by indexes: a metric's sort
 * is an expensive operator of its own. Off by default: a storage grants a sort it can run correctly, indexed or not.
 */
@WowSpi
class QueryBudget @InternalWowApi constructor(
    val label: String,
    val maxListSize: Int = 1000,
    val maxPageSize: Int = 100,
    val maxPageWindow: Long = 10_000,
    val maxFilterNodes: Int = DEFAULT_MAX_FILTER_NODES,
    val maxFilterValues: Int = DEFAULT_MAX_FILTER_VALUES,
    val allowExpensiveOperators: Boolean = true,
    val maxResidualGroups: Int = DEFAULT_MAX_RESIDUAL_GROUPS,
    val countLimit: Int = DEFAULT_COUNT_LIMIT,
    val allowExactCount: Boolean = false,
    val timeout: Duration = DEFAULT_TIMEOUT,
    val unindexedSortExpensive: Boolean = false,
) {
    init {
        require(countLimit >= 0) { "countLimit must be greater than or equal to 0." }
        require(!timeout.isNegative()) { "timeout must not be negative." }
        require(maxListSize >= 0) { "maxListSize must be greater than or equal to 0." }
        require(maxPageSize >= 0) { "maxPageSize must be greater than or equal to 0." }
        require(maxPageWindow >= 0) { "maxPageWindow must be greater than or equal to 0." }
        require(maxFilterNodes >= 0) { "maxFilterNodes must be greater than or equal to 0." }
        require(maxFilterValues >= 0) { "maxFilterValues must be greater than or equal to 0." }
        require(maxResidualGroups >= 0) { "maxResidualGroups must be greater than or equal to 0." }
    }

    /**
     * The list size applied to a list query that sends none, from the configured [default]: at most [maxListSize],
     * and `null` (none applied: the list reads every match) when either is `0`.
     */
    @InternalWowApi
    fun listDefault(default: Int): Int? =
        if (default <= 0 || maxListSize == 0) null else default.coerceAtMost(maxListSize)

    internal fun check(query: SingleQuery, scope: FilterExpression = MatchAllFilter) {
        checkFilter(query.filter, scope, counting = false)
    }

    internal fun check(query: ListQuery, scope: FilterExpression = MatchAllFilter) {
        checkResultSize(query.limit, "list")
        checkFilter(query.filter, scope, counting = false)
    }

    internal fun check(query: PagedQuery, scope: FilterExpression = MatchAllFilter) {
        checkPage(query)
        requireValid(query.total != TotalMode.EXACT || allowExactCount || countLimit == 0) {
            QueryViolation.ExactCountDisabled(label)
        }
        checkFilter(query.filter, scope, counting = query.total != TotalMode.NONE)
    }

    internal fun check(query: CursorQuery, scope: FilterExpression = MatchAllFilter) {
        query.size?.let { size ->
            requireValid(maxPageSize == 0 || size <= maxPageSize) {
                QueryViolation.SizeOutOfRange(label, "cursor size", size.toLong(), 1, maxPageSize.toLong(), "size")
            }
        }
        checkFilter(query.filter, scope, counting = false)
    }

    /**
     * The size of a cursor page that names none, from the entry's configured [default] list size, the one a list that
     * names no limit takes ([listDefault]): at most [maxPageSize]; [maxPageSize] when [default] is `0`; `null` when
     * both are `0`, so the gateway pages by its own size ([me.ahoo.wow.query.QueryGateway.DEFAULT_STREAM_CHUNK_SIZE]).
     */
    @InternalWowApi
    fun cursorDefault(default: Int): Int? = when {
        default > 0 -> if (maxPageSize == 0) default else default.coerceAtMost(maxPageSize)
        maxPageSize > 0 -> maxPageSize
        else -> null
    }

    /**
     * A resumable stream of a list, run as keyset chunks of the server's size: bounded by time and
     * bulkhead permits, not by rows, so neither its limit nor its chunk size is checked, only
     * its filter.
     */
    internal fun checkStream(query: CursorQuery, scope: FilterExpression = MatchAllFilter) {
        checkFilter(query.filter, scope, counting = false)
    }

    internal fun check(query: AggregationQuery, scope: FilterExpression = MatchAllFilter) {
        if (query.groupBy.isNotEmpty() && query.limit != null) {
            checkResultSize(query.limit, "aggregation")
        }
        val filterNodes = checkFilters(
            listOf(query.filter) +
                query.elements.map(AggregationElement::filter) +
                query.metrics.map(AggregationMetric::filter).filter { it !== MatchAllFilter } +
                scope.asScopeFilters(),
            rejectMatchAll = false,
        )
        requireValid(allowExpensiveOperators || query.elements.isEmpty()) {
            QueryViolation.ExpensiveOperatorDisabled(
                label,
                "aggregation elements",
                plural = true,
                location = "elements"
            )
        }
        val metricAliases = query.metrics.mapTo(hashSetOf(), AggregationMetric::alias)
        requireValid(allowExpensiveOperators || query.sort.none { it.field.path in metricAliases }) {
            QueryViolation.ExpensiveOperatorDisabled(label, "aggregation metric sorting", location = "sort")
        }
        if (!allowExpensiveOperators) {
            query.metrics.forEach(::checkMetricCost)
            query.groupBy.forEach(::checkGroupCost)
        }
        query.having?.let { checkHaving(it, filterNodes) }
    }

    /** Rejects [metric] when its [MetricSpec] cost is expensive: arithmetic, derived, FIRST and LAST. */
    private fun checkMetricCost(metric: AggregationMetric) {
        if (metric.spec.cost(metric) != OperatorCost.EXPENSIVE) return
        val arithmetic = metric.hasArithmeticExpression()
        val construct = if (arithmetic) "aggregation arithmetic expressions" else "aggregation metric[${metric.spec}]"
        throw QueryViolation.ExpensiveOperatorDisabled(label, construct, arithmetic, "metrics").rejection()
    }

    /** Rejects [group] when its [GroupSpec] cost is expensive: an expression input, a dense fill or a date part. */
    private fun checkGroupCost(group: AggregationGroup) {
        if (group.spec.cost(group) != OperatorCost.EXPENSIVE) return
        val (construct, plural) = when {
            group.inputExpression != null -> "aggregation expression groups" to true
            group.spec.baseCost == OperatorCost.EXPENSIVE -> "aggregation group[${group.spec}]" to false
            else -> "aggregation dense fill" to false
        }
        throw QueryViolation.ExpensiveOperatorDisabled(label, construct, plural, "groupBy").rejection()
    }

    internal fun check(query: CountQuery, scope: FilterExpression = MatchAllFilter) {
        query.limit?.let { limit ->
            requireValid(countLimit == 0 || limit <= countLimit) {
                QueryViolation.SizeOutOfRange(label, "count limit", limit.toLong(), 1, countLimit.toLong(), "limit")
            }
        }
        checkFilter(query.filter, scope, counting = true)
    }

    /**
     * The most groups [query] may answer under this budget: its own limit when it names one, else the smaller of
     * [AggregationQuery.DEFAULT_LIMIT] and [maxListSize] (or [AggregationQuery.DEFAULT_LIMIT] when [maxListSize] is
     * `0`). The query itself keeps `limit == null` so [me.ahoo.wow.query.aggregation.checksTruncation] still tells
     * that the caller named no limit.
     */
    internal fun aggregationLimit(query: AggregationQuery): Int = query.limit
        ?: if (maxListSize == 0) AggregationQuery.DEFAULT_LIMIT else AggregationQuery.DEFAULT_LIMIT.coerceAtMost(maxListSize)

    /**
     * The limit a count of [query] runs with under this budget: the query's own, else [countLimit];
     * `null` counts exactly.
     */
    internal fun countLimit(query: CountQuery): Int? = query.limit ?: totalLimit

    /** The bound of a paged query's [BOUNDED][TotalMode.BOUNDED] total: [countLimit], `null` when it is `0`. */
    val totalLimit: Int?
        get() = countLimit.takeIf { it > 0 }

    private fun FilterExpression.asScopeFilters(): List<FilterExpression> =
        if (this === MatchAllFilter) emptyList() else listOf(this)

    private fun checkFilter(filter: FilterExpression, scope: FilterExpression, counting: Boolean) {
        checkFilters(listOf(filter) + scope.asScopeFilters(), rejectMatchAll = !allowExpensiveOperators && counting)
    }

    /** [limit], at least 1 and at most [maxListSize]; `null`, every match, only when [maxListSize] is `0`. */
    private fun checkResultSize(limit: Int?, queryName: String) {
        val minimum = if (maxListSize == 0) 0 else 1
        requireValid(maxListSize == 0 || limit != null && limit in minimum..maxListSize) {
            QueryViolation.SizeOutOfRange(
                label,
                "$queryName query limit",
                (limit ?: 0).toLong(),
                minimum.toLong(),
                maxListSize.toLong(),
                "limit",
            )
        }
    }

    private fun checkPage(query: PagedQuery) {
        val pagination = query.pagination
        requireValid(maxPageSize == 0 || pagination.size <= maxPageSize) {
            QueryViolation.SizeOutOfRange(
                label,
                "page size",
                pagination.size.toLong(),
                1,
                maxPageSize.toLong(),
                PAGINATION_SIZE,
            )
        }
        val window = pagination.index.toLong() * pagination.size.toLong()
        requireValid(maxPageWindow == 0L || window <= maxPageWindow) {
            QueryViolation.SizeOutOfRange(label, "page window", window, null, maxPageWindow, PAGINATION)
        }
        // MongoDB's skip and Elasticsearch's from are ints: a deeper page is refused here, whatever the window allows.
        val offset = pagination.offset()
        requireValid(offset <= Int.MAX_VALUE) {
            QueryViolation.SizeOutOfRange(label, "page offset", offset, null, Int.MAX_VALUE.toLong(), PAGINATION)
        }
    }

    private fun checkFilters(filters: List<FilterExpression>, rejectMatchAll: Boolean): Int {
        var nodes = 0
        filters.walkFilterNodes().forEach { current ->
            nodes++
            requireValid(maxFilterNodes == 0 || nodes <= maxFilterNodes) {
                QueryViolation.FilterTooLarge(label, "query filter nodes", nodes, maxFilterNodes, FILTER)
            }
            checkFilterNode(current)
        }
        requireValid(!rejectMatchAll || !filters.all { it.isMatchAll() }) { QueryViolation.CountRequiresFilter(label) }
        return nodes
    }

    private fun checkFilterNode(filter: FilterExpression) {
        requireValid(allowExpensiveOperators || !filter.isExpensive()) {
            QueryViolation.ExpensiveOperatorDisabled(label, "query operator[${filter.operator}]", location = FILTER)
        }
        val valueCount = filter.budgetedValueCount()
        if (valueCount != null) {
            requireValid(maxFilterValues == 0 || valueCount <= maxFilterValues) {
                QueryViolation.FilterTooLarge(label, "query filter values", valueCount, maxFilterValues, FILTER)
            }
        }
    }

    private fun checkHaving(having: HavingExpression, sharedNodes: Int) {
        var nodes = sharedNodes
        having.walkHavingNodes().forEach { current ->
            nodes++
            requireValid(maxFilterNodes == 0 || nodes <= maxFilterNodes) {
                QueryViolation.FilterTooLarge(label, "filter and having nodes", nodes, maxFilterNodes, HAVING)
            }
            val valueCount = current.valueCount()
            if (valueCount > 0) {
                requireValid(maxFilterValues == 0 || valueCount <= maxFilterValues) {
                    QueryViolation.FilterTooLarge(label, "having values", valueCount, maxFilterValues, HAVING)
                }
            }
        }
    }

    companion object {
        private const val PAGINATION = "pagination"
        private const val PAGINATION_SIZE = "pagination.size"
        private const val HAVING = "having"
        const val DEFAULT_MAX_FILTER_NODES: Int = 128

        /** The default [maxFilterValues]: also the most aggregates a pinned events query names. */
        const val DEFAULT_MAX_FILTER_VALUES: Int = 1000
        const val DEFAULT_MAX_RESIDUAL_GROUPS: Int = 10_000

        /** The default [countLimit]. */
        const val DEFAULT_COUNT_LIMIT: Int = 10_000

        /** The default [timeout]. */
        val DEFAULT_TIMEOUT: Duration = 30.seconds
        const val HTTP_LABEL: String = "HTTP"
        const val IN_PROCESS_LABEL: String = "In-process"

        /** The HTTP budget with the default limits. */
        val HTTP_DEFAULT: QueryBudget = QueryBudget(HTTP_LABEL)

        /** The in-process budget with the default limits, the HTTP ones. */
        val IN_PROCESS_DEFAULT: QueryBudget = QueryBudget(IN_PROCESS_LABEL)
    }
}

/**
 * This cursor query with its page size filled in when it names none: [default], the size its entry gives one
 * ([QueryBudget.cursorDefault], or the entry's own default list size where it has no budget). Itself when it names a
 * size or [default] is `null`. Every entry fills a cursor's size through this one copy, so a field [CursorQuery] gains
 * is kept.
 */
@InternalWowApi
fun CursorQuery.withDefaultSize(default: Int?): CursorQuery =
    if (size != null || default == null) this else CursorQuery(filter, projection, sort, default, cursor)

/**
 * This list with its limit filled in when it names none: [default], the limit its entry gives one
 * ([QueryBudget.listDefault]). Itself when it names a limit or [default] is `null`, so it reads every match. Every entry
 * fills a list's limit through this one copy, so a field [ListQuery] gains is kept.
 */
@InternalWowApi
fun ListQuery.withDefaultLimit(default: Int?): ListQuery =
    if (limit != null || default == null) this else ListQuery(filter, projection, sort, default)
