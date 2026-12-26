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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.runtime.cluster.fastOptions
import me.ahoo.wow.runtime.subscription.Handled
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.transport.EnvelopeCodec
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Issue #10764: the first checkpoints of a service's subscriptions in a partition are stored all or none, at its first
 * start and when the topic gains partitions, so a store that goes down half-way through them and a node that stops
 * before it tries again lose no entry. A checkpoint of one of them alone makes the others late joiners, which start at
 * the end.
 */
class FirstCheckpointAtomicityTest : TopicSubscriptionsFixtures() {
    private val filter = SubscriptionFilter(ORDER.context, setOf(ORDER.name))
    private val orders = (1..16).map { "o-$it" }

    /** Subscriptions that start [from] there, and what each handled over every node of the test. */
    private inner class Service(vararg from: Pair<String, StartFrom>) {
        private val starts = from.toList()
        val handled: Map<String, Handled> = starts.associate { (name, _) -> name to Handled() }

        fun subscriptions(): List<Subscription> = starts.map { (name, start) ->
            Subscription(name, filter, start) { handled.getValue(name).record(it) }
        }

        fun of(name: String): Handled = handled.getValue(name)
    }

    /** Starts [node] of [service] on [store], reading [topic] and looking for new partitions every 20 ms. */
    private suspend fun start(
        node: String,
        service: Service,
        store: CheckpointStore,
        topic: String = ORDER_TOPIC,
    ): TopicSubscriptions = TopicSubscriptions(
        service = SERVICE,
        topic = topic,
        node = node,
        addressOf = { "$node.internal:9090" },
        source = topics,
        checkpoints = store,
        leases = leases,
        ledger = ledger,
        subscriptions = service.subscriptions(),
        options = testOptions(),
        cluster = fastOptions(),
        partitionRefreshInterval = 20.milliseconds,
    ).also {
        started += it
        it.start()
        it.awaitStarted()
    }

    /** [orders] are published; node-1 of [service] stops once [store] failed its first save, then node-2 starts. */
    private suspend fun restartedAtFirstStart(service: Service, store: HalfWayCheckpoints) {
        topics.publish(*orders.map { orderRecord(it, 1) }.toTypedArray())
        // Whichever partition's save fails half-way, there is history in it to lose.
        orders.map { partitionOf(it) }.toSet().assert().hasSize(PARTITIONS)
        val first = start("node-1", service, store)
        store.awaitFailure()
        first.stop()
        store.down = false
        start("node-2", service, store)
    }

    private fun Handled.assertEachOnce(ids: List<String>) =
        ids.forEach { versionsOf(it).assert().describedAs(it).containsExactly(1) }

    /** An order whose records are in [partition] of a topic of [partitions]. */
    private fun orderIn(partition: Int, partitions: Int = PARTITIONS, prefix: String = "p"): String =
        generateSequence(0) { it + 1 }.map { "$prefix-$partition-$it" }
            .first { Partitioner.partitionOf(order(it), partitions) == partition }

    @Test
    fun `a first start whose first-checkpoint save fails half-way followed by a restart should lose no entry`():
        Unit = runBlocking {
        val service = Service(FIRST to StartFrom.JOIN, SECOND to StartFrom.JOIN)
        restartedAtFirstStart(service, HalfWayCheckpoints())

        eventually { service.handled.values.all { it.size == orders.size } }
        service.handled.values.forEach { it.assertEachOnce(orders) }
    }

    @Test
    fun `a subscription from the end beside one that joins should not strand it at the end after a restart`():
        Unit = runBlocking {
        // The one from the end is stored alone: on its own no late joiner's sign, but the other reads it as one.
        val service = Service(NOTIFIER to StartFrom.END, FIRST to StartFrom.JOIN)
        restartedAtFirstStart(service, HalfWayCheckpoints(storedFirst = { it.subscription == NOTIFIER }))

        eventually { service.of(FIRST).size == orders.size }
        service.of(FIRST).assertEachOnce(orders)
        // From the end it stays: only what is published once it has started reaches it.
        eventually { started.last().runtime?.partitions?.size == PARTITIONS }
        val later = (0 until PARTITIONS).map { orderIn(it, prefix = "later") }
        topics.publish(*later.map { orderRecord(it, 1) }.toTypedArray())
        eventually { service.handled.values.all { handled -> later.all { handled.versionsOf(it) == listOf(1) } } }
        service.of(NOTIFIER).size.assert().isEqualTo(later.size)
    }

    @Test
    fun `a service of 42 subscriptions that join should lose no entry for any of them after a restart`(): Unit =
        runBlocking {
            val names = (1..42).map { "Saga$it.onOrder" }
            val service = Service(*names.map { it to StartFrom.JOIN }.toTypedArray())
            val store = HalfWayCheckpoints()
            restartedAtFirstStart(service, store)

            eventually { service.handled.values.all { it.size == orders.size } }
            service.handled.values.forEach { it.assertEachOnce(orders) }
            store.list(CheckpointGroup.of(started.last().group)).assert().hasSize(names.size * PARTITIONS)
        }

    /** A topic of two partitions, an order in each, read by node-1 of [service] on [store], then grown to [grownTo]. */
    private suspend fun grown(
        topic: String,
        service: Service,
        store: CheckpointStore,
        grownTo: Int,
    ): TopicSubscriptions {
        topics.create(topic, 2)
        val node = start("node-1", service, store, topic)
        topics.publish(*BEFORE.map { orderRecord(it, 1) }.toTypedArray(), topic = topic)
        eventually { service.handled.values.all { it.size == BEFORE.size } }
        topics.grow(topic, grownTo)
        return node
    }

