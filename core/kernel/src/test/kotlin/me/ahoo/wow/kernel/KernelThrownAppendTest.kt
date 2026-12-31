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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.observation.Observation
import me.ahoo.wow.spi.observation.Observer
import org.junit.jupiter.api.Test
import java.io.IOException

/**
 * What a log's throw says of an append: nothing (#10880). The version slot says whether the stream is there, and an
 * attempt whose stream may be is never compensated; only an answer that nothing was written gives its holds up.
 */
class KernelThrownAppendTest {
    /** The products whose undo ran, in order. */
    private val undone = mutableListOf<String>()

    private val model = aggregate<CartState>("example", "cart") {
        initial { CartState(it.id) }
        decide<CreateCart>(Creation.REQUIRED) { _, command -> Decision.events(CartCreated(command.owner)) }
        decide<AddItem> { _, command ->
            onAppendFailure { undone += command.productId }
            Decision.events(ItemAdded(command.productId, command.quantity))
        }
        evolve<CartCreated> { owner = it.owner }
        evolve<ItemAdded> { items[it.productId] = (items[it.productId] ?: 0) + it.quantity }
    }
    private val ref = model.type.ref("tenant", "cart-1")
    private val log = ThrowingLog()
    private val kernel = Kernel(log, options = KernelOptions(recentRequests = 256))
    private var sequence = 0

    private fun command(product: String) =
        Command("command-${++sequence}", "request-$sequence", ref, AddItem(product, 1))

    private suspend fun create() {
        kernel.execute(model, Command("create", "create", ref, CreateCart("alice")))
    }

    private suspend fun batch(vararg products: String): List<BatchOutcome> =
        kernel.executeBatch(model, products.map { QueuedCommand(command(it)) })

    private fun BatchOutcome.outcome(): CommandOutcome = (this as BatchOutcome.Done).outcome

    private fun CommandOutcome.committedAt(version: Int) {
        (this as CommandOutcome.Committed).stream.version.assert().isEqualTo(version)
    }

    private fun CommandOutcome.unknownFor(failure: Throwable) {
        (this as CommandOutcome.Unknown).cause.assert().isSameAs(failure)
    }

    private suspend fun versions(): List<Int> = log.memory.read(ref).toList().map { it.version }

    /** An in-memory log that commits [lands] of a call's streams and then throws [failure], when set. */
    private class ThrowingLog(val memory: InMemoryEventLog = InMemoryEventLog()) : EventLog by memory {
        var failure: Throwable? = null
        var lands = 0

        /** What an appendAll answers instead, when set. */
        var answer: (suspend (List<Append>) -> List<AppendOutcome>)? = null

        /** What reading an aggregate's entries, the read that settles an unknown append, throws, when set. */
        var readFailure: Throwable? = null
        var lookupFailure: Throwable? = null
        var reads = 0
        var lookups = 0

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
            appendAll(listOf(Append.of(stream, transport))).single()

        override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
            answer?.let { return it(streams) }
            val failure = failure ?: return memory.appendAll(streams)
            if (lands > 0) memory.appendAll(streams.take(lands))
            throw failure
        }

        override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> {
            reads++
            val failure = readFailure ?: return memory.readEntries(ref, fromVersion, toVersion)
            return flow { throw failure }
        }

        override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? {
            lookups++
            lookupFailure?.let { throw it }
            return memory.findByRequestId(ref, requestId)
        }

        /** Commits [streams] themselves, whatever is set. */
        suspend fun commit(streams: List<Append>): List<AppendOutcome> = memory.appendAll(streams)

