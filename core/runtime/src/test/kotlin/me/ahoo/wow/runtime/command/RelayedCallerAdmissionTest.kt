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
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.AdmissionPlugins
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.spi.tenant.TenantPolicy
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * #7676, #7740: a caller's request a sales node relays to the stock's command topic is refused at the relaying node
 * only for what no policy changes (a subject the framework reserves), and admitted by the stock service alone at its
 * intake by its own tenant policy and reserved targets. A refusal at the relaying node is answered at once, whatever
 * the plan; one at the serving node comes back through the command's wait, and a plan that ends at ACCEPTED does not
 * see it. Beside these, the relaying node's own refusal of a peer's internal command and the mark it writes on a
 * caller's request. [PeerCommandsTest] holds the relay itself.
 */
class RelayedCallerAdmissionTest {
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

    private suspend fun stockNode(tenants: TenantPolicy = TenantPolicy.CALLERS): ServiceNode = ServiceNode(
        STOCK_SERVICE,
        "stock-1",
        "stock-1.internal:9090",
        listOf(stock.model),
        stockManifest(),
        InMemoryBackends(PARTITIONS),
        channel,
        remoteSignals = signals,
        options = fastNodeOptions(),
        admission = AdmissionPlugins(tenants = tenants),
        topics = SourceTopics(topics, PREFIX, topics, intake = true),
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
        it.start()
    }

    private suspend fun salesNode(
        tenants: TenantPolicy = TenantPolicy.CALLERS,
        stockContract: Manifest = stockManifest(),
    ): ServiceNode = ServiceNode(
        SALES_SERVICE,
        "sales-1",
        "sales-1.internal:9090",
        listOf(orderModel()),
        salesManifest(),
        InMemoryBackends(PARTITIONS),
        channel,
        remoteSignals = signals,
        options = fastNodeOptions(),
        admission = AdmissionPlugins(tenants = tenants),
        contracts = ContractDirectory(salesManifest(), listOf(peer(stockContract))),
        topics = SourceTopics(topics, PREFIX, topics),
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
        it.start()
    }

    private val clerk = Caller(TENANT, Scope("clerk"), subject = "clerk")

    private val team = TargetScope(TENANT, Scope("(team)"))

    /**
     * [caller]'s reservation of item `i`, acting in [target] when given, waiting for [wait]: as the in-process client
     * sends it, naming no [tenant] unless another than the caller's.
     */
    private fun reserve(
        caller: Caller = clerk,
        target: TargetScope? = null,
        tenant: String? = null,
        wait: WaitPlan? = WaitPlan.ACCEPTED,
    ) = ServerCommandRequest.of(
        Reserve(1),
        ITEM.ref(tenant ?: TENANT, "i"),
        tenantId = tenant,
        caller = caller,
        targetScope = target,
        wait = wait,
    )

    private fun CommandResult.assertRefused(code: String, message: String) {
        status.assert().describedAs(toString()).isEqualTo(CommandResult.Status.REJECTED)
        error!!.code.assert().isEqualTo(code)
        error!!.message.assert().isEqualTo(message)
    }

    /**
     * Only what no policy changes (a subject the framework reserves) is refused at the relaying node before anything is
     * written, at once, even to a plan that ends at ACCEPTED (#7740).
     */
    @Test
    fun `a relaying node should refuse a reserved subject before anything is written, at once`(): Unit = runBlocking {
        stockNode()
        val sales = salesNode()
        sales.gateway.execute(reserve(Caller(TENANT, Scope("clerk"), subject = "system:clerk"))).assertRefused(
            FrameworkCodes.AUTH_FORBIDDEN,
            "The caller's subject system:clerk starts with system:, which the framework reserves for its own (a " +
                "service identity, or a component of its own): a caller of a request may not take it.",
        )
        topics.messages(COMMANDS).assert().isEmpty()
    }