    @Test
    fun `a partition growth whose first-checkpoint save fails half-way followed by a restart should lose no entry`():
        Unit = runBlocking {
        val topic = "wow.sales.growth-atomicity.state"
        val service = Service(FIRST to StartFrom.JOIN, SECOND to StartFrom.JOIN)
        val store = HalfWayCheckpoints(failWhen = { batch -> batch.any { it.partition >= 2 } })
        val first = grown(topic, service, store, PARTITIONS)
        val added = listOf(2, 3).map { orderIn(it) }
        topics.publish(*added.map { orderRecord(it, 1) }.toTypedArray(), topic = topic)

        store.awaitFailure()
        first.stop()
        store.down = false
        start("node-2", service, store, topic)

        eventually { service.handled.values.all { handled -> added.all { handled.versionsOf(it) == listOf(1) } } }
        // Stopped while it tried again, node-1 handed its partitions off: what it handled there is not read again.
        service.handled.values.forEach { it.assertEachOnce(BEFORE + added) }
    }

    @Test
    fun `the partitions held should go on being read while the added ones' first checkpoints cannot be saved`():
        Unit = runBlocking {
        val topic = "wow.sales.growth-held.state"
        val service = Service(FIRST to StartFrom.JOIN, NOTIFIER to StartFrom.END)
        val store = HalfWayCheckpoints(failWhen = { batch -> batch.any { it.partition >= 2 } })
        val node = grown(topic, service, store, PARTITIONS)
        store.awaitFailure()

        // Placed as before the growth, in a partition the node holds.
        val held = orderIn(1, partitions = 2, prefix = "held")
        topics.send(topic, EnvelopeCodec.placed(orderRecord(held, 1), 2))
        eventually { service.handled.values.all { it.versionsOf(held) == listOf(1) } }
        node.joinState.assert().isEqualTo(TopicSubscriptions.JoinState.JOINING)
        node.lastJoinFailure.assert().isInstanceOf(StorageUnavailableException::class.java)
        node.ownership?.owned.assert().isEqualTo(setOf(0, 1))

        val added = orderIn(3)
        topics.publish(orderRecord(added, 1), topic = topic)
        store.down = false
        eventually { node.ownership?.owned == (0 until PARTITIONS).toSet() }
        // From the added partitions' beginning, whatever each start says.
        eventually { service.handled.values.all { it.versionsOf(added) == listOf(1) } }
        service.handled.values.forEach { it.assertEachOnce(BEFORE + held + added) }
    }

    @Test
    fun `a partition added by a growth the node refuses should be read from its beginning after a restart`(): Unit =
        runBlocking {
            // Three partitions are no count Wow reads; waiting for an operator may outlast the node.
            val topic = "wow.sales.growth-refused.state"
            val service = Service(NOTIFIER to StartFrom.END)
            val store = HalfWayCheckpoints().also { it.down = false }
            val first = grown(topic, service, store, 3)
            eventually { first.lastJoinFailure is InvalidTopicPartitionsException }
            first.stop()
            val added = orderIn(2)
            topics.send(topic, EnvelopeCodec.placed(orderRecord(added, 1), PARTITIONS))

            topics.grow(topic, PARTITIONS)
            start("node-2", service, store, topic)

            eventually { service.of(NOTIFIER).versionsOf(added) == listOf(1) }
            service.of(NOTIFIER).assertEachOnce(BEFORE + added)
        }

    /**
     * A store that goes down in the middle of the first save of first checkpoints that [failWhen] names, and stays
     * down for first checkpoints until [down] is cleared: [saveAll] has stored one of them by then, the one
     * [storedFirst] picks, as its contract allows; [begin] none. Checkpoints that exist are saved all the while, and so
     * are the counts of the partitions reached, which are no first checkpoint of a partition.
     */
    private class HalfWayCheckpoints(
        private val failWhen: (List<Checkpoint>) -> Boolean = { it.size > 1 },
        private val storedFirst: (Checkpoint) -> Boolean = { true },
        private val store: InMemoryCheckpointStore = InMemoryCheckpointStore(),
    ) : CheckpointStore by store {
        @Volatile
        var down = true

        private val halfStored = AtomicBoolean()
        private val failed = CompletableDeferred<Unit>()

        suspend fun awaitFailure(): Unit = withTimeout(10.seconds) { failed.await() }

        override suspend fun saveAll(group: CheckpointGroup, checkpoints: List<Checkpoint>) {
            val first = checkpoints.filter { store.loadCheckpoint(group, it.subscription, it.partition) == null }
            if (down && first.isNotEmpty()) {
                if (failWhen(first) && halfStored.compareAndSet(false, true)) {
                    store.saveAll(group, listOf(first.first(storedFirst)))
                }
                if (halfStored.get()) {
                    fail()
                }
            }
            store.saveAll(group, checkpoints)
        }

        override suspend fun begin(group: CheckpointGroup, checkpoints: List<Checkpoint>): List<Checkpoint> {
            val counts = group.group.name.startsWith("topic-partitions:")
            if (down && !counts && failWhen(checkpoints)) {
                fail()
            }
            return store.begin(group, checkpoints)
        }

        private fun fail(): Nothing {
            failed.complete(Unit)
            throw StorageUnavailableException("The checkpoint store went down.")
        }
    }

    private companion object {
        const val FIRST = "FirstSaga.onOrder"
        const val SECOND = "SecondSaga.onOrder"
        const val NOTIFIER = "Notifier.onOrder"
        val BEFORE = listOf("before-1", "before-2")
    }
}
