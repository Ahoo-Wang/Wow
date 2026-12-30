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
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.client.CommandRejectedException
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
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.DecideTimeoutException
import me.ahoo.wow.kernel.NonContiguousHistoryException
import me.ahoo.wow.kernel.UnreadableEventException
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import java.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * A duplicate request a node runs itself reaches its HANDLED hop at once only when that hop ends the chain, is of the
 * command's own context, and its subscription is known to be past the stream: otherwise its wait stops at COMMITTED.
 */
class LocalExecutionTest {
    data class Place(val amount: Int)

    private val model = aggregate<Any>("shop", "order") {
        initial { Any() }
        decide<Place>(Creation.ALLOWED) { _, _ -> Decision.NoOp }
    }
    private val command: Command<Any> = Command("c-2", "r-1", model.type.ref("t", "o-1"), Place(1))
    private val stream = EventStreamRecord(
        command.ref,
        1,
        "c-1",
        "r-1",
        "shop.order.Place",
        0L,
        listOf(EventRecord("shop.order.Placed", 1, "{}")),
        Scope.NONE,
    )
    private val origin = Origin("shop", "node-1")
    private val executor = mockk<Executor> {
        coEvery { execute(any(), any(), any()) } returns CommandOutcome.AlreadyCommitted(stream)
    }

    private fun execution(kind: FunctionKind? = FunctionKind.SYSTEM): LocalExecution {
        val directory = mockk<SubscriptionDirectory> {
            coEvery { hasHandled(any(), any()) } returns true
            every { kindOf(any(), any()) } returns kind
            // Its subscriptions take the order's commits; one that leaves them out is UncoveredHopWaitTest's.
            every { covers(any(), any()) } returns true
        }
        return LocalExecution(executor, directory, Observer.NONE, Clock.systemUTC()) { origin }
    }

    private fun waitFor(vararg hops: Hop) = WaitContext(
        "w-1",
        origin,
        listOf(Hop.committed("shop")) + hops,
        Long.MAX_VALUE
    )

    @Test
    fun `a duplicate reaches its last hop at once when its subscription is past the stream`(): Unit = runBlocking {
        val settlement = execution().execute(model, command, waitFor(Hop.handled("wow.snapshot", "shop")))
        settlement.reached.single().duplicate.assert().isTrue()
    }

    @Test
    fun `a duplicate stops at COMMITTED when its handled hop is not the last, or of another context, or unknown`(): Unit =
        runBlocking {
            val notLast = waitFor(Hop.handled("order.saga", "shop"), Hop.committed("stock"))
            execution().execute(model, command, notLast).reached.assert().isEmpty()
            val elsewhere = waitFor(Hop.handled("wow.snapshot", "stock"))
            execution().execute(model, command, elsewhere).reached.assert().isEmpty()
            val unknown = waitFor(Hop.handled("wow.snapshot", "shop"))
            execution(kind = null).execute(model, command, unknown).reached.assert().isEmpty()
        }

    @Test
    fun `an unreadable historical event should name the event, revision, version, and upgrade rather than decide`(): Unit =
        runBlocking {
            val unreadable = UnreadableEventException(
                ref = command.ref,
                version = 3,
                name = "shop.order.Placed",
                revision = 1,
                cause = IllegalStateException("missing property 'total'"),
            )
            val failingExecutor = mockk<Executor> {
                coEvery { execute(any(), any(), any()) } throws unreadable
            }
            val directory = mockk<SubscriptionDirectory>()
            val local = LocalExecution(failingExecutor, directory, Observer.NONE, Clock.systemUTC()) { origin }

            val settlement = local.execute(model, command, null)
            settlement.cause.assert().isSameAs(unreadable)
            settlement.committed.status.assert().isEqualTo(CommandResult.Status.FAILED)
            val error = settlement.committed.error!!
            error.code.assert().isEqualTo(ResultCodes.FAILED)
            error.message.assert()
                .contains("shop.order.Placed", "revision 1", "version 3", "@Upgrade", "committed nothing")
                .doesNotContain("unexpected error in")
        }

