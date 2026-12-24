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

package me.ahoo.wow.kernel

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.call.DecidingCommand
import org.junit.jupiter.api.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A decision that does not finish in time (#8484): a `@Blocking` decide function or after hook runs interruptibly, so a
 * cancellation (a stop, or the lane's bound) ends a thread blocked where an interrupt reaches, with the command being
 * decided on that thread; and a statement a store stopped at its time limit fails the command as timed out, not as an
 * unexpected error, having appended nothing.
 */
class DecideTimeoutTest {
    data class Block(val name: String)
    data class BlockAfter(val name: String)
    data class Query(val name: String)
    data class QueryAfter(val name: String)
    data class Throws(val name: String)
    data class Bounds(val name: String)
    data class Awaits(val name: String)
    data class Done(val name: String)

    class Bag(val id: String)

    private val entered = CompletableDeferred<Unit>()
    private val interrupted = AtomicBoolean()
    private val onThread = AtomicReference<DecidingCommand?>()

    /** Blocks where an interrupt reaches, as a socket read does, recording the command decided on its thread. */
    private fun blockUntilInterrupted() {
        onThread.set(DecidingCommand.decidingIn(EmptyCoroutineContext))
        entered.complete(Unit)
        try {
            LinkedBlockingQueue<Unit>().take()
        } catch (interrupt: InterruptedException) {
            interrupted.set(true)
            throw interrupt
        }
    }

    private val timedOut = StorageTimeoutException(java.time.Duration.ofSeconds(30))

    /** What the [Throws] decide function throws. */
    private val thrown = AtomicReference<Throwable>()

    private val model = aggregate<Bag>("test", "bag") {
        initial { Bag(it.id) }
        decideBlocking<Block>(Creation.ALLOWED) { _, body ->
            blockUntilInterrupted()
            Decision.events(Done(body.name))
        }
        decide<BlockAfter>(Creation.ALLOWED) { _, body -> Decision.events(Done(body.name)) }
        afterBlocking(include = setOf(BlockAfter::class.java)) { _, _ ->
            blockUntilInterrupted()
            emptyList()
        }
        decideSuspending<Query>(Creation.ALLOWED) { _, _ -> throw timedOut }
        decide<QueryAfter>(Creation.ALLOWED) { _, body -> Decision.events(Done(body.name)) }
        afterSuspending(include = setOf(QueryAfter::class.java)) { _, _ -> throw timedOut }
        decideSuspending<Throws>(Creation.ALLOWED) { _, _ -> throw thrown.get() }
        decideSuspending<Bounds>(Creation.ALLOWED) { _, _ -> withTimeout(10.milliseconds) { awaitCancellation() } }
        decideSuspending<Awaits>(Creation.ALLOWED) { _, _ ->
            CompletableDeferred<Decision>().apply { cancel() }.await()
        }
        evolve<Done> { }
    }
    private val log = InMemoryEventLog()
    private val kernel = Kernel(log)

    private fun command(body: Any) = Command("c-1", "r-1", model.type.ref("t", "b-1"), body)

    @Test
    fun `a stop should interrupt a blocking decide function, not wait for its thread`(): Unit = runBlocking {
        stopsBlocked(Block("x"))
    }

    @Test
    fun `a stop should interrupt a blocking after hook, not wait for its thread`(): Unit = runBlocking {
        stopsBlocked(BlockAfter("x"))
    }

    private suspend fun stopsBlocked(body: Any) {
        val caller = CoroutineScope(Dispatchers.Default).async { kernel.execute(model, command(body)) }
        withTimeout(WITHIN) { entered.await() }
        // A stop cancels its caller: before, it waited for the blocked thread to return by itself.
        withTimeout(WITHIN) { caller.cancelAndJoin() }
        interrupted.get().assert().isTrue()
        // The command being decided was on the thread, for a call its body makes through runBlocking (#7083).
        onThread.get()!!.ref.assert().isEqualTo(model.type.ref("t", "b-1"))
        log.read(model.type.ref("t", "b-1")).toList().assert().isEmpty()
    }

    @Test
    fun `a store's statement timeout in a decide function should fail the command as timed out`(): Unit =
        runBlocking {
            storeTimedOut(Query("x"), "decide function")
        }

    @Test
    fun `a store's statement timeout in an after hook should fail the command as timed out`(): Unit = runBlocking {
        storeTimedOut(QueryAfter("x"), "after hook")
    }

    private suspend fun storeTimedOut(body: Any, function: String) {
        val failure = runCatching { kernel.execute(model, command(body)) }.exceptionOrNull()
        failure.assert().isInstanceOf(DecideTimeoutException::class.java)
        failure!!.message.assert().contains("A store stopped a statement of the $function", "committed nothing")
        (failure as DecideTimeoutException).bounded.assert().isFalse()
        failure.cause.assert().isSameAs(timedOut)
        log.read(model.type.ref("t", "b-1")).toList().assert().isEmpty()
    }

    @Test
    fun `a query that ran out of its time in process should fail the command as timed out`(): Unit = runBlocking {
        // As the in-process QueryApi answers it: the error catalog's problem of the query core's timeout.
        val problem = WowProblemException(
            FrameworkCodes.QUERY_TIMEOUT,
            504,
            RetryAdvice.NONE,
            null,
            "Query exceeded its execution timeout of 30000 ms.",
            cause = RuntimeException("statement timeout"),
        )
        queryTimedOut(problem)
    }

    @Test
    fun `a query that ran out of its time at a peer should fail the command as timed out`(): Unit = runBlocking {
        // As a Wow client answers it: the peer's problem, relayed.
        val problem = WowProblemException(
            FrameworkCodes.QUERY_TIMEOUT,
            504,
            RetryAdvice.NONE,
            null,
            "The query was answered HTTP 504 wow.query.timeout",
            null,
            null,
            emptyList(),
            relayed = true, challenges = emptyList(),
        )
        queryTimedOut(problem)
    }

    private suspend fun queryTimedOut(problem: WowProblemException) {
        thrown.set(problem)
        val failure = runCatching { kernel.execute(model, command(Throws("x"))) }.exceptionOrNull()
        failure.assert().isInstanceOf(DecideTimeoutException::class.java)
        (failure as DecideTimeoutException).bounded.assert().isFalse()
        failure.message.assert().contains("A query of the decide function", "committed nothing")
        failure.cause.assert().isSameAs(problem)
    }

    @Test
    fun `a wait that ran out in a call the decision made should not be answered as the decision's timeout`(): Unit =
        runBlocking {
            // The callee may have committed: the failure goes on as it was thrown, a command failed as before.
            val waited = WowProblemException(
                FrameworkCodes.WAIT_TIMEOUT,
                504,
                RetryAdvice.SAME_REQUEST,
                1.seconds,
                "The wait ran out of time.",
            )
            thrown.set(waited)
            val failure = runCatching { kernel.execute(model, command(Throws("x"))) }.exceptionOrNull()
            failure.assert().isSameAs(waited)
        }

    @Test
    fun `a call the decision bounded with withTimeout should fail the command as timed out`(): Unit = runBlocking {
        val failure = runCatching { kernel.execute(model, command(Bounds("x"))) }.exceptionOrNull()
        failure.assert().isInstanceOf(DecideTimeoutException::class.java)
        (failure as DecideTimeoutException).bounded.assert().isFalse()
        failure.message.assert().contains("cancelled by a timeout of its own")
    }

    @Test
    fun `a cancellation of its own that is no timeout should fail the command, not as timed out`(): Unit =
        runBlocking {
            val failure = runCatching { kernel.execute(model, command(Awaits("x"))) }.exceptionOrNull()
            failure.assert().isNotNull().isNotInstanceOf(DecideTimeoutException::class.java)
            failure!!.message.assert().contains("cancelled by a cancellation of its own")
        }

    @Test
    fun `a decision bounded by a slot should time out by that slot's clock`(): Unit = runBlocking {
        val now = AtomicLong(0L)
        val slot = DecideSlot(300.milliseconds) { now.get() }
        val call = async(Dispatchers.Default) {
            runCatching { kernel.execute(model, command(Block("x")), bound = DecideBound { slot }) }
        }
        withTimeout(WITHIN) { entered.await() }
        now.addAndGet(200.milliseconds.inWholeNanoseconds)
        slot.sweep()
        call.isActive.assert().isTrue()
        now.addAndGet(100.milliseconds.inWholeNanoseconds)
        slot.sweep()
        val failure = withTimeout(WITHIN) { call.await() }.exceptionOrNull()
        failure.assert().isInstanceOf(DecideTimeoutException::class.java)
        (failure as DecideTimeoutException).bounded.assert().isTrue()
        interrupted.get().assert().isTrue()
    }

    private companion object {
        val WITHIN = 10.seconds
    }
}
