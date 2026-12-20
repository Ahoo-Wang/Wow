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

package me.ahoo.wow.query.policy

import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.query.aggregation.windows
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.error.QueryRequestException

private const val K_COUNT_PREFIX = "_k_count"

/** Whether this decision hides the groups of an aggregation that hold few records; a minimum of 1 hides none. */
internal val DatasetPolicyDecision.hidesGroups: Boolean
    get() = minGroupCount != null && minGroupCount > 1

/**
 * Refuses [query] when it computes a window while [decision] hides small groups: a window is computed over every group
 * before HAVING drops one ([DerivedExpression.Window]), so a row that is left would hold a hidden group's value.
 */
internal fun refuseWindows(query: AggregationQuery, decision: DatasetPolicyDecision, dataset: QueryDataset) {
    if (!decision.hidesGroups || query.windows.isEmpty()) return
    throw ReadDeniedException(
        FrameworkCodes.AUTH_FORBIDDEN,
        "Dataset [${dataset.name}] computes no window metric while dataset policy hides small groups: " +
            "a window's value is computed from theirs too.",
    )
}

/** Whether this metric computes a window over the groups, which [refuseWindows] refuses. */
internal val AggregationMetric.windowed: Boolean
    get() = this is AggregationMetric.Derived && expression.windows().isNotEmpty()

/** Plan produced by [enforceKAnonymity] for an [AggregationQuery]. */
internal data class KAnonymityPlan(
    val query: AggregationQuery,
    /** Alias holding the bucket row count for post-query suppression when ungrouped, or `null`. */
    val countAlias: String? = null,
    /** Synthetic metric alias added by enforcement that must be stripped from emitted buckets, or `null`. */
    val stripAlias: String? = null,
)

/**
 * Enforces k-anonymity (`minGroupCount > 1`) on [query]: reuses an existing unfiltered `COUNT` metric when
 * present (avoiding extra work and `MAX_METRICS` overflow, and keeping the user's metric intact), otherwise
 * appends a synthetic non-colliding count metric to strip from emitted buckets (or rejects cleanly with 400 when
 * already at [AggregationQuery.MAX_METRICS]).
 */
internal fun enforceKAnonymity(query: AggregationQuery, minGroupCount: Int?): KAnonymityPlan {
    if (minGroupCount == null || minGroupCount <= 1) return KAnonymityPlan(query)
    val existingCount = query.metrics.firstOrNull {
        it is AggregationMetric.Count && it.filter === MatchAllFilter
    }
    val countAlias: String
    val stripAlias: String?
    val metrics: List<AggregationMetric>
    if (existingCount != null) {
        countAlias = existingCount.alias
        stripAlias = null
        metrics = query.metrics
    } else {
        if (query.metrics.size >= AggregationQuery.MAX_METRICS) {
            throw QueryRequestException(
                message = "Aggregation query already declares ${query.metrics.size} metrics " +
                    "(limit ${AggregationQuery.MAX_METRICS}); include an unfiltered count metric or fewer metrics.",
                code = QueryErrorCodes.INVALID_REQUEST,
                name = "metrics",
                problem = QueryErrors.INVALID,
            )
        }
        val existingAliases = query.metrics.mapTo(HashSet()) { it.alias } + query.groupBy.map { it.alias }
        countAlias = generateSequence(0) { it + 1 }
            .map { idx -> if (idx == 0) K_COUNT_PREFIX else "${K_COUNT_PREFIX}_$idx" }
            .first { it !in existingAliases }
        stripAlias = countAlias
        metrics = query.metrics + AggregationMetric.Count.of(countAlias)
    }
    val combinedHaving = if (query.groupBy.isNotEmpty()) {
        val kHaving = HavingExpression.gte(countAlias, minGroupCount.toLong())
        query.having?.let { it and kHaving } ?: kHaving
    } else {
        query.having
    }
    val rewritten = AggregationQuery(
        filter = query.filter,
        elements = query.elements,
        groupBy = query.groupBy,
        metrics = metrics,
        sort = query.sort,
        limit = query.limit,
        having = combinedHaving,
    )
    return KAnonymityPlan(rewritten, countAlias = countAlias, stripAlias = stripAlias)
}