        /** Appends another request's stream at [version] of [ref], as another node would. */
        suspend fun takeSlot(ref: AggregateRef, version: Int) {
            memory.append(
                EventStreamRecord(
                    ref = ref,
                    version = version,
                    commandId = "other-$version",
                    requestId = "other-$version",
                    commandType = "example.cart.AddItem",
                    commitTime = 1L,
                    events = listOf(EventRecord("example.cart.ItemAdded", 1, """{"productId":"x","quantity":1}""")),
                    scope = Scope.NONE,
                    appendId = "append-other-$version",
                ),
            )
        }
    }

    @Test
    fun `an appendAll that lands and throws commits every command of the batch`() = runTest {
        create()
        log.failure = IOException("connection reset")
        log.lands = 2
        val outcomes = batch("a", "b")
        outcomes[0].outcome().committedAt(2)
        outcomes[1].outcome().committedAt(3)
        undone.assert().describedAs("an undo for a stream the log holds").isEmpty()
        log.reads.assert().describedAs("each stream's slot read").isEqualTo(2)
    }

    @Test
    fun `an appendAll that throws with nothing landed leaves every command unknown, its slot read once`() = runTest {
        create()
        val failure = IOException("connection reset")
        log.failure = failure
        batch("a", "b", "c").forEach { it.outcome().unknownFor(failure) }
        undone.assert().describedAs("an undo for a write that may still land").isEmpty()
        log.reads.assert().describedAs("the first stream's slot read, those behind it not").isEqualTo(1)
        log.lookups.assert().isZero()
        // The state the batch evolved is dropped: the next command decides on the log's.
        log.failure = null
        batch("d").single().outcome().committedAt(2)
    }

    @Test
    fun `an appendAll that throws once the first stream landed commits it and leaves the others unknown`() = runTest {
        create()
        val failure = IOException("connection reset")
        log.failure = failure
        log.lands = 1
        val outcomes = batch("a", "b", "c")
        outcomes[0].outcome().committedAt(2)
        outcomes.drop(1).forEach { it.outcome().unknownFor(failure) }
        undone.assert().isEmpty()
        log.reads.assert().isEqualTo(2)
    }

    @Test
    fun `an appendAll that throws with its versions taken by another request is decided again`() = runTest {
        create()
        log.answer = {
            log.takeSlot(ref, 2)
            log.answer = null
            throw IOException("connection reset")
        }
        val outcomes = batch("a", "b")
        // Surely not appended: version 2 is another stream's. The first is decided again at once, alone.
        outcomes[0].outcome().committedAt(3)
        outcomes[1].assert().isEqualTo(BatchOutcome.Again)
        undone.assert().containsExactly("a", "b")
        versions().assert().containsExactly(1, 2, 3)
    }

    @Test
    fun `a version conflict is decided again, in a batch and alone`() = runTest {
        create()
        log.answer = { streams ->
            log.takeSlot(ref, 2)
            log.answer = null
            log.commit(streams)
        }
        val outcomes = batch("a", "b")
        outcomes[0].outcome().committedAt(3)
        outcomes[1].assert().isEqualTo(BatchOutcome.Again)
        undone.assert().containsExactly("a", "b")

        log.answer = { streams ->
            log.takeSlot(ref, 4)
            log.answer = null
            log.commit(streams)
        }
        kernel.execute(model, command("c")).committedAt(5)
        undone.assert().containsExactly("a", "b", "c")
    }

    @Test
    fun `a cancellation the backend throws, and an error short of fatal, say as little as any other throw`() = runTest {
        create()
        listOf(CancellationException("The driver's own."), StackOverflowError(), AssertionError("boom"))
            .forEach { failure ->
                log.failure = failure
                log.lands = 0
                batch("a", "b").forEach { it.outcome().unknownFor(failure) }
                kernel.execute(model, command("c")).unknownFor(failure)
                // Landed and thrown: the slot says it is there.
                log.lands = 1
                kernel.execute(model, command("d")).assert().isInstanceOf(CommandOutcome.Committed::class.java)
            }
        undone.assert().isEmpty()
        versions().assert().containsExactly(1, 2, 3, 4)
    }

    @Test
    fun `the caller's own cancellation is thrown on, alone and in a batch, and nothing is compensated`() = runTest {
        create()
        listOf<suspend () -> Any>({ kernel.execute(model, command("a")) }, { batch("a", "b") }).forEach { run ->
            var result: Result<Any>? = null
            val caller = launch(start = CoroutineStart.LAZY) { result = runCatching { run() } }
            // The append itself runs where no cancellation reaches it: only the caller's context tells whose this is.
            log.answer = {
                caller.cancel()
                throw CancellationException("The driver's, interrupted with its caller.")
            }
            caller.join()
            result?.exceptionOrNull().assert().isInstanceOf(CancellationException::class.java)
        }
        undone.assert().isEmpty()
        log.reads.assert().describedAs("nobody waits for what the slot holds").isZero()
    }

    @Test
    fun `an unwritable stream whose cause is fatal to the JVM throws it, and nothing is compensated`() = runTest {
        create()
        log.answer = { streams -> streams.map { AppendOutcome.Unwritable.of(OutOfMemoryError("not really")) } }
        // Not the same instance: a coroutine's boundary copies what it rethrows, for its stack trace.
        listOf<suspend () -> Any>({ kernel.execute(model, command("a")) }, { batch("b", "c") }).forEach { run ->
            runCatching { run() }.exceptionOrNull().assert()
                .isInstanceOf(OutOfMemoryError::class.java).hasMessage("not really")
        }
        undone.assert().isEmpty()
    }

    @Test
    fun `a fatal error of a lone append is thrown, and nothing is compensated`() = runTest {
        create()
        // Of the append itself, and of the read that settles one whose answer was lost.
        log.failure = OutOfMemoryError("not really")
        val appending = runCatching { kernel.execute(model, command("a")) }.exceptionOrNull()
        appending.assert().isInstanceOf(OutOfMemoryError::class.java)
        log.failure = IOException("connection reset")
        log.readFailure = OutOfMemoryError("not really")
        val settling = runCatching { kernel.execute(model, command("b")) }.exceptionOrNull()
        settling.assert().isInstanceOf(OutOfMemoryError::class.java)
        undone.assert().isEmpty()
    }

    @Test
    fun `a command alone whose append throws is unknown, or committed when its slot holds it`() = runTest {
        create()
        // One instance, as a driver that has a shared one throws it: the append's, and its settling read's.
        val failure = IOException("connection reset")
        log.failure = failure
        log.readFailure = failure
        kernel.execute(model, command("a")).unknownFor(failure)
        failure.suppressed.assert().isEmpty()

        log.readFailure = null
        kernel.execute(model, command("b")).unknownFor(failure)
        log.lands = 1
        kernel.execute(model, command("c")).committedAt(2)
        undone.assert().isEmpty()
        log.lookups.assert().isZero()
    }

    @Test
    fun `a batch whose store was not reached fails every command with it, compensated, after one lookup`() = runTest {
        create()
        val unavailable = StorageUnavailableException("The store is unavailable.")
        log.answer = { streams -> streams.map { AppendOutcome.Unwritable.of(unavailable) } }
        log.lookupFailure = unavailable
        val outcomes = batch("a", "b", "c")
        // None runs again: each would wait for the same store.
        outcomes.size.assert().isEqualTo(3)
        outcomes.forEach { (it as BatchOutcome.Failed).failure.assert().isSameAs(unavailable) }
        undone.assert().containsExactly("a", "b", "c")
        log.lookups.assert().isEqualTo(1)
        log.reads.assert().isZero()
        unavailable.suppressed.assert().isEmpty()
    }

    @Test
    fun `a settling read the backend cancels leaves its command unknown and the others as they are`() = runTest {
        create()
        val reset = IOException("connection reset")
        log.answer = { streams -> log.commit(streams.take(1)) + AppendOutcome.Unknown(reset) }
        log.readFailure = CancellationException("The driver's own.")
        val outcomes = batch("a", "b")
        outcomes[0].outcome().committedAt(2)
        outcomes[1].outcome().unknownFor(reset)
        undone.assert().isEmpty()
    }

    @Test
    fun `an append whose transport cannot be encoded was not made, and fails compensated`() = runTest {
        create()
        val failure = IllegalStateException("No trace.")
        val traced = Kernel(
            log,
            options = KernelOptions(recentRequests = 256),
            observer = object : Observer {
                override fun appending(stream: EventStreamRecord): Observation = object : Observation {
                    override val trace: Map<String, String> get() = throw failure
                }
            },
        )
        val outcomes = traced.executeBatch(model, listOf("a", "b").map { QueuedCommand(command(it)) })
        outcomes.forEach { (it as BatchOutcome.Failed).failure.assert().isSameAs(failure) }
        val alone = runCatching { traced.execute(model, command("c")) }.exceptionOrNull()
        alone.assert().isInstanceOf(IllegalStateException::class.java)
        alone?.message.assert().isEqualTo("No trace.")
        undone.assert().containsExactly("a", "b", "c")
        versions().assert().containsExactly(1)
    }
}
