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
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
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
import me.ahoo.wow.runtime.node.stalled
import me.ahoo.wow.runtime.subscription.eventually
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * A subscription of another context's topic stalls as a log's does (#8425): its attempt past its stalled-after is in
 * the node's stalled partitions and in its health, the health reading the runtimes' own reports by default.
 */
class SourcedStalledTest {
    private val topics = InMemoryTopics(2).also { it.create(TOPIC, 2) }
    private val released = CompletableDeferred<Unit>()
    private var node: ServiceNode? = null

    @AfterEach
    fun stop(): Unit = runBlocking {
        released.complete(Unit)
        node?.stop() ?: Unit
    }

    /** A projection of the orders another context publishes, which waits until the test is done. */
    private val board = ProcessorBinding.project<Any?>(
        "Board",
        "onOrder",
        null,
        aggregates = listOf("sales.order"),
        nullableState = true,
    ) { _, _ -> released.await() }

    private fun manifest(): Manifest = accountsManifest(BANK).let { manifest ->
        manifest.copyWith(
            contexts = manifest.contexts.map {
                it.copyWith(
                    subscriptions = listOf(
                        SubscriptionManifest(
                            name = "Board.onOrder",
                            kind = SubscriptionKind.PROJECTION,
                            source = SubscriptionSource("sales", listOf("order"), nullableState = true),
                            function = FunctionManifest(FunctionKind.PROJECT, BANK, "Board", "onOrder"),
                        ),
                    ),
                )
            },
        )
    }

    @Test
    fun `a topic subscription's attempt past its stalled-after should stall its partition in the node's health`(): Unit =
        runBlocking {
            val manifest = manifest()
            val options = fastNodeOptions().let {
                it.copyWith(subscription = it.subscription.copyWith(stalledAfter = 200.milliseconds))
            }
            val node = ServiceNode(
                NODE_SERVICE,
                "node-1",
                "node-1.internal:9090",
                listOf(accountModel(BANK)),
                manifest,
                InMemoryBackends(),
                LoopbackClusterChannel(),
                options = options,
                subscriptions = SubscriptionBindings(mapOf(BANK to listOf(board))),
                contracts = ContractDirectory(manifest, listOf(SALES)),
                topics = SourceTopics(topics, PREFIX),
            ).also { this@SourcedStalledTest.node = it }
            val subscriptions = node.topicSubscriptions.getValue(TOPIC)
            node.start()
            subscriptions.awaitStarted()
            topics.publish(orderRecord("o-1", 1), topic = TOPIC)

            eventually { node.stalled.isNotEmpty() }
            val stalled = node.stalled.single()
            stalled.group.assert().isEqualTo(subscriptions.runtime!!.group.display)
            stalled.subscription.assert().isEqualTo("Board.onOrder")

            // The health reads each runtime's own report: none is given to it here.
            val health = NodeHealth(node, NodeSampler(node), HealthOptions(storeDownAfter = Duration.ZERO))
            health.sample()
            val board = health.health().component(NodeHealth.SUBSCRIPTIONS)!!
                .component(subscriptions.runtime!!.group.display)!!.component("Board.onOrder")!!
            board.status.assert().isEqualTo(HealthStatus.DEGRADED)
            @Suppress("UNCHECKED_CAST")
            (board.details["stalled"] as List<Map<String, Any?>>).single()["partition"].assert()
                .isEqualTo(stalled.partition)
        }

    private companion object {
        const val BANK = "bank"
        const val PREFIX = "test."
        const val TOPIC = PREFIX + ORDER_TOPIC

        /** The sales service publishes its orders, as SourcedNodeTest's does. */
        val SALES = ManifestFragment(
            "sales-api.jar!/META-INF/wow/contract.json",
            Manifest(
                contexts = listOf(
                    ContextManifest(
                        "sales",
                        aggregates = listOf(
                            AggregateManifest("order", state = StateManifest(Manifest.schemaRef("sales.Order"))),
                        ),
                        published = listOf(PublishedManifest("order", ORDER_TOPIC, includeState = false)),
                    ),
                ),
            ),
        )
    }
}
