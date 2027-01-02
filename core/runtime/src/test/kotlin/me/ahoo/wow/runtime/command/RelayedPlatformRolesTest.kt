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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.PlatformRoles
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.admission.CommandAction
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.cluster.CallerWire
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.AdmissionPlugins
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.ServiceNodeOptions
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.tenant.TenantPolicy
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * #7786: a caller's request a sales node relays to the stock's command topic is held to the stock service's own
 * platform roles at its intake, as the stock's port holds that caller: a caller of another tenant than the platform's
 * that holds one is refused with 403's code before the stock's authorizer is asked, whatever the sales service
 * declares. The stock's authorizer here grants a reservation by the role, as an application's own may: without the
 * rule, the role a tenant's administrator gave its own caller would reserve.
 */
class RelayedPlatformRolesTest {
    private val topics = InMemoryTopics(PARTITIONS).also { it.create(COMMANDS, PARTITIONS) }
    private val channel = LoopbackClusterChannel()
    private val nodes = CopyOnWriteArrayList<ServiceNode>()
    private val stock = StockItems().apply { broken = false }

    private val signals = SignalSender { origin: Origin, signal: WaitSignal, _ ->
        nodes.firstOrNull { it.node == origin.node }?.waits?.signal(signal)
    }

    @AfterEach
    fun stop(): Unit = runBlocking {
        nodes.forEach { it.stop() }
    }

    /** What the stock's authorizer was asked: the caller and whether it was vouched for. */
    private val asked = CopyOnWriteArrayList<Pair<Caller, CommandAction>>()

    /** The stock's authorizer: it allows a caller that holds [STOCK_ADMIN] or [CLERK], and records what it is asked. */
    private val byRole = CommandAuthorizer { caller, action ->
        asked += caller to action
        if (caller.hasRole(STOCK_ADMIN) == true || caller.hasRole(CLERK) == true) Authorization.Allowed else DENIAL
    }

    private suspend fun stockNode(
        platformRoles: PlatformRoles,
        options: (ServiceNodeOptions) -> ServiceNodeOptions = { it },
    ): ServiceNode = ServiceNode(
        STOCK_SERVICE,
        "stock-1",
        "stock-1.internal:9090",
        listOf(stock.model),
        stockManifest(),
        InMemoryBackends(PARTITIONS),
        channel,
        remoteSignals = signals,
        options = options(fastNodeOptions()),
        admission = AdmissionPlugins(authorizer = byRole, platformRoles = platformRoles),
        topics = SourceTopics(topics, PREFIX, topics, intake = true),
    ).also { started(it) }

    private suspend fun salesNode(platformRoles: PlatformRoles = PlatformRoles.NONE): ServiceNode = ServiceNode(
        SALES_SERVICE,
        "sales-1",
        "sales-1.internal:9090",
        listOf(orderModel()),
        salesManifest(),
        InMemoryBackends(PARTITIONS),
        channel,
        remoteSignals = signals,
        options = fastNodeOptions(),
        admission = AdmissionPlugins(platformRoles = platformRoles),
        contracts = ContractDirectory(salesManifest(), listOf(peer(stockManifest()))),
        topics = SourceTopics(topics, PREFIX, topics),
    ).also { started(it) }

    private suspend fun started(node: ServiceNode) {
        nodes += node
        channel.bind(node.address, node.forwardHandler)
        node.start()
    }

    /** [caller]'s reservation of item `i`, waiting for its commit, as the in-process client sends it. */
    private fun reserve(caller: Caller) = ServerCommandRequest.of(
        Reserve(1),
        ITEM.ref(caller.tenantId, "i"),
        caller = caller,
        wait = WaitPlan.COMMITTED.within(10.seconds),
    )

