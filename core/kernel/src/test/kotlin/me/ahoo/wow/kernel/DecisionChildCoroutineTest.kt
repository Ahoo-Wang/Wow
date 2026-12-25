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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.DecideScope
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.stream.Stream
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A coroutine a decision launches on its own context (`CoroutineScope(currentCoroutineContext()).launch`) is part of its
 * attempt, whether the decision is bounded or not (#11165): one that fails fails its command alone, compensated and with
 * the failure as it was thrown, never the caller; and the decision ends once it ended.
 */
class DecisionChildCoroutineTest {
    /** What runs the decision's code. */
    enum class Form { SUSPENDING, AFTER_HOOK, BLOCKING }

    /** The lane the kernel is given: none, one without a bound (`decide-timeout: 0`), and one nothing here sweeps. */
    enum class Bound(private val timeout: Duration?) {
        NONE(null),
        INFINITE(Duration.INFINITE),
        FINITE(10.minutes),
        ;

        fun lane(): DecideBound? = timeout?.let { DecideSlot(it) }?.let { slot -> DecideBound { slot } }
    }

    data class Act(val form: Form)
    data class Block(val name: String)
    data class Next(val name: String)
    data class Claim(val name: String)
    data class Acted(val by: String)

    class Counter(val id: String)

    /** A failure of a child's own, which coroutines can copy: it has a constructor of its message. */
    class Refused(message: String) : IllegalStateException(message)

    /** What an [Act]'s decision runs, in the form the command names. */
    private var act: suspend DecideScope.() -> Unit = {}
    private val trail = CopyOnWriteArrayList<String>()

    private val model = aggregate<Counter>("test", "counter") {
        initial { Counter(it.id) }
        decideSuspending<Act>(Creation.ALLOWED) { _, body ->
            if (body.form == Form.SUSPENDING) act()
            Decision.events(Acted("act"))
        }
        afterSuspending(include = setOf(Act::class.java)) { _, body ->
            if ((body as Act).form == Form.AFTER_HOOK) act()
            emptyList()
        }
        decideBlocking<Block>(Creation.ALLOWED) { _, _ ->
            act()
            Decision.events(Acted("block"))
        }
        decide<Next>(Creation.ALLOWED) { _, body -> Decision.events(Acted(body.name)) }
        decideSuspending<Claim>(Creation.ALLOWED) { _, body ->
            if (reserve(NAMES, body.name)) Decision.events(Acted(body.name)) else Decision.reject("taken", body.name)
        }
        evolve<Acted> { }
    }

    private val log = InMemoryEventLog(partitions = 1)
    private val kernel = Kernel(log, reservations = InMemoryReservationStore())
    private val ref = model.type.ref("t", "x")
    private val sequence = AtomicInteger()

    /** The caller's scope, under a plain job: a failure that reached it would cancel it, and [sibling] with it. */
    private val caller = CoroutineScope(Dispatchers.Default + Job())
    private val sibling = caller.launch { awaitCancellation() }

    @AfterEach
    fun stop() {
        caller.cancel()
    }

    private fun command(body: Any, id: String = "x"): Command<Any> {
        val n = sequence.incrementAndGet()
        return Command("c-$n", "r-$n", model.type.ref("t", id), body)
    }

    private fun bodyOf(form: Form): Any = if (form == Form.BLOCKING) Block("x") else Act(form)

    /** Launches [work] on the decision's own context, outside any scope of the decision's making. */
    private suspend fun child(
        start: CoroutineStart = CoroutineStart.DEFAULT,
        work: suspend CoroutineScope.() -> Unit,
    ): Job = CoroutineScope(currentCoroutineContext()).launch(start = start, block = work)

    /** How an execution ended, and whether the coroutine that called the kernel was still active then. */
    private class Ended(val outcome: CommandOutcome?, val failure: Throwable?, val callerActive: Boolean)

    /** Starts an [Act] of [form] in [caller], in the lane [bound] gives, its decision running [decision]. */
    private fun start(form: Form, bound: Bound, decision: suspend DecideScope.() -> Unit) = caller.async {
        act = decision
        val result = runCatching { kernel.execute(model, command(bodyOf(form)), bound = bound.lane()) }
        Ended(result.getOrNull(), result.exceptionOrNull(), currentCoroutineContext().isActive)
    }

    private suspend fun ended(form: Form, bound: Bound, decision: suspend DecideScope.() -> Unit): Ended =
        withTimeout(WITHIN) { start(form, bound, decision).await() }

    /** The caller goes on: neither it nor its other work was cancelled, and the aggregate's next command commits. */
    private suspend fun goesOn(ended: Ended) {
        ended.callerActive.assert().isTrue()
        caller.isActive.assert().isTrue()
        sibling.isActive.assert().isTrue()
        log.read(ref).toList().assert().isEmpty()
        val next = withTimeout(WITHIN) { caller.async { kernel.execute(model, command(Next("next"))) }.await() }
        (next as CommandOutcome.Committed).stream.version.assert().isEqualTo(1)
    }

    @ParameterizedTest
    @MethodSource("rows")
    fun `a child's failure should fail its command alone, as the child threw it`(form: Form, bound: Bound): Unit =
        runBlocking {
            val refused = Refused("the child is refused")
            val ended = ended(form, bound) { child { throw refused }.join() }
            goesOn(ended)
            ended.failure.assert().isSameAs(refused)
        }

    @ParameterizedTest
    @MethodSource("rows")
    fun `a child that fails once the decision returned should fail its command, appending nothing`(
        form: Form,
        bound: Bound,
    ): Unit = runBlocking {
        val refused = Refused("the child is refused late")
        val returning = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val call = start(form, bound) {
            // Launched by a child, on the decision's context: waited for as the child is.
            val decision = CoroutineScope(currentCoroutineContext())
            child {
                decision.launch {
                    release.await()
                    throw refused
                }
            }
            returning.complete(Unit)
        }
        withTimeout(WITHIN) { returning.await() }
        // The grandchild cannot end before this: whatever the decision returned, nothing is decided yet.
        call.isActive.assert().isTrue()
        log.read(ref).toList().assert().isEmpty()
        release.complete(Unit)
        val ended = withTimeout(WITHIN) { call.await() }
        goesOn(ended)
        ended.failure.assert().isSameAs(refused)
    }

    @ParameterizedTest
    @MethodSource("rows")
    fun `a decision should commit only once the coroutines it launched ended`(form: Form, bound: Bound): Unit =
        runBlocking {
            val ended = ended(form, bound) {
                child {
                    child {
                        yield()
                        trail += "grandchild"
                    }
                    yield()
                    trail += "child"
                }
            }
            ended.outcome.assert().isInstanceOf(CommandOutcome.Committed::class.java)
            trail.assert().containsExactlyInAnyOrder("child", "grandchild")
        }

    @ParameterizedTest
    @MethodSource("rows")
    fun `a child's fatal error should leave the kernel as it was thrown`(form: Form, bound: Bound): Unit =
        runBlocking {
            val fatal = OutOfMemoryError("The child ran out of memory.")
            val ended = ended(form, bound) { child { throw fatal }.join() }
            goesOn(ended)
            ended.failure.assert().isSameAs(fatal)
        }

    @ParameterizedTest
    @MethodSource("rows")
    fun `a child's fatal error that comes second should leave the kernel, whatever failed first`(
        form: Form,
        bound: Bound,
    ): Unit = runBlocking {
        val fatal = OutOfMemoryError("The second child ran out of memory.")
        val ended = ended(form, bound) {
            // Undispatched: it waits by the time the other child's failure cancels it, so its error comes second.
            child(CoroutineStart.UNDISPATCHED) { failsOnceCancelled(fatal) }
            child { throw Refused("the first child is refused") }
        }
        goesOn(ended)
        ended.failure.assert().isSameAs(fatal)
    }

    /** Waits until it is cancelled, then fails with [failure]. */
    private suspend fun failsOnceCancelled(failure: Throwable) {
        try {
            awaitCancellation()
        } catch (_: CancellationException) {
            throw failure
        }
    }

    /** What an execution fails with whose caller is cancelled while its decision, or its child, waits to throw [failure]. */
    private suspend fun cancelledWhile(form: Form, bound: Bound, inChild: Boolean, failure: Throwable): Throwable? {
        val entered = CompletableDeferred<Unit>()
        val thrown = AtomicReference<Throwable>()
        act = {
            onAppendFailure {
                yield()
                trail += "undone"
            }
            if (inChild) {
                child(CoroutineStart.UNDISPATCHED) { failsOnceCancelled(failure) }
                entered.complete(Unit)
            } else {
                entered.complete(Unit)
                failsOnceCancelled(failure)
            }
        }
        val call = caller.launch {
            runCatching { kernel.execute(model, command(bodyOf(form)), bound = bound.lane()) }
                .onFailure(thrown::set)
        }
        withTimeout(WITHIN) { entered.await() }
        withTimeout(WITHIN) {
            call.cancel(CancellationException(STOP))
            call.join()
        }
        trail.assert().containsExactly("undone")
        log.read(ref).toList().assert().isEmpty()
        sibling.isActive.assert().isTrue()
        return thrown.get()
    }

    @ParameterizedTest
    @MethodSource("rows")
    fun `the caller's cancellation should leave the kernel, whatever the decision makes of it`(
        form: Form,
        bound: Bound,
    ): Unit = runBlocking {
        val thrown = cancelledWhile(form, bound, inChild = false, Refused("it wraps its cancellation"))
        thrown.assert().isInstanceOf(CancellationException::class.java)
        thrown!!.message.assert().isEqualTo(STOP)
    }

    @ParameterizedTest
    @MethodSource("rows")
    fun `the caller's cancellation should leave the kernel, whatever a child makes of it`(
        form: Form,
        bound: Bound,
    ): Unit = runBlocking {
        val thrown = cancelledWhile(form, bound, inChild = true, Refused("it wraps its cancellation"))
        thrown.assert().isInstanceOf(CancellationException::class.java)
        thrown!!.message.assert().isEqualTo(STOP)
    }

    @ParameterizedTest
    @MethodSource("rows")
    fun `a fatal error met as the caller is cancelled should come before the cancellation`(
        form: Form,
        bound: Bound,
    ): Unit = runBlocking {
        val fatal = OutOfMemoryError("Out of memory as the stop cancelled it.")
        cancelledWhile(form, bound, inChild = true, fatal).assert().isSameAs(fatal)
    }

    @ParameterizedTest
    @MethodSource("rows")
    fun `a decision that cancels its own context should fail its command, never pass for its caller's cancellation`(
        form: Form,
        bound: Bound,
    ): Unit = runBlocking {
        val gaveUp = CancellationException("The decision gave itself up.")
        val ended = ended(form, bound) {
            currentCoroutineContext().cancel(gaveUp)
            awaitCancellation()
        }
        goesOn(ended)
        ended.failure.assert().isNotNull().isNotInstanceOf(CancellationException::class.java)
        ended.failure.assert().isNotInstanceOf(DecideTimeoutException::class.java)
        ended.failure!!.message.assert().contains("cancelled by a cancellation of its own")
        ended.failure.cause.assert().isSameAs(gaveUp)
    }

    @ParameterizedTest
    @MethodSource("rows")
    fun `a child that ends with a cancellation of its own should not fail its command`(form: Form, bound: Bound): Unit =
        runBlocking {
            val ended = ended(form, bound) {
                child {
                    try {
                        withTimeout(1) { awaitCancellation() }
                    } finally {
                        trail += "child ended"
                    }
                }
                child { currentCoroutineContext().job.cancel() }
            }
            // Kotlin's rule: such a child did not fail, and the decision goes on without what it was to do.
            ended.outcome.assert().isInstanceOf(CommandOutcome.Committed::class.java)
            trail.assert().containsExactly("child ended")
        }

    @ParameterizedTest
    @MethodSource("rows")
    fun `a child's failure should compensate its attempt and give up what it reserved`(form: Form, bound: Bound): Unit =
        runBlocking {
            val refused = Refused("the child is refused")
            val ended = ended(form, bound) {
                reserve(NAMES, "ada").assert().isTrue()
                // Suspends: in a cancelled caller it would run only because compensations are not cancellable.
                onAppendFailure {
                    yield()
                    trail += "undone"
                }
                child { throw refused }
            }
            trail.assert().containsExactly("undone")
            // Another aggregate takes the key at once: the attempt's hold was abandoned, not left to expire.
            kernel.execute(model, command(Claim("ada"), id = "y")).assert()
                .isInstanceOf(CommandOutcome.Committed::class.java)
            goesOn(ended)
            ended.failure.assert().isSameAs(refused)
            refused.suppressed.assert().isEmpty()
        }

    @Test
    fun `a batch led by a decision whose child fails should fail that command alone`(): Unit = runBlocking {
        val refused = Refused("the child is refused")
        act = { child { throw refused } }
        val queued = listOf(Act(Form.SUSPENDING), Next("b"), Next("c")).map { QueuedCommand(command(it)) }
        val outcomes = kernel.executeBatch(model, queued)
        (outcomes.first() as BatchOutcome.Failed).failure.assert().isSameAs(refused)
        outcomes.drop(1).assert().containsOnly(BatchOutcome.Again)
        // Pure, the ones behind it are decided together, and no decision that suspends ever joins them.
        val pure = queued.drop(1) + QueuedCommand(command(Act(Form.SUSPENDING)))
        val batched = kernel.executeBatch(model, pure)
        batched.take(2).forEach { it.assert().isInstanceOf(BatchOutcome.Done::class.java) }
        batched.last().assert().isEqualTo(BatchOutcome.Again)
    }

    private companion object {
        const val NAMES = "user.name"
        const val STOP = "The caller stops."
        val WITHIN = 10.seconds

        @JvmStatic
        fun rows(): Stream<Arguments> =
            Form.entries.flatMap { form -> Bound.entries.map { Arguments.of(form, it) } }.stream()
    }
}
