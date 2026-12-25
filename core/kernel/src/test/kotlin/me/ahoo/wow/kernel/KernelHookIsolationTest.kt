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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.ThrowingSupplier
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A coroutine launched on `currentCoroutineContext()` inside an `afterAppend` or `onAppendFailure` compensation hook
 * is isolated to that hook (#11061): a failing child neither cancels sibling hooks nor fails an already-committed
 * command, while a fatal error (even suppressed behind another failure) still surfaces once every hook ran.
 */
class KernelHookIsolationTest {
    data class Open(val by: String)
    class Act
    data class Opened(val by: String)
    data class Acted(val n: Int)

    class Counter(val id: String) {
        var count = 0
    }

    private val trail = CopyOnWriteArrayList<String>()
    private var sequence = 0

    private fun command(ref: me.ahoo.wow.api.aggregate.AggregateRef, body: Any) =
        Command("c-${++sequence}", "r-$sequence", ref, body)

    /** Launches [work] on the current coroutine context outside any scope of the hook's making. */
    private suspend fun launchOnContext(work: suspend CoroutineScope.() -> Unit) {
        CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED, block = work)
    }

    /** Launches one child that fails with [first], while a sibling throws [second] when cancelled by it. */
    private suspend fun launchFailureThenFatal(first: Throwable, second: Throwable) {
        val armed = CompletableDeferred<Unit>()
        launchOnContext {
            try {
                armed.complete(Unit)
                awaitCancellation()
            } catch (_: CancellationException) {
                throw second
            }
        }
        launchOnContext {
            armed.await()
            throw first
        }
    }

    private fun modelWith(
        onOpen: me.ahoo.wow.api.decide.DecideScope.(Open) -> Decision = { Decision.events(Opened(it.by)) },
        onAct: me.ahoo.wow.api.decide.DecideScope.(Act) -> Decision = { Decision.events(Acted(1)) },
    ) = aggregate<Counter>("test", "counter") {
        initial { Counter(it.id) }
        decide<Open>(Creation.REQUIRED) { _, cmd -> onOpen(cmd) }
        decide<Act> { _, cmd -> onAct(cmd) }
        evolve<Opened> { }
        evolve<Acted> { count += it.n }
    }

    @Test
    fun `a failing child in afterAppend does not fail the committed command or cancel a suspending sibling (#11061)`() {
        val model = modelWith(
            onOpen = { cmd ->
                afterAppend {
                    launchOnContext {
                        yield()
                        throw IllegalStateException("afterAppend child boom")
                    }
                }
                afterAppend {
                    yield()
                    trail += "sibling ran"
                }
                Decision.events(Opened(cmd.by))
            },
        )
        val log = InMemoryEventLog()
        val ref = model.type.ref("t", "c-1")
        val outcome = assertTimeoutPreemptively(
            Duration.ofSeconds(10),
            ThrowingSupplier { runBlocking { Kernel(log).execute(model, command(ref, Open("me"))) } },
        )
        outcome.assert().isInstanceOf(CommandOutcome.Committed::class.java)
        trail.assert().containsExactly("sibling ran")
        runBlocking { log.read(ref).toList() }.map { it.version }.assert().containsExactly(1)
    }

    @Test
    fun `a failing child in compensate does not cancel remaining suspending compensations and keeps its instance (#11061)`() {
        val childFailure = IllegalStateException("undo child boom")
        val model = modelWith(
            onOpen = {
                onAppendFailure {
                    yield()
                    trail += "undo first"
                }
                onAppendFailure {
                    launchOnContext {
                        yield()
                        throw childFailure
                    }
                }
                throw UnsupportedOperationException("boom")
            },
        )
        val log = InMemoryEventLog()
        val ref = model.type.ref("t", "c-1")
        val failure = assertTimeoutPreemptively(
            Duration.ofSeconds(10),
            ThrowingSupplier {
                runBlocking { runCatching { Kernel(log).execute(model, command(ref, Open("me"))) }.exceptionOrNull() }
            },
        )
        failure.assert().isInstanceOf(UnsupportedOperationException::class.java)
        failure!!.message.assert().isEqualTo("boom")
        failure.suppressed.single().assert().isSameAs(childFailure)
        trail.assert().containsExactly("undo first")
    }

    @Test
    fun `a conflict whose compensation launches a failing child still retries and commits (#11061)`() {
        var attemptCount = 0
        val model = modelWith(
            onAct = {
                val n = ++attemptCount
                onAppendFailure {
                    yield()
                    trail += "undo sibling $n"
                }
                onAppendFailure {
                    launchOnContext {
                        yield()
                        throw IllegalStateException("undo child $n")
                    }
                }
                Decision.events(Acted(n))
            },
        )
        val log = InMemoryEventLog()
        val ref = model.type.ref("t", "c-1")
        runBlocking { Kernel(log).execute(model, command(ref, Open("me"))) }
        val racing = object : EventLog by log {
            var raced = false
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
                if (!raced) {
                    raced = true
                    Kernel(log).execute(model, Command("other", "other", ref, Act()))
                }
                return log.append(stream, transport)
            }
        }
        val outcome = assertTimeoutPreemptively(
            Duration.ofSeconds(10),
            ThrowingSupplier { runBlocking { Kernel(racing).execute(model, command(ref, Act())) } },
        )
        outcome.assert().isInstanceOf(CommandOutcome.Committed::class.java)
        trail.assert().containsExactly("undo sibling 1")
    }

    @Test
    fun `a fatal error suppressed behind a child exception still surfaces after all hooks run (#11061)`() {
        val afterFatal = OutOfMemoryError("afterAppend suppressed fatal")
        val afterModel = modelWith(
            onOpen = { cmd ->
                afterAppend { launchFailureThenFatal(IllegalStateException("first"), afterFatal) }
                afterAppend {
                    yield()
                    trail += "after sibling"
                }
                Decision.events(Opened(cmd.by))
            },
        )
        val afterLog = InMemoryEventLog()
        val afterRef = afterModel.type.ref("t", "c-after")
        val caughtAfter = assertTimeoutPreemptively(
            Duration.ofSeconds(10),
            ThrowingSupplier {
                runBlocking {
                    runCatching {
                        Kernel(afterLog).execute(afterModel, command(afterRef, Open("me")))
                    }.exceptionOrNull()
                }
            },
        )
        caughtAfter.assert().isSameAs(afterFatal)
        trail.assert().containsExactly("after sibling")
        runBlocking { afterLog.read(afterRef).toList() }.map { it.version }.assert().containsExactly(1)

        trail.clear()
        val undoFatal = OutOfMemoryError("compensate suppressed fatal")
        val undoModel = modelWith(
            onOpen = {
                onAppendFailure {
                    yield()
                    trail += "undo sibling"
                }
                onAppendFailure { launchFailureThenFatal(IllegalStateException("first"), undoFatal) }
                throw UnsupportedOperationException("boom")
            },
        )
        val undoRef = undoModel.type.ref("t", "c-undo")
        val caughtUndo = assertTimeoutPreemptively(
            Duration.ofSeconds(10),
            ThrowingSupplier {
                runBlocking {
                    runCatching {
                        Kernel(InMemoryEventLog()).execute(undoModel, command(undoRef, Open("me")))
                    }.exceptionOrNull()
                }
            },
        )
        caughtUndo.assert().isSameAs(undoFatal)
        caughtUndo!!.suppressed.single().message.assert().isEqualTo("boom")
        trail.assert().containsExactly("undo sibling")
    }

    @Test
    fun `a child throwing StackOverflowError or OutOfMemoryError directly still lets suspending siblings run`() {
        val soe = StackOverflowError("deep child")
        val model = modelWith(
            onOpen = { cmd ->
                afterAppend {
                    launchOnContext {
                        yield()
                        throw soe
                    }
                }
                afterAppend {
                    yield()
                    trail += "after soe sibling"
                }
                Decision.events(Opened(cmd.by))
            },
        )
        val ref = model.type.ref("t", "c-soe")
        val outcome = runBlocking { Kernel(InMemoryEventLog()).execute(model, command(ref, Open("me"))) }
        outcome.assert().isInstanceOf(CommandOutcome.Committed::class.java)
        trail.assert().containsExactly("after soe sibling")

        trail.clear()
        val oom = OutOfMemoryError("direct child oom")
        val fatalModel = modelWith(
            onOpen = {
                onAppendFailure {
                    yield()
                    trail += "undo after oom"
                }
                onAppendFailure {
                    launchOnContext {
                        yield()
                        throw oom
                    }
                }
                Decision.reject("refused", "nope")
            },
        )
        val caught = runBlocking {
            runCatching {
                Kernel(InMemoryEventLog()).execute(fatalModel, command(fatalModel.type.ref("t", "c-oom"), Open("me")))
            }.exceptionOrNull()
        }
        caught.assert().isSameAs(oom)
        trail.assert().containsExactly("undo after oom")
    }

    @Test
    fun `a hook cancelling its own context or timing out does not cancel sibling hooks`() {
        val model = modelWith(
            onOpen = { cmd ->
                afterAppend { currentCoroutineContext().cancel() }
                afterAppend { withTimeout(1) { awaitCancellation() } }
                afterAppend {
                    launchOnContext { throw CancellationException("child cancelled") }
                }
                afterAppend {
                    yield()
                    trail += "after cancel sibling"
                }
                Decision.events(Opened(cmd.by))
            },
        )
        val ref = model.type.ref("t", "c-cancel")
        val outcome = runBlocking { Kernel(InMemoryEventLog()).execute(model, command(ref, Open("me"))) }
        outcome.assert().isInstanceOf(CommandOutcome.Committed::class.java)
        trail.assert().containsExactly("after cancel sibling")

        trail.clear()
        val undoModel = modelWith(
            onOpen = {
                onAppendFailure {
                    yield()
                    trail += "undo cancel sibling"
                }
                onAppendFailure { currentCoroutineContext().cancel() }
                onAppendFailure { withTimeout(1) { awaitCancellation() } }
                Decision.reject("refused", "nope")
            },
        )
        val rejected = runBlocking {
            Kernel(InMemoryEventLog()).execute(undoModel, command(undoModel.type.ref("t", "c-uc"), Open("me")))
        }
        rejected.assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        trail.assert().containsExactly("undo cancel sibling")
    }

    @Test
    fun `a batch whose last member has a failing afterAppend child still settles all members as Done (#11061)`() {
        listOf(IllegalStateException("batch child"), StackOverflowError("batch soe")).forEach { childError ->
            trail.clear()
            var seen = 0
            val model = modelWith(
                onAct = {
                    val idx = ++seen
                    if (idx == 2) {
                        afterAppend {
                            launchOnContext {
                                yield()
                                throw childError
                            }
                        }
                        afterAppend {
                            yield()
                            trail += "member 2 sibling"
                        }
                    }
                    Decision.events(Acted(idx))
                },
            )
            val log = InMemoryEventLog()
            val ref = model.type.ref("t", "c-batch")
            runBlocking { Kernel(log).execute(model, command(ref, Open("me"))) }
            val outcomes = assertTimeoutPreemptively(
                Duration.ofSeconds(10),
                ThrowingSupplier {
                    runBlocking {
                        Kernel(log).executeBatch(
                            model,
                            listOf(QueuedCommand(command(ref, Act())), QueuedCommand(command(ref, Act()))),
                        )
                    }
                },
            )
            outcomes.forEach {
                it.assert().describedAs(childError.javaClass.name).isInstanceOf(BatchOutcome.Done::class.java)
            }
            trail.assert().describedAs(childError.javaClass.name).containsExactly("member 2 sibling")
        }
    }

    @Test
    fun `a rejected batch whose first compensation launches a failing child still compensates remaining members (#11061)`() {
        var seen = 0
        val model = modelWith(
            onAct = {
                val idx = ++seen
                if (idx == 1) {
                    onAppendFailure {
                        yield()
                        trail += "member 1 sibling"
                    }
                    onAppendFailure {
                        launchOnContext {
                            yield()
                            throw IllegalStateException("member 1 undo child")
                        }
                    }
                } else {
                    onAppendFailure {
                        yield()
                        trail += "member 2 undo"
                    }
                }
                Decision.events(Acted(idx))
            },
        )
        val base = InMemoryEventLog()
        val ref = model.type.ref("t", "c-ab")
        runBlocking { Kernel(base).execute(model, command(ref, Open("me"))) }
        val rejecting = object : EventLog by base {
            override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> =
                streams.map { AppendOutcome.Rejected(IllegalStateException("rejected")) }
        }
        val outcomes = assertTimeoutPreemptively(
            Duration.ofSeconds(10),
            ThrowingSupplier {
                runBlocking {
                    Kernel(rejecting).executeBatch(
                        model,
                        listOf(QueuedCommand(command(ref, Act())), QueuedCommand(command(ref, Act()))),
                    )
                }
            },
        )
        outcomes.size.assert().isEqualTo(2)
        outcomes[0].assert().isInstanceOf(BatchOutcome.Failed::class.java)
        outcomes[1].assert().isSameAs(BatchOutcome.Again)
        trail.assert().containsExactly("member 1 sibling", "member 2 undo")
    }

    @Test
    fun `caller cancellation during afterAppend does not cancel remaining after-append hooks`(): Unit = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val model = modelWith(
            onOpen = { cmd ->
                afterAppend {
                    entered.complete(Unit)
                    proceed.await()
                    trail += "first finished"
                }
                afterAppend {
                    yield()
                    trail += "second finished"
                }
                Decision.events(Opened(cmd.by))
            },
        )
        val log = InMemoryEventLog()
        val ref = model.type.ref("t", "c-noncancellable")
        var outcome: CommandOutcome? = null
        val job = launch {
            outcome = Kernel(log).execute(model, command(ref, Open("me")))
        }
        entered.await()
        job.cancel()
        proceed.complete(Unit)
        job.join()
        outcome.assert().isInstanceOf(CommandOutcome.Committed::class.java)
        trail.assert().containsExactly("first finished", "second finished")
    }
}
