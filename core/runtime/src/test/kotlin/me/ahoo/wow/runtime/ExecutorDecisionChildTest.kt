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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.subscription.eventually
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A coroutine a decision launches on its own context fails its command alone, on a lane without a bound
 * (`decide-timeout: 0`) as on a bounded one (#11165): its caller is answered with that failure and goes on, the lane
 * moves on to the commands behind it, and its fatal error is the node's.
 */
class ExecutorDecisionChildTest {
    /** The aggregate type's `decide-timeout`; no row waits for the finite one. */
    enum class Bound(val timeout: Duration) { INFINITE(Duration.INFINITE), FINITE(10.minutes) }

    data class Act(val name: String)
    data class Push(val amount: Int)
    data class Added(val amount: Int)

    class Counter(val id: String) {
        var total = 0
    }

    /** A failure of a child's own, which coroutines can copy: it has a constructor of its message. */
    class Refused(message: String) : IllegalStateException(message)

    /** What an [Act]'s decision runs. */
    private var act: suspend () -> Unit = {}

    private val model = aggregate<Counter>("test", "counter") {
        initial { Counter(it.id) }
        decideSuspending<Act>(Creation.ALLOWED) { _, _ ->
            act()
            Decision.events(Added(0))
        }
        decide<Push>(Creation.ALLOWED) { _, body -> Decision.events(Added(body.amount)) }
        evolve<Added> { total += it.amount }
    }
    private val fatals = NodeFatals("node-1")
    private val limit = InFlightLimit()
    private val sequence = AtomicInteger()

    /** The callers' scope, under a plain job: a failure that reached it would cancel it, and every caller with it. */
    private val callers = CoroutineScope(Dispatchers.Default + Job())

    @AfterEach
    fun stop() {
        callers.cancel()
    }

    private fun executor(bound: Bound) =
        Executor(Kernel(InMemoryEventLog()), limit = limit, fatals = fatals, decideTimeout = { bound.timeout })

    private fun command(body: Any): Command<Any> {
        val n = sequence.incrementAndGet()
        return Command("c-$n", "r-$n", model.type.ref("t", "x"), body)
    }

    /** Launches [work] on the decision's own context, outside any scope of the decision's making. */
    private suspend fun child(
        start: CoroutineStart = CoroutineStart.DEFAULT,
        work: suspend CoroutineScope.() -> Unit,
    ): Job = CoroutineScope(currentCoroutineContext()).launch(start = start, block = work)

    /**
     * What an [Act] running [decision] fails with, two commands queued behind it meanwhile: its caller is still active
     * then, the two commit, and the lane and its places in the node's bound are given back.
     */
    private suspend fun failureOf(bound: Bound, decision: suspend () -> Unit): Throwable? {
        val executor = executor(bound)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        act = {
            entered.complete(Unit)
            release.await()
            decision()
        }
        val acting = callers.async {
            val failure = runCatching { executor.execute(model, command(Act("x"))) }.exceptionOrNull()
            failure to currentCoroutineContext().isActive
        }
        withTimeout(WITHIN) { entered.await() }
        val behind = (1..2).map { callers.async { executor.execute(model, command(Push(it))) } }
        eventually { executor.queuedIn(model.type.ref("t", "x")) == 2 }
        release.complete(Unit)

        val (failure, callerActive) = withTimeout(WITHIN) { acting.await() }
        callerActive.assert().isTrue()
        // Nothing of the failed command was appended: the two are the aggregate's first commits.
        behind.map { withTimeout(WITHIN) { it.await() } as CommandOutcome.Committed }
            .map { it.stream.version }.assert().containsExactlyInAnyOrder(1, 2)
        callers.isActive.assert().isTrue()
        limit.inFlight.assert().isEqualTo(0)
        executor.activeLanes.assert().isEqualTo(0)
        return failure
    }

    @ParameterizedTest
    @EnumSource(Bound::class)
    fun `a child's failure should be its own command's answer, and the lane should move on`(bound: Bound): Unit =
        runBlocking {
            val refused = Refused("the child is refused")
            failureOf(bound) { child { throw refused } }.assert().isSameAs(refused)
            fatals.isFatal.assert().isFalse()
        }

    @ParameterizedTest
    @EnumSource(Bound::class)
    fun `a child's fatal error should be the node's, though another child failed first`(bound: Bound): Unit =
        runBlocking {
            val fatal = OutOfMemoryError("not really")
            val failure = failureOf(bound) {
                // Undispatched: it waits by the time the other child's failure cancels it, so its error comes second.
                child(CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } catch (_: CancellationException) {
                        throw fatal
                    }
                }
                child { throw Refused("the first child is refused") }
            }
            failure.assert().isSameAs(fatal)
            fatals.first!!.error.assert().isEqualTo(OutOfMemoryError::class.java.name)
        }

    @ParameterizedTest
    @EnumSource(Bound::class)
    fun `a decision that cancels its own context should be answered as failed, not as its caller's stop`(
        bound: Bound,
    ): Unit = runBlocking {
        val gaveUp = CancellationException("The decision gave itself up.")
        val failure = failureOf(bound) {
            currentCoroutineContext().cancel(gaveUp)
            awaitCancellation()
        }
        failure.assert().isNotNull().isNotInstanceOf(CancellationException::class.java)
        failure!!.cause.assert().isSameAs(gaveUp)
    }

    private companion object {
        val WITHIN = 10.seconds
    }
}
