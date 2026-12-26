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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.DeleteAggregate
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.HandlerTimeoutException
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.admission.CommandAction
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.AdmissionPlugins
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.ServiceNodeOptions
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * #7739: a caller's request a sales node relays to the stock's command topic is authorized at both ends: by the sales
 * node's authorizer before anything is written, as before, and by the stock service's own at its intake, told that the
 * caller is one a calling service vouches for. What only the stock service's authorizer refuses comes back through the
 * command's wait, as any refusal of the serving node does (#7676): the default wait and COMMITTED answer it, a plan
 * that ends at ACCEPTED does not see it. An authorizer that gives no answer refuses nothing: the command is retried, and
 * parked when it keeps failing, never settled. The service's own commands, relayed as itself or routed through its own topic,
 * are not asked about at the intake.
 */
class RelayedAuthorizationTest {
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

    /** What an authorizer was asked, with the node's name. */
    private val asked = CopyOnWriteArrayList<Triple<String, Caller, CommandAction>>()

    /** An authorizer of the node [node] that records what it is asked and answers as [decide]. */
    private fun authorizer(node: String, decide: (Caller, CommandAction) -> Authorization) =
        CommandAuthorizer { caller, action ->
            asked += Triple(node, caller, action)
            decide(caller, action)
        }

    private suspend fun stockNode(
        authorizer: CommandAuthorizer,
        models: List<AggregateModel<*>> = listOf(stock.model),
        manifest: Manifest = stockManifest(),
        options: (ServiceNodeOptions) -> ServiceNodeOptions = { it },
    ): ServiceNode = ServiceNode(
        STOCK_SERVICE,
        "stock-1",
        "stock-1.internal:9090",
        models,
        manifest,
        InMemoryBackends(PARTITIONS),
        channel,
        remoteSignals = signals,
        options = options(fastNodeOptions()),
        admission = AdmissionPlugins(authorizer = authorizer),
        topics = SourceTopics(topics, PREFIX, topics, intake = true),
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
        it.start()
    }

    private suspend fun salesNode(
        authorizer: CommandAuthorizer? = null,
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
        admission = AdmissionPlugins(authorizer = authorizer),
        contracts = ContractDirectory(salesManifest(), listOf(peer(stockContract))),
        topics = SourceTopics(topics, PREFIX, topics),
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
        it.start()
    }

    private val clerk = Caller(TENANT, Scope("clerk"), subject = "clerk")

    /** [caller]'s reservation of item `i`, waiting for [wait], as the in-process client sends it. */
    private fun reserve(caller: Caller = clerk, wait: WaitPlan? = null) = ServerCommandRequest.of(
        Reserve(1),
        ITEM.ref(TENANT, "i"),
        caller = caller,
        wait = wait,
    )

    private fun CommandResult.assertRefused(code: String, message: String) {
        status.assert().describedAs(toString()).isEqualTo(CommandResult.Status.REJECTED)
        error!!.code.assert().isEqualTo(code)
        error!!.message.assert().isEqualTo(message)
    }

    /**
     * What only the stock service's authorizer refuses is refused at its intake, with the denial's code and words, for
     * each plan: the default wait and COMMITTED are answered that refusal; a plan that ends at ACCEPTED SUCCEEDED, as
     * any refusal of the serving node is silent to it (#7676): the command does not run, and the stock node logs the
     * refusal as a WARN line. The stock service's authorizer was told the caller is vouched for, the sales node's not.
     */
    @Test
    fun `what only the serving node's authorizer refuses comes back through the wait, silently at ACCEPTED`(): Unit =
        runBlocking {
            stockNode(authorizer("stock") { _, _ -> DENIAL })
            val sales = salesNode(authorizer("sales") { _, _ -> Authorization.Allowed })
            sales.gateway.execute(reserve()).assertRefused(DENIAL.code, DENIAL.message)
            sales.gateway.execute(reserve(wait = WaitPlan.COMMITTED.within(10.seconds)))
                .assertRefused(DENIAL.code, DENIAL.message)
            LoggedEvents.of<CommandIntake>().use { logged ->
                val accepted = sales.gateway.execute(reserve(wait = WaitPlan.ACCEPTED))
                accepted.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
                val line = "Command ${accepted.commandId} (stock.item.Reserve) on ${ITEM.ref(TENANT, "i")} is " +
                    "refused: ${DENIAL.code}."
                eventually { line in logged.messages }
                logged.messages.joinToString("\n").assert().doesNotContain(DENIAL.message)
            }
            topics.messages(COMMANDS).assert().hasSize(3)
            stock.decided.assert().isEmpty()
            asked.map { (node, caller, action) -> Triple(node, caller, action.vouched) }.assert().containsExactly(
                Triple("sales", clerk, false),
                Triple("stock", clerk, true),
                Triple("sales", clerk, false),
                Triple("stock", clerk, true),
                Triple("sales", clerk, false),
                Triple("stock", clerk, true),
            )
        }

