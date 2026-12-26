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
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.Alias
import me.ahoo.wow.api.annotation.InternalCommand
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.DeleteAggregate
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.runtime.admission.CommandPermits
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.AdmissionPlugins
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.JsonNodeFactory
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * #7741: a peer service sending a command as itself through a context's command topic is held to the serving service's
 * `wow.callers` command permits ([CommandPermits]) before the body is read, refusing disallowed `@InternalCommand`,
 * domain and system commands with [FrameworkCodes.CALL_COMMAND_FORBIDDEN], while exempting the serving service's own
 * identity, sagas (`caller == null`), and non-service callers.
 */
class IntakeServicePermitsTest {
    @InternalCommand
    @Alias("Refill")
    data class AuditRestock(val quantity: Int)

    data class Restocked(val quantity: Int)

    class StockState {
        var total: Int = 0
    }

    private val topics = InMemoryTopics(2).also {
        it.create(COMMANDS, PARTITIONS)
        it.create(RECEIPTS, 1)
    }
    private val channel = LoopbackClusterChannel()
    private val nodes = CopyOnWriteArrayList<ServiceNode>()
    private val decided = CopyOnWriteArrayList<String>()
    private val rejected = CopyOnWriteArrayList<CommandResult>()

    private val signals = SignalSender { origin: Origin, signal: WaitSignal, _ ->
        if (origin.service == "desk-service") {
            if (signal.result.status == CommandResult.Status.REJECTED) rejected += signal.result
        } else {
            nodes.firstOrNull { it.node == origin.node }?.waits?.signal(signal)
        }
    }

    private val model = aggregate<StockState>(STOCK, "item") {
        initial { StockState() }
        decide<Reserve>(Creation.ALLOWED) { _, body ->
            decided += "Reserve:${command.id}"
            Decision.events(Reserved(body.quantity))
        }
        decide<AuditRestock>(Creation.ALLOWED) { _, body ->
            decided += "AuditRestock:${command.id}"
            Decision.events(Restocked(body.quantity))
        }
        alias<AuditRestock>("$STOCK.item.Refill")
        evolve<Reserved> { total += it.quantity }
        evolve<Restocked> { total += it.quantity }
    }

