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
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A command topic whose producer cannot hand a record over (#7496): Kafka's `send` blocks its thread while it has no
 * metadata for the topic or its buffer is full, up to `max.block.ms` (60 seconds), and a coroutine that hands the
 * record over inside `withContext`, as `KafkaTopicProducer` does, is not released by a cancellation until it returns.
 * The wait's deadline still answers the command, FAILED at ACCEPTED, and releases its registration, while the hand-off
 * blocks on.
 *
 * The producer's send blocks the thread it is called on until [handOff] opens, which happens only once the answer was
 * taken. A coordinator that joined the send would block its own wait's thread there before any deadline could end it,
 * so it could not answer, and the ten seconds the test allows end with no answer; one that sends apart from the wait
 * answers at the deadline whether or not its send has started to block by then. Neither depends on how soon a thread
 * runs the send.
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
    private val waits = WaitRegistry()
    private val handOff = CountDownLatch(1)

    /** Blocks the thread its send is called on until [handOff] opens, as the client's `send` blocks its own. */
    private val blocked = object : TopicProducer {
        override suspend fun send(topic: String, messages: List<TopicMessage>) {
            handOff.await()
        }
    }

    /** A peer's command topic, written through [blocked]. */
    private val peer = object : CommandRelay {
        override val topic: String = TOPIC

        override suspend fun send(command: Command<*>, wait: WaitContext?) =
            blocked.send(TOPIC, TopicMessage.of(command.id, ByteArray(0)))
    }

    private val coordinator = WaitCoordinator(
        Executor(Kernel(InMemoryEventLog(partitions = 1))),
        waits,
        SubscriptionDirectory.NONE,
        { _, _, _ -> },
        Origin("shop-service", "node-1", "127.0.0.1:9090"),
        topicRouter = TopicRouter(setOf(order.type), TOPIC, 1, blocked),
    )

    private fun command(plan: WaitPlan, timeout: Duration = 500.milliseconds) =
        Command("c-1", "r-1", order.type.ref("t", "o-1"), Place(3), wait = plan.within(timeout))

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
        val function = FunctionInfo(FunctionKind.COMMAND, "shop", "order", "Place")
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
        val function = FunctionInfo(FunctionKind.COMMAND, "shop", "order", "Place")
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

    private companion object {
        const val TOPIC = "wow.shop.commands"
    }
}
