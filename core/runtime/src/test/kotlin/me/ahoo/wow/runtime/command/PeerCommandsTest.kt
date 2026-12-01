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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.lifecycle.TransferOwner
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.admission.AdmissionLimits
import me.ahoo.wow.runtime.admission.Authorization
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CommandAction
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.CommandValidator
import me.ahoo.wow.runtime.admission.PeerCommands
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.AdmissionPlugins
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.spi.snapshot.RebuildSnapshot
import me.ahoo.wow.spi.snapshot.SnapshotRebuilds
import me.ahoo.wow.spi.tenant.TenantPolicy
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds
/**
 * Commands of a peer context from code that is not a saga (decision D259, review M-1), between a sales service and a
 * stock service over [InMemoryTopics]: the sales node's gateway admits a stock reservation it does not serve, known from
 * the stock's contract, and sends it to the stock's command topic, the path a saga's command takes; the stock intake
 * executes it and signals the waiting sales node.
 */
@Suppress("LargeClass")
class PeerCommandsTest {
    private val topics = InMemoryTopics(2).also { it.create(COMMANDS, PARTITIONS) }
    private val channel = LoopbackClusterChannel()
    private val nodes = CopyOnWriteArrayList<ServiceNode>()
    private val stock = StockItems().apply { broken = false }
    private val actions = CopyOnWriteArrayList<CommandAction>()

    private val signals = SignalSender { origin: Origin, signal: WaitSignal, _ ->
        nodes.firstOrNull { it.node == origin.node }?.waits?.signal(signal)
    }

    @AfterEach
    fun stop(): Unit = runBlocking {
        nodes.forEach { it.stop() }
    }

    private fun stockNode(tenants: TenantPolicy = TenantPolicy.CALLERS): ServiceNode = ServiceNode(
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
    }

    private fun salesNode(
        transport: Boolean = true,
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
        admission = AdmissionPlugins(
            authorizer = CommandAuthorizer { caller, action ->
                actions += action
                if (caller.subject == "mallory") Authorization.Denied("No.") else Authorization.Allowed
            },
            validators = listOf(
                CommandValidator { command ->
                    val body = command.body
                    if ((body as? Reserve)?.quantity == 0) {
                        listOf(
                            Violation("quantity", "min", "At least 1.")
                        )
                    } else {
                        emptyList()
                    }
                },
            ),
            tenants = tenants,
        ),
        contracts = ContractDirectory(salesManifest(), listOf(peer(stockContract))),
        topics = if (transport) SourceTopics(topics, PREFIX, topics) else null,
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
    }

    private suspend fun started(): ServiceNode {
        stockNode().start()
        return salesNode().also { it.start() }
    }

    private val clerk = Caller(TENANT, Scope("clerk"), subject = "clerk")

    private fun reserve(
        quantity: Int,
        item: String? = "i-1",
        wait: WaitPlan? = WaitPlan.COMMITTED.within(10.seconds),
        caller: Caller = clerk,
    ) = ServerCommandRequest.of(
        Reserve(quantity),
        if (item == null) ITEM.unassigned(TENANT) else ITEM.ref(TENANT, item),
        caller = caller,
        wait = wait,
    )

    @Test
    fun `a peer's command should go through its command topic and answer at ACCEPTED once durable`(): Unit =
        runBlocking {
            val sales = started()
            val accepted = sales.gateway.execute(reserve(2, wait = WaitPlan.ACCEPTED))
            accepted.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            accepted.hop.assert().isEqualTo(Hop.accepted(STOCK))
            accepted.function.name.assert().isEqualTo("Reserve")
            val envelope = EnvelopeCodec.decode(topics.messages(COMMANDS).single().value)
            val wire = CommandMessages.commandOf(envelope)
            wire.type.assert().isEqualTo("stock.item.Reserve")
            wire.id.assert().isEqualTo(accepted.commandId)
            wire.ref.assert().isEqualTo(ITEM.ref(TENANT, "i-1"))
            wire.scope.assert().isEqualTo(Scope("clerk"))
            wire.operator!!.id.assert().isEqualTo("clerk")
            envelope.transport.assert().isNull()
            eventually { accepted.commandId in stock.decided }
            // Checked as a command of the node is: authorized as the contract's command type.
            actions.single().type.name.assert().isEqualTo("stock.item.Reserve")
        }

