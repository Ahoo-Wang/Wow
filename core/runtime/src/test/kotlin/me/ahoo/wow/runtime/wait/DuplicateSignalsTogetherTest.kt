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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.cluster.CommandRouter
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.concurrent.CopyOnWriteArrayList

/**
 * #7324: the root command of a wait, sent through a command topic, is a duplicate, and the owner that ran it signals
 * the waiting node the hop it reached at once and then its commit, which ends the wait. Across nodes each call of the
 * sender may be its own request, and two requests in flight land in either order: here every call is a request, and
 * the test applies them in every order, each request's signals in theirs. The wait ends at the hop in each, as it does
 * when the command runs on the waiting node itself.
 */
class DuplicateSignalsTogetherTest {
    data class Place(val amount: Int)

    private val model = aggregate<Any>("shop", "order") {
        initial { Any() }
        decide<Place>(Creation.ALLOWED) { _, _ -> Decision.NoOp }
    }
    private val command: Command<Any> = Command("c-1", "r-1", model.type.ref("t", "o-1"), Place(1))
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
    private val snapshot = Hop.handled("wow.snapshot", "shop")

    /** Each call of the sender, a request across nodes: the signals it carries, in their order. */
    private val requests = CopyOnWriteArrayList<List<WaitSignal>>()
    private val signals = object : SignalSender {
        override suspend fun send(origin: Origin, signal: WaitSignal, deadline: Long) {
            requests += listOf(signal)
        }

        override suspend fun sendAll(origin: Origin, signals: List<WaitSignal>, deadline: Long) {
            requests += signals
        }
    }
    private val executor = mockk<Executor> {
        coEvery { execute(any(), any(), any()) } returns CommandOutcome.AlreadyCommitted(stream)
    }
    private val directory = mockk<SubscriptionDirectory> {
        every { kindOf(any(), any()) } returns FunctionKind.SYSTEM
        every { covers(any(), any()) } returns true
        // The snapshot is past the first commit for good: the duplicate reached its hop at once.
        coEvery { hasHandled(any(), any()) } returns true
    }
    private val clock = Clock.systemUTC()
    private val executions = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val inherited = InheritedWaits(
        CommandRouter.LOCAL,
        LocalExecution(executor, directory, Observer.NONE, clock) { Origin("shop", "node-2") },
        signals,
        directory,
        HeldDeadlines(),
        WaitOptions(),
        clock,
        Observer.NONE,
        executions,
    )

    @AfterEach
    fun stop() {
        executions.cancel()
    }

    /** Every order of [items]. */
    private fun <T> orders(items: List<T>): List<List<T>> = if (items.size <= 1) {
        listOf(items)
    } else {
        items.indices.flatMap { at -> orders(items - items[at]).map { listOf(items[at]) + it } }
    }

    @Test
    fun `a duplicate's hop and its commit reach the waiting node together, so the wait ends at the hop in any order`():
        Unit = runBlocking {
        for (plan in listOf(listOf(snapshot), listOf(Hop.committed("shop"), snapshot))) {
            requests.clear()
            inherited.forward(model, command, WaitContext("w-1", origin, plan, Long.MAX_VALUE))
            requests.flatten().map { it.result.hop }.assert().containsExactly(snapshot, Hop.committed("shop"))

            for (order in orders(requests.toList())) {
                val state = WaitState(plan, command.id)
                order.flatten().forEach { state.offer(it.result) }
                val outcome = state.outcome!!
                outcome.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
                outcome.duplicate.assert().isTrue()
                outcome.hop.assert().describedAs("the hop of plan %s, the requests in order %s", plan, order)
                    .isEqualTo(snapshot)
            }
        }
    }
}
