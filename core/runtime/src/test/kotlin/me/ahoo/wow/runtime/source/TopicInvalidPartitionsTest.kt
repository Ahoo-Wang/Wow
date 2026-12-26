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

import ch.qos.logback.classic.Level
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.cluster.fastOptions
import me.ahoo.wow.runtime.command.OrderState
import me.ahoo.wow.runtime.command.orderModel
import me.ahoo.wow.runtime.command.orderSaga
import me.ahoo.wow.runtime.command.peer
import me.ahoo.wow.runtime.command.salesManifest
import me.ahoo.wow.runtime.command.stockManifest
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.health.HealthOptions
import me.ahoo.wow.runtime.health.HealthStatus
import me.ahoo.wow.runtime.health.NodeHealth
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.NODE_SERVICE
import me.ahoo.wow.runtime.node.NodeSampler
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.accountModel
import me.ahoo.wow.runtime.node.accountsManifest
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.RetryPolicy
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.PartitionedSource
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Peer readers refuse to join a published stream topic whose partition count is not a valid Wow partition count
 * (powers of two dividing 4096, #8703): they warn, stay [TopicSubscriptions.JoinState.JOINING] (readiness `DOWN`
 * with refusal details), and recover once the topic is altered or recreated with a valid count. Receipts topics
 * remain allowed to have any partition count.
 */
class TopicInvalidPartitionsTest : TopicSubscriptionsFixtures() {
    private val nodes = CopyOnWriteArrayList<ServiceNode>()
    private val logged = CopyOnWriteArrayList<LoggedEvents>()

    @AfterEach
    fun tearDown(): Unit = runBlocking {
        nodes.forEach { it.stop() }
        logged.forEach { it.close() }
    }

    @Test
    fun `peer reader refuses a non-Wow partition count at start, reports not ready, and joins once altered`(): Unit =
        runBlocking {
            val badTopic = "wow.sales.bad-start.state"
            val store = InMemoryTopics(3).also { it.create(badTopic, 3) }
            val retries = LoggedEvents.of("me.ahoo.wow.runtime.subscription").also { logged += it }
            val node = sourcedNode(badTopic, store)
            val health = NodeHealth(node, NodeSampler(node), HealthOptions(storeDownAfter = Duration.ZERO))
            val subscriptions = node.topicSubscriptions.getValue(badTopic)

            node.start()
            eventually { subscriptions.lastJoinFailure is InvalidTopicPartitionsException }
            subscriptions.joinState.assert().isEqualTo(TopicSubscriptions.JoinState.JOINING)
            subscriptions.runtime.assert().isNull()

            val failure = subscriptions.lastJoinFailure as InvalidTopicPartitionsException
            failure.topic.assert().isEqualTo(badTopic)
            failure.partitions.assert().isEqualTo(3)
            failure.message.assert()
                .contains(badTopic)
                .contains("3 partitions")
                .contains("auto.create.topics.enable")
                .contains("num.partitions")

            val readiness = health.readiness()
            readiness.status.assert().isEqualTo(HealthStatus.DOWN)
            val topicHealth = readiness.component(NodeHealth.TOPICS)!!.components.single()
            topicHealth.status.assert().isEqualTo(HealthStatus.DOWN)
            topicHealth.details["state"].assert().isEqualTo("JOINING")
            topicHealth.details["lastJoinFailure"].assert().isEqualTo("InvalidTopicPartitionsException")
            topicHealth.details["refusal"].assert().isEqualTo(failure.message)

            eventually {
                retries.events.any {
                    it.level == Level.WARN &&
                        it.throwableProxy?.message?.contains("auto.create.topics.enable") == true
                }
            }

            // Operator alters the topic from 3 to 4 (a valid Wow partition count): joins and becomes ready.
            store.grow(badTopic, 4)
            eventually { subscriptions.joinState == TopicSubscriptions.JoinState.READING }
            health.readiness().status.assert().isEqualTo(HealthStatus.UP)
            subscriptions.ownership!!.owned.assert().isEqualTo(setOf(0, 1, 2, 3))
        }

