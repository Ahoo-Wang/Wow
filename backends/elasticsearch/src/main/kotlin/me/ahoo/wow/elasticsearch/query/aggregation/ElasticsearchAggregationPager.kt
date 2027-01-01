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

package me.ahoo.wow.elasticsearch.query.aggregation

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch._types.FieldValue
import co.elastic.clients.elasticsearch._types.SortOptions
import co.elastic.clients.elasticsearch._types.SortOrder
import co.elastic.clients.elasticsearch._types.aggregations.Aggregation
import co.elastic.clients.elasticsearch._types.query_dsl.Query
import co.elastic.clients.elasticsearch.core.SearchRequest
import co.elastic.clients.elasticsearch.core.search.ResponseBody
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.elasticsearch.query.DEFAULT_PIT_KEEP_ALIVE
import me.ahoo.wow.elasticsearch.query.DEFAULT_SEARCH_BATCH_SIZE
import me.ahoo.wow.elasticsearch.query.ElasticsearchPointInTime
import me.ahoo.wow.elasticsearch.query.awaitElasticsearchQuery
import me.ahoo.wow.elasticsearch.query.requireComplete
import me.ahoo.wow.elasticsearch.query.toObjectNode
import me.ahoo.wow.elasticsearch.query.withTimeout
import me.ahoo.wow.query.backend.GroupWindow
import tools.jackson.databind.node.ObjectNode
import java.time.Duration
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

internal const val ROOT_AGGREGATION = "__wow_aggregation"
internal const val GROUP_AGGREGATION = "__wow_groups"

/** The null group beside a native top-N's `terms` ([missingAggregation]). */
internal const val MISSING_AGGREGATION = "__wow_missing"

/**
 * A bucket_script pipeline requires a multi-bucket parent aggregation. Grouped queries nest the
 * metrics under the composite [GROUP_AGGREGATION], but a summary (ungrouped) query would otherwise
 * leave them under single-bucket scopes (`filter`/`nested`), which Elasticsearch rejects with
 * "Expected a multi bucket aggregation". One catch-all `filters` bucket provides the required
 * multi-bucket parent without changing any computed value.
 */
internal const val SUMMARY_BUCKET_AGGREGATION = "__wow_summary_bucket"
internal const val SUMMARY_BUCKET_KEY = "_wow"

