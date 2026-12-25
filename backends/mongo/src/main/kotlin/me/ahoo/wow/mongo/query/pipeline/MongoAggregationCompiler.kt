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

import com.mongodb.client.model.Accumulators
import com.mongodb.client.model.Aggregates
import com.mongodb.client.model.BsonField
import com.mongodb.client.model.Field
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Sorts
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.mongo.query.MongoMatchCompiler
import me.ahoo.wow.mongo.query.MongoSnapshotDocuments
import me.ahoo.wow.mongo.query.scoped
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.schema.QueryViolation
import org.bson.Document
import org.bson.conversions.Bson

/** The physical path of [field], [checked][MongoSnapshotDocuments.checked] before it enters a pipeline. */
internal fun AdmittedQuery<*>.path(field: QueryField<*>): String = MongoSnapshotDocuments.checked(physicalPath(field))

/**
 * Compiles an admitted aggregation to a MongoDB pipeline over the aggregate's snapshot collection (the 9.x compiler
 * of `query.aggregation`, in a package of its own so that its source paths differ from the 9.x module's):
 * `$match`, one `$unwind` per element scope and per multi-valued terms field, `$group`, the fill and metric projection, the native windows,
 * HAVING, the sort and the limit. Every path is a physical path admission resolved; every value is a literal.
 */
internal object MongoAggregationCompiler {
    /** Compiles [admitted] to a pipeline that ends with `$limit` [limit], or returns every group when it is `null`. */
    fun compile(
        admitted: AdmittedQuery<AggregationQuery>,
        limit: Int?,
        /** The documents' scope ([me.ahoo.wow.mongo.query.MongoQueryDocuments.scope]). */
        scope: Bson? = null,
    ): List<Bson> = buildList {
        val query = admitted.query
        val tieBreakers = admitted.aggregationTieKey.map { MongoSnapshotDocuments.checked(it.path) }
        requireNoMetricAliasedGroupKey(query)
        add(Aggregates.match(scoped(MongoMatchCompiler.compile(query.filter, admitted), scope)))

        query.elements.forEach { element ->
            val path = admitted.path(element.path)
            add(Aggregates.unwind("\$$path"))
            // An element scope is the array's objects: `$unwind` also emits a null or a scalar, which is no element.
            add(Aggregates.match(Filters.expr(Document("\$eq", listOf(Document("\$type", "\$$path"), "object")))))
            if (element.filter !== MatchAllFilter) {
                add(Aggregates.match(MongoMatchCompiler.compileScoped(element.filter, admitted)))
            }
        }

        query.groupBy.forEachIndexed { index, group ->
            if (group.multiValued(admitted)) addAll((group as AggregationGroup.Terms).termsValues(admitted, index))
        }

        val groupId = query.groupBy.takeIf { it.isNotEmpty() }?.let { groups ->
            val id = Document()
            val filters = groups.mapIndexedNotNull { index, group ->
                val (filter, expression) = group.compile(admitted, index)
                id[group.alias] = expression
                filter
            }
            if (filters.isNotEmpty()) {
                add(Aggregates.match(Filters.and(filters)))
            }
            id
        }

        edgeCandidates(query, admitted)?.let(::add)
        add(group(query, groupId, admitted, tieBreakers))
        add(project(query))
        val windows = MongoWindows(query)
        addAll(windows.stages())
        query.metrics.forEach { metric ->
            if (metric is AggregationMetric.Derived) {
                add(derivedProject(query, metric, windows))
            }
        }
        if (windows.windows.isNotEmpty()) add(windows.unset())
        addAll(postGroupStages(query, limit))
    }

    /**
     * Post-derivation `HAVING`, `$sort` and `$limit` stages. Any group whose double-capable metric holds a non-finite
     * `double` (`±Infinity` or `NaN`) bypasses native `HAVING` and sorts ahead of finite groups under a [limit] so
     * core validation always refuses it rather than letting native filtering or truncation hide overflow.
     */
    private fun postGroupStages(query: AggregationQuery, limit: Int?): List<Bson> = buildList {
        val nonFiniteGuard = nonFiniteDoubleGuard(query.metrics)
        query.having?.let { having ->
            val filter = nonFiniteGuard?.let { Filters.or(having.toHavingDocument(), Filters.expr(it)) }
                ?: having.toHavingDocument()
            add(Aggregates.match(filter))
        }
        val sort = query.effectiveSort()
        if (limit != null && nonFiniteGuard != null) {
            add(Aggregates.set(Field(NON_FINITE_SORT_KEY, Document("\$cond", listOf(nonFiniteGuard, 0, 1)))))
            val order = buildList {
                add(Sorts.ascending(NON_FINITE_SORT_KEY))
                sort.takeIf { it.isNotEmpty() }?.let { add(it.toBson()) }
            }
            add(Aggregates.sort(Sorts.orderBy(order)))
            add(Aggregates.limit(limit))
            add(Aggregates.unset(NON_FINITE_SORT_KEY))
        } else {
            sort.takeIf { it.isNotEmpty() }?.let { add(Aggregates.sort(it.toBson())) }
            limit?.let { add(Aggregates.limit(it)) }
        }
    }