    @Test
    fun `peer reader refuses a non-Wow partition count on growth refresh and recovers once altered`(): Unit =
        runBlocking {
            val topic = "wow.sales.bad-grow.state"
            topics.create(topic, 2)
            val subscriptions = TopicSubscriptions(
                service = SERVICE,
                topic = topic,
                node = "node-1",
                addressOf = { "node-1.internal:9090" },
                source = topics,
                checkpoints = checkpoints,
                leases = leases,
                ledger = ledger,
                subscriptions = listOf(board),
                options = testOptions(),
                cluster = fastOptions(),
                partitionRefreshInterval = 20.milliseconds,
            ).also {
                started += it
                it.start()
                it.awaitStarted()
            }
            eventually { subscriptions.ownership?.owned == setOf(0, 1) }

            // Grown to 3 (non-Wow): stops reading, refuses to join 3, stays JOINING with InvalidTopicPartitionsException.
            topics.grow(topic, 3)
            eventually {
                subscriptions.joinState == TopicSubscriptions.JoinState.JOINING &&
                    subscriptions.lastJoinFailure is InvalidTopicPartitionsException
            }
            subscriptions.runtime.assert().isNull()

            // Altered to 4 (valid Wow count): joins all 4 partitions and resumes reading.
            topics.grow(topic, 4)
            eventually {
                subscriptions.joinState == TopicSubscriptions.JoinState.READING &&
                    subscriptions.ownership?.owned == setOf(0, 1, 2, 3)
            }
            topics.send(topic, EnvelopeCodec.placed(orderRecord("o-grown", 1), 4))
            eventually { handled.versionsOf("o-grown") == listOf(1) }
        }

    @Test
    fun `peer reader refuses a recreated topic with a non-Wow partition count and joins once recreated validly`(): Unit =
        runBlocking {
            val topic = "wow.sales.bad-recreate.state"
            val recreatable = RecreatingSource(topic, 4, "inc-1")
            val subscriptions = TopicSubscriptions(
                service = SERVICE,
                topic = topic,
                node = "node-1",
                addressOf = { "node-1.internal:9090" },
                source = recreatable,
                checkpoints = checkpoints,
                leases = leases,
                ledger = ledger,
                subscriptions = listOf(board),
                options = testOptions(),
                cluster = fastOptions(),
                partitionRefreshInterval = 20.milliseconds,
            ).also {
                started += it
                it.start()
                it.awaitStarted()
            }
            eventually { subscriptions.ownership?.owned == setOf(0, 1, 2, 3) }

            // Recreated with 6 partitions (e.g., broker num.partitions=6): refuses to join.
            recreatable.recreate(6, "inc-2")
            eventually {
                subscriptions.joinState == TopicSubscriptions.JoinState.JOINING &&
                    (subscriptions.lastJoinFailure as? InvalidTopicPartitionsException)?.partitions == 6
            }
            subscriptions.runtime.assert().isNull()

            // Recreated with 8 partitions (valid Wow count): joins new incarnation cleanly.
            recreatable.recreate(8, "inc-3")
            eventually {
                subscriptions.joinState == TopicSubscriptions.JoinState.READING &&
                    subscriptions.ownership?.owned == (0 until 8).toSet()
            }
        }

