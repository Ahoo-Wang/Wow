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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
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
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.observation.Observation
import me.ahoo.wow.spi.observation.Observer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.io.IOException

/**
 * Each command of a kernel batch is settled by its own fate (#7891, #7506, #7925): one whose stream is surely not
 * appended runs its compensations, one whose stream may have committed does not, and what a command's compensations
 * meet reaches its own answer or the log, never another command's answer.
 */
class KernelBatchSettlementTest {
    /** The products whose undo ran, in order. */
    private val undone = mutableListOf<String>()

    /** What a product's undo throws, when it fails. */
    private val undoFailures = HashMap<String, Throwable>()

    /** What a product's decide function does once it registered its undo, before it decides. */
    private val onDecide = HashMap<String, () -> Unit>()

    private val model = aggregate<CartState>("example", "cart") {
        initial { CartState(it.id) }
        decide<CreateCart>(Creation.REQUIRED) { _, command -> Decision.events(CartCreated(command.owner)) }
        decide<AddItem> { _, command ->
            val product = command.productId
            onAppendFailure {
                undone += product
                undoFailures[product]?.let { throw it }
            }
            onDecide[product]?.invoke()
            Decision.events(ItemAdded(product, command.quantity))
        }
        evolve<CartCreated> { owner = it.owner }
        evolve<ItemAdded> { items[it.productId] = (items[it.productId] ?: 0) + it.quantity }
    }

    private val ref = model.type.ref("tenant", "cart-1")
    private val log = ScriptedLog()
    private val kernel = Kernel(log, options = KernelOptions(recentRequests = 256))
    private var sequence = 0

    private fun queued(product: String, requestId: String = "request-${++sequence}") =
        QueuedCommand(Command("command-${++sequence}", requestId, ref, AddItem(product, 1)))

    private suspend fun create() {
        kernel.execute(model, Command("create", "create", ref, CreateCart("alice")))
    }

    /**
     * The one warning that names [queued]'s command, with the [failures] its compensations met and the failure it was
     * compensated for, [cause].
     */
    private fun warningOf(queued: QueuedCommand, cause: String?, vararg failures: String): Warning =
        Warning(
            "The compensations of ${queued.command.ref}'s command ${queued.command.id} failed.",
            failures.toList(),
            cause,
        )

    /** A warning of the kernel: its message, the messages of its failure's suppressed, and of its failure's cause. */
    private data class Warning(val message: String, val failures: List<String>, val cause: String?)

    private fun BatchOutcome.outcome(): CommandOutcome = (this as BatchOutcome.Done).outcome

    private suspend fun versions(): List<Int> = log.versions(ref)

    @Test
    fun `a batch cancelled between two decisions compensates every command it decided`() = runTest {
        create()
        val outcome = CompletableDeferred<Result<List<BatchOutcome>>>()
        var lane: Job? = null
        launch {
            lane = coroutineContext[Job]
            outcome.complete(
                runCatching {
                    kernel.executeBatch(
                        model,
                        listOf(queued("a"), queued("b"), queued("c")),
                        // Cancelled once the second is decided: the cancellation lands in the third's preparation.
                        appending = { stream, _ -> if (stream.version == 3) lane?.cancel() },
                    )
                },
            )
        }
        outcome.await().exceptionOrNull().assert().isInstanceOf(CancellationException::class.java)
        versions().assert().containsExactly(1)
        // The third was not decided, so it registered nothing.
        undone.assert().containsExactly("a", "b")
    }

    @Test
    fun `a batch abandoned between two decisions answers the first command with its own undo's failure alone`() =
        runTest {
            create()
            undoFailures["a"] = IllegalStateException("undo-a")
            undoFailures["b"] = IllegalStateException("undo-b")
            val abort = IllegalStateException("abort")
            val b = queued("b")
            val logged = kernelWarnings {
                val thrown = assertThrows<IllegalStateException> {
                    kernel.executeBatch(
                        model,
                        listOf(queued("a"), b, queued("c")),
                        appending = { stream, _ -> if (stream.version == 3) throw abort },
                    )
                }
                thrown.assert().isSameAs(abort)
                thrown.suppressed.map { it.message }.assert().containsExactly("undo-a")
            }
            undone.assert().containsExactly("a", "b")
            logged.assert().containsExactly(warningOf(b, "abort", "undo-b"))
            versions().assert().containsExactly(1)
        }