    private fun CommandResult.assertSucceeded() {
        status.assert().describedAs(toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    /**
     * The issue's case: the stock service declares [STOCK_ADMIN] a platform role and the sales service does not, so a
     * caller of tenant `t` that holds it reaches the stock's topic. The stock's intake refuses it with the code and
     * words its port answers, before its authorizer, which would grant it, is asked; nothing is decided.
     */
    @Test
    fun `a relayed caller of another tenant holding the serving service's platform role is refused`(): Unit =
        runBlocking {
            stockNode(PlatformRoles.of(STOCK_ADMIN))
            val sales = salesNode()
            val refused = sales.gateway.execute(reserve(chief))
            refused.status.assert().describedAs(refused.toString()).isEqualTo(CommandResult.Status.REJECTED)
            refused.error!!.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            refused.error!!.message.assert().isEqualTo(
                "The caller of tenant t holds stock.admin, a platform role, which counts only for a caller of tenant " +
                    "(platform).",
            )
            topics.messages(COMMANDS).assert().hasSize(1)
            asked.assert().isEmpty()
            stock.decided.assert().isEmpty()
        }

    /**
     * The serving service's platform roles decide, not the relaying one's: the platform tenant's caller holding
     * [STOCK_ADMIN] reserves, its authorizer told the caller is vouched for; a role only the sales service declares is
     * a tenant's own at the stock, which its authorizer decides by.
     */
    @Test
    fun `the platform tenant's caller, and a role only the relaying service declares, are the serving one's to decide`():
        Unit = runBlocking {
        stockNode(PlatformRoles.of(STOCK_ADMIN))
        val sales = salesNode(PlatformRoles.of(CLERK))
        val operator = Caller.of(Caller.PLATFORM_TENANT, Scope("ops"), "ops", roles = listOf(STOCK_ADMIN))
        sales.gateway.execute(reserve(operator)).assertSucceeded()
        val clerk = Caller.of(TENANT, Scope("clerk"), "clerk", roles = listOf(CLERK))
        sales.gateway.execute(reserve(clerk)).assertSucceeded()
        asked.map { (caller, action) -> caller.subject to action.vouched }.assert()
            .containsExactly("ops" to true, "clerk" to true)
        stock.reservations.map { it.caller?.subject }.assert().containsExactly("ops", "clerk")
    }

    /**
     * The service's own command on a type it routes through its own topic is not held to its platform roles at its
     * intake: no relaying node marked it, so it is decided at the intake as its gateway decided it, as its authorizer is
     * not asked there either (#7739). Its gateway took the caller from the service's own code here; at its port its
     * edge refuses that caller first.
     */
    @Test
    fun `the service's own topic-routed command is not held to its platform roles at its intake`(): Unit = runBlocking {
        val node = stockNode(PlatformRoles.of(STOCK_ADMIN)) { it.copyWith(topicRouted = setOf(ITEM)) }
        node.gateway.execute(reserve(chief)).assertSucceeded()
        topics.messages(COMMANDS).assert().hasSize(1)
        asked.map { (caller, action) -> caller.subject to action.vouched }.assert().containsExactly("chief" to false)
    }

    /** A relayed record of the stock's `Reserve` to `i` of [tenant], carrying [caller], [relayed] as marked. */
    private fun wire(caller: Caller, relayed: Boolean = true, tenant: String = caller.tenantId) = CommandWire.of(
        "stock.item.Reserve",
        "c-1",
        "r-1",
        ITEM.ref(tenant, "i"),
        WowJson.mapper.valueToTree(Reserve(1)),
        caller = CallerWire.of(caller),
        relayed = relayed,
    )

    private val reserveType = stock.model.commandType(Reserve::class.java)

    /**
     * The intake asks the port's refusals of a marked record's caller in the port's order, before admission: a subject
     * the framework reserves first, then a platform role, then what admission refuses (a ref naming another tenant than
     * the type's fixed one, `wow.command.malformed`). A record no relaying node marked is admitted as before.
     */
    @Test
    fun `the intake refuses a marked record's caller in the port's order, and holds no unmarked record to the roles`():
        Unit = runBlocking {
        val admission = admissionOf(
            tenants = TenantPolicy.fixed(mapOf(ITEM to "warehouse")),
            authorizer = byRole,
            platformRoles = PlatformRoles.of(STOCK_ADMIN),
        )
        suspend fun refusalOf(wire: CommandWire) = admission.callerRefusalOf(stock.model, reserveType, wire)
        val roleRefusal = "The caller of tenant t holds stock.admin, a platform role, which counts only for a caller " +
            "of tenant (platform)."
        // Admission alone would answer wow.command.malformed: the ref names t, the type is fixed to warehouse.
        refusalOf(wire(chief))!!.let { it.code to it.message }.assert()
            .isEqualTo(FrameworkCodes.AUTH_FORBIDDEN to roleRefusal)
        val impostor = Caller.of(TENANT, subject = "system:chief", roles = listOf(STOCK_ADMIN))
        refusalOf(wire(impostor))!!.message.assert().isEqualTo(Caller.reservedSubjectRefusal(impostor))
        refusalOf(wire(chief, relayed = false))!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        refusalOf(wire(chief, relayed = false, tenant = "warehouse")).assert().isNull()
        val operator = Caller.of(Caller.PLATFORM_TENANT, subject = "ops", roles = listOf(STOCK_ADMIN))
        refusalOf(wire(operator, tenant = "warehouse")).assert().isNull()
        asked.map { it.first.subject }.assert().containsExactly("ops")
    }

    private companion object {
        const val PARTITIONS = 4
        const val COMMANDS = PREFIX + "wow.stock.commands"

        /** The stock service's platform role. */
        const val STOCK_ADMIN = "stock.admin"

        /** A role of a tenant's clerk, which the stock service does not declare. */
        const val CLERK = "stock.clerk"

        /** A caller of tenant [TENANT] its tenant's administrator gave [STOCK_ADMIN]. */
        val chief: Caller = Caller.of(TENANT, Scope("chief"), "chief", roles = listOf(STOCK_ADMIN))

        val DENIAL: Authorization.Denied = Authorization.Denied.of("Only an administrator or a clerk reserves.")
    }
}
