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
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.clockOf
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.command.PREFIX
import me.ahoo.wow.runtime.command.STOCK
import me.ahoo.wow.runtime.command.STOCK_SERVICE
import me.ahoo.wow.runtime.command.StockItems
import me.ahoo.wow.runtime.command.stockManifest
import me.ahoo.wow.runtime.health.ComponentHealth
import me.ahoo.wow.runtime.health.HealthOptions
import me.ahoo.wow.runtime.health.HealthStatus
import me.ahoo.wow.runtime.health.LoopReport
import me.ahoo.wow.runtime.health.NodeHealth
import me.ahoo.wow.runtime.health.TopicsHealth
import me.ahoo.wow.runtime.source.TopicSubscriptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.observation.CommandTopicMismatch
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A command topic has its log's partitions, or the node says so: refused at the start, and `DEGRADED`, counted and
 * logged while the node works, which stays ready and live.
 */
@OptIn(ExperimentalCoroutinesApi::class) // The watch's rounds and its clock follow the scheduler.
class CommandTopicsTest {
    /** The [topics] whose broker tells of each topic the count a test sets, 0 for a missing one, or fails to. */
    private class ToldTopics(private val topics: InMemoryTopics) : PartitionedSource by topics {
        @Volatile
        var count: Int? = null

        @Volatile
        var incarnation: String? = null

        @Volatile
        var incarnationFailure: Exception? = null

        @Volatile
        var failure: Exception? = null

        /** The topic whose partitions are asked for and never told. */
        @Volatile
        var silent: String? = null
        val reads = AtomicInteger()

        override suspend fun incarnation(topic: String): String? {
            incarnationFailure?.let { throw it }
            return incarnation
        }

        override suspend fun partitions(topic: String): List<Int> {
            reads.incrementAndGet()
            if (topic == silent) {
                awaitCancellation()
            }
            failure?.let { throw it }
            return count?.let { count -> List(count) { it } } ?: topics.partitions(topic)
        }
    }

    private val broker = InMemoryTopics(PARTITIONS)
    private val source = ToldTopics(broker)
    private val mismatches = CopyOnWriteArrayList<CommandTopicMismatch>()
    private val observer = object : Observer {
        override fun observed(event: ObservedEvent) {
            if (event is CommandTopicMismatch) {
                mismatches += event
            }
        }
    }
    private val nodes = CopyOnWriteArrayList<ServiceNode>()
    private val samplers = CopyOnWriteArrayList<NodeSampler>()
    private val healths = CopyOnWriteArrayList<NodeHealth>()

    @AfterEach
    fun stop(): Unit = runBlocking {
        healths.forEach { it.close() }
        samplers.forEach { it.close() }
        nodes.forEach { it.stop() }
    }

    private fun TestScope.commandTopics(takesCommands: Boolean = true, interval: Duration = INTERVAL) = CommandTopics(
        "stock-1",
        SourceTopics(source, PREFIX, broker, partitionRefreshInterval = interval),
        { takesCommands },
        observer,
        clockOf { testScheduler.currentTime },
    )

    /** The command topic of [STOCK], found right at a start and watched from now on. */
    private suspend fun TestScope.watched(
        topics: CommandTopics = commandTopics(),
        readingIncarnation: () -> String? = { null },
    ): CommandTopic {
        topics.runs(STOCK, PARTITIONS, readingIncarnation).assert().isTrue()
        topics.start(backgroundScope)
        return topics.states.single()
    }

    /** One round of the watch. */
    private fun TestScope.round() {
        advanceTimeBy(INTERVAL)
        runCurrent()
    }

    private fun LoggedEvents.at(level: Level): List<String> =
        events.filter { it.level == level && COMMANDS in it.formattedMessage }.map { it.formattedMessage }

