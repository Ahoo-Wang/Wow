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

package me.ahoo.wow.runtime.binding

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.runtime.carrying
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.command.CommandSender
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.CommandOutcomeStatus
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.BASE_NOW
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.ReceiveStock
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.SHOP
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.SHOP_SERVICE
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.billingContracts
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.manifest
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.orderModel
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.stockModel
import me.ahoo.wow.runtime.timer.TimedBackends
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TopicProducer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * Pre-send vs broker-send classification for [DerivedCommands.executeDetailed] remote batches (#10562): missing topic
 * partitions and per-command wire encoding failures report [FrameworkCodes.COMMAND_FAILED] without blocking valid
 * siblings, while unacknowledged broker sends report [FrameworkCodes.COMMAND_UNKNOWN].
 */
class DetailedRemoteSendsTest {
    private val nodes = CopyOnWriteArrayList<ServiceNode>()
    private val invoiceType = AggregateType("billing", "invoice")

    @AfterEach
    fun tearDown(): Unit = runBlocking { nodes.forEach { it.stop() } }

    private suspend fun startedNode(): ServiceNode {
        val channel = LoopbackClusterChannel()
        return ServiceNode(
            SHOP_SERVICE,
            "n-remote-iso",
            "n-remote-iso.internal:9090",
            listOf(orderModel(), stockModel()),
            manifest(),
            TimedBackends(partitions = 2),
            channel,
            clock = Clock.fixed(BASE_NOW, ZoneOffset.UTC),
            options = fastNodeOptions(),
        ).also {
            nodes += it
            channel.bind(it.address, it.forwardHandler)
            it.start()
        }
    }

    @Test
    fun `a topic without partitions fails pre-send as COMMAND_FAILED rather than COMMAND_UNKNOWN (#10562)`(): Unit =
        runBlocking {
            val node = startedNode()
            val ctx = node.context(SHOP)
            val emptySource = object : PartitionedSource by InMemoryTopics() {
                override suspend fun partitions(topic: String): List<Int> = emptyList()
            }
            val sender = CommandSender(
                billingContracts(),
                SourceTopics(emptySource, producer = InMemoryTopics()),
            )
            val derived = DerivedCommands(ctx.models, ctx.coordinator, sender = sender, admission = ctx.admission)
            val cmd = Command("c-nopart", "r-nopart", invoiceType.ref("t1", "inv-1"), ReceiveStock(1))

            val result = derived.executeDetailed(listOf(cmd), acting = "t1")

            result.commands.single().status.assert().isEqualTo(CommandOutcomeStatus.FAILED)
            result.commands.single().error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_FAILED)
        }

    class UnserializableInvoice {
        @Suppress("unused")
        val self: UnserializableInvoice = this
    }

    private fun billingWithUnserializable(): ContractDirectory = ContractDirectory(
        manifest(),
        listOf(
            ManifestFragment(
                "billing-api",
                Manifest(
                    contexts = listOf(
                        ContextManifest(
                            "billing",
                            aggregates = listOf(
                                AggregateManifest(
                                    name = "invoice",
                                    state = StateManifest(Manifest.schemaRef("StockState")),
                                    commands = listOf(
                                        CommandManifest(
                                            "ReceiveStock",
                                            schema = Manifest.schemaRef("ReceiveStock"),
                                            creation = Creation.ALLOWED,
                                        ),
                                        CommandManifest(
                                            "UnserializableInvoice",
                                            schema = Manifest.schemaRef("UnserializableInvoice"),
                                            creation = Creation.ALLOWED,
                                        ),
                                    ),
                                ),
                            ),
                        ),
                    ),
                    defs = manifest().defs + (
                        "UnserializableInvoice" to mapOf(
                            "type" to "object",
                            "x-wow-class" to UnserializableInvoice::class.java.name,
                        )
                        ),
                ),
            ),
        ),
    )

    @Test
    fun `an unserializable body fails only that command as COMMAND_FAILED and still sends valid siblings (#10562)`():
        Unit = runBlocking {
        val node = startedNode()
        val ctx = node.context(SHOP)
        val topics = InMemoryTopics()
        val sender = CommandSender(billingWithUnserializable(), SourceTopics(topics, producer = topics))
        val derived = DerivedCommands(ctx.models, ctx.coordinator, sender = sender, admission = ctx.admission)

        val bad = Command("c-encode-bad", "r-encode-bad", invoiceType.ref("t1", "inv-bad"), UnserializableInvoice())
        val good = Command("c-encode-ok", "r-encode-ok", invoiceType.ref("t1", "inv-ok"), ReceiveStock(2))

        val result = derived.executeDetailed(listOf(bad, good), acting = "t1")

        result.commands.map { it.status }.assert().containsExactly(
            CommandOutcomeStatus.FAILED,
            CommandOutcomeStatus.SENT,
        )
        result.commands[0].error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_FAILED)
        topics.messages(sender.topicOf("billing")).assert().hasSize(1)

        // When every command in a context batch fails encoding, nothing is published.
        val allBad = derived.executeDetailed(listOf(bad), acting = "t1")
        allBad.commands.single().error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_FAILED)
        topics.messages(sender.topicOf("billing")).assert().hasSize(1)
    }

    @Test
    fun `broker failure reports COMMAND_UNKNOWN naming exception class and fatals or cancellation propagate (#10562)`():
        Unit = runBlocking {
        val node = startedNode()
        val ctx = node.context(SHOP)
        val cmd = Command("c-rem", "r-rem", invoiceType.ref("t1", "inv-1"), ReceiveStock(1))
        fun derivedWith(
            source: PartitionedSource = InMemoryTopics(),
            producer: TopicProducer = InMemoryTopics(),
        ) = DerivedCommands(
            ctx.models,
            ctx.coordinator,
            sender = CommandSender(billingContracts(), SourceTopics(source, producer = producer)),
            admission = ctx.admission,
        )

        val throwingProducer = object : TopicProducer {
            override suspend fun send(topic: String, messages: List<TopicMessage>) {
                throw IllegalStateException("broker timed out")
            }
        }
        val brokerRes = derivedWith(producer = throwingProducer).executeDetailed(listOf(cmd), acting = "t1")
        brokerRes.commands.single().error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        brokerRes.commands.single().error!!.message.assert().contains("IllegalStateException")

        val fatalSource = object : PartitionedSource by InMemoryTopics() {
            override suspend fun partitions(topic: String): List<Int> = throw OutOfMemoryError("fatal partitions")
        }
        assertThrows<OutOfMemoryError> {
            runBlocking { derivedWith(source = fatalSource).executeDetailed(listOf(cmd), acting = "t1") }
        }
        carrying(OutOfMemoryError("nested partitions")).forEach { wrapped ->
            val nestedSource = object : PartitionedSource by InMemoryTopics() {
                override suspend fun partitions(topic: String): List<Int> = throw wrapped
            }
            assertThrows<OutOfMemoryError> {
                runBlocking { derivedWith(source = nestedSource).executeDetailed(listOf(cmd), acting = "t1") }
            }.message.assert().isEqualTo("nested partitions")
        }
        assertThrows<OutOfMemoryError> {
            runBlocking {
                derivedWith().executeDetailed(listOf(cmd), acting = "t1") { throw OutOfMemoryError("fatal encode") }
            }
        }
        carrying(OutOfMemoryError("nested encode")).forEach { wrapped ->
            assertThrows<OutOfMemoryError> {
                runBlocking {
                    derivedWith().executeDetailed(listOf(cmd), acting = "t1") { throw wrapped }
                }
            }.message.assert().isEqualTo("nested encode")
        }

        val entered = CompletableDeferred<Unit>()
        val blockingSource = object : PartitionedSource by InMemoryTopics() {
            override suspend fun partitions(topic: String): List<Int> {
                entered.complete(Unit)
                delay(5.seconds)
                return listOf(0)
            }
        }
        var cancelled: CancellationException? = null
        val job = launch {
            try {
                derivedWith(source = blockingSource).executeDetailed(listOf(cmd), acting = "t1")
            } catch (ex: CancellationException) {
                cancelled = ex
                throw ex
            }
        }
        entered.await()
        job.cancelAndJoin()
        cancelled.assert().isNotNull()
    }
}