    /**
     * The two ends decide apart and may disagree. The sales node's refusal is answered at once, whatever the plan,
     * and nothing is written, so the stock service's authorizer is never asked; the stock service's refusal comes back
     * through the wait (above). Allowed by both, the reservation runs.
     */
    @Test
    fun `the relaying node's refusal is answered at once, and what both allow runs`(): Unit = runBlocking {
        stockNode(authorizer("stock") { _, _ -> Authorization.Allowed })
        val sales = salesNode(
            authorizer("sales") { caller, _ -> if (caller == clerk) DENIAL else Authorization.Allowed },
        )
        sales.gateway.execute(reserve(wait = WaitPlan.ACCEPTED)).assertRefused(DENIAL.code, DENIAL.message)
        topics.messages(COMMANDS).assert().isEmpty()
        asked.map { it.first }.assert().containsExactly("sales")
        val buyer = Caller(TENANT, Scope("buyer"), subject = "buyer")
        val landed = sales.gateway.execute(reserve(buyer, WaitPlan.COMMITTED.within(10.seconds)))
        landed.status.assert().describedAs(landed.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
        stock.reservations.single().caller.assert().isEqualTo(buyer)
    }

    /**
     * An authorizer that denies a caller it cannot evaluate, a vouched one, as CoSec's does, refuses every relayed
     * caller's request at the serving service, an authenticated caller's included, which passed before #7739. The
     * service as itself is no caller's request: its relay is not marked, and the stock's intake does not ask about it.
     */
    @Test
    fun `an authorizer that denies a vouched caller refuses every relayed caller's request, not the service's own`(): Unit =
        runBlocking {
            stockNode(authorizer("stock") { _, action -> if (action.vouched) VOUCHED else Authorization.Allowed })
            val sales = salesNode()
            sales.gateway.execute(reserve()).assertRefused(VOUCHED.code, VOUCHED.message)
            val itself = sales.gateway.execute(
                reserve(Caller.ofService(SALES_SERVICE, TENANT), WaitPlan.COMMITTED.within(10.seconds)),
            )
            itself.status.assert().describedAs(itself.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            asked.map { it.third.vouched }.assert().containsExactly(true)
        }

    /**
     * The service's own command on a type it routes through its own topic is authorized by its gateway, as any
     * request at its port, and not again at its intake: the record is the service's own, which no relaying node
     * marked. An authorizer that denies a vouched caller lets it run.
     */
    @Test
    fun `the service's own topic-routed command is not asked about at its intake`(): Unit = runBlocking {
        val node = stockNode(
            authorizer("stock") { _, action -> if (action.vouched) VOUCHED else Authorization.Allowed },
            options = { it.copyWith(topicRouted = setOf(ITEM)) },
        )
        val routed = node.gateway.execute(reserve(wait = WaitPlan.COMMITTED.within(10.seconds)))
        routed.status.assert().describedAs(routed.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
        topics.messages(COMMANDS).assert().hasSize(1)
        asked.map { it.third.vouched }.assert().containsExactly(false)
    }

    /** What the stock's authorizer throws for a request of clerk's instead of an answer; it allows anyone else. */
    @Volatile
    private var stockFailure: (suspend () -> Nothing)? = null

    /** The stock's authorizer: for clerk it fails with [stockFailure] while one is set, else it allows. */
    private val failing = CommandAuthorizer { caller, action ->
        asked += Triple("stock", caller, action)
        stockFailure?.takeIf { caller == clerk }?.invoke()
        Authorization.Allowed
    }

    private fun askedOf(caller: Caller) = asked.count { it.first == "stock" && it.second == caller }

    private suspend fun ServiceNode.intakeProgress(): Long? =
        context(STOCK).intake!!.progress(CommandIntake.NAME, PARTITIONS)

    private val intakeId = SubscriptionId(STOCK, CommandIntake.NAME)

    private suspend fun ServiceNode.parkedItem() = parked.get(intakeId, ITEM.ref(TENANT, "i"))

    /**
     * A command the sender was told is accepted is not settled while the serving node's authorizer gives no answer
     * because its store is out or busy: the authorizer is asked again, nothing is parked nor passed by the checkpoint,
     * and the command commits once it answers.
     */
    @Test
    fun `an accepted command waits for an authorizer whose store is out, and commits once it answers`(): Unit =
        runBlocking {
            val node = stockNode(failing)
            val sales = salesNode()
            val outages = listOf(
                StorageUnavailableException("The policy store is unavailable."),
                StorageBusyException("The policy store is busy."),
                IllegalStateException("No answer.", StorageUnavailableException("The store is down.")),
            )
            outages.forEachIndexed { index, outage ->
                stockFailure = { throw outage }
                val before = askedOf(clerk)
                val accepted = sales.gateway.execute(reserve(wait = WaitPlan.ACCEPTED))
                accepted.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
                eventually { askedOf(clerk) >= before + 2 }
                stock.decided.assert().describedAs(outage.toString()).doesNotContain(accepted.commandId)
                (node.intakeProgress() ?: 0L).assert().describedAs(outage.toString()).isEqualTo(index.toLong())
                node.parkedItem().assert().describedAs(outage.toString()).isNull()
                stockFailure = null
                eventually { accepted.commandId in stock.decided }
                eventually { node.intakeProgress() == index + 1L }
            }
            stock.decided.assert().hasSize(outages.size)
        }

    /**
     * Any other failure of the authorizer, an `Error` or a timeout of its own among them, is retried within the
     * intake's budget; then the command is in the failure ledger, its reason naming the failure's class and none of its
     * message, and its waiting caller is answered FAILED, parked. A command to another aggregate of the same partition
     * commits meanwhile, and the parked one commits when it is retried once the authorizer answers.
     */
    @Test
    fun `a command whose authorizer keeps failing is parked where it can be retried, and other aggregates go on`():
        Unit = runBlocking {
        val node = stockNode(failing)
        val sales = salesNode()
        val buyer = Caller(TENANT, Scope("buyer"), subject = "buyer")
        val partition = Partitioner.partitionOf(ITEM.ref(TENANT, "i"), PARTITIONS)
        val others = generateSequence(1) { it + 1 }.map { ITEM.ref(TENANT, "other-$it") }
            .filter { Partitioner.partitionOf(it, PARTITIONS) == partition }.iterator()
        val failures = mapOf<String, suspend () -> Nothing>(
            IllegalStateException::class.java.name to { error("The policy service at secret-host:8443 is down.") },
            NotImplementedError::class.java.name to { throw NotImplementedError("The policy check at secret-host.") },
            TimeoutCancellationException::class.java.name to { withTimeout(1.milliseconds) { awaitCancellation() } },
        )
        failures.forEach { (thrown, fail) ->
            val release = CompletableDeferred<Unit>()
            val before = askedOf(clerk)
            stockFailure = {
                // The last attempt fails only once the other aggregate's command has committed.
                if (askedOf(clerk) >= before + ATTEMPTS) release.await()
                fail()
            }
            val waiting = async { sales.gateway.execute(reserve(wait = WaitPlan.COMMITTED.within(20.seconds))) }
            eventually { askedOf(clerk) > before }
            val other = sales.gateway.execute(
                ServerCommandRequest.of(
                    Reserve(1),
                    others.next(),
                    caller = buyer,
                    wait = WaitPlan.COMMITTED.within(10.seconds),
                ),
            )
            other.status.assert().describedAs(other.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            node.parkedItem().assert().describedAs(thrown).isNull()
            release.complete(Unit)
            val failed = waiting.await()
            failed.status.assert().describedAs(failed.toString()).isEqualTo(CommandResult.Status.FAILED)
            failed.error!!.code.assert().describedAs(thrown).isEqualTo(ResultCodes.SUBSCRIPTION_PARKED)
            stock.decided.assert().doesNotContain(failed.commandId)
            node.parkedItem()!!.entry.reason.assert().contains(thrown).doesNotContain("secret-host")
            stockFailure = null
            node.parked.retry(intakeId, ITEM.ref(TENANT, "i"))
            eventually { failed.commandId in stock.decided }
            eventually { node.parkedItem() == null }
        }
    }

    /** An authorizer that hangs is ended by the intake's timeout of an attempt, and the command parked, not settled. */
    @Test
    fun `a command whose authorizer hangs is parked once its attempts time out`(): Unit = runBlocking {
        val node = stockNode(failing, options = { options ->
            val subscription = options.subscription
            options.copyWith(
                subscription = subscription.copyWith(retry = subscription.retry.copyWith(timeout = 100.milliseconds)),
            )
        })
        stockFailure = { awaitCancellation() }
        salesNode().gateway.execute(reserve(wait = WaitPlan.ACCEPTED))
        eventually { node.parkedItem() != null }
        node.parkedItem()!!.entry.reason.assert().contains(HandlerTimeoutException::class.java.name)
        askedOf(clerk).assert().isEqualTo(ATTEMPTS)
        stock.decided.assert().isEmpty()
    }

    data class Fill(val amount: Int)
    data class Filled(val amount: Int)

    /** A stock wallet, whose id is its owner's. */
    private val walletModel = aggregate<Any>(STOCK, "wallet") {
        id(AggregateIdSource.OWNER)
        initial { Any() }
        decide<Fill>(Creation.ALLOWED) { _, body -> Decision.events(Filled(body.amount)) }
        evolve<Filled> { }
    }

    /** The stock's Manifest with [walletModel], whose id is its owner's. */
    private val withWallet: Manifest = stockManifest().let { manifest ->
        val wallet = AggregateManifest(
            "wallet",
            state = StateManifest(Manifest.schemaRef("$STOCK.wallet")),
            commands = listOf(
                CommandManifest("Fill", schema = Manifest.schemaRef("$STOCK.wallet.Fill"), creation = Creation.ALLOWED),
            ) + Lifecycle.COMMANDS.keys.filterNot { it.endsWith("TransferOwner") } // its owner is its id
                .map { SystemCommands.lifecycle(STOCK, "wallet", it) },
            events = listOf(EventManifest("Filled", schema = Manifest.schemaRef("$STOCK.wallet.Filled"))),
            idSource = AggregateIdSource.OWNER,
        )
        manifest.copyWith(
            contexts = manifest.contexts.map { it.copyWith(aggregates = it.aggregates + wallet) },
            defs = manifest.defs + mapOf(
                "$STOCK.wallet" to mapOf("type" to "object", CLASS_KEYWORD to "walletState"),
                "$STOCK.wallet.Fill" to mapOf("type" to "object", CLASS_KEYWORD to Fill::class.java.name),
                "$STOCK.wallet.Filled" to mapOf("type" to "object", CLASS_KEYWORD to Filled::class.java.name),
            ),
        )
    }

    /**
     * The ref the serving node's authorizer is asked about is the one the relaying node decided and wrote: for a type
     * whose body names its aggregate (`Restock`, `@AggregateId`), the body's id; for a type whose id is its owner's, the
     * caller's owner; a relayed lifecycle command is asked about as the system command it is. The streaming form of a
     * denial ends with it, REJECTED at the serving context's COMMITTED.
     */
    @Test
    fun `the authorizer is asked about the ref the relaying node decided, and a streamed denial ends with it`(): Unit =
        runBlocking {
            stockNode(authorizer("stock") { _, _ -> DENIAL }, listOf(stock.model, walletModel), withWallet)
            val sales = salesNode(stockContract = withWallet)
            val unaddressed = AggregateRef.UNASSIGNED
            listOf(
                ServerCommandRequest.of(Restock("i-1", 1), ITEM.ref(TENANT, unaddressed), caller = clerk),
                ServerCommandRequest.of(Fill(1), WALLET.ref(TENANT, unaddressed), caller = clerk),
                ServerCommandRequest.of(DeleteAggregate(), ITEM.ref(TENANT, "i"), caller = clerk),
            ).forEach { sales.gateway.execute(it).assertRefused(DENIAL.code, DENIAL.message) }
            val streamed = sales.gateway.send(reserve()).toList()
            streamed.last().assertRefused(DENIAL.code, DENIAL.message)
            streamed.last().hop.assert().isEqualTo(Hop.accepted(STOCK))
            asked.filter { it.first == "stock" }.map { (_, _, action) -> action.ref to action.type.name }
                .assert().containsExactly(
                    ITEM.ref(TENANT, "i-1") to "stock.item.Restock",
                    WALLET.ref(TENANT, "clerk") to "stock.wallet.Fill",
                    ITEM.ref(TENANT, "i") to "wow.lifecycle.DeleteAggregate",
                    ITEM.ref(TENANT, "i") to "stock.item.Reserve",
                )
            stock.decided.assert().isEmpty()
        }

    private companion object {
        val WALLET = AggregateType(STOCK, "wallet")

        const val PARTITIONS = 4

        /** The attempts of the intake's budget ([fastNodeOptions]). */
        const val ATTEMPTS = 3
        const val COMMANDS = PREFIX + "wow.stock.commands"

        val DENIAL: Authorization.Denied =
            Authorization.Denied.of("Only a clerk of the warehouse reserves.", "stock.warehouse-only")
        val VOUCHED: Authorization.Denied = Authorization.Denied.of("A vouched caller is not evaluated here.")
    }
}
