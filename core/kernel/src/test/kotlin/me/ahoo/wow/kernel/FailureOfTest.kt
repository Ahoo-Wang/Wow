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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.RejectedException
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.StorageTimeoutException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertTimeoutPreemptively
import java.time.Duration
import java.util.concurrent.ExecutionException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * [failureOf] must walk `cause` and `suppressed` transitively with cycle detection to surface nested fatal
 * [VirtualMachineError]s (including inside nested `coroutineScope` blocks under `-ea` stack-trace recovery), without
 * turning a parent's cancellation cause or a [StackOverflowError] into a fatal error (#11166).
 */
class FailureOfTest {
    class Refused(message: String) : IllegalStateException(message)

    /** Creates distinct instances that compare equal via equals/hashCode, guarding identity-based cycle tracking. */
    private fun equalError(tag: String): RuntimeException = object : RuntimeException(tag) {
        override fun equals(other: Any?): Boolean = other is RuntimeException && other.message == message
        override fun hashCode(): Int = message.hashCode()
    }

    private data class Open(val by: String)
    private data class Act(val mode: String)
    private data class PureWrap(val kind: String)
    private data class Opened(val by: String)
    private data class Acted(val mode: String)
    private class Counter(val id: String)

    /** Throws [first] in one child and [second] in a sibling when cancelled inside a nested `coroutineScope`. */
    private suspend fun nestedScopePair(first: Throwable, second: Throwable): Unit = coroutineScope {
        val armed = CompletableDeferred<Unit>()
        launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                armed.complete(Unit)
                awaitCancellation()
            } catch (_: CancellationException) {
                throw second
            }
        }
        launch {
            armed.await()
            throw first
        }
    }

    @Test
    fun `failureOf walks suppressed and cause chains transitively to surface nested fatal errors`() {
        val active = Job()
        try {
            // Depth-2 suppressed: outer -> mid (suppressed) -> oom (suppressed)
            val oomSuppressed = OutOfMemoryError("depth-2 suppressed")
            val midSuppressed = IllegalStateException("mid").apply { addSuppressed(oomSuppressed) }
            val outerSuppressed = IllegalStateException("outer").apply { addSuppressed(midSuppressed) }
            failureOf(active, outerSuppressed).assert().isSameAs(oomSuppressed)

            // Depth-1 cause: RuntimeException(oom) and ExecutionException(oom)
            val oomCause1 = OutOfMemoryError("depth-1 cause")
            failureOf(active, RuntimeException("wrap", oomCause1)).assert().isSameAs(oomCause1)
            val internalCause = InternalError("exec cause")
            failureOf(active, ExecutionException(internalCause)).assert().isSameAs(internalCause)

            // Depth-2 cause: outer -> mid -> oom
            val oomCause2 = UnknownError("depth-2 cause")
            val deepCause = RuntimeException("outer", IllegalStateException("mid", oomCause2))
            failureOf(active, deepCause).assert().isSameAs(oomCause2)

            // Mixed: cause -> suppressed -> oom (the -ea coroutine stack-trace recovery shape!)
            val oomMixed1 = OutOfMemoryError("cause then suppressed")
            val orig = IllegalStateException("orig").apply { addSuppressed(oomMixed1) }
            val recoveryCopy = IllegalStateException("copy", orig)
            failureOf(active, recoveryCopy).assert().isSameAs(oomMixed1)

            // Mixed: suppressed -> cause -> oom
            val oomMixed2 = OutOfMemoryError("suppressed then cause")
            val suppressedWrap = IllegalStateException("suppressed", oomMixed2)
            val root = IllegalStateException("root").apply { addSuppressed(suppressedWrap) }
            failureOf(active, root).assert().isSameAs(oomMixed2)

            // Wide direct suppressed fan-out (> 256 siblings) must never drop a trailing fatal error (#11166).
            val wideOom = OutOfMemoryError("301st suppressed")
            val wideRoot = IllegalStateException("wide root").apply {
                repeat(300) { addSuppressed(IllegalStateException("sibling-$it")) }
                addSuppressed(wideOom)
            }
            failureOf(active, wideRoot).assert().isSameAs(wideOom)
            // Under -ea recovery copy: copy -> cause -> 300 suppressed siblings + trailing fatal.
            val wideCopy = IllegalStateException("wide copy", wideRoot)
            failureOf(active, wideCopy).assert().isSameAs(wideOom)
        } finally {
            active.complete()
        }
    }

    @Test
    fun `failureOf prefers ended over failure, shallower over deeper, and cause over suppressed`() {
        // Cancelled job where ended and failure are distinct fatals: ended wins over failure.
        val endedFatal = OutOfMemoryError("ended fatal")
        val failureFatal = InternalError("failure fatal")
        val cancelled = Job().apply { cancel(CancellationException("cancelled", endedFatal)) }
        failureOf(cancelled, failureFatal).assert().isSameAs(endedFatal)

        val active = Job()
        try {
            // Direct cause beats direct suppressed on the same throwable
            val causeFatal = OutOfMemoryError("cause fatal")
            val suppFatal = InternalError("suppressed fatal")
            val both = RuntimeException("wrap", causeFatal).apply { addSuppressed(suppFatal) }
            failureOf(active, both).assert().isSameAs(causeFatal)

            // Depth-1 fatal beats depth-2 fatal
            val shallow = OutOfMemoryError("shallow")
            val deep = InternalError("deep")
            val deepBranch = IllegalStateException("mid", deep)
            val root = RuntimeException("root", deepBranch).apply { addSuppressed(shallow) }
            failureOf(active, root).assert().isSameAs(shallow)
        } finally {
            active.complete()
        }
    }

    @Test
    fun `failureOf terminates on cyclic or equal-by-value graphs with or without a fatal error`() {
        assertTimeoutPreemptively(Duration.ofSeconds(5)) {
            val active = Job()
            try {
                // Cycle through suppressed with no fatal error
                val a = IllegalStateException("a")
                val b = IllegalStateException("b")
                a.addSuppressed(b)
                b.addSuppressed(a)
                failureOf(active, a).assert().isSameAs(a)

                // Cycle through cause + suppressed with a fatal error attached behind the cycle
                val c1 = IllegalStateException("c1")
                val c2 = IllegalStateException("c2", c1)
                c1.addSuppressed(c2)
                val oom = OutOfMemoryError("behind cycle")
                c2.addSuppressed(oom)
                failureOf(active, c1).assert().isSameAs(oom)

                // Two distinct instances equal via equals/hashCode: identity tracking must visit both.
                val equalOuter = equalError("same")
                val equalInner = equalError("same").apply { addSuppressed(oom) }
                equalOuter.addSuppressed(equalInner)
                failureOf(active, equalOuter).assert().isSameAs(oom)

                // Direct single-root fatal fast path and pathological getCause() generating fresh instances.
                Fatals.fatalIn(oom).assert().isSameAs(oom)
                class FreshCause : RuntimeException("fresh") {
                    override val cause: Throwable
                        get() = FreshCause()
                }
                val infiniteCause = FreshCause()
                failureOf(active, infiniteCause).assert().isSameAs(infiniteCause)
            } finally {
                active.complete()
            }
        }
    }

    @Test
    fun `failureOf ignores StackOverflowError while still surfacing a fatal error suppressed on it`() {
        val active = Job()
        try {
            val soe = StackOverflowError("deep recursion")
            failureOf(active, soe).assert().isSameAs(soe)
            val wrappedSoe = RuntimeException("wrap", soe)
            failureOf(active, wrappedSoe).assert().isSameAs(wrappedSoe)
            val suppressedSoe = IllegalStateException("outer").apply { addSuppressed(soe) }
            failureOf(active, suppressedSoe).assert().isSameAs(suppressedSoe)

            val oom = OutOfMemoryError("fatal on soe")
            val soeWithFatal = StackOverflowError("deep recursion").apply { addSuppressed(oom) }
            failureOf(active, soeWithFatal).assert().isSameAs(oom)
        } finally {
            active.complete()
        }
    }

    @Test
    fun `failureOf does not walk CancellationException into a non-cancellation cause, but checks suppressed fatals`() {
        val active = Job()
        try {
            // Parent job cancellation carrying a fatal error as its cause must NOT be treated as this work's fatal.
            val parentOom = OutOfMemoryError("parent died")
            val parentCancel = CancellationException("parent cancelled", parentOom)
            failureOf(active, parentCancel).assert().isSameAs(parentCancel)
            val wrappedCancel = RuntimeException("wrapped cancel", parentCancel)
            failureOf(active, wrappedCancel).assert().isSameAs(wrappedCancel)

            // A fatal error directly suppressed on a CancellationException DOES belong to this work.
            val ownOom = OutOfMemoryError("own cleanup oom")
            val cancelWithSuppressed = CancellationException("cancelled").apply { addSuppressed(ownOom) }
            failureOf(active, cancelWithSuppressed).assert().isSameAs(ownOom)

            // Nested CancellationException -> CancellationException -> suppressed fatal IS surfaced.
            val nestedOom = OutOfMemoryError("nested cancel oom")
            val innerCancel = CancellationException("inner").apply { addSuppressed(nestedOom) }
            val outerCancel = CancellationException("outer", innerCancel)
            failureOf(active, outerCancel).assert().isSameAs(nestedOom)
        } finally {
            active.complete()
        }
    }

    @Test
    fun `real nested coroutineScope fatal error surfaces under -ea across AttemptWatch, isolatedFailure, and BlockingDispatcher`(): Unit =
        runBlocking {
            // Control: verify coroutine stack-trace recovery is active (-ea) so the nested scope throws a copy.
            val controlRefused = Refused("control")
            val controlThrown = runCatching {
                coroutineScope { launch { throw controlRefused } }
            }.exceptionOrNull()!!
            controlThrown.assert().isNotSameAs(controlRefused)
            controlThrown.cause.assert().isSameAs(controlRefused)

            // 1. AttemptWatch.run: plain nested coroutineScope with first normal failure + second OOM.
            val watch = AttemptWatch(5.seconds)
            val watchThrown = runCatching {
                watch.run(AttemptSlot()) {
                    nestedScopePair(Refused("first"), OutOfMemoryError("nested watch oom"))
                    "ok"
                }
            }.exceptionOrNull()
            watchThrown.assert().isInstanceOf(OutOfMemoryError::class.java)

            // 2. AttemptWatch.run: parent job cancelled by a sibling's OOM must stay a CancellationException.
            val parentSlot = AttemptSlot()
            val childEntered = CompletableDeferred<Unit>()
            val childOutcome = CompletableDeferred<Throwable?>()
            val parentError = runCatching {
                coroutineScope {
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        val caught = runCatching {
                            watch.run(parentSlot) {
                                childEntered.complete(Unit)
                                awaitCancellation()
                            }
                        }.exceptionOrNull()
                        childOutcome.complete(caught)
                    }
                    launch {
                        childEntered.await()
                        throw OutOfMemoryError("sibling killed parent")
                    }
                }
            }.exceptionOrNull()
            parentError.assert().isInstanceOf(OutOfMemoryError::class.java)
            withTimeout(5.seconds) { childOutcome.await() }.assert().isInstanceOf(CancellationException::class.java)

            // 3. isolatedFailure: nested coroutineScope OOM surfaces as fatal.
            val isoFailure = isolatedFailure {
                nestedScopePair(Refused("hook failed"), OutOfMemoryError("nested hook oom"))
            }
            isoFailure.assert().isInstanceOf(OutOfMemoryError::class.java)

            // 4. BlockingDispatcher.interruptible: nested coroutineScope OOM inside blocking call surfaces as fatal.
            val blockingThrown = runCatching {
                BlockingDispatcher.interruptible(Dispatchers.IO) {
                    nestedScopePair(Refused("blocking failed"), OutOfMemoryError("nested blocking oom"))
                }
            }.exceptionOrNull()
            blockingThrown.assert().isInstanceOf(OutOfMemoryError::class.java)
        }

    @Test
    fun `real nested coroutineScope fatal error surfaces across Kernel decide, after, and hooks`(): Unit =
        runBlocking {
            val model = aggregate<Counter>("test", "counter") {
                initial { Counter(it.id) }
                decideSuspending<Open>(Creation.REQUIRED) { _, cmd -> Decision.events(Opened(cmd.by)) }
                decideSuspending<Act> { _, cmd ->
                    when (cmd.mode) {
                        "reject-decide" -> {
                            nestedScopePair(
                                RejectedException(Rejection("R1", "rejected")),
                                OutOfMemoryError("nested decide reject oom"),
                            )
                            Decision.events(Acted(cmd.mode))
                        }

                        "after-append" -> {
                            afterAppend {
                                nestedScopePair(Refused("afterAppend"), OutOfMemoryError("nested afterAppend oom"))
                            }
                            Decision.events(Acted(cmd.mode))
                        }

                        "compensate" -> {
                            onAppendFailure {
                                nestedScopePair(Refused("comp"), OutOfMemoryError("nested comp oom"))
                            }
                            throw Refused("trigger compensate")
                        }

                        else -> Decision.events(Acted(cmd.mode))
                    }
                }
                afterSuspending { _, cmd ->
                    if ((cmd as? Act)?.mode == "reject-after") {
                        nestedScopePair(
                            RejectedException(Rejection("R2", "rejected in after")),
                            OutOfMemoryError("nested after hook reject oom"),
                        )
                    }
                    emptyList()
                }
                evolve<Opened> { }
                evolve<Acted> { }
            }
            val kernel = Kernel(InMemoryEventLog())
            val ref = model.type.ref("t", "c-1")
            kernel.execute(model, Command("c-0", "r-0", ref, Open("me")))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)

            listOf("reject-decide", "reject-after", "after-append", "compensate").forEachIndexed { idx, mode ->
                runCatching {
                    kernel.execute(model, Command("c-${idx + 1}", "r-${idx + 1}", ref, Act(mode)))
                }.exceptionOrNull().assert().describedAs(mode).isInstanceOf(OutOfMemoryError::class.java)
            }
        }

    @Test
    fun `real nested coroutineScope fatal error during timeout surfaces as fatal rather than timed out`(): Unit =
        runBlocking {
            supervisorScope {
                val timedWatch = AttemptWatch(20.milliseconds)
                val timedSlot = AttemptSlot()
                val timedEntered = CompletableDeferred<Unit>()
                val timedCall = async(start = CoroutineStart.UNDISPATCHED) {
                    timedWatch.run(timedSlot) {
                        coroutineScope {
                            val armed = CompletableDeferred<Unit>()
                            launch(start = CoroutineStart.UNDISPATCHED) {
                                try {
                                    armed.complete(Unit)
                                    awaitCancellation()
                                } catch (_: CancellationException) {
                                    throw OutOfMemoryError("oom during timeout")
                                }
                            }
                            launch {
                                armed.await()
                                timedEntered.complete(Unit)
                                awaitCancellation()
                            }
                        }
                        "ok"
                    }
                }
                withTimeout(5.seconds) { timedEntered.await() }
                withContext(NonCancellable) {
                    timedWatch.sweep(listOf(timedSlot), timedSlot.startedAt + 20.milliseconds.inWholeNanoseconds)
                }
                runCatching { withTimeout(5.seconds) { timedCall.await() } }
                    .exceptionOrNull().assert().isInstanceOf(OutOfMemoryError::class.java)
            }
        }

    private fun pureFatalModel(oom: OutOfMemoryError): AggregateModel<Counter> {
        val decideThrows = mapOf<String, () -> Throwable>(
            "wrap" to { IllegalStateException("wrapped fatal", oom) },
            "timeout" to { StorageTimeoutException(java.time.Duration.ofSeconds(1), oom) },
            "error" to { AssertionError("assert wrap", oom) },
            "plain-error" to { AssertionError("plain assertion") },
            "soe-oom" to { StackOverflowError("deep").apply { addSuppressed(oom) } },
            "ce-oom" to { CancellationException("self cancel").apply { addSuppressed(oom) } },
            "reject" to { RejectedException(Rejection("PLAIN", "plain rejection")) },
        )
        val afterThrows = mapOf<String, () -> Throwable>(
            "after-timeout" to { StorageTimeoutException(java.time.Duration.ofSeconds(1), oom) },
            "after-error" to { AssertionError("after assert wrap", oom) },
            "after-plain-error" to { AssertionError("after plain assertion") },
            "after-ce-oom" to { CancellationException("after cancel").apply { addSuppressed(oom) } },
        )
        return aggregate("test", "counter") {
            initial { Counter(it.id) }
            decide<Open>(Creation.REQUIRED) { _, cmd -> Decision.events(Opened(cmd.by)) }
            decide<PureWrap> { _, cmd ->
                decideThrows[cmd.kind]?.let { throw it() }
                Decision.events(Acted(cmd.kind))
            }
            after { _, cmd ->
                afterThrows[(cmd as? PureWrap)?.kind]?.let { throw it() }
                emptyList()
            }
            evolve<Opened> { }
            evolve<Acted> { }
        }
    }

    @Test
    fun `pure decide, after, and batch paths surface wrapped fatal errors, Errors, and timeout-wrapped fatals`(): Unit =
        runBlocking {
            val oom = OutOfMemoryError("pure wrapped oom")
            val model = pureFatalModel(oom)
            val kernel = Kernel(InMemoryEventLog())
            val ref = model.type.ref("t", "c-pure")
            kernel.execute(model, Command("p-0", "r-0", ref, Open("me")))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            kernel.execute(model, Command("p-1", "r-1", ref, PureWrap("reject")))
                .assert().isInstanceOf(CommandOutcome.Rejected::class.java)
            runCatching { kernel.execute(model, Command("p-2", "r-2", ref, PureWrap("plain-error"))) }
                .exceptionOrNull().assert().isInstanceOf(AssertionError::class.java)
            runCatching { kernel.execute(model, Command("p-3", "r-3", ref, PureWrap("after-plain-error"))) }
                .exceptionOrNull().assert().isInstanceOf(AssertionError::class.java)

            val fatalModes = listOf(
                "wrap",
                "timeout",
                "error",
                "soe-oom",
                "ce-oom",
                "after-timeout",
                "after-error",
                "after-ce-oom",
            )
            fatalModes.forEachIndexed { idx, mode ->
                val thrown = runCatching {
                    kernel.execute(model, Command("p-f-$idx", "r-f-$idx", ref, PureWrap(mode)))
                }.exceptionOrNull()
                thrown.assert().describedAs(mode).isInstanceOf(OutOfMemoryError::class.java)
                (thrown === oom || thrown?.cause === oom).assert().describedAs("$mode identity").isTrue()
            }
            val batch = listOf(
                QueuedCommand(Command("p-b-1", "r-b-1", ref, PureWrap("ok"))),
                QueuedCommand(Command("p-b-2", "r-b-2", ref, PureWrap("error"))),
            )
            val batchThrown = runCatching { kernel.executeBatch(model, batch) }.exceptionOrNull()
            batchThrown.assert().isInstanceOf(OutOfMemoryError::class.java)
            (batchThrown === oom || batchThrown?.cause === oom).assert().isTrue()
        }
}