internal class ElasticsearchAggregationPager(
    private val client: ElasticsearchAsyncClient,
    private val indexName: String,
    private val batchSize: Int = DEFAULT_SEARCH_BATCH_SIZE,
    keepAlive: Duration = DEFAULT_PIT_KEEP_ALIVE,
) {
    private val pointInTime = ElasticsearchPointInTime(client, indexName, keepAlive)

    init {
        require(batchSize in 1..DEFAULT_SEARCH_BATCH_SIZE) {
            "batchSize must be between 1 and $DEFAULT_SEARCH_BATCH_SIZE."
        }
        require(keepAlive.toMillis() > 0) { "keepAlive must be greater than or equal to 1ms." }
    }

    /**
     * Streams the plan's groups in composite order: every group for [GroupWindow.All], otherwise pages sized to stop
     * at the window's limit. An ungrouped plan answers with its one summary row. A window whose limit fits one page
     * is one search, so it needs no point in time: there is no second page for the index to change under.
     */
    fun execute(
        plan: ElasticsearchAggregationPlan,
        window: GroupWindow,
        timeout: Duration?,
    ): Flow<ObjectNode> {
        val limit = (window as? GroupWindow.First)?.limit
        if (plan.rootSources.isNotEmpty()) return executeRootGroups(plan, limit, timeout)
        if (plan.metricOrder.isNotEmpty()) return executeTopN(plan, checkNotNull(limit), timeout)
        if (plan.groupSources.isEmpty()) {
            return flow { emit(search(plan, null, plan.aggregation(emptyMap(), 0), timeout).summary(plan)) }
        }
        // Built before the point in time opens, so a plan that cannot be expressed fails without one.
        val firstAggregation = plan.aggregation(emptyMap(), plan.pageSize(limit, 0))
        if (limit != null && limit <= plan.pageSize(null, 0)) {
            return flow {
                searchPage(plan, null, 0, firstAggregation, timeout).rows.forEach { emit(it) }
            }
        }
        return pointInTime.use(timeout) { pit ->
            var page = searchPage(plan, pit, 0, firstAggregation, timeout)
            page.rows.forEach { emit(it) }
            while (!page.shouldStop(limit)) {
                val nextAggregation = plan.aggregation(page.afterKey, plan.pageSize(limit, page.fetched))
                page = searchPage(plan, pit, page.fetched, nextAggregation, timeout)
                page.rows.forEach { emit(it) }
            }
        }
    }

    /**
     * The first [limit] groups of a native top-N ([ElasticsearchAggregationPlan.metricOrder]): one `terms` request
     * ordered by the metric, on an index whose one primary shard makes the order exact, and beside it a
     * [missingAggregation], the null group a `terms` leaves out (#7547), ranked among them by the same order. One
     * search, so no point in time.
     */
    private fun executeTopN(
        plan: ElasticsearchAggregationPlan,
        limit: Int,
        timeout: Duration?,
    ): Flow<ObjectNode> = flow {
        val group = plan.groupSources.single()
        val metrics = plan.metricAggregations()
        val inner = buildMap {
            put(GROUP_AGGREGATION, group.value().toBucketAggregation(limit, metrics, plan.metricOrder))
            group.value().missingAggregation(metrics)?.let { put(MISSING_AGGREGATION, it) }
        }
        // One scope holds both: the innermost element's, or a match-all filter over the records.
        val aggregation = if (plan.elements.isEmpty()) {
            Aggregation.of { builder -> builder.filter { it.matchAll { all -> all } }.aggregations(inner) }
        } else {
            plan.elementAggregations(inner).values.single()
        }
        val response = search(plan, null, aggregation, timeout)
        val scope = if (plan.elements.isEmpty()) {
            response.aggregations().getValue(ROOT_AGGREGATION).filter().aggregations()
        } else {
            response.innermost(plan)
        }
        val buckets = scope.getValue(GROUP_AGGREGATION).keyedBuckets(group.name(), limit, complete = false)
        plan.ranked(buckets, scope[MISSING_AGGREGATION].nullGroup()).take(limit).forEach { bucket ->
            emit(
                linkedMapOf<String, Any?>(group.name() to bucket.key).toObjectNode()
                    .setAll(plan.toRow(bucket.docCount, bucket.aggregations)),
            )
        }
    }

    /** [buckets], in [ElasticsearchAggregationPlan.metricOrder], with [nullGroup] where that order puts it. */
    private fun ElasticsearchAggregationPlan.ranked(
        buckets: List<KeyedBucket>,
        nullGroup: KeyedBucket?
    ): List<KeyedBucket> {
        if (nullGroup == null) return buckets
        val at = buckets.indexOfFirst { precedes(nullGroup, it) }.takeIf { it >= 0 } ?: buckets.size
        return buckets.subList(0, at) + nullGroup + buckets.subList(at, buckets.size)
    }

    /**
     * Whether [nullGroup] comes before [other] in the top-N's order: each path in its direction, the null key before
     * every other ascending, as the composite and the core order it. The order ends with the key, so it decides.
     */
    private fun ElasticsearchAggregationPlan.precedes(nullGroup: KeyedBucket, other: KeyedBucket): Boolean {
        metricOrder.forEach { order ->
            val path = order.name()
            val comparison = if (path == KEY_ORDER) -1 else nullGroup.orderValue(path).compareTo(other.orderValue(path))
            val directed = if (order.value() == SortOrder.Desc) -comparison else comparison
            if (directed != 0) return directed < 0
        }
        return false
    }

    /** The value a `terms` order path reads of this bucket: its documents, a filter's documents or a cardinality. */
    private fun KeyedBucket.orderValue(path: String): Long {
        if (path == COUNT_ORDER) return docCount
        val names = path.split('>')
        var scope = aggregations
        names.dropLast(1).forEach { scope = scope.getValue(it).filter().aggregations() }
        val metric = scope.getValue(names.last())
        return if (metric.isFilter) metric.filter().docCount() else metric.cardinality().value()
    }

    /**
     * Streams the groups of a plan with [ElasticsearchAggregationPlan.rootSources]: pages of an outer composite over
     * the root records, each outer bucket holding all of its element groups. The rows come in sort order, since the
     * root groups lead it.
     */
    private fun executeRootGroups(
        plan: ElasticsearchAggregationPlan,
        limit: Int?,
        timeout: Duration?,
    ): Flow<ObjectNode> {
        val capacity = plan.pageSize(null, 0)
        val rows = pointInTime.use(timeout) { pit ->
            var page = searchRootPage(plan, pit, RootPage(), capacity, limit, timeout)
            page.rows.forEach { emit(it) }
            while (!page.shouldStop(limit)) {
                page = searchRootPage(plan, pit, page, capacity, limit, timeout)
                page.rows.forEach { emit(it) }
            }
        }
        return if (limit == null) rows else rows.take(limit)
    }

    private suspend fun searchRootPage(
        plan: ElasticsearchAggregationPlan,
        pit: ElasticsearchPointInTime.Session,
        previous: RootPage,
        capacity: Int,
        limit: Int?,
        timeout: Duration?,
    ): RootPage {
        val wanted = wantedRootBuckets(limit, previous.fetched, previous.buckets, previous.rows.size)
        val size = rootPageSize(previous.size, previous.widest, capacity, wanted)
        val aggregation = plan.rootAggregation(previous.afterKey, size, capacity)
        val response = search(plan, pit, aggregation, timeout)
        val composite = response.aggregations().getValue(ROOT_AGGREGATION).composite()
        val buckets = composite.buckets().array()
        val groups = buckets.map { it.rootRows(plan, capacity) }
        val rows = groups.flatten()
        return RootPage(
            rows = rows,
            afterKey = composite.afterKey(),
            size = size,
            buckets = buckets.size,
            fetched = previous.fetched + rows.size,
            widest = max(previous.widest, groups.maxOfOrNull { it.size } ?: 0),
            exhausted = buckets.isEmpty(),
        )
    }

    private fun ElasticsearchAggregationPlan.rootAggregation(
        afterKey: Map<String, FieldValue>,
        size: Int,
        innerSize: Int,
    ): Aggregation {
        val inner = if (groupSources.isEmpty()) {
            summaryMetricAggregations()
        } else {
            innerGroupAggregations(innerSize, metricAggregations())
        }
        return Aggregation.of { builder ->
            builder.composite { composite ->
                composite.sources(rootSources).size(size).apply {
                    if (afterKey.isNotEmpty()) after(afterKey)
                }
            }.aggregations(elementAggregations(inner))
        }
    }

    private suspend fun searchPage(
        plan: ElasticsearchAggregationPlan,
        pit: ElasticsearchPointInTime.Session?,
        fetched: Int,
        aggregation: Aggregation,
        timeout: Duration?,
    ): AggregationPage {
        val response = search(plan, pit, aggregation, timeout)
        val composite = response.innermost(plan).getValue(GROUP_AGGREGATION).composite()
        val rows = composite.buckets().array().map { it.toRow(plan) }
        return AggregationPage(rows, composite.afterKey(), fetched + rows.size)
    }

    private fun ElasticsearchAggregationPlan.pageSize(limit: Int?, fetched: Int): Int {
        val bucketWidth = 1 + metrics.sumOf { it.subBuckets } + metrics.count { it.filter != null }
        val pageCapacity = (batchSize / bucketWidth).coerceAtLeast(1)
        return if (limit == null) pageCapacity else min(pageCapacity, limit - fetched)
    }

    /** The buckets one metric adds per group: a terms or top-hits sub-aggregation adds one. */
    private val ElasticsearchAggregationMetric.subBuckets: Int
        get() = when (this) {
            is ElasticsearchAggregationMetric.Any, is ElasticsearchAggregationMetric.Edge -> 1
            is ElasticsearchAggregationMetric.Count, is ElasticsearchAggregationMetric.Numeric,
            is ElasticsearchAggregationMetric.DistinctCount, is ElasticsearchAggregationMetric.Percentile,
            is ElasticsearchAggregationMetric.Derived,
            -> 0
        }

    private suspend fun search(
        plan: ElasticsearchAggregationPlan,
        pit: ElasticsearchPointInTime.Session?,
        aggregation: Aggregation,
        timeout: Duration?,
    ): ResponseBody<Map<*, *>> {
        val request = SearchRequest.of {
            it.query(plan.rootQuery)
                .size(0)
                .allowPartialSearchResults(false)
                .trackTotalHits { track -> track.enabled(false) }
                .runtimeMappings(plan.runtimeMappings)
                .aggregations(ROOT_AGGREGATION, aggregation)
                .withTimeout(timeout)
                .apply {
                    if (pit == null) {
                        index(indexName)
                    } else {
                        pit { pointInTime ->
                            pointInTime.id(pit.id)
                                .keepAlive { keepAlive ->
                                    keepAlive.time(
                                        this@ElasticsearchAggregationPager.pointInTime.keepAliveValue,
                                    )
                                }
                        }
                    }
                }
        }
        val response = client.search(request, Map::class.java).awaitElasticsearchQuery(timeout)
        pit?.update(response.pitId())
        return response.requireComplete(timeout)
    }

    private fun ElasticsearchAggregationPlan.aggregation(
        afterKey: Map<String, FieldValue>,
        pageSize: Int,
    ): Aggregation {
        var aggregations = if (groupSources.isEmpty()) {
            summaryMetricAggregations()
        } else {
            mapOf(GROUP_AGGREGATION to groupAggregation(afterKey, pageSize))
        }
        aggregations = elementAggregations(aggregations)
        if (elements.isNotEmpty()) return aggregations.values.single()
        if (groupSources.isNotEmpty()) return aggregations.getValue(GROUP_AGGREGATION)
        return Aggregation.of { builder ->
            builder.filter { it.matchAll { matchAll -> matchAll } }.aggregations(aggregations)
        }
    }

    /** Wraps [inner] in the nested and filter scope of each element, outermost first. */
    private fun ElasticsearchAggregationPlan.elementAggregations(
        inner: Map<String, Aggregation>,
    ): Map<String, Aggregation> {
        var aggregations = inner
        elements.indices.reversed().forEach { index ->
            val element = elements[index]
            val scope = aggregations
            val filter = Aggregation.of { builder -> builder.filter(element.filter).aggregations(scope) }
            val nested = Aggregation.of { builder ->
                builder.nested { it.path(element.path) }
                    .aggregations(filterAggregationName(index), filter)
            }
            aggregations = mapOf(nestedAggregationName(index) to nested)
        }
        return aggregations
    }

    private fun ElasticsearchAggregationPlan.groupAggregation(
        afterKey: Map<String, FieldValue>,
        pageSize: Int,
    ): Aggregation = Aggregation.of { builder ->
        builder.composite { composite ->
            composite.sources(groupSources).size(pageSize).apply {
                if (afterKey.isNotEmpty()) after(afterKey)
            }
        }.aggregations(metricAggregations())
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod") // One exhaustive branch per metric type.
    private fun ElasticsearchAggregationPlan.metricAggregations(): Map<String, Aggregation> = buildMap {
        metrics.forEach { metric ->
            val aggName = metricAggregationName(metric.alias)
            when (metric) {
                is ElasticsearchAggregationMetric.Count -> metric.filter?.let { filter ->
                    put(metricFilterAggregationName(metric.alias), Aggregation.of { builder -> builder.filter(filter) })
                }

                is ElasticsearchAggregationMetric.Any -> putMetricAggregations(
                    metric,
                    aggName to if (metric.tieKey.isEmpty()) {
                        Aggregation.of { builder -> builder.terms { terms -> terms.field(metric.field).size(1) } }
                    } else {
                        firstHit(metric.field, metric.epochMillis, metric.tieKey.map { it to SortOrder.Asc })
                    },
                )

                is ElasticsearchAggregationMetric.Numeric -> putMetricAggregations(
                    metric,
                    aggName to Aggregation.of { builder ->
                        when (metric.function) {
                            AggregationFunction.SUM -> builder.sum { it.field(metric.field) }
                            AggregationFunction.AVG -> builder.avg { it.field(metric.field) }
                            AggregationFunction.MIN -> builder.min { it.field(metric.field) }
                            AggregationFunction.MAX -> builder.max { it.field(metric.field) }
                            AggregationFunction.STDDEV, AggregationFunction.VARIANCE ->
                                builder.scriptedMetric(metric.spread())
                        }
                    },
                    metric.valueCountAlias to Aggregation.of { builder ->
                        builder.valueCount { it.field(metric.field) }
                    },
                )

                is ElasticsearchAggregationMetric.Edge -> putMetricAggregations(metric, aggName to metric.topHit())

                is ElasticsearchAggregationMetric.DistinctCount -> putMetricAggregations(
                    metric,
                    aggName to Aggregation.of { builder ->
                        builder.cardinality { it.field(metric.field).precisionThreshold(DISTINCT_COUNT_PRECISION) }
                    },
                )

                is ElasticsearchAggregationMetric.Percentile -> putMetricAggregations(
                    metric,
                    aggName to Aggregation.of { builder ->
                        builder.percentiles {
                            it.field(metric.field)
                                .percents(listOf(metric.percentile))
                                .keyed(false)
                        }
                    },
                    metric.valueCountAlias to Aggregation.of { builder ->
                        builder.valueCount { it.field(metric.field) }
                    },
                )

                is ElasticsearchAggregationMetric.Derived -> put(
                    aggName,
                    Aggregation.of { builder ->
                        builder.bucketScript { bucketScript ->
                            bucketScript.bucketsPath { it.dict(metric.bucketsPath) }
                                .script(metric.script)
                        }
                    },
                )
            }
        }
    }

    /**
     * Wraps summary (ungrouped) metric aggregations in one catch-all [SUMMARY_BUCKET_AGGREGATION]
     * bucket whenever a derived metric requires a multi-bucket bucket_script parent.
     */
    private fun ElasticsearchAggregationPlan.summaryMetricAggregations(): Map<String, Aggregation> {
        val aggregations = metricAggregations()
        if (metrics.none { it is ElasticsearchAggregationMetric.Derived }) {
            return aggregations
        }
        return mapOf(
            SUMMARY_BUCKET_AGGREGATION to Aggregation.of { builder ->
                builder.filters { filters ->
                    filters.filters { buckets ->
                        buckets.keyed(
                            mapOf(SUMMARY_BUCKET_KEY to Query.of { it.matchAll { matchAll -> matchAll } }),
                        )
                    }
                }.aggregations(aggregations)
            },
        )
    }

    /**
     * One page of outer buckets, and what sizes the next one ([rootPageSize]): the [size] this one asked for, zero
     * before the first; the count of outer [buckets] it returned and the [rows] they held, which tell its yield; the
     * rows [fetched] so far; and [widest], the most element groups one outer bucket has held on any page. [exhausted]
     * says the outer composite has no more buckets.
     */
    private class RootPage(
        val rows: List<ObjectNode> = emptyList(),
        val afterKey: Map<String, FieldValue> = emptyMap(),
        val size: Int = 0,
        val buckets: Int = 0,
        val fetched: Long = 0L,
        val widest: Int = 0,
        val exhausted: Boolean = false,
    ) {
        fun shouldStop(limit: Int?): Boolean =
            exhausted || afterKey.isEmpty() || (limit != null && fetched >= limit)
    }

    private class AggregationPage(
        val rows: List<ObjectNode>,
        val afterKey: Map<String, FieldValue>,
        val fetched: Int,
    ) {
        fun shouldStop(limit: Int?): Boolean =
            afterKey.isEmpty() || rows.isEmpty() || (limit != null && fetched >= limit)
    }
}

/**
 * How many outer buckets the next page of root groups asks for, at least one. The first page, of no [previousSize],
 * probes one. A later one asks for as many as fit [capacity] at the [widest] seen, at most twice as many as the page
 * before, so that narrow groups followed by wide ones do not pass `search.max_buckets` (#10646), and for no more than
 * [wanted] ([wantedRootBuckets]). Without a [wanted], as after a page that held no row, only the first two bound it,
 * so the pages double through a run of groups the element filters leave empty.
 */
internal fun rootPageSize(previousSize: Int, widest: Int, capacity: Int, wanted: Int?): Int {
    if (previousSize == 0) return 1
    val fit = capacity / widest.coerceAtLeast(1)
    val grown = if (previousSize > capacity / 2) capacity else previousSize * 2
    return minOf(fit, grown, wanted ?: Int.MAX_VALUE).coerceAtLeast(1)
}

/**
 * The outer buckets that should hold the rows still missing to [limit] after the [fetched] ones, at the yield of the
 * page before, whose [lastBuckets] held [lastRows]: at least one for each row, and more where the element filters leave
 * many of them without one. Only that page tells, not the ones before it: dense groups would hide for thousands of
 * pages that the groups after them are empty. Null when nothing tells: without a limit, before the first page, or after
 * a page without a row.
 */
internal fun wantedRootBuckets(limit: Int?, fetched: Long, lastBuckets: Int, lastRows: Int): Int? {
    if (limit == null || lastRows <= 0) return null
    val remaining = (limit - fetched).coerceAtLeast(1L).toDouble()
    // In doubles, whose product does not overflow, and whose conversion stops at the largest Int.
    return maxOf(remaining, ceil(remaining * lastBuckets / lastRows)).toInt()
}

internal fun nestedAggregationName(index: Int): String = "__wow_element_$index"

internal fun filterAggregationName(index: Int): String = "__wow_element_filter_$index"

internal fun metricFilterAggregationName(alias: String): String = "__wow_metric_filter_$alias"

internal fun metricAggregationName(alias: String): String = "__wow_m_$alias"

/**
 * Publishes a metric's aggregations directly, or nested under one filter aggregation
 * so only records accepted by the metric filter contribute to it.
 */
private fun MutableMap<String, Aggregation>.putMetricAggregations(
    metric: ElasticsearchAggregationMetric,
    vararg subAggregations: Pair<String, Aggregation>,
) {
    val filter = metric.filter
    if (filter == null) {
        subAggregations.forEach { (name, aggregation) -> put(name, aggregation) }
        return
    }
    put(
        metricFilterAggregationName(metric.alias),
        Aggregation.of { builder ->
            builder.filter(filter)
            subAggregations.forEach { (name, aggregation) -> builder.aggregations(name, aggregation) }
            builder
        },
    )
}

/**
 * The single earliest (FIRST) or latest (LAST) hit by `orderBy`, then by the record's key in the same direction,
 * carrying only the value's doc value.
 */
private fun ElasticsearchAggregationMetric.Edge.topHit(): Aggregation {
    val order = if (last) SortOrder.Desc else SortOrder.Asc
    return firstHit(field, epochMillis, (listOf(orderBy) + tieKey).map { it to order })
}

/** The first hit by [sorts], carrying only [field]'s doc value, as epoch milliseconds for a `date` ([epochMillis]). */
private fun firstHit(field: String, epochMillis: Boolean, sorts: List<Pair<String, SortOrder>>): Aggregation =
    Aggregation.of { builder ->
        builder.topHits { top ->
            top.size(1)
                .source { it.fetch(false) }
                .sort(
                    sorts.map { (path, order) ->
                        SortOptions.of { sort -> sort.field { it.field(path).order(order) } }
                    },
                )
                .docvalueFields { docValue ->
                    docValue.field(field).apply { if (epochMillis) format("epoch_millis") }
                }
        }
    }

/**
 * The `precision_threshold` of a distinct count: Elasticsearch's maximum, below which counts are close to exact. The
 * default (3000) made "executions per day" approximate from 3000 a day. A count above it is still an estimate, which
 * the schema publishes (`approximateMetrics`). The memory is about 8 bytes per distinct value up to the threshold,
 * per bucket.
 */
internal const val DISTINCT_COUNT_PRECISION = 40_000
