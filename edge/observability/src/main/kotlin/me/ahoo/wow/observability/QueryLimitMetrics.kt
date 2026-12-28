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

package me.ahoo.wow.observability

import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tags
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.query.admission.AdaptiveQueryLimit
import me.ahoo.wow.query.admission.QueryBulkhead
import me.ahoo.wow.query.dataset.QueryDatasets

/**
 * The query bulkheads' meters, read live: [WowMetrics.QUERY_LIMIT_CURRENT] of every bulkhead, and, of those
 * whose limit adapts, [WowMetrics.QUERY_PRESSURE], [WowMetrics.QUERY_LIMIT_DECREASES] and
 * [WowMetrics.QUERY_LIMIT_EVALUATION_FAILURES]; each tagged with its store. And the datasets'
 * [WowMetrics.QUERY_DATASET_COMMIT_FAILURES].
 */
@InternalWowApi
object QueryLimitMetrics {
    /** Registers the meters of [bulkheads] and of their adaptive [limits] in [meters]. */
    fun register(bulkheads: Collection<QueryBulkhead>, limits: Collection<AdaptiveQueryLimit>, meters: MeterRegistry) {
        bulkheads.forEach { bulkhead ->
            WowMetrics.QUERY_LIMIT_CURRENT.gauge(meters, bulkhead, tagsOf(bulkhead)) { it.limit.toDouble() }
        }
        limits.forEach { limit ->
            val tags = tagsOf(limit.bulkhead)
            WowMetrics.QUERY_PRESSURE.gauge(meters, limit, tags) { if (it.pressed) 1.0 else 0.0 }
            WowMetrics.QUERY_LIMIT_DECREASES.functionCounter(meters, limit, tags) { it.decreases.toDouble() }
            WowMetrics.QUERY_LIMIT_EVALUATION_FAILURES
                .functionCounter(meters, limit, tags) { it.evaluationFailures.toDouble() }
        }
    }

    /** Registers the meter of the changes of [datasets] a listener failed to commit in [meters]. */
    fun registerDatasets(datasets: QueryDatasets, meters: MeterRegistry) {
        WowMetrics.QUERY_DATASET_COMMIT_FAILURES
            .functionCounter(meters, datasets, Tags.empty()) { it.commitFailures.toDouble() }
    }

    private fun tagsOf(bulkhead: QueryBulkhead): Tags = WowMetrics.QUERY_LIMIT_CURRENT.tagsOf(bulkhead.store)
}
