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
import me.ahoo.wow.runtime.cluster.intakeGroup
import me.ahoo.wow.runtime.cluster.topicGroup
import me.ahoo.wow.spi.subscription.CheckpointGroup
import org.junit.jupiter.api.Test

/**
 * #8064: the columns a node reads an incarnation's checkpoints from are those an operator's statements name
 * (`operate/kafka.md`, Checkpoints of no incarnation): the service, the group's name within it and the incarnation,
 * each a column of its own. A change to a group's name fails here, not in the field, where the statements would name a group nobody
 * reads.
 */
class TopicIncarnationsGroupsTest {
    private val store = InMemoryCheckpointStore()

    @Test
    fun `a topic's incarnation group is the service, the topic's group and the incarnation`() {
        val base = topicGroup(SERVICE, "wow.sales.order.state")
        val group = TopicIncarnations("wow.sales.order.state", base, store).groupOf("qHN7g6eVTvKORde9xAkaOw")
        group.group.service.assert().isEqualTo("shop-service")
        group.group.name.assert().isEqualTo("topic:wow.sales.order.state")
        group.incarnation.assert().isEqualTo("qHN7g6eVTvKORde9xAkaOw")
    }

    @Test
    fun `an intake's incarnation group is the service, the intake's own group and the incarnation`() {
        // The intake keeps its checkpoints in a group of its own beside its context's log group (#8613).
        val group = TopicIncarnations("wow.shop.commands", intakeGroup(SERVICE, "shop"), store)
            .groupOf("Zt3k9JvXQyWmB2c8LwA1Rg")
        group.group.service.assert().isEqualTo("shop-service")
        group.group.name.assert().isEqualTo("intake:shop")
        group.incarnation.assert().isEqualTo("Zt3k9JvXQyWmB2c8LwA1Rg")
    }

    @Test
    fun `a source that tells no incarnation keeps its checkpoints in the group under none`() {
        val base = topicGroup(SERVICE, "wow.sales.order.state")
        TopicIncarnations("wow.sales.order.state", base, store).groupOf(null).assert()
            .isEqualTo(CheckpointGroup.of(base))
    }

    private companion object {
        const val SERVICE = "shop-service"
    }
}
