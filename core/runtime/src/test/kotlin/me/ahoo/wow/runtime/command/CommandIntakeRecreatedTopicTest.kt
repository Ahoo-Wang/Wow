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

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.cluster.intakeGroup
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.NodeSample
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.node.subscriptionsView
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.transport.PartitionOffsets
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.SourceSignal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * A context's command topic deleted and created again (#7246): another incarnation, whose offsets name other commands.
 * The intake keeps its checkpoints per incarnation ([IntakeIncarnation]): a node that starts after the recreation takes
 * every command of the new topic, from its beginning, whatever the old checkpoint; a node that runs meanwhile places no
 * read of it until it starts again.
 */
class CommandIntakeRecreatedTopicTest : CommandIntakeFixtures() {
    private val commands = Recreatable()
    private val logged = CopyOnWriteArrayList<LoggedEvents>()

    @AfterEach
    fun detach() {
        logged.forEach(LoggedEvents::close)
    }

    @Test
    fun `a node that starts after its command topic was created again takes every command of the new one`(): Unit =
        runBlocking {
            val warnings = warningsOf("me.ahoo.wow.runtime.command.IntakeIncarnation")
            val first = reading("stock-1").also { it.start() }
            send("c-1", "c-2")
            eventually { stock.decided.containsAll(listOf("c-1", "c-2")) }
            eventually { savedOf(first) == 2L }
            first.stop()
            nodes -= first

            commands.recreate(B)
            send("c-3", "c-4", "c-5")
            val second = reading("stock-2").also { it.start() }

            // Read from the old topic's offset, the new topic's first two commands would never be taken.
            eventually { "c-5" in stock.decided }
            stock.decided.assert().containsExactly("c-1", "c-2", "c-3", "c-4", "c-5")
            eventually { checkpointOf(second, B) == 3L }
            checkpointOf(second, A).assert().isEqualTo(2L)
            // The intake's own checkpoints alone, never those the log subscriptions keep under the log group's name.
            warnings.messages.single { "earlier incarnations" in it }.assert()
                .contains(COMMANDS).contains("incarnation $B").contains("by incarnation: $A: ")
                .endsWith(" (${CommandIntake.NAME}). They are harmless: leave them.")
            // The incarnations are recorded under the log group's name, whose report passes over Wow's own names.
            second.subscriptionsView(NodeSample.EMPTY, maxParked = 10).orphans.assert().isEmpty()
        }

    @Test
    fun `a node that starts again on its unchanged command topic warns of no checkpoint of the log group`(): Unit =
        runBlocking {
            val warnings = warningsOf("me.ahoo.wow.runtime.command.IntakeIncarnation")
            val first = reading("stock-1").also { it.start() }
            send("c-1")
            eventually { "c-1" in stock.decided }
            val group = CheckpointGroup.of(first.context(STOCK).group)
            // The log subscriptions keep their checkpoints in the log group under no incarnation.
            eventually { logCheckpoints(group).isNotEmpty() }
            first.stop()
            nodes -= first

            reading("stock-2").start()
            send("c-2")
            // Taken: the intake resolved its incarnation, and told the earlier ones', before it placed its read.
            eventually { "c-2" in stock.decided }
            warnings.messages.filter { "earlier incarnations" in it }.assert().isEmpty()
        }

    @Test
    fun `a running node takes no command of its command topic created again until it starts again`(): Unit =
        runBlocking {
            val running = reading("stock-1").also { it.start() }
            send("c-1")
            eventually { "c-1" in stock.decided }

            commands.recreate(B)
            // The new topic holds commands at the offsets the intake reads on from.
            send("c-2", "c-3", "c-4")
            // Each read of the partition placed again asks the incarnation, and is refused; a read placed in the new
            // topic would take its commands from the old checkpoint on, before that.
            eventually { commands.askedSince() >= 3 || stock.decided.size > 1 }
            stock.decided.assert().containsExactly("c-1")

            running.stop()
            nodes -= running
            reading("stock-2").start()
            eventually { "c-4" in stock.decided }
            stock.decided.assert().containsExactly("c-1", "c-2", "c-3", "c-4")
        }