    private fun stockNode(): ServiceNode = ServiceNode(
        STOCK_SERVICE,
        "stock-1",
        "stock-1.internal:9090",
        listOf(StockItems().model),
        stockManifest(),
        InMemoryBackends(PARTITIONS),
        LoopbackClusterChannel(),
        options = fastNodeOptions(),
        topics = SourceTopics(source, PREFIX, broker, intake = true, partitionRefreshInterval = 20.milliseconds),
        observer = observer,
    ).also { nodes += it }

    private fun healthOf(node: ServiceNode): NodeHealth {
        val sampler = NodeSampler(node).also { samplers += it }
        return NodeHealth(node, sampler, HealthOptions()).also { healths += it }
    }

    private val NodeHealth.topics: ComponentHealth get() = health().component(NodeHealth.TOPICS)!!
    private val NodeHealth.commands: ComponentHealth get() = topics.component(COMMANDS)!!

    @Test
    fun `a context that takes commands is refused without its command topic, or on one that grew`(): Unit = runTest {
        val topics = commandTopics()
        source.count = 0
        assertThrows<IllegalStateException> { topics.runs(STOCK, PARTITIONS) }.message.assert()
            .contains("$COMMANDS of context $STOCK does not exist", "must have 4 partitions", "Create it so before")
            .doesNotContain("cannot grow")
        source.count = 8
        assertThrows<IllegalStateException> { topics.runs(STOCK, PARTITIONS) }.message.assert()
            .contains("has 8 partitions", "must have 4 partitions", "a command topic cannot grow", RECOVERY)
            .doesNotContain("Create it so before", "num.partitions")
        topics.states.assert().isEmpty()
        source.count = null
        topics.runs(STOCK, PARTITIONS).assert().isTrue()
        topics.states.single().topic.assert().isEqualTo(COMMANDS)
    }

    @Test
    fun `the topic DDL's refusal of a command topic that grew says so too, of one with too few it does not`(): Unit =
        runTest {
            suspend fun refusalOf(
                count: Int,
                ddl: Ddl = Ddl.VALIDATE,
                extra: List<TopicRequirement> = emptyList(),
            ): WowConfigurationException {
                val admin = InMemoryTopics(1).also { it.create(COMMANDS, count) }
                val topics = SourceTopics(admin, PREFIX, admin, admin = admin, ddl = ddl)
                val required = TopicRequirement(COMMANDS, PARTITIONS, TopicRequirement.Count.EXACT, "of stock")
                return assertThrows<WowConfigurationException> {
                    NodeTopics.prepare("stock-1", topics, listOf(required) + extra)
                }
            }
            for (ddl in listOf(Ddl.AUTO, Ddl.VALIDATE)) {
                val grown = refusalOf(8, ddl)
                grown.message.assert()
                    .contains("$COMMANDS has 8 partitions, not 4", "a command topic cannot grow", RECOVERY)
                    .doesNotContain("num.partitions")
                grown.fix.assert()
                    .contains(
                        "exporting every command the intake has not taken, its extra partitions included",
                        RECOVERY,
                    )
                    .doesNotContain("by hand", "Create them so")
            }
            // No log has six: the broker may have made it, and it is past the log all the same.
            refusalOf(6).message.assert().contains("num.partitions", "a command topic cannot grow")
            // A grown command topic alongside another problem keeps recovery guidance and the other fix.
            val otherState = TopicRequirement("wow.other.state", PARTITIONS, TopicRequirement.Count.AT_LEAST, "state")
            val mixed = refusalOf(8, Ddl.VALIDATE, extra = listOf(otherState))
            mixed.fix.assert().contains(
                "exporting every command the intake has not taken, its extra partitions included",
                RECOVERY,
                "for the others",
                "create them so",
            )
            val tooFewValidate = refusalOf(2, Ddl.VALIDATE)
            tooFewValidate.message.assert().contains("$COMMANDS has 2 partitions, not 4").doesNotContain("cannot grow")
            tooFewValidate.fix.assert().contains("Create them so").doesNotContain(RECOVERY)
            val tooFewAuto = refusalOf(2, Ddl.AUTO)
            tooFewAuto.fix.assert().contains("by hand").doesNotContain(RECOVERY)
        }

