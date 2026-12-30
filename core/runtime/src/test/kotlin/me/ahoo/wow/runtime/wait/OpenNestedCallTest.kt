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
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.RejectionCodes
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.spi.call.DecidingCommand
import me.ahoo.wow.spi.call.requestIdOf
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.time.Clock
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A decide function, or an after hook, charges a payment of another service, whose answer does not say that nothing
 * was charged: it is lost after the payment committed, tells what failed or was refused past that commit, or speaks of
 * a later attempt alone. The command is told as UNKNOWN, neither as one that failed for good nor as rejected: its
 * caller sends it again with the same request id, which makes the same call, and the payment is charged once. A
 * refusal of the charge by its own aggregate is the command's own.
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

    /**
     * The payment service: its first calls end with [answers], one each, the first once it committed when it
     * [commits]. The charge of any call after them is carried out, or answered as the repeat it is.
     */
    private inner class PaymentService(private vararg val answers: Exception, private val commits: Boolean) {
        private val log = InMemoryEventLog()
        private val kernel = Kernel(log)

        /** The request ids it was called with, in order. */
        val sent = CopyOnWriteArrayList<String>()

        /** How many charges it committed. */
        suspend fun charged(): Int = log.read(payment).toList().size

        /** Charges the payment as a client does while deciding. */
        suspend fun charge(amount: Int) {
            val request = CommandRequest.of(Charge(amount), payment.id)
            val requestId = checkNotNull(currentCoroutineContext().requestIdOf(request)) {
                "It is called while deciding."
            }
            sent += requestId
            val answer = answers.getOrNull(sent.size - 1)
            // An answer after the first is of an attempt that never reached the payment.
            if (answer == null || commits && sent.size == 1) {
                kernel.execute(payments, Command<Any>("charge-${sent.size}", requestId, payment, Charge(amount)))
            }
            answer?.let { throw it }
        }
    }

    /** The order's model by where it charges the payment. */
    private val callers: Map<String, (PaymentService) -> AggregateModel<Total>> = mapOf(
        "decide function" to { service: PaymentService ->
            aggregate<Total>("shop", "order") {
                initial { Total() }
                decideSuspending<PlaceOrder>(Creation.ALLOWED) { _, body ->
                    service.charge(body.amount)
                    Decision.events(OrderPlaced(body.amount))
                }
                evolve<OrderPlaced> { amount += it.amount }
            }
        },
        "after hook" to { service: PaymentService ->
            aggregate<Total>("shop", "order") {
                initial { Total() }
                decide<PlaceOrder>(Creation.ALLOWED) { _, body -> Decision.events(OrderPlaced(body.amount)) }
                afterSuspending { _, body ->
                    service.charge((body as PlaceOrder).amount)
                    emptyList()
                }
                evolve<OrderPlaced> { amount += it.amount }
            }
        },
    )

    /** The order service of [model], and what its log holds. */
    private class OrderService(private val model: AggregateModel<Total>) {
        val log = InMemoryEventLog()
        val order = model.type.ref("t", "o-1")
        private val local =
            LocalExecution(Executor(Kernel(log)), SubscriptionDirectory.NONE, Observer.NONE, Clock.systemUTC()) {
                Origin("shop", "node-1")
            }

        suspend fun place(commandId: String): Settlement =
            local.execute(model, Command<Any>(commandId, "r-1", order, PlaceOrder(5)), null)

        suspend fun placed(): Int = log.read(order).toList().size
    }

    /** What the payment service answers at [hop] by [code], of the charge itself or of the derived [commandId]. */
    private fun answer(status: CommandResult.Status, hop: Hop, code: String, commandId: String) = CommandResult(
        commandId = commandId,
        requestId = "request-of-$commandId",
        correlationId = CHARGE,
        ref = payment,
        hop = hop,
        function = FunctionInfo(FunctionKind.COMMAND, "payment", "payment", "Charge"),
        status = status,
        error = ErrorInfo(code, "The payment said so."),
        signalTime = 1L,
    )

    private fun problem(code: String, status: Int, retry: RetryAdvice, result: CommandResult? = null) =
        WowProblemException(code, status, retry, null, "The payment did not answer for good.", result)

    /** What a charge sent over HTTP ends with when its answer has no result the client reads: it names the request. */
    private fun unread(code: String, status: Int, retry: RetryAdvice = RetryAdvice.NONE) = WowProblemException(
        code,
        status,
        retry,
        null,
        "The payment did not answer for good.",
        result = null,
        cause = null,
        violations = emptyList(),
        relayed = true,
        challenges = emptyList(),
        requestId = "wow:derived-1",
    )

    private fun failure(code: String, commandId: String = CHARGE) = problem(
        code,
        500,
        RetryAdvice.NONE,
        answer(CommandResult.Status.FAILED, Hop.committed("payment"), code, commandId),
    )

    private fun refusal(hop: Hop, code: String = DECLINED, commandId: String = CHARGE) =
        CommandRejectedException(answer(CommandResult.Status.REJECTED, hop, code, commandId))

    /** [test] of the order that charges the payment in its decide function, and of the one that does so in its hook. */
    private fun eachWay(
        name: String,
        test: suspend ((PaymentService) -> AggregateModel<Total>) -> Unit,
    ): List<DynamicTest> = callers.map { (caller, model) ->
        DynamicTest.dynamicTest("$caller: $name") { runBlocking { test(model) } }
    }

    @TestFactory
    fun `a call that may have taken effect is made again by a retry, and commits once`(): List<DynamicTest> {
        val handled = Hop.handled("payment.saga", "payment")
        val voided = FrameworkCodes.COMMAND_REQUEST_VOIDED
        return mapOf(
            "a wait that ran out" to problem(FrameworkCodes.WAIT_TIMEOUT, 504, RetryAdvice.SAME_REQUEST),
            "a bare 500" to problem("http.500", 500, RetryAdvice.NONE),
            "a derived command that failed" to failure("payment.down", "derived-1"),
            "a failure by a newer release's code" to failure("wow.command.later"),
            "a newer release's code without a result" to problem("wow.command.later", 500, RetryAdvice.NONE),
            "a rejection the client could not read" to unread("shop.full", 422),
            "a refusal at admission" to refusal(Hop.accepted("payment")),
            "a handler's refusal" to refusal(handled),
            "a refusal at a newer release's stage" to refusal(Hop(Stage.UNKNOWN, "payment")),
            "a derived command's refusal" to refusal(Hop.committed("payment"), commandId = "derived-1"),
            "a derived command's refusal by its intake" to refusal(Hop.accepted("payment"), commandId = "derived-1"),
            "a derived command's voided request" to refusal(Hop.committed("payment"), voided, "derived-1"),
            "a voided request told at a handler's hop" to refusal(handled, voided),
            "a wrapped refusal past the commit" to RuntimeException("Not charged.", refusal(handled)),
        ).flatMap { (name, firstAnswer) -> eachWay(name) { assertChargedOnce(it, firstAnswer) } }
    }

    /** The first answer is lost once the payment committed; the second attempt's says nothing of the first. */
    @TestFactory
    fun `a retry whose answer speaks of itself alone does not settle the attempt before it`(): List<DynamicTest> =
        mapOf(
            "refused at admission" to refusal(Hop.accepted("payment")),
            "refused by a validator" to refusal(Hop.accepted("payment"), FrameworkCodes.COMMAND_INVALID),
            "a rejection the client could not read" to unread("payment.payment.declined", 422),
            "refused before admission" to unread(FrameworkCodes.AUTH_FORBIDDEN, 403),
            "a gateway's 404" to unread("http.404", 404),
            "no node reached" to unread(FrameworkCodes.PEER_UNAVAILABLE, 503, RetryAdvice.NEW_REQUEST),
            "no node reached, told without the request" to
                problem(FrameworkCodes.PEER_UNAVAILABLE, 503, RetryAdvice.NEW_REQUEST),
            "a rate limit" to unread(FrameworkCodes.REQUEST_RATE_LIMITED, 429, RetryAdvice.NEW_REQUEST),
        ).flatMap { (name, second) ->
            eachWay(name) { model ->
                val lost = problem(FrameworkCodes.WAIT_TIMEOUT, 504, RetryAdvice.SAME_REQUEST)
                assertChargedOnce(model, lost, second)
            }
        }

    /**
     * Asserts that each attempt of the order whose charge ends with one of [answers] is UNKNOWN, and that the next one
     * is placed, all of them making the same call: the payment, which the first charged, is charged once.
     */
    private suspend fun assertChargedOnce(
        model: (PaymentService) -> AggregateModel<Total>,
        vararg answers: Exception,
    ) {
        val service = PaymentService(*answers, commits = true)
        val orders = OrderService(model(service))

        answers.forEachIndexed { index, answer ->
            // The caller's retry arrives under another command id, and keeps its request id.
            val open = orders.place("c-${index + 1}")

            open.committed.status.assert().isEqualTo(CommandResult.Status.FAILED)
            open.committed.error!!.code.assert().isEqualTo(ResultCodes.UNKNOWN)
            open.outcome.assert().isNull()
            causesOf(open.cause!!).any { it === answer }.assert().isTrue()
            // It says that the command committed nothing, and it did not: the payment alone is charged.
            orders.placed().assert().isEqualTo(0)
            service.charged().assert().isEqualTo(1)
        }

        val retried = orders.place("c-${answers.size + 1}")

        retried.committed.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        orders.placed().assert().isEqualTo(1)
        val derived = DecidingCommand.requestIdOf(orders.order.type, orders.order.tenantId, "r-1", 0)
        service.sent.assert().isEqualTo(List(answers.size + 1) { derived })
        service.charged().assert().isEqualTo(1)
    }

    @TestFactory
    fun `a call its aggregate refused rejects the command as it was refused itself`(): List<DynamicTest> =
        eachWay("refused by its aggregate") { model ->
            val rejected = assertRejected(refusal(Hop.committed("payment")), model)
            rejected.code.assert().isEqualTo(DECLINED)
            rejected.message.assert().isEqualTo("The payment said so.")
        }

    @TestFactory
    fun `a call whose own request was voided rejects the command`(): List<DynamicTest> =
        listOf(Hop.accepted("payment"), Hop.committed("payment")).flatMap { hop ->
            eachWay("voided at $hop") { model ->
                val rejected = assertRejected(refusal(hop, FrameworkCodes.COMMAND_REQUEST_VOIDED), model)
                // The framework reserves the code: a domain command's rejection names it beside its own.
                rejected.code.assert().isEqualTo(FrameworkCodes.COMMAND_FAILED)
                rejected.extensions[RejectionCodes.REJECTED_CODE].assert()
                    .isEqualTo(FrameworkCodes.COMMAND_REQUEST_VOIDED)
            }
        }

    /** Asserts that the order is REJECTED when its charge is [refused], nothing committed on either side; its error. */
    private suspend fun assertRejected(
        refused: CommandRejectedException,
        model: (PaymentService) -> AggregateModel<Total>,
    ): ErrorInfo {
        val service = PaymentService(refused, commits = false)
        val orders = OrderService(model(service))

        val settlement = orders.place("c-1")

        settlement.committed.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        settlement.failed.assert().isFalse()
        orders.placed().assert().isEqualTo(0)
        service.charged().assert().isEqualTo(0)
        return settlement.committed.error!!
    }

    @TestFactory
    fun `a call answered for good without a rejection leaves the command FAILED`(): List<DynamicTest> = mapOf(
        "a query's 404 passed on" to problem("http.404", 404, RetryAdvice.NONE),
        "a newer release's refusal of a query" to problem("wow.query.later", 400, RetryAdvice.NONE),
        "a decision that threw" to failure(FrameworkCodes.COMMAND_FAILED),
        "a voided request with a result it could not read" to unread(FrameworkCodes.COMMAND_REQUEST_VOIDED, 409),
    ).flatMap { (name, answered) ->
        eachWay(name) { model ->
            val service = PaymentService(answered, commits = false)
            val orders = OrderService(model(service))
            val settlement = orders.place("c-1")
            settlement.committed.status.assert().isEqualTo(CommandResult.Status.FAILED)
            settlement.committed.error!!.code.assert().isEqualTo(ResultCodes.FAILED)
            orders.placed().assert().isEqualTo(0)
        }
    }

    private companion object {
        /** The command id of the charge, the root of whatever its commit derives. */
        const val CHARGE = "charge-1"
        const val DECLINED = "payment.payment.declined"
    }
}
