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

package me.ahoo.wow.runtime.source

import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.runtime.cluster.LeaseGroup
import org.junit.jupiter.api.Test

/**
 * #8064: the groups a node reads an incarnation's checkpoints from are the literals the published stamp writes them to
 * (backends/{mongo,postgres}/src/integrationTest/resources/upgrade/adopt-checkpoints.{js,sql}), whose upgrade tests
 * read them back by the same literals through each store's load. A change to a group's name fails here, not in the
 * field, where the published stamp would put the checkpoints in a group nobody reads.
 */
class TopicIncarnationsGroupsTest {
    private val store = InMemoryCheckpointStore()

    @Test
    fun `a topic's incarnation group is the one the published stamp writes to`() {
        val base = LeaseGroup.topic(SERVICE, "wow.sales.order.state").name
        base.assert().isEqualTo("shop-service/topic:wow.sales.order.state")
        TopicIncarnations("wow.sales.order.state", base, store).groupOf("qHN7g6eVTvKORde9xAkaOw").assert()
            .isEqualTo("shop-service/topic:wow.sales.order.state#qHN7g6eVTvKORde9xAkaOw")
    }

    @Test
    fun `an intake's incarnation group is the one the published stamp writes to`() {
        // The intake keeps its checkpoints under its context's log group (IntakeIncarnation).
        val base = LeaseGroup.of(SERVICE, "shop").name
        base.assert().isEqualTo("shop-service/shop")
        TopicIncarnations("wow.shop.commands", base, store).groupOf("Zt3k9JvXQyWmB2c8LwA1Rg").assert()
            .isEqualTo("shop-service/shop#Zt3k9JvXQyWmB2c8LwA1Rg")
    }

    private companion object {
        const val SERVICE = "shop-service"
    }
}