    @Test
    fun `a context that takes the ledger's commands alone runs without them on a topic that grew, and warns`(): Unit =
        runTest {
            val topics = commandTopics(takesCommands = false)
            source.count = 8
            LoggedEvents.of<ServiceNode>().use { logged ->
                topics.runs(STOCK, PARTITIONS).assert().isFalse()
                logged.at(Level.WARN).single().assert()
                    .contains("takes no ledger command of $STOCK", "has 8 partitions", "restarts", RECOVERY)
            }
            // It does not run, so nothing of it is watched.
            topics.start(backgroundScope)
            round()
            topics.states.assert().isEmpty()
            source.reads.get().assert().isEqualTo(1)
            mismatches.assert().isEmpty()
        }

    @Test
    fun `a topic that grows is an error once, a mismatch each round, and mended once its count is its log's`(): Unit =
        runTest {
            LoggedEvents.of<ServiceNode>().use { logged ->
                val topic = watched()
                round()
                topic.mismatch.assert().isNull()
                mismatches.assert().isEmpty()

                source.count = 8
                round()
                logged.at(Level.ERROR).single().assert()
                    .contains("has 8 partitions", "its log has 4", "a command topic cannot grow", RECOVERY)
                repeat(2) { round() }
                logged.at(Level.ERROR).assert().hasSize(1)
                mismatches.assert().containsExactly(
                    CommandTopicMismatch(COMMANDS, 8, 4),
                    CommandTopicMismatch(COMMANDS, 8, 4),
                    CommandTopicMismatch(COMMANDS, 8, 4),
                )
                topic.mismatch!!.partitions.assert().isEqualTo(8)
                topic.mismatch!!.since.assert().isEqualTo(SECOND_ROUND)

                source.count = null
                repeat(2) { round() }
                topic.mismatch.assert().isNull()
                logged.at(Level.INFO).single().assert()
                    .contains("has the 4 partitions of its log again, after 8", "reads it only after a restart")
                mismatches.assert().hasSize(3)

                // Grown again later, it is told again, and since then.
                source.count = 8
                round()
                logged.at(Level.ERROR).assert().hasSize(2)
                topic.mismatch!!.since.assert().isEqualTo(Instant.ofEpochMilli(INTERVAL.inWholeMilliseconds * 7))
            }
        }

    @Test
    fun `each other count a wrong topic comes to is an error of its own, wrong since the first`(): Unit = runTest {
        LoggedEvents.of<ServiceNode>().use { logged ->
            val topic = watched()
            round()
            listOf(8, 16, 2, 0).forEach { count ->
                source.count = count
                repeat(2) { round() }
                topic.mismatch!!.partitions.assert().isEqualTo(count)
                topic.mismatch!!.since.assert().isEqualTo(SECOND_ROUND)
            }
            val errors = logged.at(Level.ERROR)
            errors.assert().hasSize(4)
            errors[1].assert().contains("has 16 partitions")
            errors[2].assert().contains("has 2 partitions", "created again with fewer")
            errors[3].assert().contains("does not exist", "no command reaches the context")
            errors.forEach { it.assert().contains(RECOVERY) }
            mismatches.map { it.partitions }.assert().containsExactly(8, 8, 16, 16, 2, 2, 0, 0)
        }
    }

    @Test
    fun `a topic deleted and recreated with more partitions is reported as recreated, not in-place growth`(): Unit =
        runTest {
            LoggedEvents.of<ServiceNode>().use { logged ->
                val topic = watched()
                source.count = 0
                round()
                topic.mismatch!!.partitions.assert().isEqualTo(0)
                topic.mismatch!!.recreated.assert().isFalse()

                source.count = 8
                repeat(2) { round() }
                topic.mismatch!!.partitions.assert().isEqualTo(8)
                topic.mismatch!!.recreated.assert().isTrue()
                val errors = logged.at(Level.ERROR)
                errors.assert().hasSize(2)
                errors[1].assert()
                    .contains(
                        "has 8 partitions",
                        "created again with more partitions",
                        "reads none of its partitions until it restarts",
                        "export every partition before recreating it with 4",
                        RECOVERY,
                    )
                    .doesNotContain("while those below 4 still run")
            }
        }

