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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.result.FrameworkCodes
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration.Companion.milliseconds

/**
 * Regression tests for URL-encoding context and dataset path segments in [HttpQueryApi.datasetPath] and
 * [HttpQueryApi.datasets].
 */
class HttpQueryDatasetPathEncodingTest {
    private val peer = FakePeer()

    @AfterEach
    fun close() {
        peer.close()
    }

    private data class PathCase(
        val label: String,
        val context: String,
        val dataset: String,
        val expectedRawPath: String,
    )

    @Test
    fun `datasetPath URL-encodes context and dataset segments using percent encoding`() {
        val cases = listOf(
            PathCase("normal segments", "shop", "sales_v1", "/wow/dataset/shop/sales_v1/query"),
            PathCase("spaces in both segments", "my shop", "q1 sales", "/wow/dataset/my%20shop/q1%20sales/query"),
            PathCase("a slash", "shop", "x/admin", "/wow/dataset/shop/x%2Fadmin/query"),
            PathCase("slash in context", "shop/eu", "sales", "/wow/dataset/shop%2Feu/sales/query"),
            PathCase(
                "query and fragment delimiters",
                "shop?x=1",
                "sales#frag;m=1",
                "/wow/dataset/shop%3Fx%3D1/sales%23frag%3Bm%3D1/query",
            ),
            PathCase("percent and unicode", "shop%20", "订单", "/wow/dataset/shop%2520/%E8%AE%A2%E5%8D%95/query"),
        )

        cases.forEach { case ->
            HttpQueryApi.datasetPath(case.context, case.dataset)
                .assert()
                .describedAs(case.label)
                .isEqualTo(case.expectedRawPath)
        }
    }

    @Test
    fun `a name or an id a proxy resolves away is refused, and nothing is sent`() {
        listOf("shop" to "..", "." to "sales", "shop" to "", "shop" to "../admin").forEach { (context, dataset) ->
            assertThrows<WowProblemException>("$context/$dataset") { HttpQueryApi.datasetPath(context, dataset) }
                .code.assert().isEqualTo(FrameworkCodes.QUERY_MALFORMED)
        }
        val box = AggregateType("shop", "box")
        val boxes = WowClient.service(
            "reader-service",
            EndpointResolver.of(mapOf("shop" to peer.base), mapOf("shop" to peer.base)),
        ).queries.of(Caller.of(tenantId = "t1")).snapshots(box)
        listOf(".", "..", "a/../b", "..;x", "\\..\\b").forEach { id ->
            assertThrows<WowProblemException>(id) { runBlocking { boxes.state(id) } }
                .code.assert().isEqualTo(FrameworkCodes.QUERY_MALFORMED)
        }
        peer.taken.assert().isEmpty()
    }

    @Test
    fun `datasets sends requests to the encoded dataset route path`(): Unit = runBlocking {
        val queries = WowClient.service(
            "reader-service",
            EndpointResolver.of(mapOf("shop" to peer.base), mapOf("shop" to peer.base)),
            WowClientOptions(retry = RetryPolicy.of(backoff = 1.milliseconds)),
        ).queries.of(Caller.of(tenantId = "t1"))

        peer.reply(Reply.json(mapOf("count" to 0, "exact" to true)))
        queries.datasets(DatasetName.of("shop", "sales_v1"), Map::class.java)
            .count(CountQuery(MatchAllFilter))
            .count.assert().isEqualTo(0L)
        peer.taken.single().path.assert().isEqualTo("/wow/dataset/shop/sales_v1/query")

        peer.taken.clear()
        peer.reply(Reply.json(mapOf("list" to emptyList<Any>(), "limited" to false)))
        queries.datasets(DatasetName.of("shop", "sales_v1"), Map::class.java)
            .list(ListQuery(MatchAllFilter))
            .toList()
            .assert()
            .isEmpty()
        peer.taken.single().path.assert().isEqualTo("/wow/dataset/shop/sales_v1/query")
    }
}
