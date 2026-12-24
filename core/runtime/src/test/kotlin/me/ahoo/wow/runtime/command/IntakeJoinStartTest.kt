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
 * A context's intake ([IntakeIncarnation]) keeps nothing among the checkpoints of the log group it shares with the log's
 * subscriptions, so a subscription that starts where its service joins the stream (`StartFrom.JOIN`) takes no partition
 * for one another subscription has read because of the intake: it starts from the beginning in every partition no
 * subscription of the log has read.
 *
 * - #8610: the incarnation the intake reads is no checkpoint, and leaves none among the log subscriptions'.
 * - #8613: the intake's own checkpoints, offsets of its command topic, are kept in its own group (`intake:<context>`),
 *   with a source that tells no incarnation as with one that tells it.
 */
class IntakeJoinStartTest {
    private val store = InMemoryCheckpointStore()
    private val log = InMemoryEventLog(PARTITIONS)
    private val topics = InMemoryTopics(1).also { it.create(TOPIC, 1) }
    private val told = object : PartitionedSource by topics {
        override suspend fun incarnation(topic: String): String = INCARNATION
    }

    @Test
    fun `a JOIN subscription starts in partition 0 of a context whose intake resolved its incarnation as in the others`():
        Unit = runBlocking {
        val appender = Appender(log)
        var n = 0
        while ((0 until PARTITIONS).any { !appender.ends.containsKey(it) }) {
            appender.append("c-${n++}")
        }
        // The intake resolved its topic's incarnation: it keeps nothing of it in the context's log group.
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

    @Test
    fun `a JOIN subscription starts at 0 in every partition of a context whose intake, telling no incarnation, read some`():
        Unit = runBlocking {
        val appender = Appender(log)
        var n = 0
        while ((0 until PARTITIONS).any { !appender.ends.containsKey(it) }) {
            appender.append("c-${n++}")
        }
        // The intake's runtime, built with the context's log group, saved its offset in partition 0 of a topic that
        // tells no incarnation.
        val intake = IntakeIncarnation(topics, TOPIC, GROUP, store)
        intake.checkpoints.saveAll(CheckpointGroup.of(GROUP), listOf(Checkpoint.of(CommandIntake.NAME, 0, 1)))
        intake.incarnation.assert().isNull()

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
            // No subscription of the log read it before: it starts from the beginning in every partition, 0 included.
            store.list(CheckpointGroup.of(GROUP), NAME).sortedBy { it.partition }.assert()
                .containsExactly(*(0 until PARTITIONS).map { Checkpoint.of(NAME, it, 0) }.toTypedArray())
            eventually { handled.size == n }
        } finally {
            runtime.stop()
        }
        // The intake's offset is in its own group, and none in the log's.
        store.list(CheckpointGroup.of(INTAKE)).assert().containsExactly(Checkpoint.of(CommandIntake.NAME, 0, 1))
        store.list(CheckpointGroup.of(GROUP)).map { it.subscription }.toSet().assert().containsExactly(NAME)
    }

    private companion object {
        const val PARTITIONS = 2
        const val TOPIC = "test.wow.shop.commands"
        const val INCARNATION = "incarnation-a"
        const val NAME = "Report.onAdded"
        val GROUP = LeaseGroup.of("shop-service", "shop")
        val INTAKE = LeaseGroup.of("shop-service", "intake:shop")
    }
}
