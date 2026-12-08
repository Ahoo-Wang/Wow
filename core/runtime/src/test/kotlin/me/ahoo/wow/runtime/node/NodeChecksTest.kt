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

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.JobManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.ledger.LedgerPublishing
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.SubscriptionOptions
import me.ahoo.wow.runtime.subscription.SubscriptionStart
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.TimerStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows

/** The refusals of a misconfigured node, each naming the node and what to set. */
class NodeChecksTest {
    private companion object {
        val SAGE = SubscriptionId("shop", "sage")
    }

    private val names = setOf(SubscriptionId("shop", "saga"), SubscriptionId("shop", "projection"))

    @Test
    fun `a setting of a subscription the node does not have should be refused, naming the ones it has`() {
        // A typo the host reports as a configuration failure, naming the key, as for any unknown name.
        val start = assertThrows<WowConfigurationException> {
            NodeChecks.subscriptionsNamed(
                "n-1",
                names,
                SubscriptionOptions(starts = mapOf(SAGE to SubscriptionStart.Beginning))
            )
        }
        start.key.assert().isEqualTo("wow.subscriptions.[shop.sage].start")
        start.value.assert().isEqualTo("shop.sage")
        start.reason.assert().isEqualTo(
            "A start is configured for the subscription shop.sage, which node n-1 does not have: [shop.projection, shop.saga]."
        )
        start.fix.assert().isEqualTo(NodeChecks.SUBSCRIPTION_FIX)
        assertThrows<WowConfigurationException> {
            NodeChecks.subscriptionsNamed(
                "n-1",
                names,
                SubscriptionOptions(parked = ParkedRetryOptions(specs = mapOf(SAGE to ParkedRetrySpec()))),
            )
        }.key.assert().isEqualTo("wow.subscriptions.[shop.sage].parked")
        assertThrows<WowConfigurationException> {
            NodeChecks.subscriptionsNamed("n-1", names, SubscriptionOptions(retries = mapOf(SAGE to HandlerRetry())))
        }.reason.assert().isEqualTo(
            "A retry budget is configured for the subscription shop.sage, which node n-1 does not have: [shop.projection, shop.saga]."
        )
        assertDoesNotThrow {
            NodeChecks.subscriptionsNamed(
                "n-1",
                names,
                SubscriptionOptions(starts = mapOf(SubscriptionId("shop", "saga") to SubscriptionStart.Beginning))
            )
        }
    }

    @Test
    fun `a node that publishes its ledger should need a command transport`() {
        assertThrownBy<WowConfigurationException> {
            NodeChecks.ledgerTransport("n-1", LedgerPublishing(), null)
        }.hasMessageContaining(
            "Node n-1 publishes its failure ledger to ops"
        ).isInstanceOfSatisfying(WowConfigurationException::class.java) {
            it.key.assert().isEqualTo(NodeChecks.TRANSPORT)
        }
        assertDoesNotThrow { NodeChecks.ledgerTransport("n-1", null, null) }
    }

    @Test
    fun `the topic router should take served types and need a producer`() {
        val registry = ModelRegistry(listOf(accountModel("bank")))
        val served = registry.models.single().type
        assertThrownBy<WowConfigurationException> {
            NodeChecks.topicRouted("n-1", setOf(AggregateType("bank", "loan")), registry, hasProducer = true)
        }.hasMessageStartingWith(
            "The topic router is configured for [bank.loan], which node n-1 does not serve; it serves [$served]."
        ).isInstanceOfSatisfying(WowConfigurationException::class.java) {
            it.key.assert().isEqualTo("wow.aggregates.[bank.loan].routing")
        }
        assertThrownBy<WowConfigurationException> {
            NodeChecks.topicRouted("n-1", setOf(served), registry, hasProducer = false)
        }.hasMessageContaining("node n-1 has no command transport")
        assertDoesNotThrow { NodeChecks.topicRouted("n-1", emptySet(), registry, hasProducer = false) }
    }

    private fun backendsWith(timers: TimerStore? = null): ContextBackends = ContextBackends.of(
        InMemoryEventLog(2),
        InMemoryCheckpointStore(),
        InMemoryLeaseStore(),
        InMemoryFailureLedger(),
        null,
        null,
        timers,
    )

    @Test
    fun `a node should refuse a context whose aggregate schedules commands without a timer store`() {
        val bankManifest = accountsManifest("bank")
        val schedulingManifest = bankManifest.copyWith(
            contexts = bankManifest.contexts.map { ctx ->
                ctx.copyWith(
                    aggregates = ctx.aggregates.map { agg ->
                        agg.copyWith(schedules = listOf("bank.account.Deposit"))
                    },
                )
            },
        )
        // Starting a node whose context's model schedules commands with timers = null refuses before serving.
        val missing = assertThrows<WowConfigurationException> {
            ServiceNode(
                "bank-service",
                "n-1",
                "n-1.internal:9090",
                listOf(accountModel("bank")),
                schedulingManifest,
                BackendFactory { backendsWith(timers = null) },
                LoopbackClusterChannel(),
            )
        }
        missing.key.assert().isEqualTo(NodeChecks.TIMERS)
        missing.reason.assert().contains("n-1", "bank", "bank.account schedules bank.account.Deposit")
        missing.fix.assert().isEqualTo(NodeChecks.TIMERS_FIX)

        // With a timer store, the same node builds cleanly.
        assertDoesNotThrow {
            ServiceNode(
                "bank-service",
                "n-1",
                "n-1.internal:9090",
                listOf(accountModel("bank")),
                schedulingManifest,
                BackendFactory { backendsWith(timers = InMemoryTimerStore()) },
                LoopbackClusterChannel(),
            )
        }
    }

