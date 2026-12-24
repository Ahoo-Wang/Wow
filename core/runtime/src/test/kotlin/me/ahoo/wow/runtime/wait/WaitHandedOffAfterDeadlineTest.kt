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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.cluster.CommandRouter
import me.ahoo.wow.runtime.timer.TestClock
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A command whose wait ends during a suspension before the router (#8945):
 * - An admitted command whose wait ends before the coordinator's execution scope takes it is withdrawn, not started,
 *   whether the deadline thread or the hand-off notices first.
 * - A derived command whose wait ends while its ACCEPTED signal is sent routes without the wait (so held and forwarded
 *   partitions both execute it without signalling post-commit).
 */
class WaitHandedOffAfterDeadlineTest {
    data class Add(val note: String = "")
    data class Added(val note: String)

    /** A dispatcher that runs nothing until the test runs what it queued, on the test's own thread, a task at a time. */
    private class ManualDispatcher : CoroutineDispatcher() {
        private val queued = ArrayDeque<Runnable>()

        val pending: Int get() = synchronized(queued) { queued.size }

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            synchronized(queued) { queued.addLast(block) }
        }

        /** Runs the first queued task, to its next suspension. */
        fun runNext() {
            val next = synchronized(queued) { queued.removeFirstOrNull() } ?: return
            next.run()
        }

        /** Runs what is queued, and what that queues in turn. */
        fun runAll() {
            while (pending > 0) runNext()
        }
    }

    private val model = aggregate<Any>("shop", "order") {
        initial { Any() }
        decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(Added(body.note)) }
        evolve<Added> { }
    }

    private val log = InMemoryEventLog(partitions = 2)
    private val registry = WaitRegistry()
    private val origin = Origin("shop", "node-1")
    private val directory = object : SubscriptionDirectory {
        override fun kindOf(context: String, subscription: String): FunctionKind? = null

        override suspend fun hasHandled(subscription: String, stream: EventStreamRecord): Boolean = false
    }
    private val observed = CopyOnWriteArrayList<String>()
    private val observer = object : Observer {
        override fun observed(event: ObservedEvent) {
            when (event) {
                is ObservedEvent.Refused -> observed += "refused ${event.code}"
                is ObservedEvent.WaitTimedOut -> observed += "timed out at ${event.stage}"
                else -> Unit
            }
        }
    }

    /** The coordinator's and the executor's clock: it stands still until a row moves it past a wait's deadline. */
    private val clock = TestClock()

    /** The deadlines, held: a row passes them once the wait got where the row wants it to time out. */
    private val deadlines = HeldDeadlines()

    private fun coordinator(
        context: CoroutineContext = EmptyCoroutineContext,
        signals: SignalSender = LocalSignalSender(origin.node, registry),
        router: CommandRouter = CommandRouter.LOCAL,
    ) = WaitCoordinator(
        Executor(Kernel(log), clock = clock),
        registry,
        directory,
        signals,
        origin,
        WaitOptions(),
        router = router,
        clock = clock,
        executionContext = context,
        observer = observer,
        deadlines = deadlines,
    )

    private fun command(id: String, body: Any, requestId: String, wait: WaitPlan) =
        Command(id, requestId, model.type.ref("t", "o-1"), body, wait = wait)

    /** What the log holds for a request: its stream, or nothing. */
    private suspend fun streamOf(requestId: String): EventStreamRecord? =
        log.findByRequestId(model.type, "t", requestId) as? EventStreamRecord

    @Test
    fun `an admitted command whose wait ends before its execution was handed off is not started`(): Unit = runBlocking {
        val manual = ManualDispatcher()
        val coordinator = coordinator(context = manual)
        val late = command("c-2", Add("late"), "r-2", WaitPlan.COMMITTED.within(200.milliseconds))
        val answer = async(start = CoroutineStart.UNDISPATCHED) { coordinator.execute(model, late) }

        // The wait is registered and answered at ACCEPTED; its execution is handed off, and not started.
        manual.runNext()
        manual.pending.assert().isEqualTo(1)
        streamOf("r-2").assert().isNull()

        // The wait ends before the hand-off runs.
        clock.advance(1.seconds)
        deadlines.pass()
        manual.runAll()
        val answered = withTimeout(5.seconds) { answer.await() }
        coordinator.join()

        answered.status.assert().isEqualTo(CommandResult.Status.FAILED)
        answered.error!!.code.assert().isEqualTo(ResultCodes.WAIT_TIMEOUT)
        answered.hop.stage.assert().isEqualTo(Stage.ACCEPTED)
        streamOf("r-2").assert().isNull()
        // The timeout and the withdrawal are both observed, whichever noticed the deadline first.
        observed.assert().containsExactlyInAnyOrder("timed out at ACCEPTED", "refused ${ResultCodes.WAIT_TIMEOUT}")
    }

    @Test
    fun `an admitted command withdrawn at hand-off before the deadline thread fires ends its wait as timed out`(): Unit =
        runBlocking {
            val manual = ManualDispatcher()
            val coordinator = coordinator(context = manual)
            val late = command("c-2b", Add("late-hand-off"), "r-2b", WaitPlan.COMMITTED.within(200.milliseconds))
            val answer = async(start = CoroutineStart.UNDISPATCHED) { coordinator.execute(model, late) }

            manual.runNext()
            manual.pending.assert().isEqualTo(1)

            // The clock passes the deadline while the deadline thread has not fired yet.
            clock.advance(200.milliseconds)
            manual.runAll()
            val answered = withTimeout(5.seconds) { answer.await() }
            coordinator.join()

            answered.status.assert().isEqualTo(CommandResult.Status.FAILED)
            answered.error!!.code.assert().isEqualTo(ResultCodes.WAIT_TIMEOUT)
            answered.hop.stage.assert().isEqualTo(Stage.ACCEPTED)
            streamOf("r-2b").assert().isNull()
            observed.assert().containsExactlyInAnyOrder("timed out at ACCEPTED", "refused ${ResultCodes.WAIT_TIMEOUT}")
        }

    /** Nothing of it was to start: its request committed before, so there is nothing to withdraw (#10876). */
    @Test
    fun `a command whose answer is known is answered by it, though its hand-off runs past its deadline`(): Unit =
        runBlocking {
            val committed = coordinator().execute(model, command("c-5", Add("first"), "r-5", WaitPlan.COMMITTED))
            committed.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            val manual = ManualDispatcher()
            val coordinator = coordinator(context = manual)
            val known = KnownAnswer(CommandOutcome.AlreadyCommitted(streamOf("r-5")!!), committed.function)
            // The input's body, as admission answers with: no command of the model's.
            val retry = command("c-6", "an input", "r-5", WaitPlan.COMMITTED.within(200.milliseconds))
            val answer = async(start = CoroutineStart.UNDISPATCHED) { coordinator.answer(model, retry, known).toList() }

            manual.runNext()
            manual.pending.assert().isEqualTo(1)
            clock.advance(200.milliseconds)
            manual.runAll()
            val answered = withTimeout(5.seconds) { answer.await() }.last()
            coordinator.join()

            answered.status.assert().describedAs(answered.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            answered.duplicate.assert().isTrue()
            answered.function.assert().isEqualTo(committed.function)
            observed.assert().isEmpty()
        }

    /** Control: the same hand-off, run while the wait has time left. */
    @Test
    fun `control - an admitted command handed off within its wait runs`(): Unit = runBlocking {
        val manual = ManualDispatcher()
        val coordinator = coordinator(context = manual)
        val inTime = command("c-3", Add("in time"), "r-3", WaitPlan.COMMITTED.within(5.seconds))
        val answer = async(start = CoroutineStart.UNDISPATCHED) { coordinator.execute(model, inTime) }
        manual.runNext()
        manual.runAll()
        val answered = withTimeout(5.seconds) { answer.await() }
        coordinator.join()

        answered.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        streamOf("r-3")!!.version.assert().isEqualTo(1L)
    }

    /** Place 1: a derived command whose wait ends while its ACCEPTED signal is sent routes without the wait. */
    @Test
    fun `a derived command whose wait ends while its ACCEPTED signal is sent routes without the wait`(): Unit =
        runBlocking {
            val sending = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val signalled = CopyOnWriteArrayList<Stage>()
            val routedWaits = CopyOnWriteArrayList<WaitContext?>()
            val signals = SignalSender { _, signal, _ ->
                signalled += signal.result.hop.stage
                if (signal.result.hop.stage == Stage.ACCEPTED) {
                    sending.complete(Unit)
                    gate.await()
                }
            }
            val spyRouter = object : CommandRouter {
                override suspend fun route(
                    model: AggregateModel<*>,
                    command: Command<*>,
                    wait: WaitContext?,
                    local: suspend () -> Settlement,
                ): Settlement {
                    routedWaits += wait
                    return local()
                }
            }
            val coordinator = coordinator(signals = signals, router = spyRouter)
            val wait = WaitContext("w-1", origin, listOf(Hop.accepted(), Hop.committed("shop")), clock.millis() + 200)
            val derived = command("c-4", Add("derived"), "r-4", WaitPlan.COMMITTED)
            val forwarded = async(start = CoroutineStart.UNDISPATCHED) { coordinator.forward(model, derived, wait) }
            withTimeout(5.seconds) { sending.await() }

            // The wait ends while the ACCEPTED signal is in flight.
            clock.advance(1.seconds)
            gate.complete(Unit)
            val settlement = withTimeout(5.seconds) { forwarded.await() }
            coordinator.join()

            settlement.committed.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            streamOf("r-4")!!.version.assert().isEqualTo(1L)
            routedWaits.assert().containsExactly(null)
            // Only ACCEPTED was signalled before the deadline; no post-commit signal was sent after expiry.
            signalled.assert().containsExactly(Stage.ACCEPTED)
        }

    /** Control: a derived command signalled within its wait routes with the wait and signals COMMITTED. */
    @Test
    fun `control - a derived command signalled within its wait routes with the wait and signals COMMITTED`(): Unit =
        runBlocking {
            val signalled = CopyOnWriteArrayList<Stage>()
            val routedWaits = CopyOnWriteArrayList<WaitContext?>()
            val signals = SignalSender { _, signal, _ -> signalled += signal.result.hop.stage }
            val spyRouter = object : CommandRouter {
                override suspend fun route(
                    model: AggregateModel<*>,
                    command: Command<*>,
                    wait: WaitContext?,
                    local: suspend () -> Settlement,
                ): Settlement {
                    routedWaits += wait
                    return local()
                }
            }
            val coordinator = coordinator(signals = signals, router = spyRouter)
            val wait = WaitContext("w-2", origin, listOf(Hop.accepted(), Hop.committed("shop")), clock.millis() + 5_000)
            val derived = command("c-5", Add("in time"), "r-5", WaitPlan.COMMITTED)
            val settlement = coordinator.forward(model, derived, wait)
            coordinator.join()

            settlement.committed.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            streamOf("r-5")!!.version.assert().isEqualTo(1L)
            routedWaits.assert().containsExactly(wait)
            signalled.assert().containsExactly(Stage.ACCEPTED, Stage.COMMITTED)
        }
}
