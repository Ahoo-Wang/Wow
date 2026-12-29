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

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.NonContiguousHistoryException
import me.ahoo.wow.kernel.UnreadableEventException
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import java.time.Clock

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
}