    /**
     * Policy-dependent caller admission (cross-scope reach, a ref naming another tenant, and the platform backstop) is
     * decided by the serving node alone (#7740): answered through the wait, silent at ACCEPTED with an intake WARN.
     */
    @Test
    fun `a target the caller may not name should be refused at the serving node, silently at ACCEPTED`(): Unit =
        runBlocking {
            stockNode()
            val sales = salesNode()
            sales.assertRefusedOnlyThere(
                { wait -> reserve(target = TargetScope(TENANT, Scope("x")), wait = wait) },
                ITEM.ref(TENANT, "i"),
                FrameworkCodes.AUTH_FORBIDDEN,
                "The caller may not act in another scope.",
            )
        }

    @Test
    fun `a ref naming another tenant should be refused at the serving node, silently at ACCEPTED`(): Unit =
        runBlocking {
            stockNode()
            val sales = salesNode()
            sales.assertRefusedOnlyThere(
                { wait -> reserve(tenant = "other", wait = wait) },
                ITEM.ref("other", "i"),
                FrameworkCodes.COMMAND_MALFORMED,
                "The command's ref names tenant other, but it is sent in tenant $TENANT: a ref's tenant is the " +
                    "caller's, a cross-scope target's or the one fixed for its type.",
            )
        }

    @Test
    fun `the platform backstop should be refused at the serving node, silently at ACCEPTED`(): Unit =
        runBlocking {
            stockNode()
            val sales = salesNode()
            val crossScope = clerk.copyWith(crossScope = true)
            sales.assertRefusedOnlyThere(
                { wait -> reserve(crossScope, TargetScope(Caller.PLATFORM_TENANT, Scope.NONE), wait = wait) },
                ITEM.ref(Caller.PLATFORM_TENANT, "i"),
                FrameworkCodes.AUTH_FORBIDDEN,
                backstop(TENANT),
            )
        }