    @Test
    fun `a command cancelled while deciding in a batch logs its undo's failure, not the first command's answer`() =
        runTest {
            create()
            undoFailures["c"] = IllegalStateException("undo-c")
            var lane: Job? = null
            onDecide["c"] = {
                lane?.cancel()
                throw CancellationException("lane stopped")
            }
            val outcome = CompletableDeferred<Result<List<BatchOutcome>>>()
            val c = queued("c")
            val logged = kernelWarnings {
                launch {
                    lane = coroutineContext[Job]
                    outcome.complete(runCatching { kernel.executeBatch(model, listOf(queued("a"), c)) })
                }.join()
            }
            outcome.await().exceptionOrNull().assert().isInstanceOf(CancellationException::class.java)
            undone.assert().containsExactlyInAnyOrder("a", "c")
            // Compensated for the lane's cancellation, as the coroutine library raised it.
            logged.single().cause.assert().isNotNull()
            logged.map { it.copy(cause = null) }.assert().containsExactly(warningOf(c, null, "undo-c"))
            versions().assert().containsExactly(1)
        }

    @Test
    fun `an error deciding a command of a batch is its own, answered when it runs alone`() = runTest {
        create()
        onDecide["c"] = { throw AssertionError("decide-c") }
        val c = queued("c")
        val outcomes = kernel.executeBatch(model, listOf(queued("a"), queued("b"), c))
        outcomes.take(2).map { (it.outcome() as CommandOutcome.Committed).stream.version }
            .assert().containsExactly(2, 3)
        outcomes[2].assert().isEqualTo(BatchOutcome.Again)
        undone.assert().containsExactly("c")
        // Run again alone, it fails its own caller.
        assertThrows<AssertionError> { kernel.executeBatch(model, listOf(c)) }
        versions().assert().containsExactly(1, 2, 3)
    }

    @Test
    fun `a fatal error deciding a command of a batch compensates that command and ends the batch at once`() = runTest {
        create()
        onDecide["c"] = { throw OutOfMemoryError("fatal") }
        assertThrows<OutOfMemoryError> { kernel.executeBatch(model, listOf(queued("a"), queued("b"), queued("c"))) }
        undone.assert().containsExactly("c")
        versions().assert().containsExactly(1)
    }

    @Test
    fun `an error short of fatal deciding the first command of a batch is its own, answered when it runs alone`() =
        runTest {
            create()
            undoFailures["a"] = IllegalStateException("undo-a")
            onDecide["a"] = { throw StackOverflowError("deep") }
            val a = queued("a")
            val logged = kernelWarnings {
                val thrown = assertThrows<StackOverflowError> { kernel.executeBatch(model, listOf(a, queued("b"))) }
                // Decided again alone, as execute decides it: its own undo's failure joins its own answer.
                thrown.suppressed.map { it.message }.assert().containsExactly("undo-a")
            }
            undone.assert().containsExactly("a", "a")
            logged.assert().containsExactly(warningOf(a, "deep", "undo-a"))
            versions().assert().containsExactly(1)
        }

    @Test
    fun `a fatal error of a compensation ends an abandoned batch at once`() = runTest {
        create()
        undoFailures["a"] = OutOfMemoryError("fatal")
        assertThrows<OutOfMemoryError> {
            kernel.executeBatch(
                model,
                listOf(queued("a"), queued("b"), queued("c")),
                appending = { stream, _ -> if (stream.version == 3) throw IllegalStateException("abort") },
            )
        }
        undone.assert().containsExactly("a")
    }

    @Test
    fun `an abandoned batch ends the first command's execution, even when a compensation meets a fatal error`() =
        runTest {
            val ended = mutableListOf<String>()
            val observer = object : Observer {
                override fun executing(command: Command<*>, commandType: String): Observation = object : Observation {
                    private var failure: Throwable? = null

                    override fun failed(error: Throwable) {
                        failure = error
                    }

                    override fun end() {
                        ended += "${command.id} ${failure?.javaClass?.simpleName}"
                    }
                }
            }
            val kernel = Kernel(log, options = KernelOptions(recentRequests = 256), observer = observer)
            kernel.execute(model, Command("create", "create", ref, CreateCart("alice")))
            ended.clear()
            undoFailures["a"] = OutOfMemoryError("fatal")
            val a = queued("a")
            assertThrows<OutOfMemoryError> {
                kernel.executeBatch(
                    model,
                    listOf(a, queued("b"), queued("c")),
                    appending = { stream, _ -> if (stream.version == 3) throw IllegalStateException("abort") },
                )
            }
            ended.assert().containsExactly("${a.command.id} IllegalStateException")
        }

