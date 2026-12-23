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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalCommand
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.CommandValidator
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.binding.aggregateManifest
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.cluster.TopicRouter
import me.ahoo.wow.runtime.node.AdmissionPlugins
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TopicProducer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The topic router (design 02 §2; decisions D15, D143) over [InMemoryTopics]: the commands admitted for a type routed
 * through Kafka are written to the context's command topic, in their log partition, and accepted once the broker
 * acknowledged them; the owner of the partition executes them from there, signalling the later hops to the node that
 * admitted them; and a command accepted by a node that dies at once is still committed by the next owner.
 */
class TopicRouterTest {
    private val topics = InMemoryTopics(1).also { it.create(COMMANDS, PARTITIONS) }
    private val channel = LoopbackClusterChannel()
    private val nodes = CopyOnWriteArrayList<ServiceNode>()
    private val backends = InMemoryBackends(PARTITIONS)

    @AfterEach
    fun stop(): Unit = runBlocking {
        nodes.forEach { runCatching { it.stop() } }
    }

    private fun stockNode(
        name: String = "stock-1",
        stock: StockItems = StockItems(),
        producer: TopicProducer = topics,
        stores: BackendFactory = backends,
        model: AggregateModel<*> = stock.model,
        manifest: Manifest = stockManifest(),
        admission: AdmissionPlugins = AdmissionPlugins(),
    ): ServiceNode = ServiceNode(
        STOCK_SERVICE,
        name,
        "$name.internal:9090",
        listOf(model),
        manifest,
        stores,
        channel,
        options = fastNodeOptions().copyWith(topicRouted = setOf(ITEM)),
        admission = admission,
        topics = SourceTopics(topics, PREFIX, producer),
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
    }

    private fun reserve(item: String, quantity: Int = 1, wait: WaitPlan? = WaitPlan.ACCEPTED, requestId: String? = null) =
        ServerCommandRequest(
            STOCK,
            "item",
            "Reserve",
            CommandBody.of("""{"quantity":$quantity}"""),
            aggregateId = item,
            requestId = requestId,
            wait = wait,
        )

    /** A recount of an item, which only the service's own code sends. */
    @InternalCommand
    data class Recount(val quantity: Int)

