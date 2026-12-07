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
 * #7676, both ends decide: a caller's request a sales node relays to the stock's command topic is admitted by the sales
 * node's own tenant policy and reserved targets before anything is written, as before #7676, and again by the stock
 * service's, which is the authority, at its intake. A refusal of the relaying node's is answered at once, whatever the
 * plan; one that lies only at the serving node comes back through the command's wait, and a plan that ends at ACCEPTED
 * does not see it. Beside these, the relaying node's own refusal of a peer's internal command and the mark it writes on
 * a caller's request. [PeerCommandsTest] holds the relay itself.
 */
class RelayedCallerAdmissionTest {
    private val topics = InMemoryTopics(2).also { it.create(COMMANDS, PARTITIONS) }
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
     * What the relaying node's own policy refuses is refused there before anything is written, with the code and words
     * it gave before #7676, and answered at once, even to a plan that ends at ACCEPTED: the caller's reach across
     * scopes, a ref naming another tenant, the platform backstop, a target naming another tenant than the one this node
     * fixes for the type, and a subject the framework reserves.
     */
    @Test
    fun `a relaying node should refuse by its own policy before anything is written, at once`(): Unit = runBlocking {
        stockNode()
        val sales = salesNode()
        val crossScope = clerk.copyWith(crossScope = true)
        sales.gateway.execute(reserve(target = TargetScope(TENANT, Scope("x"))))
            .assertRefused(FrameworkCodes.AUTH_FORBIDDEN, "The caller may not act in another scope.")
        sales.gateway.execute(reserve(tenant = "other")).assertRefused(
            FrameworkCodes.COMMAND_MALFORMED,
            "The command's ref names tenant other, but it is sent in tenant $TENANT: a ref's tenant is the caller's, a " +
                "cross-scope target's or the one fixed for its type.",
        )
        sales.gateway.execute(
            reserve(crossScope, TargetScope(Caller.PLATFORM_TENANT, Scope.NONE)),
        ).assertRefused(FrameworkCodes.AUTH_FORBIDDEN, backstop(TENANT))
        sales.gateway.execute(reserve(Caller(TENANT, Scope("clerk"), subject = "system:clerk"))).assertRefused(
            FrameworkCodes.AUTH_FORBIDDEN,
            "The caller's subject system:clerk starts with system:, which the framework reserves for its own (a " +
                "service identity, or a component of its own): a caller of a request may not take it.",
        )
        topics.messages(COMMANDS).assert().isEmpty()
    }

    /** A type this relaying node fixes to a tenant is decided by that, before anything is written, as before #7676. */
    @Test
    fun `a relaying node should refuse a target naming another tenant than the one its own policy fixes`(): Unit =
        runBlocking {
            stockNode()
            val sales = salesNode(tenants = TenantPolicy.fixed(mapOf(ITEM to TENANT)))
            sales.gateway.execute(reserve(clerk.copyWith(crossScope = true), TargetScope("other", Scope.NONE)))
                .assertRefused(
                    FrameworkCodes.COMMAND_MALFORMED,
                    "The tenant of stock.item is fixed to $TENANT; the request names other.",
                )
            topics.messages(COMMANDS).assert().isEmpty()
        }

    /** The backstop of #7346 holds at the relaying node for a type its own policy fixes to the platform tenant. */
    @Test
    fun `a relaying node should refuse a caller of another tenant a type its own policy fixes to the platform`(): Unit =
        runBlocking {
            stockNode()
            val sales = salesNode(tenants = TenantPolicy.fixed(mapOf(ITEM to Caller.PLATFORM_TENANT)))
            sales.gateway.execute(reserve()).assertRefused(FrameworkCodes.AUTH_FORBIDDEN, backstop(TENANT))
            topics.messages(COMMANDS).assert().isEmpty()
        }