    @Test
    fun `a non-contiguous history should settle as HISTORY_INCOMPLETE naming the aggregate and version`(): Unit =
        runBlocking {
            val broken = NonContiguousHistoryException(command.ref, expected = 2, actual = 4)
            val failingExecutor = mockk<Executor> {
                coEvery { execute(any(), any(), any()) } throws broken
            }
            val local = LocalExecution(failingExecutor, mockk(), Observer.NONE, Clock.systemUTC()) { origin }

            val settlement = local.execute(model, command, null)
            settlement.cause.assert().isSameAs(broken)
            settlement.committed.status.assert().isEqualTo(CommandResult.Status.FAILED)
            val error = settlement.committed.error!!
            error.code.assert().isEqualTo(ResultCodes.HISTORY_INCOMPLETE)
            error.message.assert().isEqualTo(
                "The history of ${command.ref} is incomplete: versions 2 to 3 are missing. " +
                    "The command committed nothing.",
            )
        }

    @Test
    fun `a WowProblemException with history-incomplete thrown by a decide function stays COMMAND_FAILED`(): Unit =
        runBlocking {
            val otherRead = WowProblemException(
                FrameworkCodes.AGGREGATE_HISTORY_INCOMPLETE,
                500,
                RetryAdvice.NONE,
                null,
                "The history of shop.other/t/x is incomplete: version 2 is missing.",
                cause = NonContiguousHistoryException(model.type.ref("t", "other"), expected = 2, actual = 3),
            )
            val failingExecutor = mockk<Executor> {
                coEvery { execute(any(), any(), any()) } throws otherRead
            }
            val local = LocalExecution(failingExecutor, mockk(), Observer.NONE, Clock.systemUTC()) { origin }

            val settlement = local.execute(model, command, null)
            settlement.cause.assert().isSameAs(otherRead)
            settlement.committed.error!!.code.assert().isEqualTo(ResultCodes.FAILED)
            settlement.committed.error!!.message.assert().contains("unexpected error in", "committed nothing")
        }

    @Test
    fun `another unexpected execution failure should still report the decide function`(): Unit = runBlocking {
        val boom = IllegalStateException("boom")
        val failingExecutor = mockk<Executor> {
            coEvery { execute(any(), any(), any()) } throws boom
        }
        val directory = mockk<SubscriptionDirectory>()
        val local = LocalExecution(failingExecutor, directory, Observer.NONE, Clock.systemUTC()) { origin }

        val settlement = local.execute(model, command, null)
        settlement.cause.assert().isSameAs(boom)
        settlement.committed.error!!.message.assert().contains("unexpected error in", "committed nothing")
    }

    @Test
    fun `an open peer call problem with SAME_REQUEST or SUBSCRIPTION_PARKED settles as COMMAND_UNKNOWN without leaking peer detail`():
        Unit = runBlocking {
        val secret = "SECRET-PEER-DETAIL-9182"
        val cases = listOf(
            WowProblemException(
                FrameworkCodes.WAIT_TIMEOUT,
                504,
                RetryAdvice.SAME_REQUEST,
                1.seconds,
                "Peer wait timed out: $secret",
            ),
            WowProblemException(
                FrameworkCodes.COMMAND_UNKNOWN,
                503,
                RetryAdvice.SAME_REQUEST,
                1.seconds,
                "Peer outcome unknown: $secret",
            ),
            WowProblemException(
                FrameworkCodes.SUBSCRIPTION_PARKED,
                500,
                RetryAdvice.NONE,
                null,
                "Peer subscription parked: $secret",
            ),
            RuntimeException(
                "wrapped",
                WowProblemException(
                    FrameworkCodes.WAIT_TIMEOUT,
                    504,
                    RetryAdvice.SAME_REQUEST,
                    1.seconds,
                    "Nested secret: $secret",
                ),
            ),
        )
        for (thrown in cases) {
            val failingExecutor = mockk<Executor> {
                coEvery { execute(any(), any(), any()) } throws thrown
            }
            val local = LocalExecution(failingExecutor, mockk(), Observer.NONE, Clock.systemUTC()) { origin }
            val settlement = local.execute(model, command, null)
            settlement.cause.assert().isSameAs(thrown)
            settlement.committed.status.assert().isEqualTo(CommandResult.Status.FAILED)
            val error = settlement.committed.error!!
            error.code.assert().isEqualTo(ResultCodes.UNKNOWN)
            error.message.assert()
                .contains("same request id")
                .doesNotContain("unexpected error in")
                .doesNotContain(secret)
        }
    }

