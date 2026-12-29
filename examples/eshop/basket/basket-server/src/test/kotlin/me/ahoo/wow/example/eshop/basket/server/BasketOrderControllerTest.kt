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

package me.ahoo.wow.example.eshop.basket.server

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CountResult
import me.ahoo.wow.api.query.CursorPage
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.PagedList
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.DatasetQueries
import me.ahoo.wow.api.read.EventQueries
import me.ahoo.wow.api.read.FreshnessListener
import me.ahoo.wow.api.read.Positioned
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.QueryApi
import me.ahoo.wow.api.read.RowQueries
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.read.TenantSnapshotQueries
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import tools.jackson.databind.node.ObjectNode

/** [BasketOrderController] delegates order state reads to [QueryApi] as the request's caller. */
@OptIn(InternalWowApi::class)
class BasketOrderControllerTest {
    private val orderType = AggregateType("eshop-ordering", "order")
    private val alice = Caller.owner("alice")

    @Test
    fun `order should return 200 with the order state when the caller may see it`() {
        val state = WowJson.mapper.createObjectNode().put("status", "SUBMITTED").put("total", "17.00")
        val snapshot = Snapshot.of(
            ref = orderType.ref(Caller.DEFAULT_TENANT, "order-1"),
            version = 1,
            scope = Scope(ownerId = "alice"),
            access = emptyMap(),
            deleted = false,
            operator = Operator.of("alice", Caller.DEFAULT_TENANT),
            firstEventTime = 1_000L,
            lastEventTime = 1_000L,
            state = state,
        )
        val queries = RecordingOrderQueryApi(mapOf((alice to "order-1") to snapshot))

        val response = runBlocking { BasketOrderController(queries).order("order-1", alice) }

        response.statusCode.assert().isEqualTo(HttpStatus.OK)
        response.body.assert().isEqualTo(state)
        queries.requestedType.assert().isEqualTo(orderType)
    }

    @Test
    fun `order should return 404 when no order is visible to the caller`() {
        val queries = RecordingOrderQueryApi(emptyMap())

        val response = runBlocking { BasketOrderController(queries).order("missing", alice) }

        response.statusCode.assert().isEqualTo(HttpStatus.NOT_FOUND)
        response.body.assert().isNull()
        queries.requestedType.assert().isEqualTo(orderType)
    }

    private class RecordingOrderQueryApi(
        private val orders: Map<Pair<Caller, String>, Snapshot<ObjectNode>>,
    ) : QueryApi {
        var requestedType: AggregateType? = null

        override fun of(caller: Caller): Queries = object : Queries {
            override fun observing(listener: FreshnessListener): Queries = this

            override fun <S : Any> snapshots(stateType: Class<S>): TenantSnapshotQueries<S> =
                throw UnsupportedOperationException()

            override fun snapshots(type: AggregateType): TenantSnapshotQueries<ObjectNode> {
                requestedType = type
                return OrderSnapshots(type, caller)
            }

            override fun events(type: AggregateType): EventQueries = throw UnsupportedOperationException()

            override fun <R : Any> datasets(name: DatasetName, rowType: Class<R>): DatasetQueries<R> =
                throw UnsupportedOperationException()
        }

        override fun of(caller: Caller, target: TargetScope): Queries = throw UnsupportedOperationException()

        private inner class OrderSnapshots(
            override val type: AggregateType,
            private val caller: Caller,
        ) : TenantSnapshotQueries<ObjectNode> {
            override suspend fun state(id: String): Snapshot<ObjectNode>? = orders[caller to id]

            override suspend fun state(id: String, minVersion: Int): Snapshot<ObjectNode>? =
                throw UnsupportedOperationException()

            override suspend fun state(ref: AggregateRef): Snapshot<ObjectNode>? =
                throw UnsupportedOperationException()

            override suspend fun state(ref: AggregateRef, minVersion: Int): Snapshot<ObjectNode>? =
                throw UnsupportedOperationException()

            override fun <T : Any> dynamic(rowType: Class<T>): RowQueries<T> =
                throw UnsupportedOperationException()

            override suspend fun single(query: SingleQuery): Snapshot<ObjectNode>? =
                throw UnsupportedOperationException()

            override fun list(query: ListQuery): Flow<Snapshot<ObjectNode>> =
                throw UnsupportedOperationException()

            override fun stream(query: ListQuery, after: String?): Flow<Positioned<Snapshot<ObjectNode>>> =
                throw UnsupportedOperationException()

            override suspend fun paged(query: PagedQuery): PagedList<Snapshot<ObjectNode>> =
                throw UnsupportedOperationException()

            override suspend fun cursor(query: CursorQuery): CursorPage<Snapshot<ObjectNode>> =
                throw UnsupportedOperationException()

            override suspend fun count(query: CountQuery): CountResult = throw UnsupportedOperationException()

            override fun <G : Any> aggregate(query: AggregationQuery, groupType: Class<G>): Flow<G> =
                throw UnsupportedOperationException()
        }
    }
}
