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

package me.ahoo.wow.analytics.catalog.server

import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.client.Publication
import me.ahoo.wow.analytics.catalog.client.PublicationStorage
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import me.ahoo.wow.analytics.catalog.client.PublicationFeed as SubscribedFeed

/** The catalog's own [PublicationFeed] is, on the wire, the one a subscribing node reads. */
@OptIn(InternalWowApi::class)
class PublicationFeedWireTest {
    private fun json(feed: Any): JsonNode = WowJson.mapper.valueToTree(feed)

    @Test
    fun `the feed the catalog answers should be written as the one a node reads, its defaults too`() {
        val orders = Publication(
            name = "shop.orders",
            context = "shop",
            dataset = "orders",
            storage = PublicationStorage("clickhouse", "wow_datasets.ds_shop_orders_v1"),
        )
        json(PublicationFeed("canary", 42L, true, listOf(orders))).assert()
            .isEqualTo(json(SubscribedFeed("canary", 42L, true, listOf(orders))))
        json(PublicationFeed("canary", 42L, true, listOf(orders), "1.42.0123456789abcdef.tok")).assert()
            .isEqualTo(json(SubscribedFeed("canary", 42L, true, listOf(orders), "1.42.0123456789abcdef.tok")))
        json(PublicationFeed()).assert().isEqualTo(json(SubscribedFeed()))
    }
}