    private val manifest = Manifest(
        service = ServiceInfo(STOCK_SERVICE),
        contexts = listOf(
            ContextManifest(
                STOCK,
                aggregates = listOf(
                    AggregateManifest(
                        name = "item",
                        state = StateManifest(Manifest.schemaRef("$STOCK.item")),
                        commands = listOf(
                            CommandManifest("Reserve", schema = Manifest.schemaRef("$STOCK.item.Reserve"), creation = Creation.ALLOWED),
                            CommandManifest(
                                "AuditRestock",
                                schema = Manifest.schemaRef("$STOCK.item.AuditRestock"),
                                creation = Creation.ALLOWED,
                                internal = true,
                                aliases = listOf("Refill"),
                            ),
                        ) + Lifecycle.COMMANDS.keys.map { SystemCommands.lifecycle(STOCK, "item", it) },
                        events = listOf(
                            EventManifest("Reserved", schema = Manifest.schemaRef("$STOCK.item.Reserved")),
                            EventManifest("Restocked", schema = Manifest.schemaRef("$STOCK.item.Restocked")),
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "$STOCK.item" to mapOf("type" to "object", CLASS_KEYWORD to StockState::class.java.name),
            "$STOCK.item.Reserve" to mapOf("type" to "object", CLASS_KEYWORD to Reserve::class.java.name),
            "$STOCK.item.AuditRestock" to mapOf("type" to "object", CLASS_KEYWORD to AuditRestock::class.java.name),
            "$STOCK.item.Reserved" to mapOf("type" to "object", CLASS_KEYWORD to Reserved::class.java.name),
            "$STOCK.item.Restocked" to mapOf("type" to "object", CLASS_KEYWORD to Restocked::class.java.name),
        ),
    )

    @AfterEach
    fun stop(): Unit = runBlocking {
        nodes.forEach { it.stop() }
    }

    private suspend fun stockNode(permits: CommandPermits): ServiceNode = ServiceNode(
        STOCK_SERVICE,
        "stock-1",
        "stock-1.internal:9090",
        listOf(model),
        manifest,
        InMemoryBackends(PARTITIONS),
        channel,
        remoteSignals = signals,
        options = fastNodeOptions(),
        admission = AdmissionPlugins(callPermits = permits),
        topics = SourceTopics(topics, PREFIX, topics, intake = true),
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
        it.start()
    }

    private suspend fun salesNode(): ServiceNode = ServiceNode(
        SALES_SERVICE,
        "sales-1",
        "sales-1.internal:9090",
        listOf(orderModel()),
        salesManifest(),
        InMemoryBackends(PARTITIONS),
        channel,
        remoteSignals = signals,
        options = fastNodeOptions(),
        contracts = ContractDirectory(salesManifest(), listOf(peer(manifest))),
        topics = SourceTopics(topics, PREFIX, topics),
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
        it.start()
    }

    /** Permits only `Reserve` for `sales-service`; refuses every other command (including `@InternalCommand` and `wow.*`). */
    private val reserveOnlyForSales = CommandPermits { caller, context, aggregate, command ->
        val service = caller.subject?.removePrefix(Caller.SERVICE_SUBJECT_PREFIX)
        val qualified = "$context.$aggregate.$command"
        when {
            command.startsWith("wow.") -> "Service $service may not call the system command $qualified."
            service == SALES_SERVICE && command != "Reserve" -> "Service $service may not call $qualified."
            service == COSEC_PRINCIPAL -> "Service $service may not call $qualified."
            else -> null
        }
    }

    private suspend fun sendWire(
        type: String,
        id: String,
        body: Any,
        caller: Caller?,
        relayed: Boolean = false,
        malformedBody: Boolean = false,
    ) {
        val ref = ITEM.ref(TENANT, id)
        val raw = ClusterCodec.wire(
            type,
            Command(id, id, ref, body, scope = Scope(id), caller = caller),
            relayed = relayed
        )
        val wire = if (malformedBody) raw.copyWith(body = JsonNodeFactory.instance.objectNode()) else raw
        val partition = Partitioner.partitionOf(ref, PARTITIONS)
        val wait = WaitContext(
            "w-$id",
            Origin("desk-service", "desk-1"),
            listOf(Hop.committed(STOCK)),
            System.currentTimeMillis() + 60_000,
        )
        topics.send(COMMANDS, CommandMessages.command(wire, partition, wait))
    }

    private fun receipts() = rejected.toList()

    @Test
    fun `a peer service relaying an unlisted internal command as itself is refused with CALL_COMMAND_FORBIDDEN`(): Unit =
        runBlocking {
            stockNode(reserveOnlyForSales)
            val sales = salesNode()
            val asSales = Caller.ofService(SALES_SERVICE, TENANT)
            val refused = sales.gateway.execute(
                ServerCommandRequest.of(
                    AuditRestock(5),
                    ITEM.ref(TENANT, "i-1"),
                    caller = asSales,
                    wait = WaitPlan.COMMITTED.within(10.seconds),
                ),
            )
            refused.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            refused.error!!.code.assert().isEqualTo(FrameworkCodes.CALL_COMMAND_FORBIDDEN)
            refused.error!!.message.assert().contains(SALES_SERVICE, "stock.item.AuditRestock")
            // A listed domain command from the same service succeeds.
            val allowed = sales.gateway.execute(
                ServerCommandRequest.of(
                    Reserve(2),
                    ITEM.ref(TENANT, "i-1"),
                    caller = asSales,
                    wait = WaitPlan.COMMITTED.within(10.seconds),
                ),
            )
            allowed.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            decided.assert().containsExactly("Reserve:${allowed.commandId}")
        }

    @Test
    fun `permits check canonical names, system commands, malformed subjects, and run before body decode`(): Unit =
        runBlocking {
            stockNode(reserveOnlyForSales)
            val asSales = Caller.ofService(SALES_SERVICE, TENANT)
            // Former name (@Alias) resolves to canonical AuditRestock before permit check, and refuses before body decode.
            sendWire("stock.item.Refill", "c-alias", AuditRestock(1), asSales, malformedBody = true)
            // System command from a service caller is checked against permits.
            sendWire(Lifecycle.DELETE_AGGREGATE, "c-sys", DeleteAggregate(), asSales)
            // A service caller whose subject lacks the "service:" prefix (e.g. CoSec principal or malformed) is NOT exempted.
            sendWire(
                "stock.item.AuditRestock",
                "c-cosec",
                AuditRestock(1),
                Caller(TENANT, subject = COSEC_PRINCIPAL, service = true)
            )
            // A relayed end-user request for @InternalCommand stays COMMAND_UNHANDLED (not CALL_COMMAND_FORBIDDEN).
            sendWire(
                "stock.item.AuditRestock",
                "c-user",
                AuditRestock(1),
                Caller.of(TENANT, Scope("u"), "alice"),
                relayed = true
            )
            eventually { receipts().size == 4 }
            val byId = receipts().associate { it.commandId to (it.error!!.code to it.error!!.message) }
            byId["c-alias"]!!.first.assert().isEqualTo(FrameworkCodes.CALL_COMMAND_FORBIDDEN)
            byId["c-alias"]!!.second.assert().contains("stock.item.AuditRestock")
            byId["c-sys"]!!.first.assert().isEqualTo(FrameworkCodes.CALL_COMMAND_FORBIDDEN)
            byId["c-sys"]!!.second.assert().contains(Lifecycle.DELETE_AGGREGATE)
            byId["c-cosec"]!!.first.assert().isEqualTo(FrameworkCodes.CALL_COMMAND_FORBIDDEN)
            byId["c-user"]!!.first.assert().isEqualTo(FrameworkCodes.COMMAND_UNHANDLED)
            decided.assert().isEmpty()
        }

    @Test
    fun `own service identity, sagas with no caller, and unmarked non-service callers are not blocked by callPermits`(): Unit =
        runBlocking {
            val denyAll = CommandPermits { caller, context, aggregate, command ->
                "Service ${caller.subject} may not call $context.$aggregate.$command."
            }
            stockNode(denyAll)
            sendWire("stock.item.AuditRestock", "c-own", AuditRestock(1), Caller.ofService(STOCK_SERVICE, TENANT))
            sendWire("stock.item.AuditRestock", "c-saga", AuditRestock(2), caller = null)
            sendWire(
                "stock.item.AuditRestock",
                "c-local-user",
                AuditRestock(3),
                Caller.of(TENANT, Scope("c-local-user"), "alice")
            )
            // A service caller with the same bare name as STOCK_SERVICE but WITHOUT "service:" prefix must NOT be exempted.
            sendWire(
                "stock.item.AuditRestock",
                "c-bare",
                AuditRestock(4),
                Caller(TENANT, subject = STOCK_SERVICE, service = true)
            )
            eventually { decided.size == 3 && receipts().size == 1 }
            decided.assert().containsExactlyInAnyOrder(
                "AuditRestock:c-own",
                "AuditRestock:c-saga",
                "AuditRestock:c-local-user"
            )
            receipts().single().let { it.commandId to it.error!!.code }.assert()
                .isEqualTo("c-bare" to FrameworkCodes.CALL_COMMAND_FORBIDDEN)
        }

    /** Only a caller's request is relayed, and a service acting as itself is none: no node writes such a record. */
    @Test
    fun `a record marked relayed whose caller is a service is malformed, whatever the permits say`(): Unit =
        runBlocking {
            // Permitted, not permitted, and the service itself, which no permit holds.
            stockNode(reserveOnlyForSales)
            val commands = listOf<Triple<String, Any, String>>(
                Triple("c-permitted", Reserve(1), SALES_SERVICE),
                Triple("c-system", DeleteAggregate(), SALES_SERVICE),
                Triple("c-own", Reserve(1), STOCK_SERVICE),
            )
            commands.forEach { (id, body, service) ->
                val type = if (body is Reserve) "stock.item.Reserve" else Lifecycle.DELETE_AGGREGATE
                sendWire(type, id, body, Caller.ofService(service, TENANT), relayed = true)
            }
            eventually { receipts().size == commands.size }
            receipts().forEach { it.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED) }
            decided.assert().isEmpty()
        }

    private companion object {
        const val PARTITIONS = 4
        const val COMMANDS = PREFIX + "wow.stock.commands"
        const val RECEIPTS = PREFIX + "wow.desk.receipts"
        const val COSEC_PRINCIPAL = "cosec-principal"
    }
}
