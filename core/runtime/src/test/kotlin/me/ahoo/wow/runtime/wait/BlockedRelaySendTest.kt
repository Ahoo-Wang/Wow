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

package me.ahoo.wow.runtime.wait

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.cluster.TopicRouter
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TopicProducer
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A command topic whose producer cannot hand a record over (#7496): Kafka's `send` blocks its thread while it has no
 * metadata for the topic or its buffer is full, up to `max.block.ms` (60 seconds), and [RelayedSends] runs the send
 * apart from its waiter without cancelling it so the wait's deadline answers the command at once, FAILED at ACCEPTED,
 * and releases its registration, while the hand-off finishes on its own.
 *
 * The producer's send blocks the thread it is called on until [handOff] opens, which happens only once the answer was
 * taken. A coordinator that joined the send would block its own wait's thread there before any deadline could end it,
 * so it could not answer, and the ten seconds the test allows end with no answer; one that sends apart from the wait
 * answers at the deadline whether or not its send has started to block by then. Neither depends on how soon a thread
 * runs the send.
 *
 * In-flight command-topic sends (including those left behind after their waits end) are bounded by the waits' own limit,
 * at which a command for a command topic is refused as busy at once and a local one is not, and one that fails once its
 * wait ended is logged.
 */
class BlockedRelaySendTest {
    data class Place(val items: Int)
    data class Placed(val items: Int)
    class Order {
        var items = 0
    }

    private val order = aggregate<Order>("shop", "order") {
        initial { Order() }
        decide<Place>(Creation.ALLOWED) { _, body -> Decision.events(Placed(body.items)) }
        evolve<Placed> { items = it.items }
    }

    /** An aggregate no command topic routes: its commands run on this node. */
    private val cart = aggregate<Order>("shop", "cart") {
        initial { Order() }
        decide<Place>(Creation.ALLOWED) { _, body -> Decision.events(Placed(body.items)) }
        evolve<Placed> { items = it.items }
    }
    private val waits = WaitRegistry()
    private val handOff = CountDownLatch(1)

    /** The sends handed to [blocked]. */
    private val sends = AtomicInteger()

    /** Blocks the thread its send is called on until [handOff] opens, as the client's `send` blocks its own. */
    private val blocked = object : TopicProducer {
        override suspend fun send(topic: String, messages: List<TopicMessage>) {
            sends.incrementAndGet()
            handOff.await()
        }
    }

    /** A peer's command topic, written through [producer]. */
    private fun peerOf(producer: TopicProducer) = object : CommandRelay {
        override val topic: String = TOPIC

        override suspend fun send(command: Command<*>, wait: WaitContext?) =
            producer.send(TOPIC, TopicMessage.of(command.id, ByteArray(0), partition = 0))
    }

    private val peer = peerOf(blocked)

    private fun coordinatorOf(options: WaitOptions = WaitOptions()) = WaitCoordinator(
        Executor(Kernel(InMemoryEventLog(partitions = 1))),
        waits,
        SubscriptionDirectory.NONE,
        { _, _, _ -> },
        Origin("shop-service", "node-1"),
        options,
        topicRouter = TopicRouter(setOf(order.type), TOPIC, 1, blocked),
    )

    private val coordinator = coordinatorOf()
    private val function = FunctionInfo(FunctionKind.COMMAND, "shop", "order", "Place")

    private fun command(plan: WaitPlan, timeout: Duration = 500.milliseconds, id: String = "c-1") =
        Command(id, "r-$id", order.type.ref("t", "o-1"), Place(3), wait = plan.within(timeout))

    /** How many waits were registered once the answer was taken, the hand-off still blocked. */
    private var registeredAtAnswer = -1

    /** [answer] taken while the hand-off blocks, then the hand-off released and the coordinator joined. */
    private suspend fun answeredWhileBlocked(answer: Deferred<CommandResult>): CommandResult? = try {
        withTimeoutOrNull(10.seconds) { answer.await() }.also { registeredAtAnswer = waits.size }
    } finally {
        handOff.countDown()
        withTimeout(10.seconds) {
            answer.await()
            coordinator.join()
        }
        coordinator.close()
    }

    private fun CommandResult?.timedOutAtAccepted() {
        assert().describedAs("answered while its hand-off still blocks").isNotNull()
        this!!.status.assert().isEqualTo(CommandResult.Status.FAILED)
        error!!.code.assert().isEqualTo(ResultCodes.WAIT_TIMEOUT)
        hop.assert().isEqualTo(Hop.accepted("shop"))
    }

    // Each call runs off the test's thread, which a coordinator that joined the send would otherwise block.
    @Test
    fun `a relayed command whose hand-off blocks past its deadline is answered at the deadline, its wait released`():
        Unit = runBlocking {
        val result = answeredWhileBlocked(
            async(Dispatchers.Default) { coordinator.executeRelayed(command(WaitPlan.COMMITTED), function, peer) },
        )
        result.timedOutAtAccepted()
        registeredAtAnswer.assert().describedAs("waits registered once it was answered").isZero()
    }

    @Test
    fun `a command routed through the topic whose hand-off blocks is answered at its deadline`(): Unit = runBlocking {
        val result =
            answeredWhileBlocked(async(Dispatchers.Default) { coordinator.execute(order, command(WaitPlan.COMMITTED)) })
        result.timedOutAtAccepted()
        registeredAtAnswer.assert().describedAs("waits registered once it was answered").isZero()
    }

    @Test
    fun `a command answered at ACCEPTED whose hand-off blocks is answered at its deadline`(): Unit = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default)
        val result = answeredWhileBlocked(
            async(Dispatchers.Default) { coordinator.accept(order, command(WaitPlan.ACCEPTED), scope) },
        )
        result.timedOutAtAccepted()
    }

    @Test
    fun `a caller cancelled while its relayed hand-off blocks leaves at once, its wait released`(): Unit = runBlocking {
        val calling = async(Dispatchers.Default) {
            coordinator.executeRelayed(command(WaitPlan.COMMITTED, timeout = 1.minutes), function, peer)
        }
        try {
            eventually { waits.size == 1 }
            // Cancelled long before its deadline: a caller joined to the send would wait for the hand-off to return.
            val left = withTimeoutOrNull(10.seconds) { calling.cancelAndJoin() }
            left.assert().describedAs("left while its hand-off still blocks").isNotNull()
            waits.size.assert().isZero()
        } finally {
            handOff.countDown()
            withTimeout(10.seconds) { coordinator.join() }
            coordinator.close()
        }
    }

    @Test
    fun `at the node's limit of sends left behind, a relayed command is answered busy at once, and a local one runs`():
        Unit = runBlocking {
        // The waits' limit, one here, bounds the sends whose waits ended before the broker answered (#7496 review).
        val capped = coordinatorOf(WaitOptions(maxRegistered = 1))
        try {
            val left = withTimeout(10.seconds) {
                async(Dispatchers.Default) { capped.executeRelayed(command(WaitPlan.COMMITTED), function, peer) }
                    .await()
            }
            left.timedOutAtAccepted()
            waits.sendsInFlight.assert().isEqualTo(1)

            // Its wait has a minute: answered within the test's bound only if no send blocks it.
            val refused = withTimeoutOrNull(10.seconds) {
                async(Dispatchers.Default) {
                    capped.executeRelayed(command(WaitPlan.COMMITTED, 1.minutes, "c-2"), function, peer)
                }.await()
            }
            refused.assert().describedAs("answered at once").isNotNull()
            refused!!.status.assert().isEqualTo(CommandResult.Status.FAILED)
            refused.error!!.code.assert().isEqualTo(ResultCodes.BUSY)
            refused.hop.assert().isEqualTo(Hop.accepted("shop"))
            sends.get().assert().describedAs("sends started").isEqualTo(1)

            // A command no topic routes is not refused for the topic's sends.
            val local = Command("k-1", "k-1", cart.type.ref("t", "k-1"), Place(1), wait = WaitPlan.COMMITTED)
            val committed = withTimeout(10.seconds) { capped.execute(cart, local) }
            committed.status.assert().describedAs("${committed.error}").isEqualTo(CommandResult.Status.SUCCEEDED)

            // Once the left send returns, a relayed command is sent again.
            handOff.countDown()
            eventually { waits.sendsInFlight == 0 }
            val accepted = withTimeout(10.seconds) {
                capped.acceptRelayed(command(WaitPlan.ACCEPTED, id = "c-3"), function, peer)
            }
            accepted.status.assert().describedAs("${accepted.error}").isEqualTo(CommandResult.Status.SUCCEEDED)
            sends.get().assert().isEqualTo(2)
        } finally {
            handOff.countDown()
            withTimeout(10.seconds) { capped.join() }
            capped.close()
            coordinator.close()
        }
    }

    @Test
    fun `a send left behind that fails is logged once it ends`(): Unit = runBlocking {
        // #7496 review: its waiter had gone, so nobody else would read the failure.
        val refusing = object : TopicProducer {
            override suspend fun send(topic: String, messages: List<TopicMessage>) {
                handOff.await()
                throw IllegalStateException("The broker refused the connection.")
            }
        }
        val logger = LoggerFactory.getLogger(WaitCoordinator::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            val answer = withTimeout(10.seconds) {
                async(Dispatchers.Default) {
                    coordinator.executeRelayed(command(WaitPlan.COMMITTED), function, peerOf(refusing))
                }.await()
            }
            answer.timedOutAtAccepted()
            handOff.countDown()
            eventually { appender.list.any { it.level == Level.WARN && it.throwableProxy != null } }
            val logged = appender.list.single { it.level == Level.WARN }
            val ref = order.type.ref("t", "o-1")
            logged.formattedMessage.assert().isEqualTo(
                "Command c-1 on $ref was not acknowledged on $TOPIC, after its wait had ended: " +
                    "java.lang.IllegalStateException.",
            )
            logged.throwableProxy.message.assert().isEqualTo("The broker refused the connection.")
            eventually { waits.sendsInFlight == 0 }
        } finally {
            logger.detachAppender(appender)
            handOff.countDown()
            withTimeout(10.seconds) { coordinator.join() }
            coordinator.close()
        }
    }

    private class GatedRelay {
        val gates = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        val inFlight = AtomicInteger()
        val peakInFlight = AtomicInteger()
        val entered = AtomicInteger()
        val relay = object : CommandRelay {
            override val topic: String = TOPIC
            override suspend fun send(command: Command<*>, wait: WaitContext?) {
                val gate = gates.computeIfAbsent(command.id) { CompletableDeferred() }
                val active = inFlight.incrementAndGet()
                peakInFlight.accumulateAndGet(active, ::maxOf)
                entered.incrementAndGet()
                try {
                    gate.await()
                } finally {
                    inFlight.decrementAndGet()
                }
            }
        }
    }

    @Test
    fun `concurrent ACCEPTED sends reserve pre-send permits up to the limit and return permits on cancellation`():
        Unit = runBlocking {
        val limit = 2
        val gated = GatedRelay()
        val capped = coordinatorOf(WaitOptions(maxRegistered = limit))
        try {
            val first = async(Dispatchers.Default) {
                capped.acceptRelayed(command(WaitPlan.ACCEPTED, 1.minutes, "a-1"), function, gated.relay)
            }
            val second = async(Dispatchers.Default) {
                capped.acceptRelayed(command(WaitPlan.ACCEPTED, 1.minutes, "a-2"), function, gated.relay)
            }
            eventually { gated.entered.get() == limit }
            val overLimit = withTimeout(3.seconds) {
                capped.acceptRelayed(command(WaitPlan.ACCEPTED, 1.minutes, "a-3"), function, gated.relay)
            }
            overLimit.status.assert().isEqualTo(CommandResult.Status.FAILED)
            overLimit.error!!.code.assert().isEqualTo(ResultCodes.BUSY)
            gated.peakInFlight.get().assert().isEqualTo(limit)
            gated.entered.get().assert().isEqualTo(limit)

            gated.gates.getValue("a-1").cancel()
            assertThrows<CancellationException> { first.await() }
            val fourth = async(Dispatchers.Default) {
                capped.acceptRelayed(command(WaitPlan.ACCEPTED, 1.minutes, "a-4"), function, gated.relay)
            }
            eventually { gated.entered.get() == 3 }
            gated.peakInFlight.get().assert().isEqualTo(limit)
            fourth.cancelAndJoin()
            gated.gates.getValue("a-4").complete(Unit)
            gated.gates.getValue("a-2").complete(Unit)
            second.await().status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            eventually { waits.sendsInFlight == 0 }

            val throwing = object : CommandRelay {
                override val topic: String = TOPIC
                override suspend fun send(command: Command<*>, wait: WaitContext?) = error("synchronous failure")
            }
            capped.acceptRelayed(command(WaitPlan.ACCEPTED, 1.minutes, "a-err"), function, throwing)
                .error!!.code.assert().isEqualTo(ResultCodes.UNKNOWN)
            waits.sendsInFlight.assert().isZero()
            gated.gates["a-5"] = CompletableDeferred(Unit)
            withTimeout(3.seconds) {
                capped.acceptRelayed(command(WaitPlan.ACCEPTED, 1.minutes, "a-5"), function, gated.relay)
            }.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        } finally {
            gated.gates.values.forEach { it.complete(Unit) }
            withTimeout(10.seconds) { capped.join() }
            capped.close()
            coordinator.close()
        }
    }

    private companion object {
        const val TOPIC = "wow.shop.commands"
    }
}
