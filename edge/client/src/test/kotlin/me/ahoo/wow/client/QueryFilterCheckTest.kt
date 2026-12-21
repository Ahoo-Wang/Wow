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
import me.ahoo.wow.api.query.AggregationElement
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.spi.json.query.QueryProtocolJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode
import java.time.Instant

/** Client-side refusal of non-scalar `eq`/`ne` filter values before HTTP send (#9832). */
class QueryFilterCheckTest {
    private val order = AggregateType("shop", "order")
    private val caller = Caller.of(tenantId = "t-1")

    @Test
    fun `HttpQueryApi should refuse container values on eq and ne for single and list queries (#9832)`(): Unit =
        runBlocking {
            FakePeer().use { peer ->
                WowClient.user(
                    UserCredential.NONE,
                    EndpointResolver.of(mapOf("shop" to peer.base), emptyMap()),
                    WowClientOptions.DEFAULT,
                ).use { client ->
                    val snapshots = client.queries.of(caller).snapshots(order)

                    val eqList = assertThrows<IllegalArgumentException> {
                        snapshots.single(SingleQuery(EqualFilter(QueryField("tags"), listOf("a", "b"))))
                    }
                    eqList.message.assert().contains("eq").contains("JSON scalar")

                    val nestedNe = assertThrows<IllegalArgumentException> {
                        snapshots.list(
                            ListQuery(
                                AndFilter(
                                    listOf(
                                        NorFilter(
                                            listOf(
                                                ElementMatchFilter(
                                                    QueryField("items"),
                                                    NotEqualFilter(QueryField("tags"), listOf("a", "b")),
                                                ),
                                            ),
                                        ),
                                    ),
                                ),
                            ),
                        ).toList()
                    }
                    nestedNe.message.assert().contains("ne").contains("JSON scalar")
                    peer.taken.assert().isEmpty()
                }
            }
        }

    @Test
    fun `HttpQueryApi should refuse container values on eq and ne in aggregation queries (#9832)`(): Unit =
        runBlocking {
            FakePeer().use { peer ->
                WowClient.user(
                    UserCredential.NONE,
                    EndpointResolver.of(mapOf("shop" to peer.base), emptyMap()),
                    WowClientOptions.DEFAULT,
                ).use { client ->
                    val snapshots = client.queries.of(caller).snapshots(order)

                    val metricEq = assertThrows<IllegalArgumentException> {
                        snapshots.aggregate(
                            AggregationQuery(
                                metrics = listOf(
                                    AggregationMetric.Count(
                                        "n",
                                        filter = EqualFilter(QueryField("tags"), listOf("x")),
                                    ),
                                ),
                            ),
                            Map::class.java,
                        ).toList()
                    }
                    metricEq.message.assert().contains("eq").contains("JSON scalar")

                    val elementEq = assertThrows<IllegalArgumentException> {
                        snapshots.aggregate(
                            AggregationQuery(
                                elements = listOf(
                                    AggregationElement.of(
                                        QueryField("items"),
                                        EqualFilter(QueryField("tags"), listOf("z")),
                                    ),
                                ),
                                metrics = listOf(AggregationMetric.Count("n")),
                            ),
                            Map::class.java,
                        ).toList()
                    }
                    elementEq.message.assert().contains("eq").contains("JSON scalar")
                    peer.taken.assert().isEmpty()
                }
            }
        }

    @Test
    fun `QueryFilterCheck should accept scalar eq and ne values including Instant and null (#9832)`() {
        val query = SingleQuery(
            AndFilter(
                listOf(
                    EqualFilter(QueryField("status"), "PAID"),
                    NotEqualFilter(QueryField("total"), 42),
                    EqualFilter(QueryField("createdAt"), Instant.parse("2026-01-01T00:00:00Z")),
                    EqualFilter(QueryField("note"), null),
                ),
            ),
        )
        val body = QueryProtocolJson.mapper.valueToTree<ObjectNode>(query)
        QueryFilterCheck.checkQueryPayload(body).assert().isSameAs(body)
    }
}