    /**
     * What #7676 leaves until no node of an earlier release is supported (#7740): a target only the serving service
     * reserves is refused at the relaying node to a caller without reach, though the serving service's own port
     * admits it.
     */
    @Test
    fun `a target only the serving node reserves should be refused at the relaying node to a caller without reach`(): Unit =
        runBlocking {
            val stockNode = stockNode(tenants = TenantPolicy.CALLERS.withReserved(listOf(team)))
            val sales = salesNode()
            sales.gateway.execute(reserve(target = team))
                .assertRefused(FrameworkCodes.AUTH_FORBIDDEN, "The caller may not act in another scope.")
            topics.messages(COMMANDS).assert().isEmpty()
            // The stock service's own port admits it.
            val own = stockNode.gateway.execute(reserve(target = team, wait = WaitPlan.COMMITTED.within(10.seconds)))
            own.status.assert().describedAs(own.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
        }

    /**
     * A target only the relaying node reserves passes there and is refused by the serving node, which does not
     * reserve it: with the default wait, the caller is answered that refusal; with a plan that ends at ACCEPTED it is
     * silent, the caller SUCCEEDED, nothing runs, and the serving node logs a WARN line.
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
     * A tenant only the serving node fixes stays decided there, as the release before decided it (`refOf`, with the
     * same code and words): through the wait, silent at ACCEPTED.
     */
    @Test
    fun `a target naming another tenant than the one the peer fixes stays refused there, as before #7676, silently at ACCEPTED`(): Unit =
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
     * A relaying node whose own policy fixes the peer's type (a host of its own: a Spring host fixes only the types it
     * serves) writes the ref in that tenant, its own admission's, and the serving node decides it by its own: where it
     * fixes the same tenant the command lands there; where it fixes another, or none, the ref names a tenant it does
     * not send the command in, `wow.command.malformed`. The release before landed it in the relaying node's tenant
     * when the serving node fixed none.
     */
    @Test
    fun `a peer's type the relaying node fixes should land where the serving node fixes the same tenant`(): Unit =
        runBlocking {
            stockNode(tenants = TenantPolicy.fixed(mapOf(ITEM to FIXED)))
            val sales = salesNode(tenants = TenantPolicy.fixed(mapOf(ITEM to FIXED)))
            val landed = sales.gateway.execute(reserve(wait = WaitPlan.COMMITTED.within(10.seconds)))
            landed.status.assert().describedAs(landed.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            stock.reservations.single().ref.assert().isEqualTo(ITEM.ref(FIXED, "i"))
        }

    @Test
    fun `a peer's type the relaying node fixes otherwise than the serving node should be refused there`(): Unit =
        runBlocking {
            stockNode(tenants = TenantPolicy.fixed(mapOf(ITEM to "other")))
            val sales = salesNode(tenants = TenantPolicy.fixed(mapOf(ITEM to FIXED)))
            sales.gateway.execute(reserve(wait = WaitPlan.COMMITTED.within(10.seconds))).assertRefused(
                FrameworkCodes.COMMAND_MALFORMED,
                "The command's ref names tenant $FIXED, but it is sent in tenant other: a ref's tenant is the " +
                    "caller's, a cross-scope target's or the one fixed for its type.",
            )
            stock.decided.assert().isEmpty()
        }

    @Test
    fun `a peer's type the relaying node fixes and the serving node does not should be refused there`(): Unit =
        runBlocking {
            stockNode()
            val sales = salesNode(tenants = TenantPolicy.fixed(mapOf(ITEM to FIXED)))
            sales.gateway.execute(reserve(wait = WaitPlan.COMMITTED.within(10.seconds))).assertRefused(
                FrameworkCodes.COMMAND_MALFORMED,
                "The command's ref names tenant $FIXED, but it is sent in tenant $TENANT: a ref's tenant is the " +
                    "caller's, a cross-scope target's or the one fixed for its type.",
            )
            stock.decided.assert().isEmpty()
        }

    /**
     * A target of the caller's own tenant and scope that both nodes reserve stays one at the serving node: the command
     * acts in its own scope, its operator not acting elsewhere (#8167), and the caller recorded there. [PeerCommandsTest]
     * holds the serving node that reserves none, which drops it.
     */
    @Test
    fun `a reserved target of the caller's own tenant and scope should stay one where the serving node reserves it`(): Unit =
        runBlocking {
            stockNode(tenants = TenantPolicy.CALLERS.withReserved(listOf(team)))
            val sales = salesNode(tenants = TenantPolicy.CALLERS.withReserved(listOf(team)))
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
            val line = "Command ${accepted.commandId} (stock.item.Reserve) on $ref is refused: $code $message"
            eventually { line in logged.messages }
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
            former.function.assert().isEqualTo(unknown.function.copyWith(name = "Refill"))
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