    /**
     * #7676: the service's own internal command on a topic-routed type, sent by its in-process client as the default
     * caller (the anonymous one), goes through the service's own topic and runs at its own intake: the record is the
     * service's own, which no relaying node marked, so the intake does not answer it as a relayed caller's request.
     */
    @Test
    fun `the service's own internal command on a topic-routed type should run at its own intake`(): Unit =
        runBlocking {
            val counted = CopyOnWriteArrayList<String>()
            val model = aggregate<ItemState>(STOCK, "item") {
                initial { ItemState() }
                decide<Recount>(Creation.ALLOWED) { _, body ->
                    counted += command.id
                    Decision.events(Reserved(body.quantity))
                }
                evolve<Reserved> { reserved += it.quantity }
            }
            val item = aggregateManifest("item", listOf("Recount" to Creation.ALLOWED), listOf("Reserved"), STOCK)
            val manifest = Manifest(
                service = ServiceInfo(STOCK_SERVICE),
                contexts = listOf(
                    ContextManifest(
                        STOCK,
                        aggregates = listOf(
                            item.copyWith(
                                commands = item.commands.map {
                                    if (it.name == "Recount") it.copyWith(internal = true) else it
                                },
                            ),
                        ),
                    ),
                ),
            )
            val node = stockNode(model = model, manifest = manifest).also { it.start() }
            fun recount(item: String, wait: WaitPlan, caller: Caller = Caller.ANONYMOUS) = ServerCommandRequest(
                STOCK,
                "item",
                "Recount",
                CommandBody.of("""{"quantity":1}"""),
                caller = caller,
                aggregateId = item,
                wait = wait,
            )
            val accepted = node.gateway.execute(recount("i-1", WaitPlan.ACCEPTED))
            accepted.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            eventually { accepted.commandId in counted }
            val committed = node.gateway.execute(recount("i-2", WaitPlan.COMMITTED.within(10.seconds)))
            committed.status.assert().describedAs(committed.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            counted.assert().contains(committed.commandId)
            // The same with a caller the service's own code authenticated: who wrote the record decides, not its caller.
            val alice = Caller.of("acme", Scope("alice"), "alice")
            val asAlice = node.gateway.execute(recount("i-3", WaitPlan.COMMITTED.within(10.seconds), alice))
            asAlice.status.assert().describedAs(asAlice.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            counted.assert().contains(asAlice.commandId)
        }

    @Test
    fun `an accepted command should be on the command topic before it is answered, then executed by the owner`(): Unit =
        runBlocking {
            val stock = StockItems().apply { broken = false }
            val node = stockNode(stock = stock).also { it.start() }
            // The context takes the commands of its topic without wow.kafka.command-intake.
            node.context(STOCK).intake.assert().isNotNull()
            val result = node.gateway.execute(reserve("i-1"))
            result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            result.hop.assert().isEqualTo(Hop.accepted(STOCK))
            val message = topics.messages(COMMANDS).single()
            val envelope = EnvelopeCodec.decode(message.value)
            CommandMessages.commandOf(envelope).id.assert().isEqualTo(result.commandId)
            envelope.transport.assert().isNull()
            message.key.assert().isEqualTo(ITEM.ref(result.ref.tenantId, "i-1").toString())
            eventually { result.commandId in stock.decided }
        }

    /**
     * A client's `{"quantity":1}` admitted by a topic-routed node of release N+1, its `Reserve` read into [model]'s
     * class [type], and the record it sends read by an intake of release N: the record's body, and what that decided.
     */
    private suspend fun throughTopic(model: AggregateModel<*>, type: Class<*>): Pair<String, List<String>> {
        // The node sends to the topic a release N intake reads; its own intake reads the other.
        val sent = InMemoryTopics(1).also { it.create(COMMANDS, PARTITIONS) }
        val node = stockNode(producer = sent, model = model, manifest = withReserveOf(stockManifest(), type))
            .also { it.start() }
        node.gateway.execute(reserve("i-p")).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        val wire = CommandMessages.commandOf(EnvelopeCodec.decode(sent.messages(COMMANDS).single().value))
        val stock = StockItems().apply { broken = false }
        CommandIntake(
            STOCK,
            listOf(stock.model),
            node.context(STOCK).coordinator,
            SourceTopics(topics, PREFIX, topics, intake = true),
            admissionOf(),
        ).execute(wire, null)
        return wire.body.toString() to stock.decided.toList()
    }

    @Test
    fun `the command topic carries a nullable property nobody set as null, which an intake of release N commits`():
        Unit = runBlocking {
        val (body, decided) = throughTopic(newerItems<NotedReserve>(), NotedReserve::class.java)

        body.assert().isEqualTo("""{"quantity":1,"note":null}""")
        decided.assert().hasSize(1)
    }

    @Test
    fun `the command topic carries a default nobody set, which an intake of release N refuses`(): Unit = runBlocking {
        val (body, decided) = throughTopic(newerItems<PrioritisedReserve>(), PrioritisedReserve::class.java)

        body.assert().isEqualTo("""{"quantity":1,"priority":0}""")
        decided.assert().isEmpty()
    }

    @Test
    fun `a longer wait should go on with the signals of the owner that executed it`(): Unit = runBlocking {
        val stock = StockItems().apply { broken = false }
        val node = stockNode(stock = stock).also { it.start() }
        val results = node.gateway.send(reserve("i-2", wait = WaitPlan.COMMITTED.within(10.seconds))).toList()
        results.map { it.hop.stage }.assert().containsExactly(Stage.COMMITTED)
        val committed = results.single()
        committed.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        committed.version.assert().isEqualTo(1)
        // The command went through the topic with the wait's context, without its ACCEPTED hop.
        val envelope = EnvelopeCodec.decode(topics.messages(COMMANDS).single().value)
        envelope.transport!!.wait!!.remaining.assert().containsExactly(Hop.committed(STOCK))
        // A rejection comes back as the owner's signal too.
        val rejected = node.gateway.execute(reserve("i-3", AVAILABLE + 1, WaitPlan.COMMITTED.within(10.seconds)))
        rejected.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        rejected.error!!.code.assert().isEqualTo(INSUFFICIENT)
        rejected.hop.assert().isEqualTo(Hop.committed(STOCK))
    }

    /**
     * #10749: a command committed and its answer was lost; while its retry waits on the topic, a date it names passes.
     * The intake refuses it before the kernel looks the request id up, so at ACCEPTED, which tells the client nothing
     * of the first attempt: at COMMITTED it would take a new id, and carry the command out twice.
     */
    @Test
    fun `a retry the intake refuses, of a command that committed, should end its wait at once at ACCEPTED`(): Unit =
        runBlocking {
            val stock = StockItems().apply { broken = false }
            // The gateway and the intake check the first attempt, then the gateway the retry; the intake comes too late.
            val checks = AtomicInteger()
            val inTime = CommandValidator {
                if (checks.incrementAndGet() <= 3) emptyList() else listOf(Violation("until", "future", "is past"))
            }
            val node = stockNode(stock = stock, admission = AdmissionPlugins(validators = listOf(inTime)))
                .also { it.start() }
            val wait = WaitPlan.COMMITTED.within(10.seconds)
            node.gateway.execute(reserve("i-7", wait = wait, requestId = "r-7"))
                .status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)

            val retried = node.gateway.execute(reserve("i-7", wait = wait, requestId = "r-7"))

            retried.error?.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
            retried.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            retried.hop.assert().isEqualTo(Hop.accepted(STOCK))
            stock.decided.assert().hasSize(1)
        }

    @Test
    fun `a command the broker does not acknowledge should fail at ACCEPTED`(): Unit = runBlocking {
        val stock = StockItems()
        val node = stockNode(stock = stock).also { it.start() }
        topics.failure = IllegalStateException("The broker is down.")
        val accepted = node.gateway.execute(reserve("i-4"))
        accepted.status.assert().isEqualTo(CommandResult.Status.FAILED)
        accepted.hop.assert().isEqualTo(Hop.accepted(STOCK))
        accepted.error!!.code.assert().isEqualTo(ResultCodes.UNKNOWN)
        accepted.error!!.message.assert().doesNotContain("The broker is down.").contains("same request id")
        val waited = node.gateway.execute(reserve("i-4", wait = WaitPlan.COMMITTED.within(10.seconds)))
        waited.status.assert().isEqualTo(CommandResult.Status.FAILED)
        waited.hop.assert().isEqualTo(Hop.accepted(STOCK))
        topics.failure = null
        topics.messages(COMMANDS).assert().isEmpty()
        stock.decided.assert().isEmpty()
    }

    @Test
    fun `a broker that does not acknowledge within the wait's timeout should time the wait out at ACCEPTED`(): Unit =
        runBlocking {
            val never = CompletableDeferred<Unit>()
            val stuck = object : TopicProducer {
                override suspend fun send(topic: String, messages: List<TopicMessage>) = never.await()
            }
            val node = stockNode(producer = stuck).also { it.start() }
            listOf(WaitPlan.ACCEPTED, WaitPlan.COMMITTED).forEach { plan ->
                val result = node.gateway.execute(reserve("i-5", wait = plan.within(100.milliseconds)))
                result.status.assert().isEqualTo(CommandResult.Status.FAILED)
                result.hop.assert().isEqualTo(Hop.accepted(STOCK))
                result.error!!.code.assert().isEqualTo(ResultCodes.WAIT_TIMEOUT)
            }
        }

    @Test
    fun `every command accepted by a node that dies at once should still be committed`(): Unit = runBlocking {
        // The first node accepts the commands, but dies before it executes any: its decisions wait on a gate, and
        // once it is killed nothing it does reaches the stores any more, as for a process that is gone.
        val doomed = StockItems().apply { broken = false }
        val killed = Killable(backends)
        val first = stockNode("stock-1", doomed, stores = killed).also { it.start() }
        val ids = (0 until COMMANDS_SENT).map { "i-k$it" }
        ids.forEach { doomed.gates[it] = CompletableDeferred() }
        val accepted = ids.map { first.gateway.execute(reserve(it)) }
        accepted.map { it.status }.toSet().assert().containsExactly(CommandResult.Status.SUCCEEDED)
        killed.kill()
        channel.unbind(first.address)
        doomed.gates.values.forEach { it.completeExceptionally(IllegalStateException("The node is gone.")) }
        // The next owner takes the partitions once the dead node's leases expire, and executes every command from
        // the checkpoint the dead node never moved.
        val survivor = StockItems().apply { broken = false }
        stockNode("stock-2", survivor).start()
        // A command is decided before its events are appended: wait for the commits, not for the decisions.
        val log = backends.backends(STOCK).log
        eventually(30.seconds) { accepted.none { log.read(it.ref).toList().isEmpty() } }
        accepted.forEach { result ->
            val streams = log.read(result.ref).toList()
            streams.single().commandId.assert().isEqualTo(result.commandId)
        }
        survivor.decided.toSet().assert().isEqualTo(accepted.map { it.commandId }.toSet())
        doomed.decided.assert().isEmpty()
    }

    @Test
    fun `the topic router should need a producer and a type the node serves`() {
        assertThrows<WowConfigurationException> {
            ServiceNode(
                STOCK_SERVICE,
                "stock-x",
                "stock-x.internal:9090",
                listOf(StockItems().model),
                stockManifest(),
                backends,
                channel,
                options = fastNodeOptions().copyWith(topicRouted = setOf(ORDER)),
                topics = SourceTopics(topics, PREFIX, topics),
            )
        }.message.assert().contains("does not serve")
        assertThrows<WowConfigurationException> {
            ServiceNode(
                STOCK_SERVICE,
                "stock-x",
                "stock-x.internal:9090",
                listOf(StockItems().model),
                stockManifest(),
                backends,
                channel,
                options = fastNodeOptions().copyWith(topicRouted = setOf(ITEM)),
                topics = SourceTopics(topics, PREFIX),
            )
        }.message.assert().contains("no command transport")
        assertThrows<IllegalArgumentException> { TopicRouter(emptySet(), COMMANDS, PARTITIONS, topics) }
        assertThrows<IllegalArgumentException> { TopicRouter(setOf(ITEM, ORDER), COMMANDS, PARTITIONS, topics) }
        assertThrows<IllegalArgumentException> { TopicRouter(setOf(ITEM), COMMANDS, 0, topics) }
        TopicRouter(setOf(ITEM), COMMANDS, PARTITIONS, topics).routes(ORDER).assert().isFalse()
    }

    /**
     * The stores of [backends], until [kill]: from then on every call to the log, checkpoints, leases and ledger
     * fails, as when the process that held them is gone.
     */
    private class Killable(private val backends: BackendFactory) : BackendFactory {
        @Volatile
        private var killed = false

        fun kill() {
            killed = true
        }

        override fun backends(context: String): ContextBackends {
            val stores = backends.backends(context)
            return stores.copyWith(
                log = killable(stores.log, EventLog::class.java),
                checkpoints = killable(stores.checkpoints, CheckpointStore::class.java),
                leases = killable(stores.leases, LeaseStore::class.java),
                ledger = killable(stores.ledger, FailureLedger::class.java),
            )
        }

        private fun <T : Any> killable(store: T, type: Class<T>): T = type.cast(
            Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
                check(!killed) { "The node is gone." }
                try {
                    method.invoke(store, *(args ?: emptyArray()))
                } catch (failure: InvocationTargetException) {
                    throw failure.targetException
                }
            },
        )
    }

    private companion object {
        const val PARTITIONS = 4
        const val COMMANDS_SENT = 12
        const val COMMANDS = PREFIX + "wow.stock.commands"
    }
}
