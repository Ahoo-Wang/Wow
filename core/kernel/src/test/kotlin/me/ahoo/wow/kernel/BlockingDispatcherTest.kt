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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What a `@Blocking` call fails with ([BlockingDispatcher.interruptible]): the failure it, or a coroutine it launched
 * on its context, threw (#10761); the caller's cancellation once the caller is cancelled; and a fatal error first.
 */
class BlockingDispatcherTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** The watch's clock, moved by hand. */
    private val now = AtomicLong()
    private val watch = AttemptWatch(TIMEOUT) { now.get() }

    @AfterEach
    fun cancel() {
        scope.cancel()
    }

    /** A failure coroutines can copy: it has a constructor of its message. */
    class Refused(message: String) : IllegalStateException(message)

    /** Launches [work] on the call's own context, outside any scope of the call's making. */
    private suspend fun child(
        start: CoroutineStart = CoroutineStart.DEFAULT,
        work: suspend CoroutineScope.() -> Unit,
    ): Job = CoroutineScope(currentCoroutineContext()).launch(start = start, block = work)

    /** What a blocking call of [block] fails with. */
    private suspend fun thrownBy(block: suspend () -> Unit): Throwable? = withTimeout(WITHIN) {
        runCatching { BlockingDispatcher.interruptible { block() } }.exceptionOrNull()
    }

    /** What an attempt fails with that makes a blocking call of [block], timed out once the call is [entered]. */
    private suspend fun thrownAsTimedOut(entered: CompletableDeferred<Unit>, block: suspend () -> Unit): Throwable? {
        val slot = AttemptSlot()
        val call = scope.async {
            runCatching { watch.run(slot) { BlockingDispatcher.interruptible { block() } } }.exceptionOrNull()
        }
        return withTimeout(WITHIN) {
            entered.await()
            now.addAndGet(TIMEOUT.inWholeNanoseconds)
            watch.sweep(listOf(slot))
            call.await()
        }
    }

    @Test
    fun `a child's failure the call joined should leave as the child threw it`(): Unit = runBlocking {
        val refused = Refused("the child is refused")
        thrownBy { child { throw refused }.join() }.assert().isSameAs(refused)
    }

    @Test
    fun `a child's failure nobody joined should leave as the child threw it`(): Unit = runBlocking {
        val refused = Refused("the child is refused, the call returned")
        thrownBy { child { throw refused } }.assert().isSameAs(refused)
    }

    @Test
    fun `a child's fatal error should leave the call, not the cancellation the call met`(): Unit = runBlocking {
        val fatal = OutOfMemoryError("The child ran out of memory.")
        thrownBy { child { throw fatal }.join() }.assert().isSameAs(fatal)
    }

    @Test
    fun `a fatal error in what the call threw should leave it, and a stack overflow in it should not`(): Unit =
        runBlocking {
            val fatal = OutOfMemoryError("The call ran out of memory.")
            thrownBy { throw IOException("lost", fatal) }.assert().isSameAs(fatal)
            thrownBy { throw IOException("lost").apply { addSuppressed(fatal) } }.assert().isSameAs(fatal)
            val overflown = IOException("lost", StackOverflowError("nested"))
            thrownBy { throw overflown }.assert().isSameAs(overflown)
        }

    @Test
    fun `a child's fatal error as the timeout cancels the call should leave the attempt`(): Unit = runBlocking {
        val fatal = OutOfMemoryError("The child ran out of memory as it was cancelled.")
        val entered = CompletableDeferred<Unit>()
        val thrown = thrownAsTimedOut(entered) {
            child(CoroutineStart.UNDISPATCHED) {
                try {
                    entered.complete(Unit)
                    awaitCancellation()
                } catch (cancelled: CancellationException) {
                    throw fatal
                }
            }.join()
        }
        thrown.assert().isSameAs(fatal)
    }

    @Test
    fun `the call's own fatal error as the timeout interrupts it should leave the attempt`(): Unit = runBlocking {
        val fatal = OutOfMemoryError("The call ran out of memory as it was interrupted.")
        val entered = CompletableDeferred<Unit>()
        val thrown = thrownAsTimedOut(entered) {
            try {
                entered.complete(Unit)
                LinkedBlockingQueue<Unit>().take()
            } catch (interrupted: InterruptedException) {
                throw fatal
            }
        }
        thrown.assert().isSameAs(fatal)
    }

    @Test
    fun `any other failure as the timeout interrupts the call should be the timeout`(): Unit = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val thrown = thrownAsTimedOut(entered) {
            try {
                entered.complete(Unit)
                LinkedBlockingQueue<Unit>().take()
            } catch (interrupted: InterruptedException) {
                throw Refused("closed by interrupt")
            }
        }
        // Timed out: the attempt is answered with null, nothing thrown.
        thrown.assert().isNull()
    }

    @Test
    fun `the call's own interrupt and its own cancellation should leave as it threw them`(): Unit = runBlocking {
        val interrupted = InterruptedException("The call's own.")
        thrownBy { throw interrupted }.assert().isSameAs(interrupted)
        thrownBy { withTimeout(1.milliseconds) { awaitCancellation() } }
            .assert().isInstanceOf(TimeoutCancellationException::class.java)
    }

    private companion object {
        val TIMEOUT = 10.seconds

        /** How long a row waits in real time for what its gates already released. */
        val WITHIN = 5.seconds
    }
}
