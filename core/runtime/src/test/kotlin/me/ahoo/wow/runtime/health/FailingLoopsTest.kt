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

package me.ahoo.wow.runtime.health

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.runtime.access.ModelMembership
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.ledger.LedgerPublisher
import me.ahoo.wow.runtime.ledger.LedgerPublishing
import me.ahoo.wow.runtime.node.ContextNode
import me.ahoo.wow.runtime.node.NODE_SERVICE
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.SourcedSubscription
import me.ahoo.wow.runtime.node.SubscriptionFactory
import me.ahoo.wow.runtime.node.accountsManifest
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.source.ORDER
import me.ahoo.wow.runtime.source.ORDER_TOPIC
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.transport.PartitionedSource
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

/**
 * A node's background loops, each over a store that fails it: the loop is named in the node's `loops` health, which its
 * readiness and its liveness leave out, until a round works.
 */
class FailingLoopsTest : NodeHealthFixtures() {
    private val fatals = NodeFatals("node-1")
    private val down = AtomicBoolean(true)

    /** The loops that call the lease store whatever the node holds; a reconcile asks it only for what is missing. */
    private val leaseLoops = listOf(
        "membership/$NODE_SERVICE/heartbeat",
        "membership/$NODE_SERVICE/read the members",
        "ownership/$NODE_SERVICE/$BANK/lease renewals",
        "ownership/$NODE_SERVICE/$BANK/route refresh",
    )

    private fun failWhileDown() {
        if (down.get()) throw StorageUnavailableException("The store fails its calls.")
    }

    @Test
    fun `a node whose lease store fails its calls should name the loops that make them, and work on after`(): Unit =
        runBlocking {
            val node = node()
            val health = health(node)
            node.start()
            eventually { node.context(BANK).ownership.owned.size == PARTITIONS }
            health.health().status(NodeHealth.LOOPS).assert().isEqualTo(HealthStatus.UP)

            leases.down = true
            val named = HashSet<String>()
            eventually {
                named += health.health().component(NodeHealth.LOOPS)!!.components.map { it.name }
                named.containsAll(leaseLoops)
            }
            health.liveness().status.assert().isEqualTo(HealthStatus.UP)
            listOf(health.readiness(), health.liveness()).forEach {
                it.component(NodeHealth.LOOPS).assert().isNull()
            }

            leases.down = false
            eventually { health.health().component(NodeHealth.LOOPS)!!.status == HealthStatus.UP }
            eventually { node.context(BANK).ownership.owned.size == PARTITIONS }
        }

    @Test
    fun `a reader of the node's sample that fails should be named, the node ready and live all the same`(): Unit =
        runBlocking {
            val node = node()
            val options = HealthOptions(sampleInterval = 50.milliseconds, storeDownAfter = 1.milliseconds)
            val health = health(node, options)
            samplers.getValue(health).listen { failWhileDown() }
            val told = AtomicInteger()
            samplers.getValue(health).listen { told.incrementAndGet() }
            node.start()
            start(health)

            eventually { health.health().component(NodeHealth.LOOPS)!!.status == HealthStatus.DEGRADED }
            val sampler = health.health().component(NodeHealth.LOOPS)!!.components.single()
            sampler.name.assert().isEqualTo("node/sampler/sampler")
            sampler.details["lastError"].assert().isEqualTo(StorageUnavailableException::class.java.name)
            // The readers after it are told all the same, the health itself before it.
            eventually { told.get() > 0 }
            eventually { health.readiness().status == HealthStatus.UP }
            health.liveness().status.assert().isEqualTo(HealthStatus.UP)

            down.set(false)
            eventually { health.health().component(NodeHealth.LOOPS)!!.status == HealthStatus.UP }
        }

    @Test
    fun `a sample asked for should be taken though a reader of it fails, and fail nobody who asked`(): Unit =
        runBlocking {
            val node = node()
            val health = health(node)
            val sampler = samplers.getValue(health)
            sampler.listen { failWhileDown() }
            node.start()

            val sample = sampler.sample()

            sampler.latest.assert().isSameAs(sample)
            node.fatals.failingLoops.assert().isEmpty()
        }

