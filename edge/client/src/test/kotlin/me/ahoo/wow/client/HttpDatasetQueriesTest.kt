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

package me.ahoo.wow.client

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.DatasetQueries
import me.ahoo.wow.api.read.datasets
import me.ahoo.wow.api.read.dynamic
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import kotlin.time.Duration.Companion.milliseconds

class HttpDatasetQueriesTest {
    private val peer = FakePeer()

    data class OrderSummary(val id: String = "", val total: Long = 0L)

    @AfterEach
    fun close() {
        peer.close()
    }

    @Test
    fun `HttpQueryApi returns DatasetQueries with name and dynamic re-decoding`(): Unit = runBlocking {
        val sales = DatasetName.of("shop", "sales_v1")
        HttpQueryApi.datasetPath(sales).assert().isEqualTo("/wow/dataset/shop/sales_v1/query")

        val queries = WowClient.service(
            "reader-service",
            EndpointResolver.of(mapOf("shop" to peer.base), mapOf("shop" to peer.base)),
            WowClientOptions(retry = RetryPolicy.of(backoff = 1.milliseconds)),
        ).queries.of(Caller.of(tenantId = "t1"))

        peer.reply(Reply.json(mapOf("list" to listOf(mapOf("id" to "o-1", "total" to 42)), "limited" to false)))
        val typed: DatasetQueries<OrderSummary> = queries.datasets(sales)
        typed.name.assert().isEqualTo(sales)
        val rows = typed.list(ListQuery(MatchAllFilter)).toList()
        rows.assert().containsExactly(OrderSummary("o-1", 42L))

        peer.reply(Reply.json(mapOf("list" to listOf(mapOf("id" to "o-1", "total" to 42)), "limited" to false)))
        val dynamic: DatasetQueries<ObjectNode> = typed.dynamic()
        dynamic.name.assert().isEqualTo(sales)
        val nodes = dynamic.list(ListQuery(MatchAllFilter)).toList()
        nodes.single().get("id").stringValue().assert().isEqualTo("o-1")
    }
}