    @Test
    fun `the first command cancelled while deciding joins its undo's failure to its own answer`() = runTest {
        create()
        undoFailures["a"] = IllegalStateException("undo-a")
        var lane: Job? = null
        onDecide["a"] = {
            lane?.cancel()
            throw CancellationException("lane stopped")
        }
        val outcome = CompletableDeferred<Result<List<BatchOutcome>>>()
        val logged = kernelWarnings {
            launch {
                lane = coroutineContext[Job]
                outcome.complete(runCatching { kernel.executeBatch(model, listOf(queued("a"), queued("b"))) })
            }.join()
        }
        outcome.await().exceptionOrNull().assert().isInstanceOf(CancellationException::class.java)
        undone.assert().containsExactly("a")
        logged.assert().describedAs("joined to its own answer, not logged").isEmpty()
    }

    @Test
    fun `a command that fails deciding in a batch logs its undo's failure, which nobody is answered with`() =
        runTest {
            create()
            undoFailures["b"] = IllegalStateException("undo-b")
            onDecide["b"] = { throw UnsupportedOperationException("decide-b") }
            val b = queued("b")
            val logged = kernelWarnings {
                val outcomes = kernel.executeBatch(model, listOf(queued("a"), b))
                (outcomes[0].outcome() as CommandOutcome.Committed).stream.version.assert().isEqualTo(2)
                outcomes[1].assert().isEqualTo(BatchOutcome.Again)
            }
            undone.assert().containsExactly("b")
            logged.assert().containsExactly(warningOf(b, "decide-b", "undo-b"))
        }

    @Test
    fun `an append that throws answers each command with the append's failure, no other command's undo in it`() =
        runTest {
            create()
            undoFailures["a"] = IllegalStateException("undo-a")
            undoFailures["b"] = IllegalStateException("undo-b")
            log.failure = IOException("unreachable")
            val (a, b) = queued("a") to queued("b")
            val logged = kernelWarnings {
                val outcomes = kernel.executeBatch(model, listOf(a, b, queued("c")))
                outcomes.forEach { outcome ->
                    val failure = (outcome as BatchOutcome.Failed).failure
                    failure.message.assert().isEqualTo("unreachable")
                    failure.suppressed.assert().describedAs("another command's undo").isEmpty()
                }
            }
            undone.assert().containsExactly("a", "b", "c")
            // Once for each command whose compensations failed, with its own failures; nothing for the third.
            logged.assert()
                .containsExactly(warningOf(a, "unreachable", "undo-a"), warningOf(b, "unreachable", "undo-b"))
        }

    @Test
    fun `an append of one command that throws answers it with its own undo's failure`() = runTest {
        create()
        undoFailures["a"] = IllegalStateException("undo-a")
        log.failure = IOException("unreachable")
        // The same request ends the batch: the batch appends the first command's stream alone.
        val outcomes = kernel.executeBatch(model, listOf(queued("a", "same"), queued("b", "same")))
        val failure = (outcomes[0] as BatchOutcome.Failed).failure
        failure.message.assert().isEqualTo("unreachable")
        failure.suppressed.map { it.message }.assert().containsExactly("undo-a")
        outcomes[1].assert().isEqualTo(BatchOutcome.Again)
    }