    @Test
    fun `a topic with a new incarnation and more partitions is reported as recreated in logs and health`(): Unit =
        runTest {
            LoggedEvents.of<ServiceNode>().use { logged ->
                source.incarnation = "inc-1"
                val topics = commandTopics()
                val topic = watched(topics) { "inc-1" }
                val node = mockk<ServiceNode> {
                    every { topicSubscriptions } returns emptyMap()
                    every { commandTopics } returns topics
                    every { standby } returns false
                }

                // In-place growth keeps the same incarnation: partitions below N still run.
                source.count = 8
                round()
                val since = topic.mismatch!!.since
                topic.mismatch!!.recreated.assert().isFalse()
                logged.at(Level.ERROR).single().assert().contains("while those below 4 still run")
                TopicsHealth.of(node, HealthOptions()).component(COMMANDS)!!.details.keys.assert()
                    .doesNotContain("recreated")

                // Transient 0-partition blip followed by 8 with the SAME incarnation does not stick as recreated.
                source.count = 0
                round()
                topic.mismatch!!.partitions.assert().isEqualTo(0)
                source.count = 8
                round()
                topic.mismatch!!.partitions.assert().isEqualTo(8)
                topic.mismatch!!.recreated.assert().isFalse()
                topic.mismatch!!.since.assert().isEqualTo(since)
                TopicsHealth.of(node, HealthOptions()).component(COMMANDS)!!.details.keys.assert()
                    .doesNotContain("recreated")

                // Deleted and recreated with 8 partitions under a new incarnation: logs recreation, keeps `since`.
                source.incarnation = "inc-2"
                repeat(2) { round() }
                topic.mismatch!!.recreated.assert().isTrue()
                topic.mismatch!!.since.assert().isEqualTo(since)
                logged.at(Level.ERROR).last().assert()
                    .contains("created again with more partitions", "reads none of its partitions until it restarts")
                val health = TopicsHealth.of(node, HealthOptions()).component(COMMANDS)!!
                health.details["recreated"].assert().isEqualTo(true)
            }
        }

    @Test
    fun `a failed incarnation read at startup does not stop a command-taking or ledger-only node`(): Unit = runTest {
        source.incarnationFailure = TransportUnavailableException("Incarnation unavailable.")
        commandTopics(takesCommands = true).runs(STOCK, PARTITIONS).assert().isTrue()
        commandTopics(takesCommands = false).runs(STOCK, PARTITIONS).assert().isTrue()
    }

    @Test
    fun `a broker that does not answer is one warning an outage, and what was known of the topic stands`(): Unit =
        runTest {
            LoggedEvents.of<LoopReport>().use { loopLogged ->
                LoggedEvents.of<ServiceNode>().use { logged ->
                    val topic = watched()
                    source.failure = TransportUnavailableException("The broker is away.")
                    repeat(3) { round() }
                    loopLogged.at(Level.WARN).single().assert().contains("failed to read the partitions")
                    topic.mismatch.assert().isNull()
                    mismatches.assert().isEmpty()

                    source.failure = null
                    repeat(2) { round() }
                    loopLogged.at(Level.INFO).single().assert().contains("works again", "3 failed rounds")

                    // Wrong before the next outage: wrong through it, and counted by no round that read nothing.
                    source.count = 8
                    round()
                    val since = topic.mismatch!!.since
                    source.failure = TransportUnavailableException("The broker is away.")
                    repeat(3) { round() }
                    loopLogged.at(Level.WARN).assert().hasSize(2)
                    topic.mismatch!!.partitions.assert().isEqualTo(8)
                    mismatches.assert().hasSize(1)

                    // Back, and as wrong as it was: no error of its own.
                    source.failure = null
                    round()
                    topic.mismatch!!.since.assert().isEqualTo(since)
                    logged.at(Level.ERROR).assert().hasSize(1)
                    mismatches.assert().hasSize(2)
                }
            }
        }