    @Test
    fun `receipts topic may still have any partition count and grow to any count`(): Unit = runBlocking {
        val receiptsTopic = "wow.sales.receipts"
        val store = InMemoryTopics(3).also {
            it.create(receiptsTopic, 3)
            it.create("wow.sales.order.state", 4)
            it.create("wow.stock.commands", 4)
        }
        val manifest = salesManifest().let { m ->
            m.copyWith(
                contexts = m.contexts.map {
                    it.copyWith(published = listOf(PublishedManifest("order", "wow.sales.order.state")))
                },
            )
        }
        val node = ServiceNode(
            "sales-service",
            "sales-1",
            "sales-1.internal:9090",
            listOf(orderModel()),
            manifest,
            InMemoryBackends(4),
            LoopbackClusterChannel(),
            options = fastNodeOptions(),
            subscriptions = SubscriptionBindings(mapOf("sales" to listOf(orderSaga()))),
            contracts = ContractDirectory(manifest, listOf(peer(stockManifest()))),
            topics = SourceTopics(
                store,
                producer = store,
                admin = store,
                ddl = Ddl.VALIDATE,
                partitionRefreshInterval = 20.milliseconds,
            ),
        ).also { nodes += it }

        // Even though the receipts topic has 3 partitions, TopicAssembly disables the Wow-count check for receipts.
        node.start()
        val receipts = node.topicSubscriptions.getValue(receiptsTopic)
        eventually {
            receipts.joinState == TopicSubscriptions.JoinState.READING &&
                receipts.ownership?.owned == setOf(0, 1, 2)
        }
        // And growing a receipts topic to 5 partitions is accepted too.
        store.grow(receiptsTopic, 5)
        eventually {
            receipts.joinState == TopicSubscriptions.JoinState.READING &&
                receipts.ownership?.owned == setOf(0, 1, 2, 3, 4)
        }
    }

    private fun sourcedNode(topic: String, store: PartitionedSource): ServiceNode {
        val peerManifest = salesManifest().let { m ->
            m.copyWith(
                contexts = m.contexts.map { ctx ->
                    ctx.copyWith(published = listOf(PublishedManifest(ORDER.name, topic)))
                },
            )
        }
        val localManifest = accountsManifest("bank").let { m ->
            m.copyWith(
                contexts = m.contexts.map { ctx ->
                    ctx.copyWith(
                        subscriptions = listOf(
                            SubscriptionManifest(
                                name = "Board.onOrder",
                                kind = SubscriptionKind.PROJECTION,
                                source = SubscriptionSource(ORDER.context, listOf(ORDER.name), nullableState = true),
                                function = FunctionManifest(FunctionKind.PROJECT, "bank", "Board", "onOrder"),
                            ),
                        ),
                    )
                },
            )
        }
        val binding = ProcessorBinding.project<OrderState?>(
            "Board",
            "onOrder",
            OrderState::class.java,
            aggregates = listOf(ORDER.toString()),
            nullableState = true,
        ) { _, _ -> }
        val base = fastNodeOptions()
        return ServiceNode(
            NODE_SERVICE,
            "node-1",
            "node-1.internal:9090",
            listOf(accountModel("bank")),
            localManifest,
            InMemoryBackends(4),
            LoopbackClusterChannel(),
            options = base.copyWith(
                subscription = base.subscription.copyWith(
                    readRetry = RetryPolicy(
                        maxAttempts = 3,
                        initialBackoff = 1.milliseconds,
                        maxBackoff = 5.milliseconds,
                    ),
                ),
            ),
            subscriptions = SubscriptionBindings(mapOf("bank" to listOf(binding))),
            contracts = ContractDirectory(localManifest, listOf(peer(peerManifest))),
            topics = SourceTopics(store),
        ).also { nodes += it }
    }

    private class RecreatingSource(
        private val topicName: String,
        initialPartitions: Int,
        initialIncarnation: String,
    ) : PartitionedSource {
        @Volatile
        private var current = InMemoryTopics(initialPartitions).also { it.create(topicName, initialPartitions) }

        @Volatile
        private var currentIncarnation = initialIncarnation

        fun recreate(partitions: Int, nextIncarnation: String) {
            currentIncarnation = nextIncarnation
            current = InMemoryTopics(partitions).also { it.create(topicName, partitions) }
        }

        override suspend fun partitions(topic: String): List<Int> = current.partitions(topic)

        override suspend fun offsets(topic: String, partition: Int) = current.offsets(topic, partition)

        override suspend fun partitionOf(topic: String, key: String): Int = current.partitionOf(topic, key)

        override fun read(
            topic: String,
            partition: Int,
            from: me.ahoo.wow.spi.transport.ReadPosition,
            until: Long?,
        ): Flow<me.ahoo.wow.spi.transport.SourceSignal> = current.read(topic, partition, from, until)

        override suspend fun incarnation(topic: String): String = currentIncarnation
    }
}
