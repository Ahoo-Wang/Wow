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

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.VirtualThreads
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * The dispatcher every `@Blocking` call runs on: a virtual thread per call (JDK 21).
 * The kernel runs blocking decide functions and after hooks on it, the runtime its blocking subscription
 * handlers and receipts, so a node has one of it.
 */
@InternalWowApi
object BlockingDispatcher {
    /** A virtual thread per call: the backends' [VirtualThreads.dispatcher], one executor per node. */
    val dispatcher: CoroutineDispatcher get() = VirtualThreads.dispatcher

    /**
     * Runs [block], the call of a `@Blocking` subscription handler, decide function or after hook, on a virtual thread
     * of [on] ([dispatcher] by default), and interrupts that thread when the caller is cancelled: an attempt's timeout,
     * a decision's bound, or a stop. A call blocked where an interrupt
     * reaches (a sleep, a blocking queue, `Lock.lockInterruptibly`, a socket's read or write, as a JDBC driver's or an
     * HTTP client's) then throws, and the attempt ends; a `FileChannel` it was using is closed. A suspending call in
     * [block] is cancelled with the caller.
     *
     * A call that does not answer the interrupt (it swallows it, waits on a monitor or `Lock.lock`, or never blocks)
     * runs on, and the caller waits for it: what cancelled it is thrown once it returns. So no second attempt of the
     * same work ever runs beside it.
     *
     * Whatever the interrupt made the call throw, an `InterruptedException` or a socket's "closed by interrupt", the
     * caller's cancellation is thrown in its place: a timeout is the attempt's timeout, never a failure of the network.
     * Only a fatal error ([Fatals.fatalIn]) comes before it: that one stops the caller, timed out or not.
     * Any other failure leaves as [block], or a coroutine it launched on its context (#10761), threw it ([failureOf]),
     * not as the copy coroutines' stack-trace recovery (on with assertions) makes of it as it leaves the thread, the
     * original its cause.
     *
     * [block] runs in the caller's coroutine context but for its dispatcher, plus [context] (the command being decided,
     * kept on the thread), a child of the caller's job: the context's elements (a trace's, say) reach the thread, and
     * the caller's cancellation reaches what [block] checks or suspends.
     */
    // Any failure of a cancelled call but a fatal one is the cancellation's; any other leaves as it was thrown.
    @Suppress("TooGenericExceptionCaught")
    suspend fun <T> interruptible(
        on: CoroutineContext = dispatcher,
        context: CoroutineContext = EmptyCoroutineContext,
        block: suspend () -> T,
    ): T {
        // The caller's elements, then those of the dispatcher's context (a kernel's own), then [context]'s.
        val caller = (currentCoroutineContext() + on + context).minusKey(ContinuationInterceptor)
        var thrown: Throwable? = null
        return try {
            runInterruptible(on) {
                var call: Job? = null
                try {
                    runBlocking(caller) {
                        call = coroutineContext.job
                        block()
                    }
                } catch (failure: Throwable) {
                    // What the call ended with, not what [block] threw: a mere cancellation when a child failed. Read
                    // here, before an InterruptedException of the call's own leaves the thread as a cancellation.
                    thrown = call?.let { failureOf(it, failure) } ?: failure
                    throw failure
                }
            }
        } catch (failure: Throwable) {
            val ended = (thrown ?: failure).let { Fatals.fatalIn(it) ?: it }
            if (!Fatals.isFatal(ended)) {
                currentCoroutineContext().ensureActive()
            }
            throw ended
        }
    }
}