    @Test
    fun `the heartbeats of a model membership that fail should be named, until one is answered`(): Unit = runBlocking {
        val membership = ModelMembership(
            LeaseGroup.of(NODE_SERVICE, BANK),
            "node-1",
            listOf(account()),
            leases,
            ttl = 60.milliseconds,
        )
        val scope = CoroutineScope(
            Dispatchers.Default + SupervisorJob() + fatals.contextOf(Component.NODE, "background")
        )
        try {
            membership.enter(scope)
            fatals.failingLoopNames().assert().isEmpty()

            leases.down = true
            eventually { fatals.failingLoopNames() == listOf("node/background/model membership of $BANK") }

            leases.down = false
            eventually { fatals.failingLoops.isEmpty() }
            membership.leave()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `scans of a ledger that cannot be read should be named, until one reads it`(): Unit = runBlocking {
        val publisher = LedgerPublisher(
            NODE_SERVICE,
            LedgerPublishing(interval = 10.milliseconds),
            ParkedOps {
                failWhileDown()
                emptyList()
            },
            {},
            context = Dispatchers.Default + fatals.contextOf(Component.LEDGER, Ledger.OPS_CONTEXT),
        )
        publisher.start()
        try {
            eventually { fatals.failingLoopNames() == listOf("ledger/${Ledger.OPS_CONTEXT}/ledger scan of $NODE_SERVICE") }

            down.set(false)
            eventually { fatals.failingLoops.isEmpty() }
        } finally {
            publisher.stop()
        }
    }

    @Test
    fun `checks of the ops context that fail should be named, until one is answered or the publisher stops`(): Unit =
        runBlocking {
            val publisher = LedgerPublisher(
                NODE_SERVICE,
                LedgerPublishing(interval = 10.milliseconds),
                ParkedOps { emptyList() },
                {},
                context = Dispatchers.Default + fatals.contextOf(Component.LEDGER, Ledger.OPS_CONTEXT),
                available = {
                    failWhileDown()
                    false
                },
            )
            val checks = listOf("ledger/${Ledger.OPS_CONTEXT}/ops availability of $NODE_SERVICE")
            publisher.start()
            try {
                eventually { fatals.failingLoopNames() == checks }
                publisher.open.assert().isFalse()

                down.set(false)
                eventually { fatals.failingLoops.isEmpty() }

                down.set(true)
                eventually { fatals.failingLoopNames() == checks }
            } finally {
                publisher.stop()
            }
            eventually { fatals.failingLoops.isEmpty() }
        }

    @Test
    fun `partition refreshes of a topic that keep failing should be named in loops health, until one works`(): Unit =
        runBlocking {
            val topics = InMemoryTopics(PARTITIONS).also { it.create(ORDER_TOPIC, PARTITIONS) }
            val failRefresh = AtomicBoolean(false)
            val flakySource = object : PartitionedSource by topics {
                override suspend fun partitions(topic: String): List<Int> {
                    if (failRefresh.get()) {
                        throw StorageUnavailableException("The topic metadata cannot be read.")
                    }
                    return topics.partitions(topic)
                }
            }
            val manifest = accountsManifest(BANK)
            val sales = ManifestFragment(
                "sales",
                Manifest(
                    contexts = listOf(
                        ContextManifest("sales", published = listOf(PublishedManifest("order", ORDER_TOPIC))),
                    ),
                ),
            )
            val node = ServiceNode(
                NODE_SERVICE,
                "node-1",
                "node-1.internal:9090",
                listOf(account()),
                manifest,
                backends,
                channel,
                options = fastNodeOptions(),
                subscriptions = object : SubscriptionFactory {
                    override fun subscriptions(context: ContextNode): List<Subscription> = emptyList()

                    override fun sourced(context: ContextNode): List<SourcedSubscription> = listOf(
                        SourcedSubscription(
                            Subscription(
                                "Board.onOrder",
                                SubscriptionFilter(ORDER.context, setOf(ORDER.name)),
                                context = BANK,
                            ) {},
                            setOf(ORDER),
                        ),
                    )
                },
                contracts = ContractDirectory(manifest, listOf(sales)),
                topics = SourceTopics(flakySource, producer = topics, partitionRefreshInterval = 10.milliseconds),
            ).also {
                nodes += it
                channel.bind(it.address, it.forwardHandler)
            }
            val health = health(node)
            node.start()
            val topicSubs = node.topicSubscriptions.getValue(ORDER_TOPIC)
            topicSubs.awaitStarted()
            health.health().status(NodeHealth.LOOPS).assert().isEqualTo(HealthStatus.UP)

            val expectedLoop = "ownership/${topicSubs.group.display}/partition refresh of $ORDER_TOPIC"
            failRefresh.set(true)
            eventually {
                val loops = health.health().component(NodeHealth.LOOPS)!!
                loops.status == HealthStatus.DEGRADED && loops.components.any { it.name == expectedLoop }
            }
            val entry = health.health().component(NodeHealth.LOOPS)!!.components.single { it.name == expectedLoop }
            entry.status.assert().isEqualTo(HealthStatus.DEGRADED)
            entry.details["lastError"].assert().isEqualTo(StorageUnavailableException::class.java.name)
            health.readiness().status.assert().isEqualTo(HealthStatus.UP)
            health.liveness().status.assert().isEqualTo(HealthStatus.UP)

            failRefresh.set(false)
            eventually { health.health().component(NodeHealth.LOOPS)!!.status == HealthStatus.UP }
        }
}
