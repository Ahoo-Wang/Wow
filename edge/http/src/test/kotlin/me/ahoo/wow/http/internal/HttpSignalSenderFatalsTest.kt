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

package me.ahoo.wow.http.internal

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.runtime.cluster.ClusterChannelHandler
import me.ahoo.wow.runtime.cluster.ForwardReply
import me.ahoo.wow.runtime.cluster.Refusal
import me.ahoo.wow.runtime.wait.OriginResolver
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedEvent.SignalDropped.Reason
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.net.http.HttpClient
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * What [HttpSignalSender] does with a failure that is no exception: a fatal error reaches the handler of the context
 * the sender runs in, any other error drops its signals as an exception does, and neither leaves an origin's queue
 * stuck.
 */
class HttpSignalSenderFatalsTest {
    private val received = CopyOnWriteArrayList<WaitSignal>()
    private val refusing = ClusterChannelHandler { ForwardReply.refused(Refusal.NOT_OWNER) }
    private val server = InternalServer(internalRoutes(refusing, { received += it }))
    private val escaped = CopyOnWriteArrayList<Throwable>()
    private val drops = CopyOnWriteArrayList<Reason>()
    private val senders = CopyOnWriteArrayList<HttpSignalSender>()
    private val logger = LoggerFactory.getLogger(HttpSignalSender::class.java) as Logger
    private val logged = ListAppender<ILoggingEvent>()
    private var level: Level? = null

    @BeforeEach
    fun capture() {
        level = logger.level
        logger.level = Level.DEBUG
        logged.start()
        logger.addAppender(logged)
    }

    @AfterEach
    fun close() {
        logger.detachAppender(logged)
        logger.level = level
        senders.forEach { it.close() }
        server.close()
    }