    /**
     * #7740: a target only the serving service reserves is admitted to a caller without cross-scope reach when relayed
     * through a node that does not reserve it, matching the serving service's own port.
     */
    @Test
    fun `a target only the serving node reserves should be admitted when relayed for a caller without reach`(): Unit =
        runBlocking {
            stockNode(tenants = TenantPolicy.CALLERS.withReserved(listOf(team)))
            val sales = salesNode()
            val relayed = sales.gateway.execute(reserve(target = team, wait = WaitPlan.COMMITTED.within(10.seconds)))
            relayed.status.assert().describedAs(relayed.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            val reservation = stock.reservations.single()
            reservation.ref.assert().isEqualTo(ITEM.ref(TENANT, "i"))
            reservation.scope.assert().isEqualTo(Scope("(team)"))
            reservation.operator!!.actedElsewhere.assert().isTrue()
            reservation.caller.assert().isEqualTo(Caller(TENANT, Scope("(team)"), subject = "clerk"))
        }

    /**
     * A target only the relaying node reserves is refused by the serving node, which does not reserve it: with the
     * default wait, the caller is answered that refusal; with a plan that ends at ACCEPTED it is silent, the caller
     * SUCCEEDED, nothing runs, and the serving node logs a WARN line.
     */
    @Test
    fun `a target only the relaying node reserves should be refused at the serving node, silently at ACCEPTED`(): Unit =
        runBlocking {
            stockNode()
            val sales = salesNode(tenants = TenantPolicy.CALLERS.withReserved(listOf(team)))
            sales.assertRefusedOnlyThere(
                { wait -> reserve(target = team, wait = wait) },
                ITEM.ref(TENANT, "i"),
                FrameworkCodes.AUTH_FORBIDDEN,
                "The caller may not act in another scope.",
            )
        }

    /**
     * A tenant only the serving node fixes is decided there: through the wait, silent at ACCEPTED.
     */
    @Test
    fun `a target naming another tenant than the one the peer fixes stays refused there, silently at ACCEPTED`(): Unit =
        runBlocking {
            // The peer fixes its type's tenant; the relaying node, which does not know it, relays.
            stockNode(tenants = TenantPolicy { if (it == ITEM) TENANT else null })
            val sales = salesNode()
            sales.assertRefusedOnlyThere(
                { wait -> reserve(clerk.copyWith(crossScope = true), TargetScope("other", Scope.NONE), wait = wait) },
                ITEM.ref("other", "i"),
                FrameworkCodes.COMMAND_MALFORMED,
                "The tenant of stock.item is fixed to $TENANT; the request names other.",
            )
        }

    /**
     * The relaying node's own tenant policy does not apply to a peer's type (#7740): the serving node's policy alone
     * decides where the command lands, whether or not the relaying node fixes that type.
     */
    @Test
    fun `a peer's type should follow the serving node's tenant policy, never the relaying node's`(): Unit =
        runBlocking {
            stockNode(tenants = TenantPolicy.fixed(mapOf(ITEM to "other")))
            val sales = salesNode(tenants = TenantPolicy.fixed(mapOf(ITEM to FIXED)))
            val landed = sales.gateway.execute(reserve(wait = WaitPlan.COMMITTED.within(10.seconds)))
            landed.status.assert().describedAs(landed.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            stock.reservations.single().ref.assert().isEqualTo(ITEM.ref("other", "i"))
        }

    @Test
    fun `a peer's type fixed only at the relaying node should land in the caller's tenant at the serving node`(): Unit =
        runBlocking {
            stockNode()
            val sales = salesNode(tenants = TenantPolicy.fixed(mapOf(ITEM to Caller.PLATFORM_TENANT)))
            val landed = sales.gateway.execute(reserve(wait = WaitPlan.COMMITTED.within(10.seconds)))
            landed.status.assert().describedAs(landed.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            stock.reservations.single().ref.assert().isEqualTo(ITEM.ref(TENANT, "i"))
        }

    /**
     * A target of the caller's own tenant and scope that the serving node reserves stays one at the serving node even
     * when the relaying node reserves nothing (#7740): the command acts in its own scope, its operator not acting
     * elsewhere (#8167), and the caller recorded there. [PeerCommandsTest] holds the serving node that reserves none,
     * which drops it.
     */
    @Test
    fun `a reserved target of the caller's own tenant and scope should stay one where the serving node reserves it`(): Unit =
        runBlocking {
            stockNode(tenants = TenantPolicy.CALLERS.withReserved(listOf(team)))
            val sales = salesNode()
            val inTeam = Caller(TENANT, Scope("(team)"), subject = "clerk")
            val landed = sales.gateway.execute(reserve(inTeam, team, wait = WaitPlan.COMMITTED.within(10.seconds)))
            landed.status.assert().describedAs(landed.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            val reservation = stock.reservations.single()
            reservation.scope.assert().isEqualTo(Scope("(team)"))
            reservation.operator!!.actedElsewhere.assert().isFalse()
            reservation.caller.assert().isEqualTo(inTeam)
        }

    /**
     * [request], relayed to [ref], with the default wait is answered the serving node's refusal, [code] and [message];
     * with a plan that ends at ACCEPTED it SUCCEEDED, and the serving node refused it all the same, logging the refusal
     * as a WARN line, which only a refused command is: nothing ran.
     */
    private suspend fun ServiceNode.assertRefusedOnlyThere(
        request: (WaitPlan?) -> ServerCommandRequest,
        ref: AggregateRef,
        code: String,
        message: String,
    ) {
        gateway.execute(request(null)).assertRefused(code, message)
        LoggedEvents.of<CommandIntake>().use { logged ->
            val accepted = gateway.execute(request(WaitPlan.ACCEPTED))
            accepted.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            val line = "Command ${accepted.commandId} (stock.item.Reserve) on $ref is refused: $code."
            eventually { line in logged.messages }
            logged.messages.joinToString("\n").assert().doesNotContain(message)
        }
        topics.messages(COMMANDS).assert().hasSize(2)
        stock.decided.assert().isEmpty()
    }

    /**
     * #7676: a peer's internal command, as its contract marks it, is none of its commands to a caller's request: the
     * relaying node refuses it as one the peer does not have, `wow.command.unhandled`, and writes nothing. The service as
     * itself relays it.
     */
    @Test
    fun `a caller's request for a peer's internal command should be refused before anything is written`(): Unit =
        runBlocking {
            val contract = stockManifest().copyWith(
                contexts = stockManifest().contexts.map { context ->
                    context.copyWith(
                        aggregates = context.aggregates.map { aggregate ->
                            aggregate.copyWith(
                                commands = aggregate.commands.map {
                                    if (it.name == "Restock") it.copyWith(internal = true) else it
                                },
                            )
                        },
                    )
                },
            )
            val sales = salesNode(stockContract = contract)
            fun restock(caller: Caller) = ServerCommandRequest.of(
                Restock("i-1", 1),
                ITEM.ref(TENANT, "i-1"),
                caller = caller,
                wait = WaitPlan.ACCEPTED,
            )
            sales.gateway.execute(restock(clerk))
                .assertRefused(FrameworkCodes.COMMAND_UNHANDLED, "$ITEM has no command $ITEM.Restock.")
            topics.messages(COMMANDS).assert().isEmpty()
            val own = sales.gateway.execute(restock(Caller.ofService(SALES_SERVICE, TENANT)))
            own.status.assert().describedAs(own.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            // The service's own relay is no caller's request: its record carries no mark the peer's intake refuses by.
            val owned = CommandMessages.commandOf(EnvelopeCodec.decode(topics.messages(COMMANDS).single().value))
            owned.relayed.assert().isFalse()
        }

    /**
     * #7676: a request by a former name of a peer's internal command is answered as one by a name the contract does
     * not list, in every member: its function is the one the request names, not the command's current name.
     */
    @Test
    fun `a caller's request for a peer's internal command by a former name should be answered as an unknown command`(): Unit =
        runBlocking {
            val contract = stockManifest().copyWith(
                contexts = stockManifest().contexts.map { context ->
                    context.copyWith(
                        aggregates = context.aggregates.map { aggregate ->
                            aggregate.copyWith(
                                commands = aggregate.commands.map {
                                    if (it.name != "Restock") {
                                        it
                                    } else {
                                        it.copyWith(internal = true, aliases = listOf("Refill"))
                                    }
                                },
                            )
                        },
                    )
                },
            )
            val sales = salesNode(stockContract = contract)
            suspend fun named(command: String) = sales.gateway.execute(
                ServerCommandRequest.of(
                    STOCK,
                    "item",
                    command,
                    CommandBody.of("""{"item":"i-1","quantity":1}"""),
                    caller = clerk,
                    wait = WaitPlan.ACCEPTED,
                ),
            )
            val former = named("Refill")
            val unknown = named("Nothing")
            former.assertRefused(FrameworkCodes.COMMAND_UNHANDLED, "$ITEM has no command Refill.")
            unknown.assertRefused(FrameworkCodes.COMMAND_UNHANDLED, "$ITEM has no command Nothing.")
            former.function.assert()
                .isEqualTo(unknown.function.let { FunctionInfo(it.kind, it.context, it.processor, "Refill") })
            former.ref.assert().isEqualTo(unknown.ref)
            topics.messages(COMMANDS).assert().isEmpty()
        }

    /** #7676: what a relaying node relays for a caller's request carries the mark the peer's intake reads. */
    @Test
    fun `a caller's request should be relayed marked as one`(): Unit = runBlocking {
        stockNode()
        val sales = salesNode()
        sales.gateway.execute(reserve()).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        CommandMessages.commandOf(EnvelopeCodec.decode(topics.messages(COMMANDS).first().value)).relayed
            .assert().isTrue()
    }

    private companion object {
        const val PARTITIONS = 4
        const val COMMANDS = PREFIX + "wow.stock.commands"
        const val FIXED = "fixed"

        /** The platform backstop's refusal of a caller of [tenant]. */
        fun backstop(tenant: String) =
            "A caller of tenant $tenant may not send a command into tenant ${Caller.PLATFORM_TENANT}, which takes " +
                "commands only from callers of that tenant and from the service's own code."
    }
}