    @Test
    fun `a read cancelled by itself is a read that failed, and the watch goes on`(): Unit = runTest {
        LoggedEvents.of<LoopReport>().use { logged ->
            val topic = watched()
            source.failure = CancellationException("The client gave up.")
            round()
            logged.at(Level.WARN).assert().hasSize(1)
            source.failure = null
            source.count = 8
            round()
            topic.mismatch!!.partitions.assert().isEqualTo(8)
        }
    }

    @Test
    fun `a stop while a topic is read ends its watch and says nothing`(): Unit = runTest {
        LoggedEvents.of<LoopReport>().use { logged ->
            val topics = commandTopics()
            topics.runs(STOCK, PARTITIONS)
            val scope = CoroutineScope(backgroundScope.coroutineContext + Job())
            topics.start(scope)
            source.silent = COMMANDS
            round()
            val reads = source.reads.get()
            reads.assert().isEqualTo(2)
            scope.cancel()
            repeat(2) { round() }
            source.reads.get().assert().isEqualTo(reads)
            logged.at(Level.WARN).assert().isEmpty()
        }
    }

    @Test
    fun `each topic is watched on its own, so one whose broker is silent hides no other`(): Unit = runTest {
        val topics = commandTopics()
        topics.runs("other", PARTITIONS)
        topics.runs(STOCK, PARTITIONS)
        topics.start(backgroundScope)
        source.silent = PREFIX + "wow.other.commands"
        source.count = 8
        round()
        topics.states.map { it.mismatch?.partitions }.assert().containsExactly(null, 8)
    }

    @Test
    fun `an infinite refresh interval watches nothing`(): Unit = runTest {
        val topic = watched(commandTopics(interval = Duration.INFINITE))
        source.count = 8
        repeat(3) { round() }
        source.reads.get().assert().isEqualTo(1)
        topic.mismatch.assert().isNull()
    }

    @Test
    fun `a wrong command topic never hides a topic that is down`(): Unit = runTest {
        val topics = commandTopics()
        watched(topics)
        source.count = 8
        round()
        val stopped = mockk<TopicSubscriptions> {
            every { joinState } returns TopicSubscriptions.JoinState.STOPPED
            every { subscriptions } returns emptyList()
            every { joinFailures } returns 0
            every { lastJoinFailure } returns null
        }
        val node = mockk<ServiceNode> {
            every { topicSubscriptions } returns mapOf("stream" to stopped)
            every { commandTopics } returns topics
            every { standby } returns false
        }
        val health = TopicsHealth.of(node, HealthOptions())
        health.status.assert().isEqualTo(HealthStatus.DOWN)
        health.component("stream")!!.status.assert().isEqualTo(HealthStatus.DOWN)
        health.component(COMMANDS)!!.status.assert().isEqualTo(HealthStatus.DEGRADED)
    }

    @Test
    fun `a running node shows its command topic degraded until it is mended, and stays ready and live`(): Unit =
        runBlocking {
            val node = stockNode()
            val health = healthOf(node)
            node.start()
            eventually { health.readiness().status == HealthStatus.UP }
            health.topics.status.assert().isEqualTo(HealthStatus.UP)
            health.commands.details.assert()
                .isEqualTo(mapOf("context" to STOCK, "partitions" to 4, "expectedPartitions" to 4))

            source.count = 8
            eventually { mismatches.size >= 2 }
            health.topics.status.assert().isEqualTo(HealthStatus.DEGRADED)
            val grown = health.commands
            grown.status.assert().isEqualTo(HealthStatus.DEGRADED)
            grown.details["partitions"].assert().isEqualTo(8)
            grown.details["expectedPartitions"].assert().isEqualTo(4)
            (Instant.parse(grown.details["since"] as String) <= Instant.now()).assert().isTrue()
            health.readiness().status.assert().isEqualTo(HealthStatus.UP)
            health.liveness().status.assert().isEqualTo(HealthStatus.UP)

            source.count = 0
            eventually { health.commands.details["partitions"] == 0 }
            health.commands.status.assert().isEqualTo(HealthStatus.DEGRADED)
            health.readiness().status.assert().isEqualTo(HealthStatus.UP)

            source.count = null
            eventually { health.commands.status == HealthStatus.UP }
            health.topics.status.assert().isEqualTo(HealthStatus.UP)
            health.commands.details.keys.assert().doesNotContain("since")
        }

