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

package me.ahoo.wow.spring.boot.query

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.TransferOwner
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.runtime.cluster.ClusterChannel
import me.ahoo.wow.runtime.manifest.ManifestLoader
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.Routing
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.ServiceNodeOptions
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spring.boot.Account
import me.ahoo.wow.spring.boot.AccountOpened
import me.ahoo.wow.spring.boot.BANK
import me.ahoo.wow.spring.boot.BankModels
import me.ahoo.wow.spring.boot.DecidedCommands
import me.ahoo.wow.spring.boot.Deposit
import me.ahoo.wow.spring.boot.Deposited
import me.ahoo.wow.spring.boot.OpenAccount
import me.ahoo.wow.spring.boot.store.memoryHostBackends
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.support.StaticListableBeanFactory

/**
 * Verifies [QueryAutoConfiguration.NodeQueries.wowAggregateLogPresence] probes each aggregate type independently:
 * committing to a sibling aggregate type in the same log group does not mark another type as having commits (#10344).
 */
class AggregateLogPresenceWiringTest {
    @Test
    fun `wowAggregateLogPresence should probe per aggregate type and ignore sibling types in the same log group`(): Unit =
        runBlocking {
            val node = twoTypeNode()
            val beanFactory = StaticListableBeanFactory(mapOf("wowServiceNode" to node))
            val presence = QueryAutoConfiguration.NodeQueries()
                .wowAggregateLogPresence(beanFactory.getBeanProvider(ServiceNode::class.java))
            val account = AggregateType("bank", "account")
            val coupon = AggregateType("bank", "coupon")

            val group = node.contexts.getValue("bank").logGroups.single { account in it.types }
            (coupon in group.types).assert().isTrue()

            presence.hasCommits(account).assert().isFalse()
            presence.hasCommits(coupon).assert().isFalse()
            presence.hasCommits(AggregateType("bank", "unknown")).assert().isFalse()
            presence.hasCommits(AggregateType("other", "missing")).assert().isFalse()

            // Commit ONLY to coupon in the shared log group: coupon is present, account MUST remain false.
            group.log.append(
                eventRecord(
                    type = coupon,
                    id = "cpn-1",
                    commandId = "cmd-c1",
                    commandType = "bank.coupon.IssueCoupon",
                    eventName = "coupon_issued",
                    body = """{"code":"SAVE10"}""",
                ),
            )
            presence.hasCommits(coupon).assert().isTrue()
            presence.hasCommits(account).assert().isFalse()

            // Once account itself commits, account becomes present too.
            group.log.append(
                eventRecord(
                    type = account,
                    id = "acc-1",
                    commandId = "cmd-1",
                    commandType = "bank.account.OpenAccount",
                    eventName = "account_opened",
                    body = """{"owner":"Alice"}""",
                ),
            )
            presence.hasCommits(account).assert().isTrue()
        }

    @Test
    fun `wowAggregateLogPresence handles missing ServiceNode and non-AccessWalks EventLog fallback`(): Unit =
        runBlocking {
            val account = AggregateType("bank", "account")
            val emptyFactory = StaticListableBeanFactory()
            val absentPresence = QueryAutoConfiguration.NodeQueries()
                .wowAggregateLogPresence(emptyFactory.getBeanProvider(ServiceNode::class.java))
            absentPresence.hasCommits(account).assert().isFalse()

            val backingLog = InMemoryEventLog(2)
            val plainLog: EventLog = object : EventLog by backingLog {
                override val accessWalks: AccessWalks? get() = null
            }
            val manifest = ManifestLoader(javaClass.classLoader, WowJson.mapper).load("bank-service")
            val node = ServiceNode(
                service = "bank-service",
                node = "node-1",
                address = "127.0.0.1:1",
                models = ServiceNode.models(Dependencies.of(DecidedCommands()), listOf(BankModels())),
                manifest = manifest,
                backends = {
                    ContextBackends.of(
                        plainLog,
                        InMemoryCheckpointStore(),
                        InMemoryLeaseStore(),
                        InMemoryFailureLedger(),
                        null,
                        null,
                        null,
                    )
                },
                channel = ClusterChannel { _, _ -> error("A single node forwards nothing.") },
                options = ServiceNodeOptions(routing = Routing.LOCAL),
            )
            val beanFactory = StaticListableBeanFactory(mapOf("wowServiceNode" to node))
            val presence = QueryAutoConfiguration.NodeQueries()
                .wowAggregateLogPresence(beanFactory.getBeanProvider(ServiceNode::class.java))
            presence.hasCommits(account).assert().isFalse()

            backingLog.append(
                eventRecord(
                    type = account,
                    id = "acc-plain-1",
                    commandId = "cmd-p1",
                    commandType = "bank.account.OpenAccount",
                    eventName = "account_opened",
                    body = """{"owner":"Bob"}""",
                ),
            )
            presence.hasCommits(account).assert().isTrue()
        }

    private fun twoTypeNode(): ServiceNode {
        val dependencies = Dependencies.of(DecidedCommands())
        val baseManifest = ManifestLoader(javaClass.classLoader, WowJson.mapper).load("bank-service")
        val bankContext = baseManifest.contexts.single { it.name == "bank" }
        val accountManifest = bankContext.aggregates.single { it.name == "account" }
        val couponManifest = AggregateManifest(
            name = "coupon",
            commands = accountManifest.commands,
            events = accountManifest.events,
            state = accountManifest.state,
        )
        val twoTypeManifest = Manifest(
            format = baseManifest.format,
            service = baseManifest.service,
            contexts = listOf(
                ContextManifest(
                    name = bankContext.name,
                    aggregates = listOf(accountManifest, couponManifest),
                ),
            ),
            errors = baseManifest.errors,
            defs = baseManifest.defs,
            requires = baseManifest.requires,
        )
        val twoTypeProvider = object : ModelProvider {
            override val context: String = BANK
            override val binding: Int = ModelProvider.BINDING
            override val fragment: String = BankModels().fragment
            override fun models(dependencies: Dependencies): List<AggregateModel<*>> =
                BankModels().models(dependencies) + aggregate<Account>(BANK, "coupon") {
                    initial { Account() }
                    lifecycle(TransferOwner::class.java)
                    decide<OpenAccount>(Creation.REQUIRED) { _, body -> Decision.events(AccountOpened(body.owner)) }
                    decide<Deposit> { _, body -> Decision.events(Deposited(body.amount)) }
                    evolve<AccountOpened> { owner = it.owner }
                    evolve<Deposited> { balance += it.amount }
                }
        }
        return ServiceNode(
            service = "bank-service",
            node = "node-1",
            address = "127.0.0.1:1",
            models = ServiceNode.models(dependencies, listOf(twoTypeProvider)),
            manifest = twoTypeManifest,
            backends = memoryHostBackends(2).factory,
            channel = ClusterChannel { _, _ -> error("A single node forwards nothing.") },
            options = ServiceNodeOptions(routing = Routing.LOCAL),
        )
    }

    private fun eventRecord(
        type: AggregateType,
        id: String,
        commandId: String,
        commandType: String,
        eventName: String,
        body: String,
    ): EventStreamRecord = EventStreamRecord.of(
        ref = type.ref("tenant-1", id),
        version = 1,
        commandId = commandId,
        requestId = "req-$commandId",
        commandType = commandType,
        commitTime = 1_760_000_000_000L,
        scope = Scope.NONE,
        events = listOf(EventRecord.of(eventName, 1, body)),
        appendId = "append-$commandId",
    )
}
