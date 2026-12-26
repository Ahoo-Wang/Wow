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

package me.ahoo.wow.kernel

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.DatasetQueries
import me.ahoo.wow.api.read.EventQueries
import me.ahoo.wow.api.read.FreshnessListener
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.QueryApi
import me.ahoo.wow.api.read.SubscriptionQueries
import me.ahoo.wow.api.read.TenantSnapshotQueries
import me.ahoo.wow.api.read.TrustedQueries
import me.ahoo.wow.spi.read.TenantQueryApi
import tools.jackson.databind.node.ObjectNode

/**
 * The queries a subscription handler reads with ([me.ahoo.wow.api.subscribe.SubscriptionContext.queries]),
 * by the tenant of the commit it handles: the node's query API on a node, a test's fake in a domain module's test.
 */
@InternalWowApi
fun interface ContextQueries {
    /** The queries of a handler of a commit of [tenantId]. */
    fun of(tenantId: String): SubscriptionQueries

    @InternalWowApi
    companion object {
        /** No queries: a handler that reads fails, naming what the node lacks. */
        @JvmField
        val NONE: ContextQueries = ContextQueries {
            throw UnsupportedOperationException(
                "No queries are served to the handlers of this node: it has no query plane (wow.query.enabled).",
            )
        }

        /**
         * The queries of [api] by tenant, as a node and a test alike build them: those of a [TenantQueryApi], the
         * node's, which pins the tenant as trusted code ([TenantQueryApi.tenant]); for any other API, a test's fake
         * say, [QueryApi.of] a tenant-level caller ([Caller.tenantLevel]) of that tenant with no space, subject or
         * attribute, the rest [NodeQueryApi.trusted].
         */
        @JvmStatic
        fun of(api: NodeQueryApi): ContextQueries = if (api is TenantQueryApi) {
            ContextQueries(api::tenant)
        } else {
            ContextQueries { tenantId -> TenantQueries(api, tenantId) }
        }
    }
}

/** [api]'s queries in [tenantId], as a tenant-level caller of that tenant; see [ContextQueries.of]. */
private class TenantQueries(
    private val api: NodeQueryApi,
    override val tenantId: String,
    private val listener: FreshnessListener? = null,
) : SubscriptionQueries {
    // Stated, since a handler reads its commit's whole tenant: a caller with no owner does not reach it by itself.
    private val queries by lazy {
        val base = api.of(Caller.of(tenantId = tenantId, tenantLevel = true))
        listener?.let(base::observing) ?: base
    }

    override fun observing(listener: FreshnessListener): SubscriptionQueries {
        val prev = this.listener
        val combined = if (prev == null) {
            listener
        } else {
            FreshnessListener { freshness ->
                prev.read(freshness)
                listener.read(freshness)
            }
        }
        return TenantQueries(api, tenantId, combined)
    }

    override fun <S : Any> snapshots(stateType: Class<S>): TenantSnapshotQueries<S> = queries.snapshots(stateType)

    override fun snapshots(type: AggregateType): TenantSnapshotQueries<ObjectNode> = queries.snapshots(type)

    override fun events(type: AggregateType): EventQueries = queries.events(type)

    override fun <R : Any> datasets(name: DatasetName, rowType: Class<R>): DatasetQueries<R> =
        queries.datasets(name, rowType)

    override fun trusted(): TrustedQueries {
        val base = api.trusted()
        return listener?.let(base::observing) ?: base
    }

    /**
     * Refused: these queries read as a caller of the tenant, whose reads are never revealed, and [api] pins no tenant
     * for trusted code. A test reads a handler's revealed queries through the node's query API (`memoryQueries`),
     * a [TenantQueryApi].
     */
    override fun revealed(): SubscriptionQueries = throw UnsupportedOperationException(
        "$api pins no tenant for trusted code, so it has no revealing queries of tenant $tenantId: a handler's " +
            "revealed() needs the node's query API (a TenantQueryApi), as memoryQueries gives a test."
    )
}