    /**
     * Refuses a metric aliased `_id`, the field `$group` keeps a group's key in, which the protocol admits (#7213): its
     * accumulator would name the key a second time. It is the storage's limit ([QueryViolation.StorageUnsupported]), a
     * query the caller can mend under another alias; a group aliased `_id` is a field of the key and is taken.
     */
    private fun requireNoMetricAliasedGroupKey(query: AggregationQuery) {
        if (query.metrics.any { it.alias == GROUP_KEY }) {
            throw QueryViolation.StorageUnsupported(
                "a metric aliased $GROUP_KEY, the field MongoDB keeps a group's key in",
            ).rejection()
        }
    }

    /** The field `$group` keeps a group's key in. */
    private const val GROUP_KEY = "_id"

    /** Temporary sort key placing groups with non-finite double metrics ahead of finite ones under a limit. */
    private const val NON_FINITE_SORT_KEY = "__wow_non_finite"

    @Suppress("LongMethod")
    private fun group(
        query: AggregationQuery,
        id: Document?,
        admitted: AdmittedQuery<AggregationQuery>,
        tieBreakers: List<String>,
    ): Bson {
        val accumulators = buildList {
            query.metrics.forEach { metric ->
                val guard = metricFilter(metric, admitted)?.toGuardCondition()
                when (metric) {
                    is AggregationMetric.Count -> add(
                        if (guard == null) {
                            Accumulators.sum(metric.alias, 1)
                        } else {
                            Accumulators.sum(metric.alias, Document("\$cond", listOf(guard, 1, 0)))
                        },
                    )
                    is AggregationMetric.Any ->
                        add(anyAccumulator(query.metrics.indexOf(metric), metric, admitted, tieBreakers))
                    is AggregationMetric.Numeric -> {
                        val nullGuarded = metric.function == AggregationFunction.MIN ||
                            metric.function == AggregationFunction.MAX
                        val (participation, contributes) =
                            numericParticipation(metric.expression, nullGuarded, admitted)
                        // A plain field's sum and average are exact: of integers alone (a whole decimal is stored as
                        // one) `$avg` is a double, and `$sum` one past 64 bits (#10641); of Decimal128s each is a
                        // Decimal128 (#7590). Only an integer is made a decimal: a legacy double would keep 15 digits.
                        val accumulates = metric.function == AggregationFunction.SUM ||
                            metric.function == AggregationFunction.AVG
                        val input = if (accumulates && metric.expression is AggregationExpression.Field) {
                            integerAsDecimal(participation)
                        } else {
                            participation
                        }
                        add(metric.function.accumulate(metric.alias, guard.wrapParticipation(input)))
                        add(
                            Accumulators.sum(
                                metric.countAlias,
                                Document("\$cond", listOf(guard.wrapContribution(contributes), 1, 0)),
                            ),
                        )
                    }
                    is AggregationMetric.Percentile -> {
                        val (input, contributes) = numericParticipation(
                            metric.expression,
                            nullGuarded = true,
                            admitted,
                        )
                        add(
                            BsonField(
                                metric.alias,
                                Document(
                                    "\$percentile",
                                    Document("input", guard.wrapParticipation(input))
                                        .append("p", listOf(metric.percentile / PERCENT))
                                        .append("method", "approximate"),
                                ),
                            ),
                        )
                        add(
                            Accumulators.sum(
                                metric.countAlias,
                                Document("\$cond", listOf(guard.wrapContribution(contributes), 1, 0)),
                            ),
                        )
                    }
                    is AggregationMetric.DistinctCount -> add(
                        Accumulators.addToSet(
                            metric.alias,
                            guard.wrapParticipation(distinctCountInput(metric.expression, admitted)),
                        ),
                    )
                    is AggregationMetric.Derived -> Unit
                    is AggregationMetric.Edge ->
                        add(edgeAccumulator(query.metrics.indexOf(metric), metric, admitted, tieBreakers))
                }
            }
        }
        return Aggregates.group(id, accumulators)
    }

    /**
     * Marks, for every ANY, FIRST and LAST metric, whether each record takes part: it has the value (and, for FIRST
     * and LAST, the ordering field), and passes the metric filter. `$top` / `$bottom` sort by that mark first, so a
     * qualifying record wins whenever the group has one.
     */
    private fun edgeCandidates(query: AggregationQuery, admitted: AdmittedQuery<AggregationQuery>): Bson? {
        val marks = query.metrics.withIndex().filter {
            it.value is AggregationMetric.Edge || it.value is AggregationMetric.Any
        }.map { (index, metric) ->
            val conditions = buildList {
                when (metric) {
                    is AggregationMetric.Edge -> {
                        add(present(admitted.path(metric.field)))
                        add(present(admitted.path(checkNotNull(metric.orderBy))))
                    }
                    is AggregationMetric.Any -> add(present(admitted.path(metric.field)))
                    else -> Unit
                }
                metricFilter(metric, admitted)?.toGuardCondition()?.let(::add)
            }
            Field(edgeMark(index), Document("\$cond", listOf(Document("\$and", conditions), 1, 0)))
        }
        return marks.takeIf { it.isNotEmpty() }?.let { Aggregates.set(it) }
    }

