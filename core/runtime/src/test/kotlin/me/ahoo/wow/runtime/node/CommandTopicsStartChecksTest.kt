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

package me.ahoo.wow.runtime.node

import ch.qos.logback.classic.Level
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.command.PREFIX
import me.ahoo.wow.runtime.command.STOCK
import me.ahoo.wow.runtime.command.STOCK_SERVICE
import me.ahoo.wow.runtime.command.StockItems
import me.ahoo.wow.runtime.command.stockManifest
import me.ahoo.wow.runtime.health.HealthStatus
import me.ahoo.wow.runtime.health.NodeHealth
import me.ahoo.wow.runtime.health.StartChecks
import me.ahoo.wow.runtime.ledger.LedgerPublishing
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.transport.PartitionedSource
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList

/** Verifies [CommandTopics] surfaces unready ledger-only command topics via [StartChecks] and [NodeStepFailed]. */
class CommandTopicsStartChecksTest {
    private val nodes = CopyOnWriteArrayList<ServiceNode>()
    private val samplers = CopyOnWriteArrayList<NodeSampler>()
    private val healths = CopyOnWriteArrayList<NodeHealth>()
    private val checks = StartChecks()
    private val observed = CopyOnWriteArrayList<ObservedEvent>()
    private val observer = object : Observer {
        override fun observed(event: ObservedEvent) {
            observed += event
        }
    }

    @AfterEach
    fun stop(): Unit = runBlocking {
        healths.forEach { it.close() }
        samplers.forEach { it.close() }
        nodes.forEach { it.stop() }
    }

    @Test
    fun `unready ledger-only command topic should record LEDGER_TOPIC in StartChecks, node health, and Observer`(): Unit =
        runBlocking {
            val node = node { emptyList() }
            val sampler = NodeSampler(node).also { samplers += it }
            val health = NodeHealth(node, sampler).also { healths += it }

            node.start()

            node.state.assert().isEqualTo(ServiceNode.State.RUNNING)
            val expectedKey = "${NodeStepFailed.Step.LEDGER_TOPIC.value}/$COMMANDS"
            val expectedError = IllegalStateException::class.java.name
            checks.failures.assert().isEqualTo(mapOf(expectedKey to expectedError))
            node.failedChecks.assert().isEqualTo(mapOf(expectedKey to expectedError))
            val nodeComponent = health.health().component(NodeHealth.NODE)!!
            nodeComponent.status.assert().isEqualTo(HealthStatus.UP)
            nodeComponent.details[NodeHealth.FAILED_CHECKS].assert().isEqualTo(mapOf(expectedKey to expectedError))
            observed.filterIsInstance<NodeStepFailed>().assert().containsExactly(
                NodeStepFailed(NodeStepFailed.Step.LEDGER_TOPIC, COMMANDS, expectedError),
            )
        }

    @Test
    fun `a ledger-only command topic read the broker cancels of its own should start the node, its check recorded`():
        Unit = runBlocking {
        val secret = "secret-broker-host-10.1.2.3"
        val node = node { throw CancellationException("timed out at $secret") }

        LoggedEvents.of<ServiceNode>().use { logged ->
            node.start()
            val warning = logged.events.single { "takes no ledger command of $STOCK" in it.formattedMessage }
            warning.level.assert().isEqualTo(Level.WARN)
            warning.formattedMessage.assert().contains(CancellationException::class.java.name).doesNotContain(secret)
        }

        node.state.assert().isEqualTo(ServiceNode.State.RUNNING)
        val step = NodeStepFailed.Step.LEDGER_TOPIC
        val error = CancellationException::class.java.name
        checks.failures.assert().isEqualTo(mapOf("${step.value}/$COMMANDS" to error))
        val event = observed.filterIsInstance<NodeStepFailed>().single()
        event.assert().isEqualTo(NodeStepFailed(step, COMMANDS, error))
        event.toString().assert().doesNotContain(secret)
    }

    @Test
    fun `a start its caller cancels as it reads a ledger-only command topic should record no check`(): Unit =
        runBlocking {
            val reading = CompletableDeferred<Unit>()
            val node = node {
                reading.complete(Unit)
                awaitCancellation()
            }

            val starting = async { node.start() }
            reading.await()
            starting.cancel()

            assertThrows<CancellationException> { starting.await() }
            node.state.assert().isEqualTo(ServiceNode.State.STOPPED)
            checks.failures.assert().isEmpty()
            observed.filterIsInstance<NodeStepFailed>().assert().isEmpty()
        }

    /** A node that takes the ledger's commands alone, whose broker [answers] the partitions of its command topic. */
    private fun node(answers: suspend () -> List<Int>): ServiceNode {
        val broker = InMemoryTopics(PARTITIONS)
        val source = object : PartitionedSource by broker {
            override suspend fun partitions(topic: String): List<Int> =
                if (topic == COMMANDS) answers() else broker.partitions(topic)
        }
        return ServiceNode(
            STOCK_SERVICE,
            "stock-1",
            "stock-1.internal:9090",
            listOf(StockItems().model),
            stockManifest(),
            InMemoryBackends(PARTITIONS),
            LoopbackClusterChannel(),
            options = fastNodeOptions().copyWith(ledger = LedgerPublishing("ops", automatic = true)),
            topics = SourceTopics(source, PREFIX, broker, intake = false),
            observer = observer,
            startChecks = checks,
        ).also { nodes += it }
    }

    private companion object {
        const val PARTITIONS = 4
        const val COMMANDS = PREFIX + "wow.$STOCK.commands"
    }
}
