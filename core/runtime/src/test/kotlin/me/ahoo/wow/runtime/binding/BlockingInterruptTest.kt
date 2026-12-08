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

package me.ahoo.wow.runtime.binding

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.kernel.ExecutionContext
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.runtime.subscription.eventually
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A `@Blocking` handler runs on a virtual thread, and the call ends when the attempt does (#8425): its timeout or the
 * stop of its lane cancels the call, which interrupts the thread, so a handler blocked in a sleep, a socket read or a
 * blocking queue ends instead of holding its lane for good. One that swallows the interrupt does not end; it was
 * interrupted, and the attempt still waits for it, so no second attempt of its aggregate runs beside it.
 *
 * The time is real: the handler's thread blocks, which no virtual time ends. A cancel waits for the handler to have
 * entered its block; a timeout cannot, so the virtual threads are warmed first and the timeout leaves the handler far
 * more than it takes to enter.
 */
class BlockingInterruptTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val releases = ArrayList<() -> Unit>()

    private val event = StateEvent(
        ORDER.ref(TENANT, "o-1"),
        1,
        "c-1",
        "r-1",
        "shop.order.Place",
        1L,
        listOf(Placed(listOf("apple"))),
        OrderState(),
        causation = Causation("root", "shop.order/t/o-0@1"),
    )
    private val execution = ExecutionId(event.ref.type.context, "View.onEvent", event.ref, event.version)

    /** How a handler blocks its thread, and how the test lets it go where nothing interrupted it. */
    enum class Blocked {
        SLEEP {
            override fun block(releases: MutableList<() -> Unit>) {
                Thread.sleep(BLOCKED.inWholeMilliseconds)
            }
        },

        /** A read from a server that accepted the connection and never writes. */
        SOCKET_READ {
            override fun block(releases: MutableList<() -> Unit>) {
                val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
                val client = Socket(InetAddress.getLoopbackAddress(), server.localPort)
                synchronized(releases) {
                    releases += {
                        client.close()
                        server.close()
                    }
                }
                client.getInputStream().read()
            }
        },
        QUEUE_TAKE {
            override fun block(releases: MutableList<() -> Unit>) {
                val queue = LinkedBlockingQueue<Unit>()
                synchronized(releases) { releases += { queue.put(Unit) } }
                queue.take()
            }
        },
        ;

        abstract fun block(releases: MutableList<() -> Unit>)
    }

    /** Runs one blocking call first, so that no test's timeout pays for starting the virtual threads. */
    @BeforeEach
    fun warm(): Unit = runBlocking {
        val warm = ProcessorBinding.project("View", "onEvent", OrderState::class.java, blocking = true) { _, _ -> }
        SubscriptionBindings.call(warm, event, ExecutionContext(execution))
    }

    @AfterEach
    fun release() {
        synchronized(releases) { releases.forEach { runCatching(it) } }
        scope.cancel()
    }

    /**
     * A `@Blocking` handler that completes [entered] and then blocks as [blocked] does, and completes [ended] with what
     * ended it.
     */
    private fun handler(blocked: Blocked, ended: CompletableFuture<Throwable>, entered: CompletableFuture<Unit>) =
        ProcessorBinding.project("View", "onEvent", OrderState::class.java, blocking = true) { _, _ ->
            entered.complete(Unit)
            try {
                blocked.block(releases)
                ended.complete(IllegalStateException("The blocked call returned by itself."))
            } catch (thrown: Throwable) {
                ended.complete(thrown)
                throw thrown
            }
        }

    /** Whether the call [call] ended within [WITHIN] of real time. */
    private fun ends(call: Deferred<*>): Boolean = runBlocking { withTimeoutOrNull(WITHIN) { call.join() } != null }

    /** Whether [thrown] is what an interrupt makes of the blocking call: it ended the call, not the call itself. */
    private fun interrupted(thrown: Throwable): Boolean = thrown is InterruptedException || thrown is IOException

    @ParameterizedTest
    @EnumSource(Blocked::class)
    fun `a blocked handler should end at its attempt's timeout, its thread interrupted`(blocked: Blocked) {
        val ended = CompletableFuture<Throwable>()
        val entered = CompletableFuture<Unit>()
        val binding = handler(blocked, ended, entered)
        val call = scope.async {
            withTimeoutOrNull(TIMEOUT) { SubscriptionBindings.call(binding, event, ExecutionContext(execution)) }
        }

        entered.get(WITHIN.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        ends(call).assert().describedAs("the attempt ended at its timeout").isTrue()
        runBlocking { call.await() }.assert().isNull()
        interrupted(ended.get(WITHIN.inWholeMilliseconds, TimeUnit.MILLISECONDS)).assert().isTrue()
    }

    @ParameterizedTest
    @EnumSource(Blocked::class)
    fun `a blocked handler should end when the stop cancels its lane, its thread interrupted`(blocked: Blocked) {
        val ended = CompletableFuture<Throwable>()
        val entered = CompletableFuture<Unit>()
        val binding = handler(blocked, ended, entered)
        val call = scope.async { SubscriptionBindings.call(binding, event, ExecutionContext(execution)) }
        entered.get(WITHIN.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        call.cancel()

        ends(call).assert().describedAs("the attempt ended at the stop").isTrue()
        interrupted(ended.get(WITHIN.inWholeMilliseconds, TimeUnit.MILLISECONDS)).assert().isTrue()
    }

    @Test
    fun `a handler that swallows the interrupt should not end, and should have been interrupted`(): Unit = runBlocking {
        val interrupts = AtomicInteger()
        val let = AtomicBoolean(false)
        val queue = LinkedBlockingQueue<Unit>()
        val entered = CompletableFuture<Unit>()
        val stubborn = ProcessorBinding.project("View", "onEvent", OrderState::class.java, blocking = true) { _, _ ->
            entered.complete(Unit)
            while (!let.get()) {
                try {
                    queue.take()
                } catch (_: InterruptedException) {
                    interrupts.incrementAndGet()
                }
            }
        }
        val call = scope.async {
            withTimeoutOrNull(TIMEOUT) { SubscriptionBindings.call(stubborn, event, ExecutionContext(execution)) }
        }

        entered.get(WITHIN.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        eventually(WITHIN) { interrupts.get() >= 1 }
        // Its attempt still waits for it: no second attempt of the aggregate runs while it holds its thread.
        delay(TIMEOUT * 2)
        call.isCompleted.assert().isFalse()

        let.set(true)
        queue.put(Unit)
        ends(call).assert().isTrue()
        call.await().assert().isNull()
    }

    @Test
    fun `a blocking handler's failure should leave the call as the handler threw it`(): Unit = runBlocking {
        val refused = Refused("o-1 is refused")
        val failing = ProcessorBinding.project("View", "onEvent", OrderState::class.java, blocking = true) { _, _ ->
            throw refused
        }
        val thrown = runCatching { SubscriptionBindings.call(failing, event, ExecutionContext(execution)) }
        // Not the copy coroutines' stack-trace recovery makes as it leaves the virtual thread, the original its cause.
        thrown.exceptionOrNull().assert().isSameAs(refused)
    }

    /** A handler's own failure, which coroutines can copy: it has a constructor of its message. */
    class Refused(message: String) : IllegalStateException(message)

    @Test
    fun `a handler that checks for cancellation without blocking should end at its attempt's timeout`(): Unit =
        runBlocking {
            val checked = CompletableFuture<Throwable>()
            val busy = ProcessorBinding.project("View", "onEvent", OrderState::class.java, blocking = true) { _, _ ->
                val until = System.nanoTime() + BLOCKED.inWholeNanoseconds
                try {
                    // A loop that never blocks: no interrupt reaches it, only the cancellation it checks.
                    while (System.nanoTime() < until) {
                        currentCoroutineContext().ensureActive()
                        Thread.onSpinWait()
                    }
                    checked.complete(IllegalStateException("The loop ran to its end."))
                } catch (cancelled: CancellationException) {
                    checked.complete(cancelled)
                    throw cancelled
                }
            }
            val call = scope.async {
                withTimeoutOrNull(TIMEOUT) { SubscriptionBindings.call(busy, event, ExecutionContext(execution)) }
            }

            ends(call).assert().describedAs("the attempt ended at its timeout").isTrue()
            checked.get(WITHIN.inWholeMilliseconds, TimeUnit.MILLISECONDS).assert()
                .isInstanceOf(CancellationException::class.java)
        }

    @Test
    fun `a blocking handler should run in its caller's context, its elements with it`(): Unit = runBlocking {
        var name: String? = null
        val named = ProcessorBinding.project("View", "onEvent", OrderState::class.java, blocking = true) { _, _ ->
            name = currentCoroutineContext()[CoroutineName]?.name
        }
        withContext(CoroutineName("attempt-1")) {
            SubscriptionBindings.call(named, event, ExecutionContext(execution))
        }
        name.assert().isEqualTo("attempt-1")
    }

    private companion object {
        /** The attempt's timeout. */
        val TIMEOUT = 500.milliseconds

        /** How long the test waits for what the timeout or the stop must end. */
        val WITHIN = 5.seconds

        /** Longer than any wait of the test: a sleep nothing interrupted outlives it. */
        val BLOCKED = 60.seconds
    }
}
