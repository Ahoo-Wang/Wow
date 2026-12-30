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

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.spi.call.DecidingCommand
import me.ahoo.wow.spi.call.requestIdOf
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * A decide function, or an after hook, charges a payment of another service, whose answer is lost after it committed.
 * The command is told as UNKNOWN, not as one that failed for good: its caller sends it again with the same request id,
 * which makes the same call, and the payment is charged once.
 */
class OpenNestedCallTest {
    data class PlaceOrder(val amount: Int)
    data class OrderPlaced(val amount: Int)
    data class Charge(val amount: Int)
    data class Charged(val amount: Int)

    class Total {
        var amount: Int = 0
    }

    private val payments = aggregate<Total>("payment", "payment") {
        initial { Total() }
        decide<Charge>(Creation.ALLOWED) { _, body -> Decision.events(Charged(body.amount)) }
        evolve<Charged> { amount += it.amount }
    }
    private val payment = payments.type.ref("t", "p-1")
    private val paymentLog = InMemoryEventLog()
    private val paymentKernel = Kernel(paymentLog)

    /** The request ids the payment service was called with, in order. */
    private val sent = CopyOnWriteArrayList<String>()

    /** Charges the payment as a client does while deciding; the answer of the first call never comes. */
    private suspend fun charge(amount: Int) {
        val request = CommandRequest.of(Charge(amount), payment.id)
        val requestId = checkNotNull(currentCoroutineContext().requestIdOf(request)) { "It is called while deciding." }
        sent += requestId
        val call = Command<Any>("charge-${sent.size}", requestId, payment, Charge(amount))
        paymentKernel.execute(payments, call)
        if (sent.size == 1) {
            throw WowProblemException(
                FrameworkCodes.WAIT_TIMEOUT,
                504,
                RetryAdvice.SAME_REQUEST,
                1.seconds,
                "The payment did not answer in time.",
            )
        }
    }

    private suspend fun assertChargedOnce(orders: AggregateModel<Total>) {
        val log = InMemoryEventLog()
        val executor = Executor(Kernel(log))
        val local = LocalExecution(executor, SubscriptionDirectory.NONE, Observer.NONE, Clock.systemUTC()) {
            Origin("shop", "node-1")
        }
        val order = orders.type.ref("t", "o-1")

        val open = local.execute(orders, Command<Any>("c-1", "r-1", order, PlaceOrder(5)), null)

        open.committed.status.assert().isEqualTo(CommandResult.Status.FAILED)
        open.committed.error!!.code.assert().isEqualTo(ResultCodes.UNKNOWN)
        open.outcome.assert().isNull()
        (open.cause as WowProblemException).code.assert().isEqualTo(FrameworkCodes.WAIT_TIMEOUT)
        // It says that the command committed nothing, and it did not: the payment alone is charged.
        log.read(order).toList().assert().isEmpty()
        paymentLog.read(payment).toList().assert().hasSize(1)

        // The caller's retry arrives under another command id, and keeps its request id.
        val retried = local.execute(orders, Command<Any>("c-2", "r-1", order, PlaceOrder(5)), null)

        retried.committed.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        log.read(order).toList().assert().hasSize(1)
        val derived = DecidingCommand.requestIdOf(order.type, order.tenantId, "r-1", 0)
        sent.assert().containsExactly(derived, derived)
        paymentLog.read(payment).toList().assert().hasSize(1)
    }

    @Test
    fun `a decide function's call that lost its answer is made again by a retry, and commits once`(): Unit =
        runBlocking {
            assertChargedOnce(
                aggregate<Total>("shop", "order") {
                    initial { Total() }
                    decideSuspending<PlaceOrder>(Creation.ALLOWED) { _, body ->
                        charge(body.amount)
                        Decision.events(OrderPlaced(body.amount))
                    }
                    evolve<OrderPlaced> { amount += it.amount }
                },
            )
        }

    @Test
    fun `an after hook's call that lost its answer is made again by a retry, and commits once`(): Unit = runBlocking {
        assertChargedOnce(
            aggregate<Total>("shop", "order") {
                initial { Total() }
                decide<PlaceOrder>(Creation.ALLOWED) { _, body -> Decision.events(OrderPlaced(body.amount)) }
                afterSuspending { _, body ->
                    charge((body as PlaceOrder).amount)
                    emptyList()
                }
                evolve<OrderPlaced> { amount += it.amount }
            },
        )
    }
}
