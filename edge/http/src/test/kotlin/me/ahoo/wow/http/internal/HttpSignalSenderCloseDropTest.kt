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

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.runtime.wait.OriginResolver
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedEvent.SignalDropped.Reason
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.buildAndAwait
import org.springframework.web.reactive.function.server.coRouter
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.Continuation
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

/**
 * [HttpSignalSender.close] accounts for every unsent signal as [Reason.CLOSED] (#8729): one still resolving its
 * origin, one waiting for a delivery permit, one whose delivery coroutine is cancelled before starting, and one
 * waiting in retry backoff.
 */
class HttpSignalSenderCloseDropTest {
    private val senders = CopyOnWriteArrayList<HttpSignalSender>()

    @AfterEach
    fun tearDown() {
        senders.forEach { it.close() }
    }

    private fun signal(n: Int) = WaitSignal(waitId = "w-$n", result = committed("c-$n"))

    private fun origin() = Origin("bank-service", "node-1")

    private fun recorder(drops: MutableList<ObservedEvent.SignalDropped>) = object : Observer {
        override fun observed(event: ObservedEvent) {
            if (event is ObservedEvent.SignalDropped) {
                drops += event
            }
        }
    }

    /** Runs coroutine continuations inline so queue handover and permit acquisition happen deterministically. */
    private open class InlineInterceptor :
        AbstractCoroutineContextElement(ContinuationInterceptor),
        ContinuationInterceptor {
        override fun <T> interceptContinuation(continuation: Continuation<T>): Continuation<T> = continuation
    }

    @Test
    fun `close drops as CLOSED a signal whose delivery is still resolving its origin`(): Unit = runBlocking {
        val drops = CopyOnWriteArrayList<ObservedEvent.SignalDropped>()
        val resolving = CompletableDeferred<Unit>()
        val sender = HttpSignalSender(
            observer = recorder(drops),
            options = HttpSignalSenderOptions(queueCapacity = 10, concurrency = 1, idleTimeout = 60.seconds),
            origins = OriginResolver { _ ->
                resolving.complete(Unit)
                awaitCancellation()
            },
        ).also { senders += it }

        sender.send(origin(), signal(1), deadline())
        withTimeout(5.seconds) { resolving.await() }

        sender.close()

        eventually { sender.dropped == 1L }
        sender.dropped.assert().isEqualTo(1L)
        drops.map { it.reason }.assert().containsExactly(Reason.CLOSED)
    }

    @Test
    fun `close drops as CLOSED signals waiting for a delivery permit as well as queued ones`(): Unit = runBlocking {
        val drops = CopyOnWriteArrayList<ObservedEvent.SignalDropped>()
        val resolving = CompletableDeferred<Unit>()
        val sender = HttpSignalSender(
            observer = recorder(drops),
            options = HttpSignalSenderOptions(
                queueCapacity = 10,
                concurrency = 1,
                maxBatch = 1,
                idleTimeout = 60.seconds,
            ),
            context = InlineInterceptor(),
            origins = OriginResolver { _ ->
                resolving.complete(Unit)
                awaitCancellation()
            },
        ).also { senders += it }

        // w-1 holds the only permit, suspended in resolve; inline resumption parks w-2 at permits.acquire() immediately.
        sender.send(origin(), signal(1), deadline())
        withTimeout(5.seconds) { resolving.await() }
        sender.send(origin(), signal(2), deadline())
        sender.sendAll(origin(), listOf(signal(3), signal(4)), deadline())
        sender.dropped.assert().isEqualTo(0L)

        sender.close()

        eventually { sender.dropped == 4L }
        sender.dropped.assert().isEqualTo(4L)
        drops.map { it.reason }.assert().containsExactly(Reason.CLOSED, Reason.CLOSED, Reason.CLOSED, Reason.CLOSED)
    }