    @Test
    fun `a node on standby watches its command topic once it is activated`(): Unit = runBlocking {
        val node = stockNode()
        val health = healthOf(node)
        node.start(standby = true)
        health.commands.status.assert().isEqualTo(HealthStatus.UP)
        health.commands.details["standby"].assert().isEqualTo(true)
        val reads = source.reads.get()
        source.count = 8
        // Several rounds, were there any.
        delay(200.milliseconds)
        source.reads.get().assert().isEqualTo(reads)
        mismatches.assert().isEmpty()

        node.activate("operator")
        eventually { mismatches.isNotEmpty() }
        health.commands.status.assert().isEqualTo(HealthStatus.DEGRADED)
        health.commands.details.keys.assert().doesNotContain("standby")
        node.stop()
        // Stopped, it watches no more.
        val seen = mismatches.size
        delay(100.milliseconds)
        mismatches.assert().hasSize(seen)
    }

    @Test
    fun `a topic recreated while on standby that later grows in place is not reported as recreated`(): Unit =
        runBlocking {
            source.incarnation = "inc-1"
            val node = stockNode()
            val health = healthOf(node)
            node.start(standby = true)

            // Recreated while the node is on standby, then activated: intake resolves and reads inc-2.
            source.incarnation = "inc-2"
            node.activate("operator")
            eventually { node.contexts.getValue(STOCK).intake!!.shown().incarnation == "inc-2" }

            // Grows in place under inc-2: the intake still reads partitions below N, so not recreated.
            source.count = 8
            eventually { health.commands.status == HealthStatus.DEGRADED }
            health.commands.details["partitions"].assert().isEqualTo(8)
            health.commands.details.keys.assert().doesNotContain("recreated")
            node.commandTopics.states.single().mismatch!!.recreated.assert().isFalse()
        }

    @Test
    fun `sustained partition read failures degrade loops health and clear when the broker answers again`(): Unit =
        runBlocking {
            val node = stockNode()
            val sampler = NodeSampler(node).also { samplers += it }
            val health = NodeHealth(node, sampler, HealthOptions(storeDownAfter = 50.milliseconds))
                .also { healths += it }
            node.start()
            eventually { health.readiness().status == HealthStatus.UP }
            health.health().component(NodeHealth.LOOPS)!!.status.assert().isEqualTo(HealthStatus.UP)

            source.failure = TransportUnavailableException("The broker is away.")
            eventually { health.health().component(NodeHealth.LOOPS)!!.status == HealthStatus.DEGRADED }
            val loops = health.health().component(NodeHealth.LOOPS)!!
            val loop = loops.component("node/background/partition check of $COMMANDS")!!
            loop.status.assert().isEqualTo(HealthStatus.DEGRADED)
            loop.details["lastError"].assert().isEqualTo(TransportUnavailableException::class.java.name)
            health.readiness().status.assert().isEqualTo(HealthStatus.UP)

            source.failure = null
            eventually { health.health().component(NodeHealth.LOOPS)!!.status == HealthStatus.UP }
        }

    private companion object {
        const val PARTITIONS = 4
        const val COMMANDS = PREFIX + "wow.$STOCK.commands"
        const val RECOVERY = "operate/kafka#recover-a-grown-command-topic"
        val INTERVAL = 30.seconds

        /** When the second round reads the topics, by the scheduler's clock. */
        val SECOND_ROUND: Instant = Instant.ofEpochMilli(INTERVAL.inWholeMilliseconds * 2)
    }
}
