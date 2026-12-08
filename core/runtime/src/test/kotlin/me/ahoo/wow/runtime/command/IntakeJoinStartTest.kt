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

package me.ahoo.wow.runtime.command

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.subscription.Appender
import me.ahoo.wow.runtime.subscription.Handled
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.transport.PartitionedSource
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.hours

/**
 * #8610: the incarnation a context's intake records ([IntakeIncarnation]) is no checkpoint of the log group it shares
 * with the log's subscriptions, so a subscription that starts where its service joins the stream (`StartFrom.JOIN`)
 * does not take it for one that has read partition 0: it starts in partition 0 as in every other partition no
 * subscription has read, from the beginning.
 */
class IntakeJoinStartTest {
    private val store = InMemoryCheckpointStore()
    private val log = InMemoryEventLog(PARTITIONS)
    private val topics = InMemoryTopics(1).also { it.create(TOPIC, 1) }
    private val told = object : PartitionedSource by topics {
        override suspend fun incarnation(topic: String): String = INCARNATION
    }

    @Test
    fun `a JOIN subscription starts in partition 0 of a context whose intake recorded its incarnation as in the others`():
        Unit = runBlocking {
        val appender = Appender(log)
        var n = 0
        while ((0 until PARTITIONS).any { !appender.ends.containsKey(it) }) {
            appender.append("c-${n++}")
        }
        // The intake resolved its topic's incarnation, and recorded it, in the context's log group.
        IntakeIncarnation(told, TOPIC, GROUP, store).resolve().assert().isEqualTo(INCARNATION)

        val handled = Handled()
        val joining = Subscription(NAME, SubscriptionFilter("shop"), StartFrom.JOIN) { handled.record(it) }
        val runtime = SubscriptionRuntime(
            CheckpointGroup.of(GROUP),
            log,
            store,
            InMemoryFailureLedger(),
            listOf(joining),
            testOptions(checkpointInterval = 1.hours),
        )
        runtime.start((0 until PARTITIONS).toSet())
        try {
            // No subscription read the log before: it starts from the beginning in every partition, 0 included.
            store.list(CheckpointGroup.of(GROUP), NAME).sortedBy { it.partition }.assert()
                .containsExactly(*(0 until PARTITIONS).map { Checkpoint.of(NAME, it, 0) }.toTypedArray())
            eventually { handled.size == n }
        } finally {
            runtime.stop()
        }
    }

    private companion object {
        const val PARTITIONS = 2
        const val TOPIC = "test.wow.shop.commands"
        const val INCARNATION = "incarnation-a"
        const val NAME = "Report.onAdded"
        val GROUP = LeaseGroup.of("shop-service", "shop")
    }
}
