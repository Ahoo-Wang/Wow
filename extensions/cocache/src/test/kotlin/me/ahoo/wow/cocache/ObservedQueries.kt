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

package me.ahoo.wow.cocache

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.read.FreshnessListener
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.read.SubscriptionQueries
import me.ahoo.wow.api.read.TenantSnapshotQueries
import me.ahoo.wow.spi.read.TenantQueryApi
import tools.jackson.databind.node.ObjectNode

/**
 * Queries as [queryApiOf] builds them, each list answer reporting [freshness] once before its first row (or never
 * when [freshness] returns `null`), and routing by tenant when [snapshotsOf] is given.
 */
fun observedQueryApiOf(
    snapshots: TenantSnapshotQueries<ObjectNode>,
    type: AggregateType = ORDER,
    freshness: () -> ReadFreshness? = { ReadFreshness.CURRENT },
): TenantQueryApi = observedQueryApiByTenant(type, freshness) { snapshots }

/** Per-tenant variant of [observedQueryApiOf] for multi-tenant batch tests. */
fun observedQueryApiByTenant(
    type: AggregateType = ORDER,
    freshness: () -> ReadFreshness? = { ReadFreshness.CURRENT },
    snapshotsOf: (String) -> TenantSnapshotQueries<ObjectNode>,
): TenantQueryApi = mockk {
    every { tenant(any()) } answers {
        val tenantId = firstArg<String>()
        val rows = snapshotsOf(tenantId)
        observedSubscriptionQueries(rows, type, freshness)
    }
}

private fun observedSubscriptionQueries(
    rows: TenantSnapshotQueries<ObjectNode>,
    type: AggregateType,
    freshness: () -> ReadFreshness?,
    listener: FreshnessListener? = null,
): SubscriptionQueries = mockk {
    fun observed(next: FreshnessListener): SubscriptionQueries {
        val composed = listener?.let { prev ->
            FreshnessListener { f ->
                prev.read(f)
                next.read(f)
            }
        } ?: next
        return observedSubscriptionQueries(rows, type, freshness, composed)
    }
    every { snapshots(type) } returns (listener?.let { ReportingSnapshots(rows, it, freshness) } ?: rows)
    every { observing(any()) } answers { observed(firstArg()) }
    every { (this@mockk as Queries).observing(any()) } answers { observed(firstArg()) }
}

private class ReportingSnapshots(
    private val rows: TenantSnapshotQueries<ObjectNode>,
    private val listener: FreshnessListener,
    private val freshness: () -> ReadFreshness?,
) : TenantSnapshotQueries<ObjectNode> by rows {
    override fun list(query: ListQuery): Flow<Snapshot<ObjectNode>> = flow {
        val answer = rows.list(query).toList()
        freshness()?.let(listener::read)
        emitAll(answer.asFlow())
    }
}