    private fun sender(
        client: HttpClient = InternalHttp.client(),
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
        origins: OriginResolver = OriginResolver { server.address },
    ) = HttpSignalSender(
        client = client,
        observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                if (event is ObservedEvent.SignalDropped) drops += event.reason
            }
        },
        options = HttpSignalSenderOptions(maxAttempts = 1),
        context = dispatcher + CoroutineExceptionHandler { _, failure -> escaped += failure },
        origins = origins,
    ).also { senders += it }

    /** Resolves to the server, but for the first time, which fails with [failure]. */
    private fun failingOnce(failure: Throwable): OriginResolver {
        val first = AtomicBoolean(true)
        return OriginResolver { if (first.getAndSet(false)) throw failure else server.address }
    }

    private fun failingClient(failure: Throwable): HttpClient = mockk {
        every { sendAsync<Any>(any(), any()) } throws failure
    }

    private fun origin() = Origin("bank-service", "node-1")

    private fun signal(n: Int) = WaitSignal(waitId = "w-$n", result = committed("c-$n"))

    @Test
    fun `a fatal error of the resolver drops the batch, reaches the handler, and the sender goes on`(): Unit =
        runBlocking {
            val sender = sender(origins = failingOnce(OutOfMemoryError("resolve")))
            sender.send(origin(), signal(1), deadline())
            eventually { escaped.isNotEmpty() }
            escaped.single().assert().isInstanceOf(OutOfMemoryError::class.java)
            drops.assert().containsExactly(Reason.CLOSED)

            sender.send(origin(), signal(2), deadline())
            eventually { received.isNotEmpty() }
            received.assert().containsExactly(signal(2))
        }

    @Test
    fun `a fatal error wrapped in another failure is thrown on as itself`(): Unit = runBlocking {
        val failure = IllegalStateException("wrapping", OutOfMemoryError("wrapped"))
        sender(origins = failingOnce(failure)).send(origin(), signal(1), deadline())
        eventually { escaped.isNotEmpty() }
        escaped.single().assert().isInstanceOf(OutOfMemoryError::class.java)
    }

    @Test
    fun `an error of the resolver that is not fatal drops the signal as failed and reaches no handler`(): Unit =
        runBlocking {
            val sender = sender(origins = failingOnce(NotImplementedError("resolve")))
            sender.send(origin(), signal(1), deadline())
            eventually { drops.isNotEmpty() }
            drops.assert().containsExactly(Reason.FAILED)
            escaped.assert().isEmpty()
        }

    @Test
    fun `a fatal error of a request drops the batch and reaches the handler`(): Unit = runBlocking {
        sender(client = failingClient(OutOfMemoryError("send"))).send(origin(), signal(1), deadline())
        eventually { escaped.isNotEmpty() }
        escaped.single().assert().isInstanceOf(OutOfMemoryError::class.java)
        drops.assert().containsExactly(Reason.CLOSED)
    }

    @Test
    fun `an error of a request that is not fatal drops the signal as failed, naming its class alone`(): Unit =
        runBlocking {
            val sender = sender(client = failingClient(LinkageError(MARKER)))
            sender.send(origin(), signal(1), deadline())
            eventually { logged.list.any { it.level == Level.WARN } }
            drops.assert().containsExactly(Reason.FAILED)
            escaped.assert().isEmpty()
            val warning = logged.list.single { it.level == Level.WARN }.formattedMessage
            warning.assert().contains("java.lang.LinkageError").doesNotContain(MARKER)
        }

    @Test
    fun `a signal that cannot be written drops as failed, quoting nothing of it`(): Unit = runBlocking {
        val unwritable = WaitSignal(
            waitId = "w-1",
            result = committed("c-1").copyWith(results = mapOf("value" to Unwritable())),
        )
        sender().send(origin(), unwritable, deadline())
        eventually { logged.list.any { it.level == Level.WARN } }
        drops.assert().containsExactly(Reason.FAILED)
        logged.list.forEach { it.formattedMessage.assert().doesNotContain(MARKER) }
        received.assert().isEmpty()
    }

    @Test
    fun `an outbox a fatal error ends drops what it holds, and the next signal opens another`(): Unit = runBlocking {
        lateinit var sender: HttpSignalSender
        // The first dispatch starts the outbox, the second the delivery of its first batch.
        val dispatcher = FailingDispatch(failing = 2) {
            runBlocking { sender.send(origin(), signal(2), deadline()) }
        }
        sender = sender(dispatcher = dispatcher)
        sender.send(origin(), signal(1), deadline())
        dispatcher.start()
        eventually { escaped.isNotEmpty() && drops.size == 2 }
        escaped.forEach { it.assert().isInstanceOf(OutOfMemoryError::class.java) }
        // Both the batch in hand whose launch threw and the signal queued behind it are counted as CLOSED.
        drops.assert().containsExactly(Reason.CLOSED, Reason.CLOSED)
        sender.dropped.assert().isEqualTo(2L)

        sender.send(origin(), signal(3), deadline())
        eventually { received.isNotEmpty() }
        received.assert().containsExactly(signal(3))
    }

    @Test
    fun `a fatal error on a mixed batch counts expired signals once and drops only live signals as closed`(): Unit =
        runBlocking {
            val sender = sender(client = failingClient(OutOfMemoryError("mixed")))
            sender.sendAll(origin(), listOf(signal(1), signal(2)), deadline = System.currentTimeMillis() - 1)
            eventually { drops.size == 2 }
            drops.assert().containsExactly(Reason.EXPIRED, Reason.EXPIRED)
            drops.clear()

            // Enqueue an expired signal and a live signal into one batch: expired is EXPIRED, live is CLOSED once.
            val gate = FailingDispatch(failing = 99) {}
            val batched = sender(client = failingClient(OutOfMemoryError("mixed-live")), dispatcher = gate)
            batched.send(origin(), signal(1), deadline = System.currentTimeMillis() - 1)
            batched.send(origin(), signal(2), deadline = deadline())
            gate.start()
            eventually { escaped.isNotEmpty() && drops.size == 2 }
            drops.assert().containsExactly(Reason.EXPIRED, Reason.CLOSED)
            batched.dropped.assert().isEqualTo(2L)
        }

    /**
     * A dispatcher that holds its first task until [start], so that the outbox finds its first signal queued rather
     * than waiting for it, and whose [failing]th dispatch runs [before], then fails with an [OutOfMemoryError].
     */
    private class FailingDispatch(
        private val failing: Int,
        private val before: () -> Unit,
    ) : CoroutineDispatcher() {
        private val dispatches = AtomicInteger()
        private lateinit var first: Runnable

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            val count = dispatches.incrementAndGet()
            if (count == failing) {
                before()
                throw OutOfMemoryError("dispatch")
            }
            if (count == 1) first = block else Dispatchers.Default.dispatch(context, block)
        }

        fun start() = Dispatchers.Default.dispatch(EmptyCoroutineContext, first)
    }

    /** A value no signal can be written with: reading it fails, naming what a signal may hold. */
    private class Unwritable {
        val value: String
            get() = error(MARKER)
    }

    private companion object {
        const val MARKER = "SECRETTOKEN4711"
    }
}
