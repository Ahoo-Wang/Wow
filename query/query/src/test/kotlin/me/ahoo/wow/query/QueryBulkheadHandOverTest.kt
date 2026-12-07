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

package me.ahoo.wow.query

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.query.admission.QueryBulkhead
import me.ahoo.wow.query.error.QueryBusyException
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * A permit the bulkhead's semaphore hands to a waiting query at the moment its wait ends (#7569): its wait runs out, or
 * its caller is cancelled, after the hand-over and before the waiter's own code has the permit. On a real dispatcher
 * that moment is a race the timer's thread wins now and then; [HandOver] lands it every time, on each way a query takes
 * a permit, and [QueuedDispatcher] lands the other order, where the dispatcher meets the timer before the waiter runs.
 * Each case reads what the waiter's read answered, and the bulkhead's `running`, `queued` and contended count, right
 * afterwards. A bulkhead's ceiling sits above its limit, so a permit given back twice shows as `running` below zero
 * instead of being refused by a full semaphore.
 */
class QueryBulkheadHandOverTest {
    /** A bulkhead of [limit] permits whose ceiling is one higher. */
    private fun bulkhead(limit: Int = 1) = QueryBulkhead("main", limit, maxWait = 1.minutes, ceiling = limit + 1)

    /** A read started in [HandOver]: its coroutine, and what the read answered, a cancellation included. */
    private class Waiter(val job: Job, val outcome: Deferred<Result<String>>)

    /**
     * [path]'s read, started in [handOver], within an [enclosing] timeout when one is given, on a bulkhead at its limit
     * and left waiting for a permit: the read takes the last permit itself as another query would ([PermitPath.read]'s
     * `hold`), and the test gives one back to hand it over.
     */
    private fun CoroutineScope.waiting(
        path: PermitPath,
        bulkhead: QueryBulkhead,
        handOver: HandOver,
        enclosing: Duration? = null,
    ): Waiter {
        val outcome = CompletableDeferred<Result<String>>()
        val job = launch(handOver) {
            outcome.complete(
                runCatching {
                    if (enclosing == null) {
                        path.read(bulkhead) { bulkhead.acquire() }
                    } else {
                        withTimeout(enclosing) { path.read(bulkhead) { bulkhead.acquire() } }
                    }
                },
            )
        }
        bulkhead.running.assert().isEqualTo(bulkhead.limit)
        bulkhead.queued.assert().isEqualTo(1)
        return Waiter(job, outcome)
    }

    /** What the waiter's read answered, once its coroutine has ended. */
    private suspend fun Waiter.answer(): Result<String> {
        job.join()
        return outcome.await()
    }

    /** The permit is free again: a next query is admitted at once, without waiting. */
    private suspend fun QueryBulkhead.admitsAtOnce() {
        run { "next" }.assert().isEqualTo("next")
        takeContended().assert().isZero()
        running.assert().isZero()
    }

    @ParameterizedTest
    @EnumSource(PermitPath::class)
    fun `a permit the waiter has received when its wait runs out should be kept, not lost`(path: PermitPath): Unit =
        runBlocking {
            val bulkhead = bulkhead()
            val handOver = HandOver()
            val waiter = waiting(path, bulkhead, handOver)
            handOver.atHandOver = { handOver.timeOut() }
            bulkhead.release()
            val answer = waiter.answer()
            bulkhead.running.assert().isZero()
            bulkhead.queued.assert().isZero()
            bulkhead.takeContended().assert().isEqualTo(1)
            // The permit was the waiter's: its query ran.
            answer.getOrThrow().assert().isEqualTo(path.answer)
            bulkhead.admitsAtOnce()
        }

    @ParameterizedTest
    @EnumSource(PermitPath::class)
    fun `a caller cancelled as it is handed a permit should give the permit back`(path: PermitPath): Unit =
        runBlocking {
            val bulkhead = bulkhead()
            val handOver = HandOver()
            val waiter = waiting(path, bulkhead, handOver)
            handOver.atHandOver = { waiter.job.cancel() }
            bulkhead.release()
            val answer = waiter.answer()
            bulkhead.running.assert().isZero()
            bulkhead.queued.assert().isZero()
            bulkhead.takeContended().assert().isEqualTo(1)
            // Its read ran nothing and was answered its cancellation.
            answer.exceptionOrNull().assert().isInstanceOf(CancellationException::class.java)
            waiter.job.isCancelled.assert().isTrue()
            bulkhead.admitsAtOnce()
        }