    @Test
    fun `close drops as CLOSED a signal whose delivery coroutine is cancelled before starting`(): Unit = runBlocking {
        val drops = CopyOnWriteArrayList<ObservedEvent.SignalDropped>()
        val dispatches = AtomicInteger()
        val pendingDelivery = AtomicReference<Runnable?>(null)
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                // #1 starts Outbox.run(), #2 resumes it from queue.receive(), #3 is the queued delivery coroutine.
                if (dispatches.incrementAndGet() == 3) {
                    pendingDelivery.set(block)
                } else {
                    block.run()
                }
            }
        }
        val sender = HttpSignalSender(
            observer = recorder(drops),
            options = HttpSignalSenderOptions(queueCapacity = 10, concurrency = 1, idleTimeout = 60.seconds),
            context = dispatcher,
            origins = OriginResolver { error("delivery must not start after close") },
        ).also { senders += it }

        sender.send(origin(), signal(1), deadline())
        pendingDelivery.get().assert().isNotNull()
        sender.dropped.assert().isEqualTo(0L)

        sender.close()
        pendingDelivery.getAndSet(null)!!.run()

        sender.dropped.assert().isEqualTo(1L)
        drops.map { it.reason }.assert().containsExactly(Reason.CLOSED)
    }

    @OptIn(InternalCoroutinesApi::class)
    @Test
    fun `close drops as CLOSED a signal waiting in retry backoff`(): Unit = runBlocking {
        val drops = CopyOnWriteArrayList<ObservedEvent.SignalDropped>()
        val backingOff = CompletableDeferred<Unit>()
        val delayInterceptor = object : InlineInterceptor(), Delay {
            override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
                backingOff.complete(Unit)
            }
        }
        InternalServer(
            coRouter {
                POST(InternalHttp.SIGNALS_PATH) { ServerResponse.status(503).buildAndAwait() }
            },
        ).use { busy ->
            val sender = HttpSignalSender(
                observer = recorder(drops),
                options = HttpSignalSenderOptions(
                    retryBackoff = 60.seconds,
                    maxAttempts = 3,
                    idleTimeout = 60.seconds,
                ),
                context = delayInterceptor,
                origins = OriginResolver { busy.address },
            ).also { senders += it }

            sender.send(origin(), signal(1), deadline(120.seconds))
            withTimeout(5.seconds) { backingOff.await() }
            sender.dropped.assert().isEqualTo(0L)

            sender.close()

            eventually { sender.dropped == 1L }
            sender.dropped.assert().isEqualTo(1L)
            drops.map { it.reason }.assert().containsExactly(Reason.CLOSED)
        }
    }

    @Test
    fun `close drops only live signals when a batch also held an expired signal`(): Unit = runBlocking {
        val drops = CopyOnWriteArrayList<ObservedEvent.SignalDropped>()
        val first = CompletableDeferred<Unit>()
        val resolving = CompletableDeferred<Unit>()
        val now = System.currentTimeMillis()
        var calls = 0
        val sender = HttpSignalSender(
            observer = recorder(drops),
            clock = { now },
            options = HttpSignalSenderOptions(
                queueCapacity = 10,
                concurrency = 1,
                maxBatch = 4,
                idleTimeout = 60.seconds,
            ),
            context = InlineInterceptor(),
            origins = OriginResolver { _ ->
                when (++calls) {
                    1 -> {
                        first.await()
                        null
                    }
                    2 -> null
                    else -> {
                        resolving.complete(Unit)
                        awaitCancellation()
                    }
                }
            },
        ).also { senders += it }

        // w-1 holds the permit, w-2 parks at permits.acquire(), and w-3 (expired) + w-4 (live) queue to batch together.
        sender.send(origin(), signal(1), now + 60_000)
        sender.send(origin(), signal(2), now + 60_000)
        sender.send(origin(), signal(3), now - 1)
        sender.send(origin(), signal(4), now + 60_000)
        first.complete(Unit)
        withTimeout(5.seconds) { resolving.await() }
        drops.map { it.reason }.assert().containsExactly(Reason.FAILED, Reason.FAILED, Reason.EXPIRED)

        sender.close()

        eventually { sender.dropped == 4L }
        drops.map { it.reason }.assert().containsExactly(Reason.FAILED, Reason.FAILED, Reason.EXPIRED, Reason.CLOSED)
    }
}
