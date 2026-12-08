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
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.call.DecidingCommand
import org.junit.jupiter.api.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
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
        failure.cause.assert().isSameAs(timedOut)
        log.read(model.type.ref("t", "b-1")).toList().assert().isEmpty()
    }

    private companion object {
        val WITHIN = 10.seconds
    }
}