    /** What the command settles as when its handling throws [thrown]. */
    private suspend fun settlementOf(thrown: Throwable): Settlement {
        val failingExecutor = mockk<Executor> {
            coEvery { execute(any(), any(), any()) } throws thrown
        }
        return LocalExecution(failingExecutor, mockk(), Observer.NONE, Clock.systemUTC()) { origin }
            .execute(model, command, null)
    }

    /** The problem a call to another service ends with, [result] being what its target answered, if it did. */
    private fun problem(
        code: String,
        retry: RetryAdvice = RetryAdvice.NONE,
        result: CommandResult? = null,
        cause: Throwable? = null,
        status: Int = 500,
    ) = WowProblemException(code, status, retry, null, "The peer said: $PEER_DETAIL", result, cause)

    /** The problem a command sent over HTTP ends with: it names the request id, and has no result it could read. */
    private fun commandProblem(code: String, status: Int, retry: RetryAdvice = RetryAdvice.NONE) = WowProblemException(
        code,
        status,
        retry,
        null,
        "The peer said: $PEER_DETAIL",
        result = null,
        cause = null,
        violations = emptyList(),
        relayed = true,
        challenges = emptyList(),
        requestId = "wow:derived-1",
    )

    /**
     * What the target of a call answered at [hop], by [code]: of the called command `peer-c-1` itself, or of
     * [commandId], which a saga derived from it.
     */
    private fun answerAt(
        hop: Hop,
        status: CommandResult.Status = CommandResult.Status.FAILED,
        commandId: String = "peer-c-1",
        code: String = "peer.failed",
    ) = CommandResult(
        commandId = commandId,
        requestId = "peer-r-1",
        correlationId = "peer-c-1",
        ref = model.type.ref("t", "peer-1"),
        hop = hop,
        function = FunctionInfo(FunctionKind.COMMAND, "shop", "order", "Place"),
        status = status,
        error = if (status == CommandResult.Status.UNKNOWN) null else ErrorInfo(code, PEER_DETAIL),
        signalTime = 1L,
    )

    /** The rejection a call ends with at [hop], by [code]: of the called command, or of the derived [commandId]. */
    private fun refusal(hop: Hop, commandId: String = "peer-c-1", code: String = "peer.refused") =
        CommandRejectedException(answerAt(hop, CommandResult.Status.REJECTED, commandId, code))

    /** The code of the outermost answer of a call in [thrown]'s causes. */
    private fun codeOf(thrown: Throwable): String = causesOf(thrown).firstNotNullOf {
        (it as? WowProblemException)?.code ?: (it as? CommandRejectedException)?.code
    }