    @Test
    fun `a stream the store cannot take as it stands answers each command as an append that throws it`() = runTest {
        // #7622: each stream of the batch is answered with what the append alone throws, settled as that thrown failure.
        // Unwritable first: the cached state it leaves is the thrown case's to start from.
        listOf<(Exception) -> Unit>(
            { cause -> log.script = { streams -> streams.map { AppendOutcome.Unwritable(cause) } } },
            { cause -> log.failure = cause },
        ).forEach { refuse ->
            undone.clear()
            create()
            undoFailures["a"] = IllegalStateException("undo-a")
            undoFailures["b"] = IllegalStateException("undo-b")
            val cause = IllegalStateException("The collection does not exist.")
            refuse(cause)
            val (a, b) = queued("a") to queued("b")
            val logged = kernelWarnings {
                val outcomes = kernel.executeBatch(model, listOf(a, b, queued("c")))
                outcomes.forEach { outcome ->
                    val failure = (outcome as BatchOutcome.Failed).failure
                    failure.assert().isSameAs(cause)
                    failure.suppressed.assert().describedAs("another command's undo").isEmpty()
                }
            }
            log.failure = null
            log.script = null
            undone.assert().containsExactly("a", "b", "c")
            logged.assert().containsExactly(
                warningOf(a, cause.message, "undo-a"),
                warningOf(b, cause.message, "undo-b"),
            )
            log.read(ref).toList().map { it.version }.assert().containsExactly(1)
        }
    }

    @Test
    fun `a stream of one command the store cannot take answers it with its own undo's failure, as a thrown one`() =
        runTest {
            // Unwritable first: the cached state it leaves is the thrown case's to start from.
            listOf<(Exception) -> Unit>(
                { cause -> log.script = { streams -> streams.map { AppendOutcome.Unwritable(cause) } } },
                { cause -> log.failure = cause },
            ).forEach { refuse ->
                create()
                undoFailures["a"] = IllegalStateException("undo-a")
                val cause = IllegalStateException("The collection does not exist.")
                refuse(cause)
                val outcomes = kernel.executeBatch(model, listOf(queued("a", "same"), queued("b", "same")))
                log.failure = null
                log.script = null
                val failure = (outcomes[0] as BatchOutcome.Failed).failure
                failure.assert().isSameAs(cause)
                failure.suppressed.map { it.message }.assert().containsExactly("undo-a")
                outcomes[1].assert().isEqualTo(BatchOutcome.Again)
            }
        }

    @Test
    fun `a stream the store cannot take for an error leaves the batch as that error thrown`() = runTest {
        // An Error is not settled per command: thrown by the append, it leaves the batch; answered, the same.
        val ends = listOf<(Error) -> Unit>(
            { cause -> log.script = { streams -> streams.map { AppendOutcome.Unwritable.of(cause) } } },
            { cause -> log.failure = cause },
        ).map { refuse ->
            undone.clear()
            create()
            val cause = Error("The store is out of order.")
            refuse(cause)
            val thrown = runCatching { kernel.executeBatch(model, listOf(queued("a"), queued("b"))) }.exceptionOrNull()
            log.failure = null
            log.script = null
            Triple(thrown?.javaClass, thrown?.message, undone.toList())
        }
        ends[0].first.assert().isEqualTo(Error::class.java)
        ends[0].assert().isEqualTo(ends[1])
    }

    @Test
    fun `a command alone whose stream the store cannot take fails with it, its own undo's failure in it`() = runTest {
        // As a thrown one: the same failure, compensated with it (a debug run's recovered copy wraps the original).
        listOf<(Exception) -> Unit>(
            { cause -> log.aloneFailure = cause },
            { cause -> log.alone = AppendOutcome.Unwritable(cause) },
        ).forEach { refuse ->
            undone.clear()
            create()
            undoFailures["a"] = IllegalStateException("undo-a")
            val cause = IllegalStateException("The collection does not exist.")
            refuse(cause)
            val failure = runCatching { kernel.execute(model, queued("a").command) }.exceptionOrNull()
            log.alone = null
            log.aloneFailure = null
            failure.assert().isInstanceOf(IllegalStateException::class.java)
            failure?.message.assert().isEqualTo(cause.message)
            cause.suppressed.map { it.message }.assert().containsExactly("undo-a")
            undone.assert().containsExactly("a")
            log.read(ref).toList().map { it.version }.assert().containsExactly(1)
        }
    }