    @Test
    fun `a node should refuse a hosted target context of a saga schedule without a timer store`() {
        val sagaManifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    "orders",
                    aggregates = listOf(
                        AggregateManifest("order", state = StateManifest(Manifest.schemaRef("orders.OrderState"))),
                    ),
                    subscriptions = listOf(
                        SubscriptionManifest(
                            name = "OrderSaga.onPlaced",
                            kind = SubscriptionKind.SAGA,
                            source = SubscriptionSource("orders", listOf("order")),
                            function = FunctionManifest(FunctionKind.SAGA, "orders", "OrderSaga", "onPlaced"),
                            schedules = listOf(Manifest.schemaRef("bank.Deposit")),
                        ),
                    ),
                ),
                ContextManifest(
                    "bank",
                    aggregates = listOf(
                        AggregateManifest(
                            "account",
                            state = StateManifest(Manifest.schemaRef("bank.AccountState")),
                            commands = listOf(CommandManifest("Deposit", schema = Manifest.schemaRef("bank.Deposit"))),
                        ),
                    ),
                ),
            ),
        )
        val contracts = ContractDirectory(sagaManifest)
        assertThrownBy<WowConfigurationException> {
            NodeChecks.timers(
                "n-1",
                contracts,
                sagaManifest,
                mapOf("orders" to backendsWith(InMemoryTimerStore()), "bank" to backendsWith(null)),
                emptyMap(),
            )
        }.hasMessageContaining("context bank", "orders.OrderSaga.onPlaced schedules")
        // Target context `bank` is not hosted on this node: `orders` does not need a timer store for it.
        assertDoesNotThrow {
            NodeChecks.timers("n-1", contracts, sagaManifest, mapOf("orders" to backendsWith(null)), emptyMap())
        }
    }

    @Test
    fun `a saga scheduling an external command absent from contracts should not blame its own context`() {
        val externalOnly = Manifest(
            contexts = listOf(
                ContextManifest(
                    "orders",
                    aggregates = listOf(
                        AggregateManifest("order", state = StateManifest(Manifest.schemaRef("orders.OrderState"))),
                    ),
                    subscriptions = listOf(
                        SubscriptionManifest(
                            name = "OrderSaga.onPlaced",
                            kind = SubscriptionKind.SAGA,
                            source = SubscriptionSource("orders", listOf("order")),
                            function = FunctionManifest(FunctionKind.SAGA, "orders", "OrderSaga", "onPlaced"),
                            schedules = listOf(
                                Manifest.schemaRef("com.example.shipping.CreateShipment"),
                                "shipping.shipment.Create",
                            ),
                        ),
                    ),
                ),
            ),
        )
        assertDoesNotThrow {
            NodeChecks.timers(
                "n-1",
                ContractDirectory(externalOnly),
                externalOnly,
                mapOf("orders" to backendsWith(null)),
                emptyMap(),
            )
        }
    }

    @Test
    fun `a node should refuse a context declaring scheduled jobs without a timer store`() {
        val bankManifest = accountsManifest("bank")
        val jobManifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    "bank",
                    subscriptions = listOf(
                        SubscriptionManifest(
                            name = "Sweep.onTick",
                            kind = SubscriptionKind.SAGA,
                            source = SubscriptionSource("bank", listOf("schedule")),
                            function = FunctionManifest(FunctionKind.SAGA, "bank", "Sweep", "onTick"),
                            job = JobManifest("sweep", "0 0 * * * ?"),
                        ),
                    ),
                ),
            ),
        )
        val sweepJob = ScheduleJob("sweep", ScheduleRule.Cron("0 0 * * * ?"))
        assertThrownBy<WowConfigurationException> {
            NodeChecks.timers(
                "n-1",
                ContractDirectory(jobManifest),
                jobManifest,
                mapOf("bank" to backendsWith(null)),
                mapOf("bank" to listOf(sweepJob)),
            )
        }.hasMessageContaining("bank.Sweep.onTick declares job sweep")
        assertThrownBy<WowConfigurationException> {
            NodeChecks.timers(
                "n-1",
                ContractDirectory(bankManifest),
                bankManifest,
                mapOf("bank" to backendsWith(null)),
                mapOf("bank" to listOf(sweepJob)),
            )
        }.hasMessageContaining("job sweep")
    }
}