    @ParameterizedTest
    @EnumSource(PermitPath::class)
    fun `a caller cancelled as it is handed a permit, the limit lowered meanwhile, should keep it back`(
        path: PermitPath,
    ): Unit = runBlocking {
        val bulkhead = bulkhead(limit = 2)
        bulkhead.acquire()
        val handOver = HandOver()
        val waiter = waiting(path, bulkhead, handOver)
        handOver.atHandOver = {
            bulkhead.limit(1)
            waiter.job.cancel()
        }
        bulkhead.release()
        waiter.answer().exceptionOrNull().assert().isInstanceOf(CancellationException::class.java)
        // One query still runs, at the lowered limit of one: the permit given back is kept back, so the next waits.
        bulkhead.running.assert().isEqualTo(1)
        val next = CompletableDeferred<Result<String>>()
        launch(HandOver()) { next.complete(runCatching { bulkhead.run { "next" } }) }
        bulkhead.queued.assert().isEqualTo(1)
        next.isCompleted.assert().isFalse()
        bulkhead.release()
        next.await().getOrThrow().assert().isEqualTo("next")
        bulkhead.running.assert().isZero()
        bulkhead.queued.assert().isZero()
    }

    @ParameterizedTest
    @EnumSource(PermitPath::class)
    fun `an enclosing timeout that runs out as the permit is handed over should give the permit back`(
        path: PermitPath,
    ): Unit = runBlocking {
        val bulkhead = bulkhead()
        val handOver = HandOver()
        val waiter = waiting(path, bulkhead, handOver, enclosing = 1.hours)
        handOver.atHandOver = { handOver.timeOutEnclosing() }
        bulkhead.release()
        val answer = waiter.answer()
        bulkhead.running.assert().isZero()
        bulkhead.queued.assert().isZero()
        bulkhead.takeContended().assert().isEqualTo(1)
        // The enclosing timeout, such as a query's own execution timeout, is the read's answer.
        answer.exceptionOrNull().assert().isInstanceOf(TimeoutCancellationException::class.java)
        bulkhead.admitsAtOnce()
    }

    @ParameterizedTest
    @EnumSource(PermitPath::class)
    fun `a caller cancelled before its wait, when a permit frees as the wait begins, should give the permit back`(
        path: PermitPath,
    ): Unit = runBlocking {
        val bulkhead = bulkhead()
        val handOver = HandOver()
        var self: Job? = null
        // As the wait begins, with no permit free when it asked: the caller is cancelled and a permit frees, so the
        // semaphore takes it without suspending, on a caller already cancelled.
        handOver.atTimer = {
            checkNotNull(self).cancel()
            bulkhead.release()
        }
        val outcome = CompletableDeferred<Result<String>>()
        launch(handOver) {
            self = coroutineContext.job
            outcome.complete(runCatching { path.read(bulkhead) { bulkhead.acquire() } })
        }.join()
        bulkhead.running.assert().isZero()
        bulkhead.queued.assert().isZero()
        bulkhead.takeContended().assert().isEqualTo(1)
        outcome.await().exceptionOrNull().assert().isInstanceOf(CancellationException::class.java)
        bulkhead.admitsAtOnce()
    }

    @ParameterizedTest
    @EnumSource(PermitPath::class)
    fun `a wait that runs out before a permit is handed over should be refused and take none`(path: PermitPath): Unit =
        runBlocking {
            val bulkhead = bulkhead()
            val handOver = HandOver()
            val waiter = waiting(path, bulkhead, handOver)
            handOver.timeOut()
            val answer = waiter.answer()
            // Still the one permit the other query holds.
            bulkhead.running.assert().isEqualTo(1)
            bulkhead.queued.assert().isZero()
            bulkhead.takeContended().assert().isEqualTo(1)
            answer.exceptionOrNull().assert().isInstanceOf(QueryBusyException::class.java)
            bulkhead.release()
            bulkhead.admitsAtOnce()
        }

    @ParameterizedTest
    @EnumSource(PermitPath::class)
    fun `a caller cancelled while it waits should take no permit and leave its queue slot`(path: PermitPath): Unit =
        runBlocking {
            val bulkhead = bulkhead()
            val handOver = HandOver()
            val waiter = waiting(path, bulkhead, handOver)
            waiter.job.cancel()
            val answer = waiter.answer()
            bulkhead.running.assert().isEqualTo(1)
            bulkhead.queued.assert().isZero()
            bulkhead.takeContended().assert().isEqualTo(1)
            answer.exceptionOrNull().assert().isInstanceOf(CancellationException::class.java)
            bulkhead.release()
            bulkhead.admitsAtOnce()
        }

