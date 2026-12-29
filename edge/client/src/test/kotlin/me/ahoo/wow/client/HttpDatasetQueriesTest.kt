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

import io.mockk.mockk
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
import me.ahoo.wow.spi.read.TenantQueryApi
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

    @Test
    fun `a stream of a hosted dataset should resume at its host after a held end and a cut connection`(): Unit =
        FakePeer().use { shop ->
            // The dataset's own context is a peer too: no request of the stream, resumed or not, goes there.
            val urls = mapOf("shop" to shop.base, "analytics" to peer.base)
            val client = WowClient.service(
                "reader-service",
                EndpointResolver.of(urls, urls),
                WowClientOptions(retry = RetryPolicy.of(backoff = 1.milliseconds)),
            )
            val peers = PeerClients(
                modes = mapOf("shop" to PeerMode.SERVICE, "analytics" to PeerMode.SERVICE),
                local = setOf("mail"),
                contracts = setOf("shop"),
                service = lazyOf(client),
                user = lazyOf(client),
                defaultMode = PeerMode.SERVICE,
                serviceName = "reader-service",
                described = setOf("analytics"),
                datasetHosts = DatasetHosts.of(mapOf("analytics" to listOf("shop.*"))),
            )
            val queries = RoutedQueryApi(mockk<TenantQueryApi>(relaxed = true), peers, emptySet()) { false }
                .of(Caller.of(tenantId = "t1"))
            peer.reply(
                Reply.events(row("o-1"), "event: end\ndata: {\"reason\":\"hold-expired\",\"resumable\":true}\n\n"),
                Reply.cut(row("o-2")),
                Reply.events(row("o-3"), "event: end\ndata: {\"reason\":\"complete\",\"resumable\":false}\n\n"),
            )

            val rows = runBlocking {
                queries.datasets<OrderSummary>(DatasetName.of("shop", "sales_v1"))
                    .stream(ListQuery(MatchAllFilter)).toList()
            }

            rows.map { it.row.id }.assert().containsExactly("o-1", "o-2", "o-3")
            peer.taken.map { it.path }.distinct().assert().containsExactly("/wow/dataset/shop/sales_v1/query")
            peer.taken.map { it.headers["Last-Event-ID"] }.assert().containsExactly(null, "p-o-1", "p-o-2")
            shop.taken.assert().isEmpty()
        }

    private fun row(id: String): String = "event: row\nid: p-$id\ndata: {\"id\":\"$id\",\"total\":1}\n\n"
}
