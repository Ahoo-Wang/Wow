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

package me.ahoo.wow.http.internal

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies [HttpClusterChannel] evicts idle peer entries from `connections` and `freeStreams` and never leaves a
 * failed connection future cached on non-`IOException` failures (#8347).
 */
class HttpClusterChannelLifecycleTest {
    @Test
    fun `connect evicts failed opening future on non-IOException async and sync failures and recovers`(): Unit =
        runBlocking {
            val attempts = AtomicInteger()
            val ok = mockk<HttpResponse<Void>>(relaxed = true)
            val client = mockk<HttpClient> {
                every {
                    sendAsync(any<HttpRequest>(), any<HttpResponse.BodyHandler<Void>>())
                } answers {
                    when (attempts.incrementAndGet()) {
                        1 -> CompletableFuture.failedFuture(IllegalStateException("async failure"))
                        2 -> CompletableFuture.failedFuture(CancellationException("cancelled"))
                        3 -> throw IllegalStateException("sync sendAsync failure")
                        else -> CompletableFuture.completedFuture(ok)
                    }
                }
            }
            val channel = HttpClusterChannel(client)

            assertThrows<IllegalStateException> { channel.connect("peer-a:8080") }
            channel.cachedConnections.assert().isEqualTo(0)

            assertThrows<CancellationException> { channel.connect("peer-a:8080") }
            channel.cachedConnections.assert().isEqualTo(0)

            assertThrows<IllegalStateException> { channel.connect("peer-a:8080") }
            channel.cachedConnections.assert().isEqualTo(0)

            // Fourth attempt succeeds without being poisoned by earlier non-IOException failures.
            channel.connect("peer-a:8080")
            channel.cachedConnections.assert().isEqualTo(1)
            attempts.get().assert().isEqualTo(4)
        }

    @Test
    fun `idle peers are evicted from connections and freeStreams while active peers are retained`(): Unit =
        runBlocking {
            val now = AtomicLong(1_000L)
            val ok = mockk<HttpResponse<Void>>(relaxed = true)
            val client = mockk<HttpClient> {
                every {
                    sendAsync(any<HttpRequest>(), any<HttpResponse.BodyHandler<Void>>())
                } returns CompletableFuture.completedFuture(ok)
            }
            val channel = HttpClusterChannel(
                client = client,
                clock = now::get,
                idleTimeout = 10.seconds,
            )

            // Connect and reserve streams for two peers at t=1_000ms.
            channel.connect("peer-old:8080")
            val oldStream = channel.reserve("peer-old:8080")
            oldStream.release()

            channel.connect("peer-active:8080")
            val activeStream = channel.reserve("peer-active:8080")

            channel.cachedConnections.assert().isEqualTo(2)
            channel.cachedStreamPools.assert().isEqualTo(2)

            // Before idleTimeout elapses, nothing is evicted.
            now.addAndGet(5_000L)
            channel.evictIdle()
            channel.cachedConnections.assert().isEqualTo(2)
            channel.cachedStreamPools.assert().isEqualTo(2)

            // Touch peer-active's connection while peer-old goes idle past 10s.
            channel.connect("peer-active:8080")
            // t=12_000ms: peer-old idle 11s (>=10s); peer-active conn idle 6s, stream still active.
            now.addAndGet(6_000L)
            channel.connect("peer-new:8080")

            // peer-old evicted from both maps; peer-active and peer-new remain.
            channel.cachedConnections.assert().isEqualTo(2)
            channel.cachedStreamPools.assert().isEqualTo(1)

            // Even past idleTimeout, peer-active's stream pool stays while a stream is held.
            now.addAndGet(15_000L)
            channel.evictIdle()
            channel.cachedStreamPools.assert().isEqualTo(1)

            // Once released and idle again, peer-active's stream pool is evicted on the next sweep.
            activeStream.release()
            now.addAndGet(15_000L)
            channel.evictIdle()
            channel.cachedStreamPools.assert().isEqualTo(0)
            channel.cachedConnections.assert().isEqualTo(0)
        }

    @Test
    fun `caller cancellation during in-flight connect leaves opening connection cached for other callers`(): Unit =
        runBlocking {
            val pending = CompletableFuture<HttpResponse<Void>>()
            val client = mockk<HttpClient> {
                every { sendAsync(any<HttpRequest>(), any<HttpResponse.BodyHandler<Void>>()) } returns pending
            }
            val now = AtomicLong(1_000L)
            val channel = HttpClusterChannel(client = client, clock = now::get, idleTimeout = 5.seconds)

            val job = async { channel.connect("peer-slow:8080") }
            yield()
            job.cancelAndJoin()
            channel.cachedConnections.assert().isEqualTo(1)

            // Even if clock advances past idleTimeout, an in-flight connection is not evicted.
            now.addAndGet(10_000L)
            channel.evictIdle()
            channel.cachedConnections.assert().isEqualTo(1)

            pending.complete(mockk(relaxed = true))
            channel.connect("peer-slow:8080")
            channel.cachedConnections.assert().isEqualTo(1)
        }

    @Test
    fun `isConnected is true immediately when async connect resumes`(): Unit = runBlocking {
        val pending = CompletableFuture<Unit>()
        val transport = mockk<ClusterTransport>(relaxed = true) {
            every { open(any(), any()) } returns pending
        }
        val channel = HttpClusterChannel(
            transport = transport,
            clock = System::currentTimeMillis,
            connectTimeout = HttpClusterChannel.DEFAULT_CONNECT_TIMEOUT,
            service = null,
            streams = HttpClusterChannel.DEFAULT_STREAMS,
            answerGrace = InternalHttp.ANSWER_GRACE,
            idleTimeout = HttpClusterChannel.DEFAULT_IDLE_TIMEOUT,
            notifyTimeout = HttpClusterChannel.DEFAULT_NOTIFY_TIMEOUT,
        )

        // Dispatchers.Unconfined resumes connect() inline on the thread calling pending.complete(...), which
        // deterministically exposes CompletableFuture's LIFO completion order when connect() awaits the raw
        // future instead of the stage returned by whenComplete (the ReactorNettyClusterTransport Mono.toFuture path).
        val connectedAfterResume = async(Dispatchers.Unconfined) {
            channel.connect("peer-async:8080")
            channel.isConnected("peer-async:8080")
        }
        channel.isConnected("peer-async:8080").assert().isFalse()

        pending.complete(Unit)

        connectedAfterResume.await().assert().isTrue()
    }

    @Test
    fun `idleTimeout must be positive`() {
        assertThrows<IllegalArgumentException> {
            HttpClusterChannel(mockk(), idleTimeout = Duration.ZERO)
        }
    }
}
