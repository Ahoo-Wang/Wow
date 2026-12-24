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

package me.ahoo.wow.runtime

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.DecideTimeoutException
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A command's decision is bounded by its aggregate's lane (#8484): a decide function or after hook that does not return
 * is ended once it has run the bound, its command answered as timed out with nothing appended, and the lane, its place
 * in the node's bound and the commands behind it move on. The watch sweeps the lanes every [PERIOD], in real time.
 */
class DecideBoundTest {
    data class Hang(val name: String)
    data class Block(val name: String)
    data class Hooked(val name: String)
    data class Slow(val millis: Long)
    data class Add(val amount: Int)
    data class Push(val amount: Int)
    data class Pause(val name: String)
    data class Added(val amount: Int)

    class Counter(val id: String) {
        var total = 0
    }

    private val entered = CompletableDeferred<Unit>()
    private val interrupted = AtomicBoolean()
    private val attemptEntered = List(2) { CompletableDeferred<Unit>() }
    private val attemptRelease = List(2) { CompletableDeferred<Unit>() }

    private val model = aggregate<Counter>("test", "counter") {
        initial { Counter(it.id) }
        decideSuspending<Hang>(Creation.ALLOWED) { _, _ ->
            entered.complete(Unit)
            awaitCancellation()
        }
        decideBlocking<Block>(Creation.ALLOWED) { _, _ ->
            entered.complete(Unit)
            try {
                // A call that blocks its thread where an interrupt reaches, as a socket read does.
                LinkedBlockingQueue<Unit>().take()
            } catch (interrupt: InterruptedException) {
                interrupted.set(true)
                throw interrupt
            }
            Decision.events(Added(0))
        }
        decide<Hooked>(Creation.ALLOWED) { _, _ -> Decision.events(Added(0)) }
        afterSuspending(include = setOf(Hooked::class.java)) { _, _ ->
            entered.complete(Unit)
            awaitCancellation()
        }
        // Pure: no I/O, so nothing would end it, and it is not bounded.
        decide<Slow>(Creation.ALLOWED) { _, body ->
            Thread.sleep(body.millis)
            Decision.events(Added(0))
        }
        decideSuspending<Add>(Creation.ALLOWED) { _, body -> Decision.events(Added(body.amount)) }
        decide<Push>(Creation.ALLOWED) { _, body -> Decision.events(Added(body.amount)) }
        decideSuspending<Pause>(Creation.ALLOWED) { _, _ ->
            val attempt = paused.getAndIncrement()
            attemptEntered[attempt].complete(Unit)
            attemptRelease[attempt].await()
            Decision.events(Added(0))
        }
        evolve<Added> { total += it.amount }
    }

    private val sequence = AtomicInteger()

    /** How many attempts of a [Pause] decided. */
    private val paused = AtomicInteger()
    private val watching = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun stop() {
        watching.cancel()
    }

    private fun command(id: String, body: Any): Command<Any> {
        val n = sequence.incrementAndGet()
        return Command("c-$n", "r-$n", model.type.ref("t", id), body)
    }

    /** An executor whose decisions run [BOUND] at most, its lanes swept every [PERIOD] as a node's watch does. */
    private fun bounded(log: EventLog = InMemoryEventLog(), limit: InFlightLimit = InFlightLimit()) =
        Executor(Kernel(log), limit = limit, decideTimeout = { BOUND }).also { executor ->
            watching.launch {
                while (isActive) {
                    delay(PERIOD)
                    executor.sweep()
                }
            }
        }

    @Test
    fun `a hung decision should be ended at its bound, appending nothing, and the commands behind it should run`(): Unit =
        runBlocking {
            val limit = InFlightLimit()
            val executor = bounded(limit = limit)
            val started = TimeSource.Monotonic.markNow()
            val hung = async(Dispatchers.Default) { runCatching { executor.execute(model, command("x", Hang("x"))) } }
            withTimeout(WITHIN) { entered.await() }
            // Queued behind it, with no wait of its own: before the bound, it waited for good.
            val behind = async(Dispatchers.Default) { executor.execute(model, command("x", Add(1))) }

            val failure = withTimeout(WITHIN) { hung.await() }.exceptionOrNull()
            failure.assert().isInstanceOf(DecideTimeoutException::class.java)
            failure!!.message.assert().contains("Hang", "ran past their bound of $BOUND", "committed nothing")
            started.elapsedNow().assert().isGreaterThanOrEqualTo(BOUND)
            // The hung command appended nothing: the one behind it is the aggregate's first commit.
            val committed = withTimeout(WITHIN) { behind.await() } as CommandOutcome.Committed
            committed.stream.version.assert().isEqualTo(1)
            limit.inFlight.assert().isEqualTo(0)
            executor.commandsInFlight.assert().isEqualTo(0)
            executor.activeLanes.assert().isEqualTo(0)
        }

    // A bound of its own, a little over the decision's, in a thread of its own: were the thread not interrupted, the row
    // fails within it, never hangs (a runBlocking that is interrupted waits for its coroutine).
    @Test
    @Timeout(value = 3, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a hung blocking decision should have its thread interrupted at its bound`(): Unit = runBlocking {
        val executor = bounded()
        val failure = withTimeout(WITHIN) {
            runCatching { executor.execute(model, command("b", Block("b"))) }.exceptionOrNull()
        }
        failure.assert().isInstanceOf(DecideTimeoutException::class.java)
        interrupted.get().assert().isTrue()
        executor.execute(model, command("b", Add(1))).assert().isInstanceOf(CommandOutcome.Committed::class.java)
    }

    @Test
    fun `a hung after hook should be ended at the bound too`(): Unit = runBlocking {
        val executor = bounded()
        val failure = withTimeout(WITHIN) {
            runCatching { executor.execute(model, command("h", Hooked("h"))) }.exceptionOrNull()
        }
        failure.assert().isInstanceOf(DecideTimeoutException::class.java)
        executor.execute(model, command("h", Add(1))).assert().isInstanceOf(CommandOutcome.Committed::class.java)
    }

    @Test
    fun `a pure decision should not be bounded, however long it runs`(): Unit = runBlocking {
        val executor = bounded()
        val slow = withTimeout(WITHIN) {
            executor.execute(model, command("p", Slow(PAST_THE_BOUND.inWholeMilliseconds)))
        }
        slow.assert().isInstanceOf(CommandOutcome.Committed::class.java)
    }

    @Test
    fun `an append that runs past the bound should not be cut, and the command should commit`(): Unit = runBlocking {
        val log = InMemoryEventLog()
        // An append slower than the bound: the decision ended before it, and nothing cuts it.
        val delegating = object : EventLog by log {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
                delay(PAST_THE_BOUND)
                return log.append(stream, transport)
            }
        }
        val executor = bounded(delegating)
        val added = withTimeout(WITHIN) { executor.execute(model, command("a", Add(1))) }
        added.assert().isInstanceOf(CommandOutcome.Committed::class.java)
    }

    @Test
    fun `a batch led by a hung decision should end it at its bound, and commit the pure commands it took`(): Unit =
        runBlocking {
            val executor = bounded()
            val ref = model.type.ref("t", "q")
            // A pure command leads, sleeping, while the hung one and two pure ones queue behind it: the next batch is
            // the three, which runs its first alone, within the bound (Kernel.executeBatch).
            val leader = async(Dispatchers.Default) {
                executor.execute(model, command("q", Slow(PAST_THE_BOUND.inWholeMilliseconds)))
            }
            eventually { executor.activeLanes == 1 }
            val hung = async(Dispatchers.Default) { runCatching { executor.execute(model, command("q", Hang("q"))) } }
            eventually { executor.queuedIn(ref) == 1 }
            val pushes = (1..2).map { amount ->
                async(Dispatchers.Default) { executor.execute(model, command("q", Push(amount))) }
            }
            eventually { executor.queuedIn(ref) == 3 }

            val committed = CommandOutcome.Committed::class.java
            withTimeout(WITHIN) { leader.await() }.assert().isInstanceOf(committed)
            val failure = withTimeout(WITHIN) { hung.await() }.exceptionOrNull()
            failure.assert().isInstanceOf(DecideTimeoutException::class.java)
            pushes.forEach { withTimeout(WITHIN) { it.await() }.assert().isInstanceOf(committed) }
        }

    @Test
    fun `each attempt of a command decided again after a version conflict should be bounded on its own`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val other = Executor(Kernel(log))
            // The first append races another command of the aggregate: the command is decided again on the newer state.
            val racing = object : EventLog by log {
                var raced = false

                override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
                    if (!raced) {
                        raced = true
                        other.execute(model, command("c", Push(1)))
                    }
                    return log.append(stream, transport)
                }
            }
            // Controlled monotonic clock + manual sweeps: each attempt runs two thirds of BOUND in clock time (four
            // thirds together, past BOUND), with no dependence on wall-clock scheduling.
            val now = AtomicLong(0L)
            val executor = Executor(Kernel(racing), decideTimeout = { BOUND }, decideNanos = { now.get() })
            val decided = async(Dispatchers.Default) {
                executor.execute(model, command("c", Pause("c")))
            }

            withTimeout(WITHIN) { attemptEntered[0].await() }
            now.addAndGet((BOUND * 2 / 3).inWholeNanoseconds)
            executor.sweep()
            attemptRelease[0].complete(Unit)

            withTimeout(WITHIN) { attemptEntered[1].await() }
            now.addAndGet((BOUND * 2 / 3).inWholeNanoseconds)
            executor.sweep()
            attemptRelease[1].complete(Unit)

            withTimeout(WITHIN) { decided.await() }.assert().isInstanceOf(CommandOutcome.Committed::class.java)
            paused.get().assert().isEqualTo(2)
        }

    private companion object {
        val BOUND: Duration = 300.milliseconds
        val PERIOD: Duration = 50.milliseconds

        /** Longer than the bound and a sweep. */
        val PAST_THE_BOUND: Duration = 600.milliseconds

        /** How long a row waits in real time for what its bound already ends. */
        val WITHIN: Duration = 10.seconds
    }
}
