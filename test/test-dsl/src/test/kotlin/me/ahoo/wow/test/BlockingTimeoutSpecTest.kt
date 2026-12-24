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

package me.ahoo.wow.test

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.AggregateOwnFailure
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.HandlerTimeoutException
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.RejectionBinding
import me.ahoo.wow.kernel.aggregate
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * As the runtime does (#8425), a `@Blocking` handler whose thread blocks for good is interrupted at its `@Retry`
 * timeout: the attempt fails with a [HandlerTimeoutException], retried, then parked, instead of the specification
 * waiting for the thread forever.
 */
class BlockingTimeoutSpecTest {
    data class OrderPlaced(val total: Int)
    data class OrderPaid(val amount: Int)

    class Order(val id: String) {
        var total = 0
    }

    private val orderModel: AggregateModel<Order> = aggregate("shop", "order") {
        initial { Order(it.id) }
        evolve<OrderPlaced> { total = it.total }
        evolve<OrderPaid> { }
    }

    /** What the handler waits on: nothing is put in it, but at the end to let a thread go. */
    private val blocked = LinkedBlockingQueue<Unit>()

    @AfterEach
    fun release() {
        repeat(2) { blocked.put(Unit) }
    }

    @Test
    // A thread nothing interrupts would hold the specification for good: this fails it instead.
    @Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a blocked @Blocking handler should be interrupted at its timeout, retried, then parked`() {
        val blocks = AtomicInteger()
        val interrupts = AtomicInteger()
        val retry = HandlerRetry(maxAttempts = 2, timeout = TIMEOUT)
        val blocking = ProcessorBinding.react("Notifier", "onPaid", Order::class.java, true, retry = retry) { _, _ ->
            blocks.incrementAndGet()
            try {
                blocked.take()
            } catch (interrupted: InterruptedException) {
                interrupts.incrementAndGet()
                throw interrupted
            }
        }
        reactorSpec(listOf(blocking)) {
            givenAggregate(orderModel, "order-1", OrderPlaced(10))
            whenEvent(OrderPaid(1)) {
                val timedOut = expectRetried() as HandlerTimeoutException
                timedOut.timeout.assert().isEqualTo(TIMEOUT)
                // The runtime's class, its aggregate's own (#8467); the DSL has no pause, so this pins the type.
                timedOut.assert().isInstanceOf(AggregateOwnFailure::class.java)
                expectParked(attempt = 2)
            }
        }
        // Every attempt that reached its block was interrupted there; one whose timeout came first was cancelled before.
        blocks.get().assert().isGreaterThanOrEqualTo(1)
        interrupts.get().assert().isEqualTo(blocks.get())
    }

    @Test
    fun `a handler's failure under its timeout should be the one it threw`() {
        val refused = Refused("order-1 is refused")
        val retry = HandlerRetry(maxAttempts = 1, timeout = 5.seconds)
        val failing = ProcessorBinding.react("Notifier", "onPaid", Order::class.java, retry = retry) { _, _ ->
            delay(1.milliseconds)
            throw refused
        }
        reactorSpec(listOf(failing)) {
            givenAggregate(orderModel, "order-1", OrderPlaced(10))
            // Not the copy coroutines' stack-trace recovery makes as it leaves the timeout's scope.
            whenEvent(OrderPaid(1)) { expectParked().assert().isSameAs(refused) }
        }
    }

    @Test
    fun `a coroutine a handler launched on its context should fail it under its timeout, not pass for one`() {
        childFails(timeout = 5.seconds)
    }

    @Test
    fun `a fatal error from a handler's launched coroutine should propagate out of a timed specification`() {
        val fatal = OutOfMemoryError("child fatal under timeout")
        val retry = HandlerRetry(maxAttempts = 1, timeout = 5.seconds)
        val failing = ProcessorBinding.react("Notifier", "onPaid", Order::class.java, retry = retry) { _, _ ->
            CoroutineScope(currentCoroutineContext()).launch { throw fatal }.join()
        }
        val thrown = runCatching {
            reactorSpec(listOf(failing)) {
                givenAggregate(orderModel, "order-1", OrderPlaced(10))
                whenEvent(OrderPaid(1)) { expectParked() }
            }
        }.exceptionOrNull()
        thrown.assert().isSameAs(fatal)
    }

    @Test
    fun `a coroutine a handler with no timeout launched on its context should fail it`() {
        childFails(timeout = Duration.INFINITE)
    }

    /** A handler with [timeout] joins a coroutine it launched on its own context, which fails (#10761). */
    private fun childFails(timeout: Duration) {
        val refused = Refused("order-1 is refused in a child")
        val retry = HandlerRetry(maxAttempts = 1, timeout = timeout)
        val launching = ProcessorBinding.react("Notifier", "onPaid", Order::class.java, retry = retry) { _, _ ->
            CoroutineScope(currentCoroutineContext()).launch { throw refused }.join()
        }
        reactorSpec(listOf(launching)) {
            givenAggregate(orderModel, "order-1", OrderPlaced(10))
            whenEvent(OrderPaid(1)) { expectParked().assert().isSameAs(refused) }
        }
    }

    /** A handler's own failure, which coroutines can copy: it has a constructor of its message. */
    class Refused(message: String) : IllegalStateException(message)

    /** A failure the handler wraps its cancellation in, which its @Retry takes for unrecoverable. */
    class Wrapped(cause: Throwable) : RuntimeException(cause)

    @Test
    fun `a handler that wraps the cancellation of its timeout should still time out`() {
        val retry = HandlerRetry(maxAttempts = 2, timeout = TIMEOUT, unrecoverable = listOf(Wrapped::class.java))
        val wrapping = ProcessorBinding.react("Notifier", "onPaid", Order::class.java, retry = retry) { _, _ ->
            try {
                delay(BLOCKED)
            } catch (cancelled: CancellationException) {
                throw Wrapped(cancelled)
            }
        }
        reactorSpec(listOf(wrapping)) {
            givenAggregate(orderModel, "order-1", OrderPlaced(10))
            // A timeout, retried: not the handler's Wrapped, which would park at once.
            whenEvent(OrderPaid(1)) { expectRetried().assert().isInstanceOf(HandlerTimeoutException::class.java) }
        }
    }

    @Test
    fun `a coroutine a handler launched and left should not hide its timeout by wrapping the cancellation`() {
        val retry = HandlerRetry(maxAttempts = 2, timeout = TIMEOUT, unrecoverable = listOf(Wrapped::class.java))
        val leaving = ProcessorBinding.react("Notifier", "onPaid", Order::class.java, retry = retry) { _, _ ->
            CoroutineScope(currentCoroutineContext()).launch {
                try {
                    delay(BLOCKED)
                } catch (cancelled: CancellationException) {
                    throw Wrapped(cancelled)
                }
            }
        }
        reactorSpec(listOf(leaving)) {
            givenAggregate(orderModel, "order-1", OrderPlaced(10))
            // As above, though the handler had returned: a timeout, retried, not the coroutine's Wrapped.
            whenEvent(OrderPaid(1)) { expectRetried().assert().isInstanceOf(HandlerTimeoutException::class.java) }
        }
    }

    @Test
    fun `a handler that asks for no timeout should run as long as it takes`() {
        val unbounded = ProcessorBinding.react(
            "Notifier",
            "onPaid",
            Order::class.java,
            retry = HandlerRetry.of(timeout = "0"),
        ) { _, _ -> delay(TIMEOUT * 2) }
        reactorSpec(listOf(unbounded)) {
            givenAggregate(orderModel, "order-1", OrderPlaced(10))
            whenEvent(OrderPaid(1)) { expectHandledBy("onPaid") }
        }
    }

    data class Notify(val orderId: String)

    @Test
    // A thread nothing interrupts would hold the specification for good: this fails it instead.
    @Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a blocked @OnRejected handler of a call's rejection should end at the calling handler's timeout`() {
        val blocks = AtomicInteger()
        val interrupts = AtomicInteger()
        val onRejected = RejectionBinding.of("Notifier", "onRejected", Notify::class.java, blocking = true) { _, _ ->
            blocks.incrementAndGet()
            try {
                blocked.take()
            } catch (interrupted: InterruptedException) {
                interrupts.incrementAndGet()
                throw interrupted
            }
            emptyList()
        }
        val saga = ProcessorBinding.saga(
            "Notifier",
            "onPaid",
            Order::class.java,
            rejections = listOf(onRejected),
            retry = HandlerRetry(maxAttempts = 1, timeout = TIMEOUT),
            calls = listOf(Notify::class.java),
        ) { event: StateEvent<Order>, context ->
            context.call(CommandRequest.to(mailbox.ref(event.ref.tenantId, "inbox"), Notify(event.ref.id)))
            emptyList()
        }
        sagaSpec(listOf(saga)) {
            answerCalls { rejectedResult(it, "mail.mailbox.full") }
            givenAggregate(orderModel, "order-1", OrderPlaced(10))
            // As a node does: the @OnRejected handler of the call's rejection runs within the calling attempt.
            whenEvent(OrderPaid(1)) { expectParked().assert().isInstanceOf(HandlerTimeoutException::class.java) }
        }
        // Its one attempt reached the block and was interrupted there, unless its timeout came first.
        blocks.get().assert().isGreaterThanOrEqualTo(1)
        interrupts.get().assert().isEqualTo(blocks.get())
    }

    private val mailbox = AggregateType("mail", "mailbox")

    private companion object {
        /** The attempts' timeout: far more than a warm handler takes to reach its block. */
        val TIMEOUT = 500.milliseconds

        /** Longer than any wait of the test. */
        val BLOCKED = 60.seconds
    }
}