    private fun present(path: String): Document =
        Document("\$ne", listOf(Document("\$ifNull", listOf("\$$path", null)), null))

    /**
     * FIRST is the top record by (mark desc, orderBy asc); LAST the bottom by (mark asc, orderBy asc). Records tied
     * on the ordering field are ordered by their aggregate ID and tenant, so the choice is stable.
     */
    private fun edgeAccumulator(
        index: Int,
        metric: AggregationMetric.Edge,
        admitted: AdmittedQuery<AggregationQuery>,
        tieBreakers: List<String>,
    ): BsonField {
        val mark = edgeMark(index)
        val orderBy = admitted.path(checkNotNull(metric.orderBy) { "Admission names every FIRST / LAST orderBy." })
        val first = metric is AggregationMetric.First
        val output = Document(
            "\$cond",
            listOf(
                Document("\$eq", listOf("\$$mark", 1)),
                "\$${admitted.path(metric.field)}",
                null,
            ),
        )
        val sortBy = Document(mark, if (first) -1 else 1).append(orderBy, 1)
        tieBreakers
            .filterNot(sortBy::containsKey)
            .forEach { sortBy.append(it, 1) }
        val accumulator = Document("sortBy", sortBy).append("output", output)
        return BsonField(metric.alias, Document(if (first) "\$top" else "\$bottom", accumulator))
    }

    /**
     * ANY is a FIRST by the record's key (#7899): the top record by (mark desc, then the tie-breakers, the aggregate
     * ID first), computed inside the group.
     */
    private fun anyAccumulator(
        index: Int,
        metric: AggregationMetric.Any,
        admitted: AdmittedQuery<AggregationQuery>,
        tieBreakers: List<String>,
    ): BsonField {
        val mark = edgeMark(index)
        val output = Document(
            "\$cond",
            listOf(Document("\$eq", listOf("\$$mark", 1)), "\$${admitted.path(metric.field)}", null),
        )
        val sortBy = Document(mark, -1)
        tieBreakers.forEach { sortBy.append(it, 1) }
        return BsonField(metric.alias, Document("\$top", Document("sortBy", sortBy).append("output", output)))
    }

    private fun edgeMark(index: Int): String = "__wow_edge_$index"

    /**
     * Compiles the record-level filter of [metric] against its enclosing scope,
     * or returns `null` for [MatchAllFilter] so unfiltered metrics keep their unwrapped accumulators.
     */
    private fun metricFilter(metric: AggregationMetric, admitted: AdmittedQuery<AggregationQuery>): Bson? {
        val filter = metric.filter
        if (filter === MatchAllFilter) {
            return null
        }
        if (admitted.query.elements.isEmpty()) {
            // A metric filter is translated to a `$cond` expression (MongoMetricFilterGuards), where `$eq` over the
            // array field `access_null` would compare the whole array to a string rather than matching an element.
            return MongoMatchCompiler.compile(filter, admitted, useNullMarker = false)
        }
        return MongoMatchCompiler.compileScoped(filter, admitted)
    }

    /** Wraps a participating value so records rejected by the filter contribute `null` instead. */
    private fun Any?.wrapParticipation(input: Any): Any = if (this == null) {
        input
    } else {
        Document("\$cond", listOf(this, input, null))
    }

    /** Extends a contribution predicate with the filter so rejected records add zero to the value count. */
    private fun Any?.wrapContribution(contributes: Any): Any = if (this == null) {
        contributes
    } else {
        Document("\$and", listOf(this, contributes))
    }

    private fun AggregationFunction.accumulate(field: String, input: Any): BsonField = when (this) {
        AggregationFunction.SUM -> Accumulators.sum(field, input)
        AggregationFunction.AVG -> Accumulators.avg(field, input)
        AggregationFunction.MIN -> Accumulators.min(field, input)
        AggregationFunction.MAX -> Accumulators.max(field, input)
        AggregationFunction.STDDEV,
        AggregationFunction.VARIANCE,
        -> BsonField(field, Document("\$stdDevPop", input))
    }

    private const val PERCENT = 100.0

    /** [value] as a Decimal128 when it is a BSON integer, else as it is: `$toDecimal` of a double keeps 15 digits. */
    private fun integerAsDecimal(value: Any): Document = Document(
        "\$let",
        Document("vars", Document("value", value)).append(
            "in",
            Document(
                "\$cond",
                listOf(
                    Document("\$in", listOf(Document("\$type", "\$\$value"), listOf("int", "long"))),
                    Document("\$toDecimal", "\$\$value"),
                    "\$\$value",
                ),
            ),
        ),
    )
}
