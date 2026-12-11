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
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.Continuation
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

/**
 * Deterministic handover tests for [HttpSignalSender]'s bounded `queue.receive()` (#7620 / #7528):
 * - when `idleTimeout` fires right as `queue.receive()` hands over a signal, the signal is dispatched rather than dropped;
 * - when `close()` cancels the outbox right at handover, the signal is accounted for once as [Reason.CLOSED].
 */
class HttpSignalSenderHandOverTest {
    @OptIn(InternalCoroutinesApi::class)
    private class HandOver :
        AbstractCoroutineContextElement(ContinuationInterceptor),
        ContinuationInterceptor,
        Delay {
        private val timers = ArrayDeque<Runnable>()

        val atHandOver = AtomicReference<(() -> Unit)?>(null)

        val timersRegistered = AtomicInteger()

        fun timeOut() = synchronized(timers) { timers.last() }.run()

        override fun <T> interceptContinuation(continuation: Continuation<T>): Continuation<T> =
            object : Continuation<T> {
                override val context: CoroutineContext get() = continuation.context

                override fun resumeWith(result: Result<T>) {
                    atHandOver.getAndSet(null)?.invoke()
                    continuation.resumeWith(result)
                }
            }

        override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle {
            synchronized(timers) { timers.addLast(block) }
            timersRegistered.incrementAndGet()
            return DisposableHandle { synchronized(timers) { timers.remove(block) } }
        }

        override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) =
            error("Unexpected delay.")
    }

    private val received = CopyOnWriteArrayList<WaitSignal>()
    private val refusing = ClusterChannelHandler { ForwardReply.refused(Refusal.NOT_OWNER) }
    private val server = InternalServer(internalRoutes(refusing, { received += it }))
    private val senders = CopyOnWriteArrayList<HttpSignalSender>()

    @AfterEach
    fun tearDown() {
        senders.forEach { it.close() }
        server.close()
    }

    private fun signal(n: Int) = WaitSignal(waitId = "w-$n", result = committed("c-$n"))

    private fun origin() = Origin("bank-service", "node-1")

    /**
     * Resolves to [server]'s address and completes [firstDelivered] once the first delivery coroutine finishes its
     * HTTP round trip and exits, so its `sendAsync().await()` resumption cannot steal [HandOver.atHandOver] (#8648).
     */
    private fun originsTrackingFirst(firstDelivered: CompletableDeferred<Unit>): OriginResolver = OriginResolver {
        if (!firstDelivered.isCompleted) {
            currentCoroutineContext()[Job]!!.invokeOnCompletion { firstDelivered.complete(Unit) }
        }
        server.address
    }

    @Test
    fun `a signal handed over as idleTimeout fires is dispatched, never dropped`(): Unit = runBlocking {
        val handOver = HandOver()
        val firstDelivered = CompletableDeferred<Unit>()
        val sender = HttpSignalSender(
            options = HttpSignalSenderOptions(idleTimeout = 5.seconds),
            context = handOver,
            origins = originsTrackingFirst(firstDelivered),
        ).also { senders += it }

        // First signal opens the outbox, finishes delivery completely, and leaves the outbox suspended on receive().
        sender.send(origin(), signal(1), deadline())
        withTimeout(10.seconds) { firstDelivered.await() }
        eventually { handOver.timersRegistered.get() >= 2 }
        received.size.assert().isEqualTo(1)

        // Fire idleTimeout at the exact handover of signal(2) from queue.receive().
        handOver.atHandOver.set { handOver.timeOut() }
        sender.send(origin(), signal(2), deadline())
        handOver.atHandOver.get().assert().isNull()

        eventually { received.size == 2 }
        received.map { it.waitId }.assert().containsExactlyInAnyOrder("w-1", "w-2")
        sender.dropped.assert().isEqualTo(0L)
    }

    @Test
    fun `a signal handed over as close cancels the outbox is dropped as CLOSED exactly once`(): Unit = runBlocking {
        val handOver = HandOver()
        val firstDelivered = CompletableDeferred<Unit>()
        val drops = CopyOnWriteArrayList<ObservedEvent.SignalDropped>()
        val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                if (event is ObservedEvent.SignalDropped) {
                    drops += event
                }
            }
        }
        val sender = HttpSignalSender(
            observer = observer,
            options = HttpSignalSenderOptions(idleTimeout = 5.seconds),
            context = handOver,
            origins = originsTrackingFirst(firstDelivered),
        ).also { senders += it }

        sender.send(origin(), signal(1), deadline())
        withTimeout(10.seconds) { firstDelivered.await() }
        eventually { handOver.timersRegistered.get() >= 2 }
        received.size.assert().isEqualTo(1)

        // Close cancels the outbox scope at the exact handover of signal(2) from queue.receive().
        handOver.atHandOver.set { sender.close() }
        sender.send(origin(), signal(2), deadline())
        handOver.atHandOver.get().assert().isNull()

        eventually { sender.dropped == 1L }
        sender.dropped.assert().isEqualTo(1L)
        drops.map { it.reason }.assert().containsExactly(Reason.CLOSED)
    }
}