    /**
     * Asserts that [thrown] leaves the command UNKNOWN, and tells its caller and the log nothing but its code, which
     * the log takes as [loggedCode].
     */
    private suspend fun assertLeftOpen(thrown: Throwable, loggedCode: String = codeOf(thrown)) {
        val logged = LoggedEvents.of<WaitCoordinator>().use { events ->
            val settlement = settlementOf(thrown)
            settlement.cause.assert().isSameAs(thrown)
            settlement.outcome.assert().isNull()
            settlement.failed.assert().isTrue()
            val function = settlement.committed.function
            settlement.committed.error!!.code.assert().describedAs("$thrown").isEqualTo(ResultCodes.UNKNOWN)
            settlement.committed.error!!.message.assert().isEqualTo(
                "A call made by ${function.processor}.${function.name} did not end with a final answer. " +
                    "This command committed nothing; send it again with the same request id.",
            )
            events.events
        }
        logged.single().level.assert().isEqualTo(Level.WARN)
        logged.single().formattedMessage.assert().isEqualTo(
            "Command ${command.id} on ${command.ref} failed: a call its handling made ended with $loggedCode, " +
                "without a final answer.",
        )
        // A copy of the failure without its messages, made once: it names the failure's class, not the copy's.
        logged.single().throwableProxy.message.assert().isEqualTo(thrown.javaClass.name)
    }

    /** Asserts that [thrown] leaves the command FAILED, for a new request, with nothing of what it says told. */
    private suspend fun assertFailed(thrown: Throwable) {
        val settlement = settlementOf(thrown)
        settlement.cause.assert().isSameAs(thrown)
        settlement.committed.error!!.code.assert().describedAs("$thrown").isEqualTo(ResultCodes.FAILED)
        settlement.committed.error!!.message.assert()
            .contains("unexpected error in", "committed nothing").doesNotContain(PEER_DETAIL)
    }

    @Test
    fun `a call whose answer does not say whether it took effect leaves the command UNKNOWN, told by its code alone`():
        Unit = runBlocking {
        val open = listOf(
            // Not taken, or answered by no one: the same request may be sent again.
            problem(FrameworkCodes.COMMAND_BUSY, RetryAdvice.SAME_REQUEST),
            problem(FrameworkCodes.NODE_CLOSING, RetryAdvice.SAME_REQUEST),
            // Nothing was done this time, which says nothing of an earlier attempt of the same decision.
            problem(FrameworkCodes.PEER_UNAVAILABLE, RetryAdvice.NEW_REQUEST, status = 503),
            problem(FrameworkCodes.REQUEST_RATE_LIMITED, RetryAdvice.NEW_REQUEST, status = 429),
            problem(FrameworkCodes.QUERY_BUSY, RetryAdvice.NEW_REQUEST, status = 503),
            problem(FrameworkCodes.AUTH_UNAVAILABLE, RetryAdvice.NEW_REQUEST, status = 503),
            // Refused at admission, before the target could look for one.
            problem(
                FrameworkCodes.COMMAND_MALFORMED,
                result = answerAt(Hop.accepted("shop"), CommandResult.Status.REJECTED),
            ),
            // A newer target's answer: a status, or a stage, this node does not know.
            problem("peer.newer", result = answerAt(Hop.committed("shop"), CommandResult.Status.UNKNOWN)),
            problem("peer.newer", result = answerAt(Hop(Stage.UNKNOWN, "shop"))),
            // Failed past its commit.
            problem("peer.failed", result = answerAt(Hop.handled("order.saga", "shop"))),
            // A command a saga derived from its commit failed: the called one has committed.
            problem("peer.failed", result = answerAt(Hop.committed("shop"), commandId = "derived-1")),
            problem("peer.failed", result = answerAt(Hop.accepted("shop"), commandId = "derived-1")),
            // The code alone leaves it open, whatever its retry.
            problem(FrameworkCodes.COMMAND_UNKNOWN),
            problem(FrameworkCodes.WAIT_TIMEOUT, result = answerAt(Hop.committed("shop"))),
            // The outermost problem is what the call ended with, whatever it came from.
            problem(
                FrameworkCodes.WAIT_TIMEOUT,
                RetryAdvice.SAME_REQUEST,
                cause = problem(FrameworkCodes.COMMAND_FAILED),
            ),
            // One the log takes without its messages anyway is copied once all the same.
            problem(
                FrameworkCodes.COMMAND_UNKNOWN,
                RetryAdvice.SAME_REQUEST,
                cause = NonContiguousHistoryException(command.ref, expected = 2, actual = 3),
            ),
        )
        open.forEach { assertLeftOpen(it) }
    }

