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

package me.ahoo.wow.postgres

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.postgres.subscription.PostgresLeaseStore
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.concurrent.CountDownLatch
import javax.sql.DataSource
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.Continuation
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

/**
 * Deterministic handover tests for [PostgresLeaseStore.closeWithin] (#7620): when `closeTimeout` or cancellation
 * lands right as `pinning.lock()` hands the mutex over, `pinning` is unlocked rather than leaked forever.
 */
class PostgresLeaseStoreCloseHandOverTest {
    @OptIn(InternalCoroutinesApi::class)
    private class HandOver :
        AbstractCoroutineContextElement(ContinuationInterceptor),
        ContinuationInterceptor,
        Delay {
        private val timers = ArrayDeque<Runnable>()
        var atHandOver: (() -> Unit)? = null

        fun timeOut() = timers.last().run()

        override fun <T> interceptContinuation(continuation: Continuation<T>): Continuation<T> =
            object : Continuation<T> {
                override val context: CoroutineContext get() = continuation.context

                override fun resumeWith(result: Result<T>) {
                    atHandOver?.let { landing ->
                        atHandOver = null
                        landing()
                    }
                    continuation.resumeWith(result)
                }
            }

        override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle {
            timers.addLast(block)
            return DisposableHandle { timers.remove(block) }
        }

        override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) =
            error("Unexpected delay.")
    }

    private fun gatedConnection(entered: CountDownLatch, release: CountDownLatch): Connection {
        val rows = mockk<ResultSet>(relaxed = true) { every { next() } returns false }
        val statement = mockk<PreparedStatement>(relaxed = true) {
            every { executeQuery() } answers {
                entered.countDown()
                release.await()
                rows
            }
        }
        return mockk(relaxed = true) {
            answersSession()
            every { autoCommit } returns true
            every { prepareStatement(any<String>()) } returns statement
        }
    }

    @Test
    fun `closeWithin unlocks pinning and closes cleanly when closeTimeout lands at lock handover`(): Unit = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val connection = gatedConnection(entered, release)
        val source = mockk<DataSource>(relaxed = true) { every { getConnection() } returns connection }
        val store = PostgresLeaseStore(source, closeTimeout = 5.seconds)

        val holding = async(Dispatchers.IO) { store.owners(LeaseGroup.of("", "service")) }
        entered.await()

        val handOver = HandOver()
        val closing = launch(handOver, start = CoroutineStart.UNDISPATCHED) {
            store.closeWithin()
        }
        handOver.atHandOver = { handOver.timeOut() }
        release.countDown()
        holding.await()
        closing.join()

        verify(exactly = 1) { connection.close() }
        verify(exactly = 0) { connection.abort(any()) }
        // If pinning were leaked, owners() would suspend forever instead of failing immediately as closed.
        assertThrows<IllegalStateException> {
            withTimeout(2.seconds) { store.owners(LeaseGroup.of("", "service")) }
        }.message.assert().contains("closed")
    }

    @Test
    fun `closeWithin unlocks pinning when cancelled right at lock handover`(): Unit = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val connection = gatedConnection(entered, release)
        val source = mockk<DataSource>(relaxed = true) { every { getConnection() } returns connection }
        val store = PostgresLeaseStore(source, closeTimeout = 5.seconds)

        val holding = async(Dispatchers.IO) { store.owners(LeaseGroup.of("", "service")) }
        entered.await()

        val handOver = HandOver()
        var caught: Throwable? = null
        val closing = launch(handOver, start = CoroutineStart.UNDISPATCHED) {
            try {
                store.closeWithin()
            } catch (e: CancellationException) {
                caught = e
                throw e
            }
        }
        handOver.atHandOver = { closing.cancel() }
        release.countDown()
        holding.await()
        closing.join()

        caught.assert().isNotNull()
        // pinning was unlocked on cancellation, so a subsequent close succeeds cleanly without timing out.
        withTimeout(2.seconds) { store.closeWithin() }
        verify(exactly = 1) { connection.close() }
        verify(exactly = 0) { connection.abort(any()) }
    }

    @Test
    fun `closeWithin cancelled before handover leaves holder lock intact`(): Unit = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val connection = gatedConnection(entered, release)
        val source = mockk<DataSource>(relaxed = true) { every { getConnection() } returns connection }
        val store = PostgresLeaseStore(source, closeTimeout = 5.seconds)

        val holding = async(Dispatchers.IO) { store.owners(LeaseGroup.of("", "service")) }
        entered.await()

        val handOver = HandOver()
        val closing = launch(handOver, start = CoroutineStart.UNDISPATCHED) { store.closeWithin() }
        closing.cancel()
        closing.join()
        release.countDown()
        holding.await()

        withTimeout(2.seconds) { store.closeWithin() }
        verify(exactly = 1) { connection.close() }
    }
}