    @Test
    fun `a command behind a stream that stays unknown, unknown itself, is answered unknown and not compensated`() =
        runTest {
            create()
            val cause = IOException("connection reset")
            log.script = { streams -> streams.map { AppendOutcome.Unknown(cause) } }
            log.readFailure = IOException("still unreachable")
            val outcomes = kernel.executeBatch(model, listOf(queued("a"), queued("b")))
            outcomes.forEach { it.outcome().assert().isInstanceOf(CommandOutcome.Unknown::class.java) }
            undone.assert().describedAs("an undo for a commit that may have happened").isEmpty()
            log.reads.assert().describedAs("the first stream's slot read, the second's not").isEqualTo(1)
        }

    @Test
    fun `a command behind an unknown stream, committed itself, is answered committed and not compensated`() =
        runTest {
            // #8038: a write carried both; the first's read failed (unknown), the second's found it (committed).
            create()
            val cause = IOException("connection reset")
            log.script = { streams -> listOf(AppendOutcome.Unknown(cause)) + log.commit(streams).drop(1) }
            log.readFailure = IOException("still unreachable")
            val outcomes = kernel.executeBatch(model, listOf(queued("a"), queued("b")))
            outcomes[0].outcome().assert().isInstanceOf(CommandOutcome.Unknown::class.java)
            (outcomes[1].outcome() as CommandOutcome.Committed).stream.version.assert().isEqualTo(3)
            undone.assert().describedAs("an undo for a stream the log holds").isEmpty()
        }

    @Test
    fun `a command behind a stream that surely did not commit, committed itself, is answered committed`() = runTest {
        // A log that holds the second stream though it refused the first: what it holds is never compensated.
        create()
        log.script = { streams -> listOf(AppendOutcome.Conflict(1)) + log.commit(streams).drop(1) }
        val outcomes = kernel.executeBatch(model, listOf(queued("a"), queued("b")))
        outcomes[1].outcome().assert().isInstanceOf(CommandOutcome.Committed::class.java)
        undone.assert().describedAs("an undo for a stream the log holds").doesNotContain("b")
    }

    @Test
    fun `behind a committed stream, an unknown one stops the batch and the unknown after it is answered unknown`() =
        runTest {
            create()
            log.script = { streams ->
                log.commit(streams.take(1)) + List(streams.size - 1) { AppendOutcome.Unknown(IOException("reset")) }
            }
            log.readFailure = IOException("still unreachable")
            val outcomes = kernel.executeBatch(model, listOf(queued("a"), queued("b"), queued("c")))
            (outcomes[0].outcome() as CommandOutcome.Committed).stream.version.assert().isEqualTo(2)
            outcomes.drop(1).forEach { it.outcome().assert().isInstanceOf(CommandOutcome.Unknown::class.java) }
            undone.assert().isEmpty()
        }

    @Test
    fun `a command behind a stream that surely did not commit, though unknown itself, is compensated and runs again`() =
        runTest {
            create()
            val cause = IOException("connection reset")
            log.script = {
                listOf(AppendOutcome.Unknown(cause), AppendOutcome.Conflict(2), AppendOutcome.Unknown(cause))
            }
            log.readFailure = IOException("still unreachable")
            val outcomes = kernel.executeBatch(model, listOf(queued("a"), queued("b"), queued("c")))
            outcomes[0].outcome().assert().isInstanceOf(CommandOutcome.Unknown::class.java)
            outcomes.drop(1).forEach { it.assert().isEqualTo(BatchOutcome.Again) }
            undone.assert().containsExactly("b", "c")
        }