    @Test
    fun `a 5xx without a code of the service's leaves the command UNKNOWN, any other status alone FAILED`(): Unit =
        runBlocking {
            // The target's route threw, after its command committed maybe, or a gateway answered in its stead.
            for (status in listOf(500, 502, 503, 504)) {
                assertLeftOpen(problem("http.$status", status = status))
            }
            assertFailed(problem("http.404", status = 404))
            assertFailed(problem("http.400", status = 400))
            // A domain's own code is the service's word, at any status.
            assertFailed(problem("peer.http.500"))
        }

    @Test
    fun `a failure by a framework code of a newer target leaves the command UNKNOWN, a query's refusal FAILED`(): Unit =
        runBlocking {
            val later = "wow.command.later"
            assertLeftOpen(problem(later, result = answerAt(Hop.committed("shop"), code = later)))
            assertLeftOpen(problem(later))
            // Its refusal at admission speaks of this attempt alone; in its aggregate's lane, of every one.
            val refused = answerAt(Hop.accepted("shop"), CommandResult.Status.REJECTED, code = later)
            assertLeftOpen(problem(later, result = refused, status = 400))
            val rejected = answerAt(Hop.committed("shop"), CommandResult.Status.REJECTED, code = later)
            assertFailed(problem(later, result = rejected, status = 400))
            assertFailed(problem(later, status = 400))
        }

    @Test
    fun `a command answered without a result leaves the command UNKNOWN unless its request was voided`(): Unit =
        runBlocking {
            val open = listOf(
                // A result of a later format, which the client dropped: the rejection it told cannot be trusted.
                commandProblem("shop.full", 422),
                // No node reached, or none that took it: this attempt did nothing, an earlier one may have.
                commandProblem(FrameworkCodes.PEER_UNAVAILABLE, 503, RetryAdvice.NEW_REQUEST),
                commandProblem(FrameworkCodes.REQUEST_RATE_LIMITED, 429, RetryAdvice.NEW_REQUEST),
                commandProblem(FrameworkCodes.NODE_CLOSING, 503, RetryAdvice.SAME_REQUEST),
                // Refused before admission.
                commandProblem(FrameworkCodes.COMMAND_MALFORMED, 400),
                commandProblem(FrameworkCodes.AUTH_FORBIDDEN, 403),
                // A route that threw, or a gateway's word.
                commandProblem("http.500", 500),
                commandProblem("http.404", 404),
                commandProblem("wow.command.later", 400),
            )
            open.forEach { assertLeftOpen(it) }
            // No attempt of it ever commits, whatever became of its result.
            assertFailed(commandProblem(FrameworkCodes.COMMAND_REQUEST_VOIDED, 409))
        }

    @Test
    fun `a target's code takes one bounded line of the log, whatever it holds`(): Unit = runBlocking {
        val forged = "peer.down\r\n2026-01-01 ERROR forged\u0085\u001b[2Jline"
        val told = "peer.down  2026-01-01 ERROR forged  [2Jline"
        assertLeftOpen(problem(forged, RetryAdvice.SAME_REQUEST), loggedCode = told)
        assertLeftOpen(refusal(Hop.accepted("shop"), code = forged), loggedCode = told)
        assertLeftOpen(problem("x".repeat(10_000), RetryAdvice.SAME_REQUEST), loggedCode = "x".repeat(200))
    }