    private suspend fun send(vararg ids: String) {
        val current = commands.current
        val sender = CommandSender(ContractDirectory(stockManifest()), SourceTopics(current, PREFIX, current))
        ids.forEach { sender.send(Command(it, "r-$it", ITEM.ref(TENANT, "i-1"), Reserve(1))) }
    }

    /** The intake's checkpoint of item `i-1`'s partition under [incarnation]'s group. */
    private suspend fun checkpointOf(node: ServiceNode, incarnation: String): Long =
        checkpointIn(CheckpointGroup.of(intakeOf(node), incarnation))

    /** The intake's own group (`intake:<context>`) of the stock context of [node]. */
    private fun intakeOf(node: ServiceNode) = node.context(STOCK).group.let { intakeGroup(it.service, it.name) }

    /**
     * The intake's checkpoint of item `i-1`'s partition as saved, whichever group keeps it: the intake's group under no
     * incarnation, or the incarnation's group. The test then runs against either wiring.
     */
    private suspend fun savedOf(node: ServiceNode): Long =
        maxOf(checkpointIn(CheckpointGroup.of(intakeOf(node))), checkpointOf(node, A))

    /** The checkpoints of [group] that are not the intake's: the log subscriptions'. */
    private suspend fun logCheckpoints(group: CheckpointGroup): List<Checkpoint> =
        stockBackends.backends(STOCK).checkpoints.list(group).filter { it.subscription != CommandIntake.NAME }

    private suspend fun checkpointIn(group: CheckpointGroup): Long = stockBackends.backends(STOCK).checkpoints.loadCheckpoint(
        group,
        CommandIntake.NAME,
        Partitioner.partitionOf(ITEM.ref(TENANT, "i-1"), PARTITIONS),
    )?.position ?: 0L

    /** A stock node whose intake reads [commands], its receipts on the fixture's topics. */
    private fun reading(name: String): ServiceNode = ServiceNode(
        STOCK_SERVICE,
        name,
        "$name.internal:9090",
        listOf(stock.model),
        stockManifest(),
        stockBackends,
        channel,
        options = fastNodeOptions(),
        contracts = ContractDirectory(stockManifest()),
        topics = SourceTopics(commands, PREFIX, topics, intake = true),
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
    }

    /** What the logger [name] logs until the test ends: named rather than a class's, so the test compiles against either wiring. */
    private fun warningsOf(name: String): LoggedEvents = LoggedEvents.of(name).also { logged += it }

    /**
     * The command topic, which may be deleted and created again ([recreate]): another [InMemoryTopics], another
     * incarnation. A read placed on the one deleted fails, as a read of a deleted topic does.
     */
    private class Recreatable : PartitionedSource {
        @Volatile
        var current = InMemoryTopics(2).also { it.create(COMMANDS, PARTITIONS) }
            private set

        @Volatile
        private var incarnation = A

        private val asked = AtomicInteger()

        @Volatile
        private var recreatedAt = 0

        fun recreate(next: String) {
            current = InMemoryTopics(2).also { it.create(COMMANDS, PARTITIONS) }
            incarnation = next
            recreatedAt = asked.get()
        }

        /** How often the incarnation was asked since the last [recreate]. */
        fun askedSince(): Int = asked.get() - recreatedAt

        override suspend fun incarnation(topic: String): String = incarnation.also { asked.incrementAndGet() }

        override suspend fun partitions(topic: String): List<Int> = current.partitions(topic)

        override suspend fun partitionOf(topic: String, key: String): Int = current.partitionOf(topic, key)

        override suspend fun offsets(topic: String, partition: Int): PartitionOffsets =
            current.offsets(topic, partition)

        override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> =
            if (until != null && from.offset >= until) {
                emptyFlow()
            } else {
                channelFlow {
                    val bound = current
                    val watcher = if (until == null) {
                        launch {
                            while (bound === current) {
                                delay(2)
                            }
                            throw IllegalStateException("Topic $topic was deleted.")
                        }
                    } else {
                        null
                    }
                    try {
                        bound.read(topic, partition, from, until).collect { send(it) }
                    } finally {
                        watcher?.cancel()
                    }
                }
            }
    }

    private companion object {
        const val A = "incarnation-a"
        const val B = "incarnation-b"
    }
}
