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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.ContextNode
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.SourcedSubscription
import me.ahoo.wow.runtime.node.SubscriptionFactory
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.source.ORDER
import me.ahoo.wow.runtime.source.ORDER_TOPIC
import me.ahoo.wow.runtime.source.orderRecord
import me.ahoo.wow.runtime.source.publish
import me.ahoo.wow.runtime.subscription.SMALL_BACKLOG
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap

/**
 * A node that catches one partition up at once ([me.ahoo.wow.runtime.subscription.SubscriptionOptions.maxCatchUps]),
 * behind in its own log and in another context's topic: each has permits of its own, so a slow handler of the one never
 * keeps the other from catching up (#11569).
 */
class CatchUpIsolationTest {
    /** One subscription's handling: its first entry waits for [gate], so its partition keeps its catch-up permit. */
    private class Held {
        val gate = CompletableDeferred<Unit>()
        val begun = CompletableDeferred<Unit>()
        val handled: MutableSet<String> = ConcurrentHashMap.newKeySet()

        suspend fun handle(id: String) {
            begun.complete(Unit)
            gate.await()
            handled += id
        }
    }

    private val memory = InMemoryEventLog(PARTITIONS)
    private val topics = InMemoryTopics(PARTITIONS).also { it.create(ORDER_TOPIC, PARTITIONS) }
    private val ofLog = Held()
    private val ofTopic = Held()

    private val node = shopManifest().let { manifest ->
        ServiceNode(
            SHOP_SERVICE,
            "node-1",
            "node-1.internal:9090",
            listOf(orderModel(), cartModel()),
            manifest,
            BackendFactory {
                ContextBackends(memory, InMemoryCheckpointStore(), InMemoryLeaseStore(), InMemoryFailureLedger())
            },
            LoopbackClusterChannel(),
            // Room for two entries in flight: behind a handler that waits, a subscription stays short of its head.
            options = fastNodeOptions().let {
                it.copyWith(subscription = it.subscription.copyWith(maxInFlight = 2, maxCatchUps = 1))
            },
            subscriptions = object : SubscriptionFactory {
                override fun subscriptions(context: ContextNode): List<Subscription> =
                    listOf(Subscription("CartView.onEvent", SubscriptionFilter(SHOP)) { ofLog.handle(it.ref.id) })

                override fun sourced(context: ContextNode): List<SourcedSubscription> = listOf(
                    SourcedSubscription(
                        Subscription(
                            "OrderView.onOrder",
                            SubscriptionFilter(ORDER.context, setOf(ORDER.name)),
                            context = SHOP,
                        ) { ofTopic.handle(it.ref.id) },
                        setOf(ORDER),
                    ),
                )
            },
            contracts = ContractDirectory(manifest, listOf(SALES)),
            topics = SourceTopics(topics, producer = topics),
        )
    }

    private suspend fun backlogs() = repeat(BACKLOG) { n ->
        val stream = EventStreamRecord(
            CART.ref(TENANT, "c-$n"),
            1,
            "h-$n",
            "h-$n",
            "shop.cart.AddItems",
            n * 1_000L,
            listOf(EventRecord("shop.cart.ItemsAdded", 1, """{"items":["i"]}""")),
            Scope.NONE,
        )
        memory.append(stream).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        topics.publish(orderRecord("o-$n", 1))
    }

    @Test
    fun `a log and a topic should catch up at once, whichever of them is slow`(): Unit = runBlocking {
        backlogs()
        try {
            node.start()
            // Both hold the one permit of their own: with one for both, the second would read nothing yet.
            eventually { ofLog.begun.isCompleted && ofTopic.begun.isCompleted }

            ofLog.gate.complete(Unit)
            eventually { ofLog.handled.size == BACKLOG }
            ofTopic.handled.assert().isEmpty()
            ofTopic.gate.complete(Unit)
            eventually { ofTopic.handled.size == BACKLOG }
        } finally {
            ofLog.gate.complete(Unit)
            ofTopic.gate.complete(Unit)
            node.stop()
        }
    }

    private companion object {
        const val PARTITIONS = 1

        /** Further behind than a partition reads without a permit. */
        const val BACKLOG = SMALL_BACKLOG + 8
        val SALES = ManifestFragment(
            "sales",
            Manifest(
                contexts = listOf(
                    ContextManifest("sales", published = listOf(PublishedManifest("order", ORDER_TOPIC))),
                ),
            ),
        )
    }
}