    @Test
    fun `a call refused at admission, or past its commit, leaves the command UNKNOWN, wrapped or not`(): Unit =
        runBlocking {
            val handled = Hop.handled("order.saga", "shop")
            val open = listOf(
                // It speaks of this attempt alone: an earlier one under the same request id may have committed.
                refusal(Hop.accepted("shop")),
                refusal(Hop.accepted("shop"), code = FrameworkCodes.COMMAND_INVALID),
                refusal(handled),
                refusal(Hop(Stage.UNKNOWN, "shop")),
                refusal(Hop.committed("shop"), commandId = "derived-1"),
                refusal(Hop.accepted("shop"), commandId = "derived-1"),
                // The voided request is the derived command's: the called one has committed.
                refusal(handled, code = FrameworkCodes.COMMAND_REQUEST_VOIDED),
                refusal(Hop.committed("shop"), "derived-1", FrameworkCodes.COMMAND_REQUEST_VOIDED),
            )
            for (thrown in open) {
                assertLeftOpen(thrown)
                assertLeftOpen(RuntimeException("wrapped: $PEER_DETAIL", thrown))
            }
            // The outermost answer decides between the two kinds too.
            assertLeftOpen(RuntimeException("wrapped", refusal(handled).apply { initCause(problem("peer.failed")) }))
        }

    @Test
    fun `a wrapped refusal in the called command's lane, and a voided request, leave the command FAILED`(): Unit =
        runBlocking {
            // Unwrapped, the kernel relays it as the command's own rejection (OpenNestedCallTest).
            assertFailed(RuntimeException("wrapped", refusal(Hop.committed("shop"))))
            val voided = FrameworkCodes.COMMAND_REQUEST_VOIDED
            // No attempt of it ever commits, whether its result was read or not.
            assertFailed(problem(voided, status = 409))
            for (hop in listOf(Hop.accepted("shop"), Hop.committed("shop"))) {
                assertFailed(RuntimeException("wrapped", refusal(hop, code = voided)))
                assertFailed(problem(voided, result = answerAt(hop, code = voided), status = 409))
            }
        }

    @Test
    fun `a call with a final answer, or a query that fails for good, leaves the command FAILED`(): Unit = runBlocking {
        val answered = listOf(
            // Neither a command's answer nor one a retry gets past: a query's, or a failure of this process.
            problem("peer.out-of-stock"),
            problem(FrameworkCodes.COMMAND_FAILED),
            problem(FrameworkCodes.AGGREGATE_HISTORY_INCOMPLETE),
            problem(FrameworkCodes.QUERY_INVALID, status = 400),
            problem(FrameworkCodes.QUERY_FAILED),
            problem(FrameworkCodes.AUTH_FORBIDDEN, status = 403),
            // The called command failed, or was rejected, in its aggregate's lane: no attempt of it committed.
            problem(FrameworkCodes.COMMAND_FAILED, result = answerAt(Hop.committed("shop"))),
            problem(
                "peer.busy",
                RetryAdvice.NEW_REQUEST,
                result = answerAt(Hop.committed("shop"), CommandResult.Status.REJECTED),
                status = 409,
            ),
            // The outermost problem decides here too: the service on the way answered for good.
            problem(
                FrameworkCodes.COMMAND_FAILED,
                cause = problem(FrameworkCodes.WAIT_TIMEOUT, RetryAdvice.SAME_REQUEST),
            ),
        )
        answered.forEach { assertFailed(it) }
    }

    @Test
    fun `a query that ran out of its time still ends the decision as DECIDE_TIMEOUT, not as an open call`(): Unit =
        runBlocking {
            val limited = DecideTimeoutException.query(
                Place::class.java,
                "decide function",
                problem(FrameworkCodes.QUERY_TIMEOUT, RetryAdvice.SAME_REQUEST),
            )
            settlementOf(limited).committed.error!!.code.assert().isEqualTo(ResultCodes.DECIDE_TIMEOUT)
        }

    private companion object {
        /** What a target says of its own command: never told to the caller of the command that called it. */
        const val PEER_DETAIL = "SECRET-PEER-DETAIL-4410"
    }
}