    @ParameterizedTest
    @EnumSource(PermitPath::class)
    fun `on a dispatcher, a wait that runs out before the handed-over waiter runs is refused, the permit back once`(
        path: PermitPath,
    ): Unit = runBlocking {
        val bulkhead = bulkhead()
        val dispatcher = QueuedDispatcher()
        val outcome = CompletableDeferred<Result<String>>()
        launch(dispatcher) { outcome.complete(runCatching { path.read(bulkhead) { bulkhead.acquire() } }) }
        dispatcher.runQueued()
        bulkhead.running.assert().isEqualTo(1)
        bulkhead.queued.assert().isEqualTo(1)
        // The semaphore hands the permit over and dispatches the waiter; the wait runs out before it runs.
        bulkhead.release()
        dispatcher.pending.assert().isTrue()
        dispatcher.timeOut()
        // The dispatcher finds the waiter cancelled and the semaphore takes the permit back; the bulkhead does not.
        dispatcher.runQueued()
        bulkhead.running.assert().isZero()
        bulkhead.queued.assert().isZero()
        bulkhead.takeContended().assert().isEqualTo(1)
        outcome.await().exceptionOrNull().assert().isInstanceOf(QueryBusyException::class.java)
        bulkhead.admitsAtOnce()
    }

    @ParameterizedTest
    @EnumSource(PermitPath::class)
    fun `a permit returned by a timed-out waiter pays an owed lowered limit before admitting a new query (#7628)`(
        path: PermitPath,
    ): Unit = runBlocking {
        // Test both arrival orders for C: before and after the timed-out waiter's finally block runs.
        listOf(true, false).forEach { arriveBeforeFinally ->
            val bulkhead = bulkhead(limit = 2)
            // A and B run at limit 2; W waits.
            bulkhead.acquire()
            val dispatcher = QueuedDispatcher()
            val waiterOutcome = CompletableDeferred<Result<String>>()
            launch(dispatcher) { waiterOutcome.complete(runCatching { path.read(bulkhead) { bulkhead.acquire() } }) }
            dispatcher.runQueued()
            bulkhead.running.assert().isEqualTo(2)
            bulkhead.queued.assert().isEqualTo(1)

            // A finishes and hands its permit to W (queued); limit lowers to 1 (owes 1); W's wait times out.
            bulkhead.release()
            dispatcher.pending.assert().isTrue()
            bulkhead.limit(1)
            dispatcher.timeOut()
            if (!arriveBeforeFinally) {
                dispatcher.runQueued()
                waiterOutcome.await().exceptionOrNull().assert().isInstanceOf(QueryBusyException::class.java)
            }

            // C arrives while B is still running at limit 1: C must wait, never running beside B.
            val next = CompletableDeferred<Result<String>>()
            launch(HandOver()) { next.complete(runCatching { bulkhead.run { "next" } }) }
            if (arriveBeforeFinally) {
                dispatcher.runQueued()
                waiterOutcome.await().exceptionOrNull().assert().isInstanceOf(QueryBusyException::class.java)
            }
            bulkhead.running.assert().isEqualTo(1)
            bulkhead.queued.assert().isEqualTo(1)
            next.isCompleted.assert().isFalse()

            // Once B ends, C runs and completes.
            bulkhead.release()
            next.await().getOrThrow().assert().isEqualTo("next")
            bulkhead.running.assert().isZero()
            bulkhead.queued.assert().isZero()
        }
    }

    @ParameterizedTest
    @EnumSource(PermitPath::class)
    fun `a permit handed from a timed-out waiter to a second waiter still pays an owed lowered limit (#7628)`(
        path: PermitPath,
    ): Unit = runBlocking {
        val bulkhead = bulkhead(limit = 2)
        // A and B run; W1 and W2 wait in FIFO order.
        bulkhead.acquire()
        val dispatcher = QueuedDispatcher()
        val firstOutcome = CompletableDeferred<Result<String>>()
        launch(dispatcher) { firstOutcome.complete(runCatching { path.read(bulkhead) { bulkhead.acquire() } }) }
        dispatcher.runQueued()
        val secondOutcome = CompletableDeferred<Result<String>>()
        val secondDispatcher = QueuedDispatcher()
        launch(secondDispatcher) { secondOutcome.complete(runCatching { bulkhead.run { "second" } }) }
        secondDispatcher.runQueued()
        bulkhead.running.assert().isEqualTo(2)
        bulkhead.queued.assert().isEqualTo(2)

        // A hands its permit to W1; limit lowers to 1; W1 times out and Semaphore hands the permit directly to W2.
        bulkhead.release()
        bulkhead.limit(1)
        dispatcher.timeOut()
        dispatcher.runQueued()
        firstOutcome.await().exceptionOrNull().assert().isInstanceOf(QueryBusyException::class.java)
        // W2 resumes, pays the owed permit, and keeps waiting while B runs at limit 1.
        secondDispatcher.runQueued()
        bulkhead.running.assert().isEqualTo(1)
        bulkhead.queued.assert().isEqualTo(1)
        secondOutcome.isCompleted.assert().isFalse()

        // Once B ends, W2 runs and completes.
        bulkhead.release()
        secondDispatcher.runQueued()
        secondOutcome.await().getOrThrow().assert().isEqualTo("second")
        bulkhead.running.assert().isZero()
        bulkhead.queued.assert().isZero()
    }
}