    @Test
    fun `a command behind an unknown stream whose request is voided is compensated and runs again`() = runTest {
        // #8523: the first's slot is empty, so its request is voided: surely not appended, nor anything after it.
        create()
        log.script = { streams -> streams.map { AppendOutcome.Unknown(IOException("connection reset")) } }
        val outcomes = kernel.executeBatch(model, listOf(queued("a"), queued("b")))
        (outcomes[0].outcome() as CommandOutcome.Rejected).rejection.code
            .assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_VOIDED)
        outcomes[1].assert().isEqualTo(BatchOutcome.Again)
        undone.assert().containsExactly("a", "b")
        log.versions(ref).assert().containsExactly(1)
    }

    @Test
    fun `a command behind an unknown stream whose slot another stream holds is compensated and runs again`() =
        runTest {
            create()
            log.script = { streams ->
                // Another node took version 2 meanwhile: the batch's group commits nothing, answered unknown.
                log.takeSlot(ref, 2)
                streams.map { AppendOutcome.Unknown(IOException("connection reset")) }
            }
            val outcomes = kernel.executeBatch(model, listOf(queued("a"), queued("b")))
            // The first, a conflict once read again, is decided again alone and commits.
            (outcomes[0].outcome() as CommandOutcome.Committed).stream.version.assert().isEqualTo(3)
            outcomes[1].assert().isEqualTo(BatchOutcome.Again)
            undone.assert().containsExactly("a", "b")
        }

    @Test
    fun `a command behind an unknown stream, a conflict itself, is compensated and runs again`() = runTest {
        create()
        val cause = IOException("connection reset")
        log.script = { listOf(AppendOutcome.Unknown(cause), AppendOutcome.Conflict(2)) }
        log.readFailure = IOException("still unreachable")
        val outcomes = kernel.executeBatch(model, listOf(queued("a"), queued("b")))
        outcomes[0].outcome().assert().isInstanceOf(CommandOutcome.Unknown::class.java)
        outcomes[1].assert().isEqualTo(BatchOutcome.Again)
        undone.assert().containsExactly("b")
    }

    @Test
    fun `a command behind an unknown stream that the backend refused is compensated and runs again`() = runTest {
        create()
        val cause = IOException("connection reset")
        log.script = { listOf(AppendOutcome.Unknown(cause), AppendOutcome.Rejected(IllegalStateException("refused"))) }
        log.readFailure = IOException("still unreachable")
        val outcomes = kernel.executeBatch(model, listOf(queued("a"), queued("b")))
        outcomes[0].outcome().assert().isInstanceOf(CommandOutcome.Unknown::class.java)
        outcomes[1].assert().isEqualTo(BatchOutcome.Again)
        undone.assert().containsExactly("b")
    }

    /** The kernel's warnings logged while [block] runs: each one's message, with its failure's suppressed messages. */
    private suspend fun kernelWarnings(block: suspend () -> Unit): List<Warning> {
        val logger = LoggerFactory.getLogger(Kernel::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.filter { it.level == Level.WARN }
            .map { event ->
                val failure = event.throwableProxy
                val failures = failure?.suppressed.orEmpty().map { it.message }
                Warning(event.formattedMessage, failures, failure?.cause?.message)
            }
    }

    /**
     * An in-memory log whose appendAll fails with [failure] or answers what [script] says, writing nothing, whose
     * append answers [alone] or throws [aloneFailure], and whose readEntries fails with [readFailure], when set.
     */
    private class ScriptedLog(private val delegate: EventLog = InMemoryEventLog()) : EventLog by delegate {
        var failure: Throwable? = null
        var script: (suspend (List<Append>) -> List<AppendOutcome>)? = null
        var readFailure: Exception? = null

        /** What an append of one stream answers, or [aloneFailure] it throws, writing nothing, when set. */
        var alone: AppendOutcome? = null
        var aloneFailure: Exception? = null

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
            aloneFailure?.let { throw it }
            return alone ?: delegate.append(stream, transport)
        }

        /** How many times readEntries was asked. */
        var reads = 0

        override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
            failure?.let { throw it }
            script?.let { return it(streams) }
            return delegate.appendAll(streams)
        }

        override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> {
            reads++
            return readFailure?.let { failure -> flow<LogEntry> { throw failure } }
                ?: delegate.readEntries(ref, fromVersion, toVersion)
        }

        /** Commits [streams] in the log itself: their outcomes. */
        suspend fun commit(streams: List<Append>): List<AppendOutcome> = delegate.appendAll(streams)

        /** Appends another request's stream at [version] of [ref], as another node would. */
        suspend fun takeSlot(ref: AggregateRef, version: Int) {
            delegate.append(
                EventStreamRecord(
                    ref = ref,
                    version = version,
                    commandId = "other",
                    requestId = "other",
                    commandType = "example.cart.AddItem",
                    commitTime = 1L,
                    events = listOf(EventRecord("example.cart.ItemAdded", 1, """{"productId":"x","quantity":1}""")),
                    scope = Scope.NONE,
                ),
            )
        }

        suspend fun versions(ref: AggregateRef): List<Int> = delegate.read(ref).toList().map { it.version }
    }
}