    @Test
    fun `a wait for the peer's COMMITTED should end with the result its intake signals`(): Unit = runBlocking {
        val sales = started()
        val results = sales.gateway.send(reserve(3)).toList()
        val committed = results.single()
        committed.hop.assert().isEqualTo(Hop.committed(STOCK))
        committed.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        committed.version.assert().isEqualTo(1)
        val wait = EnvelopeCodec.decode(topics.messages(COMMANDS).single().value).transport!!.wait!!
        wait.remaining.assert().containsExactly(Hop.committed(STOCK))
        wait.origin.node.assert().isEqualTo("sales-1")
        // A rejection is signalled as well, at once.
        val rejected = sales.gateway.execute(reserve(AVAILABLE + 1, item = "i-2"))
        rejected.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        rejected.error!!.code.assert().isEqualTo(INSUFFICIENT)
        // With no plan, the default: the peer's COMMITTED.
        val defaulted = sales.gateway.execute(reserve(1, item = "i-3", wait = null))
        defaulted.hop.assert().isEqualTo(Hop.committed(STOCK))
        defaulted.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        // A JSON body names the command, as an edge's request does: the same path.
        val json = ServerCommandRequest.of(
            STOCK,
            "item",
            "Reserve",
            CommandBody.of("""{"quantity":1}"""),
            caller = clerk,
            aggregateId = "i-4",
            wait = WaitPlan.COMMITTED,
        )
        sales.gateway.execute(json).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    @Test
    fun `a creation without an id should take the one the peer's intake gives it`(): Unit = runBlocking {
        val sales = started()
        val created = sales.gateway.execute(reserve(1, item = null))
        created.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        created.ref.isAssigned.assert().isTrue()
        val accepted = sales.gateway.execute(reserve(1, item = null, wait = WaitPlan.ACCEPTED))
        accepted.ref.isAssigned.assert().isFalse()
    }

    @Test
    fun `a peer's command whose body names its aggregate should go keyed by it, a ref beside it naming the same one`(): Unit =
        runBlocking {
            val sales = started()
            fun restock(body: String, item: String? = null) =
                ServerCommandRequest.of(
                    STOCK,
                    "item",
                    "Restock",
                    CommandBody.of(body),
                    caller = clerk,
                    aggregateId = item,
                    wait = WaitPlan.ACCEPTED,
                )
            val accepted = sales.gateway.execute(restock("""{"item":"i-7","quantity":2}"""))
            accepted.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            accepted.ref.assert().isEqualTo(ITEM.ref(TENANT, "i-7"))
            CommandMessages.commandOf(EnvelopeCodec.decode(topics.messages(COMMANDS).single().value)).ref.assert()
                .isEqualTo(ITEM.ref(TENANT, "i-7"))
            // Authorized as the aggregate the body names, read before the body is decoded for anything else.
            actions.single().ref.assert().isEqualTo(ITEM.ref(TENANT, "i-7"))
            sales.gateway.execute(restock("""{"item":"i-7","quantity":2}""", item = "i-7")).status.assert()
                .isEqualTo(CommandResult.Status.SUCCEEDED)
            mapOf(
                restock("""{"item":"i-7","quantity":2}""", item = "i-8") to
                    "The request names the aggregate i-8, but the body of stock.item.Restock names i-7.",
                restock("""{"item":" ","quantity":2}""") to "The body of stock.item.Restock names a blank aggregate id.",
                restock("""{"quantity":2}""") to "The body is not a stock.item.Restock.",
                restock("""{"item":"i-\u0000","quantity":2}""") to
                    "The body writes \\u0000 in a string, which no store keeps.",
            ).forEach { (request, message) ->
                val refused = sales.gateway.execute(request)
                refused.status.assert().isEqualTo(CommandResult.Status.REJECTED)
                refused.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
                refused.error!!.message.assert().isEqualTo(message)
            }
            topics.messages(COMMANDS).size.assert().isEqualTo(2)
        }

    @Test
    fun `a wait beyond the peer's COMMITTED should be refused at admission`(): Unit = runBlocking {
        val sales = started()
        listOf(
            WaitPlan.SNAPSHOT,
            WaitPlan.of(Hop.committed(), Hop.handled("Board.onOrder", STOCK)),
            WaitPlan.of(Hop.committed(SALES)),
        ).forEach { plan ->
            val result = sales.gateway.execute(reserve(1, wait = plan))
            result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            result.error!!.code.assert().isEqualTo(ResultCodes.WAIT_INVALID)
            result.error!!.message.assert().contains("command topic")
        }
        topics.messages(COMMANDS).assert().isEmpty()
    }

    @Test
    fun `a peer's command is refused as a command of the node is`(): Unit = runBlocking {
        val sales = started()
        sales.gateway.execute(reserve(0)).error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
        sales.gateway.execute(reserve(1, caller = Caller(TENANT, Scope("m"), subject = "mallory")))
            .error!!.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        // A target the caller may not name, and a ref of another tenant, are the peer's to decide by its policy
        // (#7676): relayed, and refused there with the same answer.
        sales.gateway.execute(
            ServerCommandRequest.of(
                Reserve(1),
                ITEM.ref(TENANT, "i"),
                caller = clerk,
                targetScope = TargetScope(TENANT, Scope("x")),
            ),
        ).error!!.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        sales.gateway.execute(ServerCommandRequest.of(Reserve(1), ITEM.ref("other", "i"), caller = clerk))
            .error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        sales.gateway.execute(
            ServerCommandRequest.of(
                STOCK,
                "item",
                "Reserve",
                CommandBody.of("""{"quantity":"many"}"""),
                caller = clerk,
                aggregateId = "i",
            ),
        ).error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        val call = CallContext.of("c-1", TENANT, Scope.NONE, me.ahoo.wow.api.decide.Causation("r", "r"))
        sales.gateway.execute(
            ServerCommandRequest(STOCK, "item", "Reserve", CommandBody.Value(Reserve(1)), clerk, "i", call = call),
        ).error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        // The owner a lifecycle command transfers to is held to the ids' length, as at the node's own gateway.
        val long = "o".repeat(AdmissionLimits.MAX_ID_LENGTH + 1)
        sales.gateway.execute(
            ServerCommandRequest(
                STOCK,
                "item",
                Lifecycle.TRANSFER_OWNER,
                CommandBody.Value(TransferOwner(long)),
                clerk,
                "i",
            ),
        ).error!!.let {
            it.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
            it.message.assert()
                .isEqualTo("The owner id is at most ${AdmissionLimits.MAX_ID_LENGTH} characters; this one has 257.")
        }
        topics.messages(COMMANDS).map { it.key }.assert().containsExactly("stock.item/t/i", "stock.item/other/i")
    }

    @Test
    fun `a lifecycle command to a peer's aggregate should go through its command topic under its system name`(): Unit =
        runBlocking {
            val sales = started()
            // By its system name, as a route names it, and as a command object, as a client builds it.
            val byName = ServerCommandRequest.of(
                STOCK,
                "item",
                Lifecycle.TRANSFER_OWNER,
                CommandBody.Value(TransferOwner("bob")),
                caller = clerk,
                aggregateId = "i-1",
                wait = WaitPlan.ACCEPTED,
            )
            val byObject = ServerCommandRequest.of(
                TransferOwner("carol"),
                ITEM.ref(TENANT, "i-2"),
                caller = clerk,
                wait = WaitPlan.ACCEPTED,
            )
            listOf(byName, byObject).forEach { request ->
                sales.gateway.execute(request).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            }
            topics.messages(COMMANDS).map { CommandMessages.commandOf(EnvelopeCodec.decode(it.value)) }.let { sent ->
                sent.map { it.type }.assert().containsOnly(Lifecycle.TRANSFER_OWNER)
                sent.map { it.ref }.assert().containsExactlyInAnyOrder(ITEM.ref(TENANT, "i-1"), ITEM.ref(TENANT, "i-2"))
            }
            // Authorized as the system command of that name, as the node's own lifecycle commands are.
            actions.map { it.type.name }.assert().containsOnly(Lifecycle.TRANSFER_OWNER)
            // Its relay is the target context's command topic, which a failure to send it names.
            val peers = PeerCommands(
                ContractDirectory(salesManifest(), listOf(peer(stockManifest()))),
                CommandSender(ContractDirectory(stockManifest()), SourceTopics(topics, PREFIX, topics)),
            )
            val relay = peers.relayOf(STOCK, Lifecycle.TRANSFER_OWNER, null, null, requested = true)
            relay!!.topic.assert().isEqualTo(COMMANDS)
        }

    @Test
    fun `an unknown command or context stays unhandled`(): Unit = runBlocking {
        val sales = started()
        val unknownCommand = sales.gateway.execute(
            ServerCommandRequest.of(
                STOCK,
                "item",
                "Release",
                CommandBody.of("{}"),
                caller = clerk,
                aggregateId = "i",
            ),
        )
        unknownCommand.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNHANDLED)
        unknownCommand.error!!.message.assert().contains("has no command Release")
        val unknownContext = sales.gateway.execute(
            ServerCommandRequest.of(
                Reserve(1),
                AggregateType("billing", "invoice").ref(TENANT, "x"),
                caller = clerk,
            ),
        )
        unknownContext.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNHANDLED)
        unknownContext.error!!.message.assert().contains("No aggregate billing.invoice is served here")
        // A command class of another aggregate is not this one's.
        val misdirected = sales.gateway.execute(
            ServerCommandRequest.of(PlaceOrder(1), ITEM.ref(TENANT, "x"), caller = clerk),
        )
        misdirected.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNHANDLED)
    }

    @Test
    fun `a node without a command transport should refuse a peer's command, saying why`(): Unit = runBlocking {
        val sales = salesNode(transport = false).also { it.start() }
        val result = sales.gateway.execute(reserve(1))
        result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        result.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNHANDLED)
        result.error!!.message.assert().contains("no command transport")
    }

    @Test
    fun `a broker that does not acknowledge should fail the command at ACCEPTED`(): Unit = runBlocking {
        val sales = started()
        topics.failure = IllegalStateException("The broker is down.")
        listOf(WaitPlan.ACCEPTED, WaitPlan.COMMITTED).forEach { plan ->
            val result = sales.gateway.execute(reserve(1, wait = plan))
            result.status.assert().isEqualTo(CommandResult.Status.FAILED)
            result.hop.stage.assert().isEqualTo(Stage.ACCEPTED)
            result.error!!.code.assert().isEqualTo(ResultCodes.UNKNOWN)
        }
        topics.failure = null
    }

    @Test
    fun `a peer's command whose class is not on the class path should be refused, naming the api module to depend on`(): Unit =
        runBlocking {
            stockNode().start()
            val sales = salesNode(stockContract = withItemCommand(stockManifest(), "Recount", Creation.NONE))
                .also { it.start() }
            val result = sales.gateway.execute(
                ServerCommandRequest.of(
                    STOCK,
                    "item",
                    "Recount",
                    CommandBody.of("{}"),
                    caller = clerk,
                    aggregateId = "i",
                ),
            )
            result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            result.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNHANDLED)
            result.error!!.message.assert().isEqualTo(
                "The class of stock.item.Recount is not on the class path: depend on the api module of stock, whose " +
                    "jar carries its contract and its commands.",
            )
            topics.messages(COMMANDS).assert().isEmpty()
        }

    @Test
    fun `a peer's rebuild, a command of its built-in aggregates, should be refused before it is sent, saying why`(): Unit =
        runBlocking {
            stockNode().start()
            val contract = stockManifest().copyWith(
                contexts = stockManifest().contexts.map { context ->
                    context.copyWith(
                        aggregates = context.aggregates.map {
                            it.copyWith(commands = it.commands + SystemCommands.rebuild(STOCK, it.name))
                        },
                    )
                },
            )
            val sales = salesNode(stockContract = contract).also { it.start() }
            val body = CommandBody.Value(RebuildSnapshot(listOf("i-1")))
            // Under the aggregate whose contract lists it: recognised as the contract's, and not relayed.
            val listed = sales.gateway.execute(
                ServerCommandRequest.of(
                    STOCK,
                    "item",
                    SnapshotRebuilds.REBUILD_SNAPSHOT,
                    body,
                    caller = clerk,
                    wait = WaitPlan.ACCEPTED,
                ),
            )
            listed.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            listed.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNHANDLED)
            listed.error!!.message.assert().isEqualTo(
                "${SnapshotRebuilds.REBUILD_SNAPSHOT} is a command of stock's built-in aggregates, which this node " +
                    "does not relay to a peer: send it to stock's service.",
            )
            // Under the built-in aggregate the routes address: no contract aggregate, so none is served here.
            val builtIn = sales.gateway.execute(
                ServerCommandRequest.of(
                    STOCK,
                    SnapshotRebuilds.AGGREGATE,
                    SnapshotRebuilds.REBUILD_SNAPSHOT,
                    body,
                    caller = clerk,
                    aggregateId = "item",
                    wait = WaitPlan.ACCEPTED,
                ),
            )
            builtIn.error!!.message.assert().isEqualTo("No aggregate stock.snapshot is served here.")
            topics.messages(COMMANDS).assert().isEmpty()
        }

    @Test
    fun `a peer's command whose identity facts conflict should be refused as malformed`(): Unit = runBlocking {
        val sales = started()
        mapOf(
            ServerCommandRequest.of(Reserve(1), ITEM.ref(TENANT, "i"), caller = clerk, expectedVersion = -1) to
                "An expected version is never negative.",
            ServerCommandRequest.of(
                Reserve(1), ITEM.ref(TENANT, "i"),
                caller = clerk,
                headers = mapOf("Wow-Tenant" to "other"),
            ) to
                "Header Wow-Tenant is reserved: identity, ids and the wait have fields of their own.",
        ).forEach { (request, message) ->
            val refused = sales.gateway.execute(request)
            refused.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
            refused.error!!.message.assert().isEqualTo(message)
        }
        topics.messages(COMMANDS).assert().isEmpty()
    }

    @Test
    fun `a peer's command should be sent for its caller's tenant unless its request names one (#6556)`(): Unit =
        runBlocking {
            val sales = started()
            // A request that names no tenant: the peer decides its type's tenant from the caller's.
            val unnamed = ServerCommandRequest.of(
                Reserve(1),
                ITEM.ref(TENANT, "i-7"),
                tenantId = null,
                caller = clerk,
                wait = WaitPlan.ACCEPTED,
            )
            sales.gateway.execute(unnamed).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            // One whose ref names its tenant names it: the peer holds it to that tenant.
            sales.gateway.execute(reserve(1, item = "i-8", wait = WaitPlan.ACCEPTED))
                .status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            topics.messages(COMMANDS).map { CommandMessages.commandOf(EnvelopeCodec.decode(it.value)) }
                .associate { it.ref.id to it.actingTenant }.assert().isEqualTo(mapOf("i-7" to TENANT, "i-8" to null))
        }

    @Test
    fun `a cross-scope caller should send a peer's command in the scope it names`(): Unit = runBlocking {
        val sales = started()
        val crossScope = clerk.copyWith(crossScope = true)
        val accepted = sales.gateway.execute(
            ServerCommandRequest.of(
                Reserve(1),
                ITEM.ref(TENANT, "i-5"),
                caller = crossScope,
                targetScope = TargetScope(TENANT, Scope("x")),
                wait = WaitPlan.ACCEPTED,
            ),
        )
        accepted.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        val wire = CommandMessages.commandOf(EnvelopeCodec.decode(topics.messages(COMMANDS).single().value))
        wire.scope.assert().isEqualTo(Scope("x"))
        wire.ref.assert().isEqualTo(ITEM.ref(TENANT, "i-5"))
        // A target names its tenant: the peer holds the command to it.
        wire.actingTenant.assert().isNull()
    }

    @Test
    fun `a target of the caller's own tenant and scope should reach the peer as named, the peer keeping a reserved one`(): Unit =
        runBlocking {
            stockNode().start()
            val team = TargetScope(TENANT, Scope("(team)"))
            val sales = salesNode(tenants = TenantPolicy.CALLERS.withReserved(listOf(team))).also { it.start() }
            val accepted = sales.gateway.execute(
                ServerCommandRequest.of(
                    Reserve(1),
                    ITEM.ref(TENANT, "i-6"),
                    tenantId = null,
                    caller = Caller(TENANT, Scope("(team)"), subject = "clerk"),
                    targetScope = team,
                    wait = WaitPlan.ACCEPTED,
                ),
            )
            accepted.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            val wire = CommandMessages.commandOf(EnvelopeCodec.decode(topics.messages(COMMANDS).single().value))
            wire.scope.assert().isEqualTo(Scope("(team)"))
            // Whether a reserved target stays one is the peer's to decide, by its own reserved targets (#7498, #7676):
            // the relaying node, whatever it reserves, takes a target of the caller's own tenant and scope as none for
            // the tenant the caller acts for, and relays the target as named, which the peer's admission keeps or drops.
            wire.target.assert().isEqualTo(team)
            wire.actingTenant.assert().isEqualTo(TENANT)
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
            val sales = salesNode(stockContract = contract).also { it.start() }
            fun restock(caller: Caller) = ServerCommandRequest.of(
                Restock("i-1", 1),
                ITEM.ref(TENANT, "i-1"),
                caller = caller,
                wait = WaitPlan.ACCEPTED,
            )
            val refused = sales.gateway.execute(restock(clerk))
            refused.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            refused.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNHANDLED)
            refused.error!!.message.assert().isEqualTo("$ITEM has no command $ITEM.Restock.")
            topics.messages(COMMANDS).assert().isEmpty()
            val own = sales.gateway.execute(restock(Caller.ofService(SALES_SERVICE, TENANT)))
            own.status.assert().describedAs(own.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            // The service's own relay is no caller's request: its record carries no mark the peer's intake refuses by.
            val owned = CommandMessages.commandOf(EnvelopeCodec.decode(topics.messages(COMMANDS).single().value))
            owned.relayed.assert().isFalse()
        }

    /** #7676: what a relaying node relays for a caller's request carries the mark the peer's intake reads. */
    @Test
    fun `a caller's request should be relayed marked as one`(): Unit = runBlocking {
        val sales = started()
        sales.gateway.execute(reserve(1, wait = WaitPlan.ACCEPTED)).status.assert()
            .isEqualTo(CommandResult.Status.SUCCEEDED)
        CommandMessages.commandOf(EnvelopeCodec.decode(topics.messages(COMMANDS).first().value)).relayed
            .assert().isTrue()
    }

    @Test
    fun `a peer's command should carry its caller's application, never one its request names (#6536)`(): Unit =
        runBlocking {
            val sales = started()
            val inApp = clerk.copyWith(attributes = mapOf(Caller.APP to listOf("app-a")))
            val forged = mapOf(RequestFacts.APP_ID to "forged", "X-Trace" to "t-1")
            sales.gateway.execute(
                ServerCommandRequest.of(
                    Reserve(1),
                    ITEM.ref(TENANT, "i-6"),
                    caller = inApp,
                    headers = forged,
                    wait = WaitPlan.ACCEPTED,
                ),
            ).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            val wire = CommandMessages.commandOf(EnvelopeCodec.decode(topics.messages(COMMANDS).single().value))
            wire.headers.assert().isEqualTo(mapOf("X-Trace" to "t-1", RequestFacts.APP_ID to "app-a"))
        }

    @Test
    fun `a target naming another tenant than the one the peer fixes should be refused there, silently at ACCEPTED`(): Unit =
        runBlocking {
            // The peer fixes its type's tenant; the relaying node, which does not know it, relays (#7676).
            stockNode(tenants = TenantPolicy { if (it == ITEM) TENANT else null }).start()
            val sales = salesNode().also { it.start() }
            fun elsewhere(wait: WaitPlan?) = ServerCommandRequest.of(
                Reserve(1),
                ITEM.ref(TENANT, "i"),
                caller = clerk.copyWith(crossScope = true),
                targetScope = TargetScope("other", Scope.NONE),
                wait = wait,
            )
            // With the default wait, the caller is answered the peer's refusal.
            val refused = sales.gateway.execute(elsewhere(null))
            refused.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
            refused.error!!.message.assert().isEqualTo(
                "The tenant of stock.item is fixed to $TENANT; the request names other."
            )
            topics.messages(COMMANDS).assert().hasSize(1)
            // With a plan that ends at ACCEPTED it is silent: the caller has SUCCEEDED and nothing runs. A command after
            // it on the same aggregate, one partition, commits, so the peer read the refused one first.
            val accepted = sales.gateway.execute(elsewhere(WaitPlan.ACCEPTED))
            accepted.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            val after = sales.gateway.execute(
                ServerCommandRequest.of(
                    Reserve(1),
                    ITEM.ref(TENANT, "i"),
                    caller = clerk,
                    wait = WaitPlan.COMMITTED.within(10.seconds),
                ),
            )
            after.status.assert().describedAs(after.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            stock.decided.assert().containsExactly(after.commandId)
        }

    @Test
    fun `a creation whose body may name its aggregate but names none should leave the id to the peer's intake`(): Unit =
        runBlocking {
            stockNode().start()
            val contract = stockManifest().copyWith(
                contexts = stockManifest().contexts.map { context ->
                    context.copyWith(aggregates = context.aggregates.map { it.withIdProperty("Reserve", "item") })
                },
            )
            val sales = salesNode(stockContract = contract).also { it.start() }
            val accepted = sales.gateway.execute(
                ServerCommandRequest.of(
                    STOCK,
                    "item",
                    "Reserve",
                    CommandBody.of("""{"quantity":1}"""),
                    caller = clerk,
                    wait = WaitPlan.ACCEPTED,
                ),
            )
            accepted.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            accepted.ref.isAssigned.assert().isFalse()
            CommandMessages.commandOf(EnvelopeCodec.decode(topics.messages(COMMANDS).single().value)).ref.isAssigned
                .assert().isFalse()
        }

    @Test
    fun `a peer's command whose ids or body no store keeps should be refused before it is sent`(): Unit = runBlocking {
        val sales = started()
        val long = "i".repeat(AdmissionLimits.MAX_ID_LENGTH + 1)
        mapOf(
            ServerCommandRequest.of(Reserve(1), ITEM.ref(TENANT, "i"), caller = clerk, requestId = long) to
                "The request id is at most ${AdmissionLimits.MAX_ID_LENGTH} characters; this one has ${long.length}.",
            ServerCommandRequest.of(
                STOCK, "item", "Reserve", CommandBody.of("""{"quantity":1,"note":"\u0000"}"""),
                caller = clerk,
                aggregateId = "i",
            ) to
                "The body writes \\u0000 in a string, which no store keeps.",
        ).forEach { (request, message) ->
            val refused = sales.gateway.execute(request)
            refused.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
            refused.error!!.message.assert().isEqualTo(message)
        }
        topics.messages(COMMANDS).assert().isEmpty()
    }

    @Test
    fun `a default plan with a timeout, or one that waits for the peer's own COMMITTED, should end at that COMMITTED`(): Unit =
        runBlocking {
            val sales = started()
            listOf(WaitPlan.DEFAULT.within(10.seconds), WaitPlan.of(Hop.committed(STOCK)).within(10.seconds))
                .forEachIndexed { at, plan ->
                    val committed = sales.gateway.execute(reserve(1, item = "i-${10 + at}", wait = plan))
                    committed.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
                    committed.hop.assert().isEqualTo(Hop.committed(STOCK))
                }
            val waits = topics.messages(COMMANDS).map { EnvelopeCodec.decode(it.value).transport!!.wait!!.remaining }
            waits.assert().containsExactly(listOf(Hop.committed(STOCK)), listOf(Hop.committed(STOCK)))
        }

    /** A sales node whose stock contract is release N+1's, its `Reserve` read into [type], and a release N stock. */
    private suspend fun newerSales(type: Class<*>): ServiceNode {
        stockNode().start()
        return salesNode(stockContract = withReserveOf(stockManifest(), type)).also { it.start() }
    }

    /** A client's `{"quantity":1}` for the stock's item through the sales gateway and its peer relay. */
    private suspend fun ServiceNode.reserveAsSent(): CommandResult = gateway.execute(
        ServerCommandRequest.of(
            STOCK,
            "item",
            "Reserve",
            CommandBody.of("""{"quantity":1}"""),
            caller = clerk,
            aggregateId = "i-1",
            wait = WaitPlan.COMMITTED.within(10.seconds),
        ),
    )

    @Test
    fun `a peer's command whose client left a nullable property unset commits at the peer's intake of release N`():
        Unit = runBlocking {
        // The sales service builds on release N+1 of the stock's api: its Reserve has a note the stock's lacks.
        val result = newerSales(NotedReserve::class.java).reserveAsSent()

        result.status.assert().describedAs("${result.error}").isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    @Test
    fun `a peer's command whose client left a defaulted property unset is refused at the peer's intake of release N`():
        Unit = runBlocking {
        // Its Reserve has a priority the stock's lacks: the relay writes the default nobody set.
        val result = newerSales(PrioritisedReserve::class.java).reserveAsSent()

        result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        result.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        result.error!!.violations.assert()
            .containsExactly(Violation.of("priority", "unknown-property", "Not a property of its type."))
    }

    /** [manifest] with one more command of the stock item, [name], whose class is on no class path. */
    private fun withItemCommand(manifest: Manifest, name: String, creation: Creation): Manifest =
        manifest.copyWith(
            contexts = manifest.contexts.map { context ->
                context.copyWith(
                    aggregates = context.aggregates.map { aggregate ->
                        aggregate.copyWith(
                            commands = aggregate.commands + CommandManifest(
                                name,
                                schema = Manifest.schemaRef("me.ahoo.wow.runtime.command.$name"),
                                creation = creation,
                            ),
                        )
                    },
                )
            },
        )

    private companion object {
        const val PARTITIONS = 4
        const val COMMANDS = PREFIX + "wow.stock.commands"
    }
}
