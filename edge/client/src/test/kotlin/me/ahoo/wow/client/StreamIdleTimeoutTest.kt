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

package me.ahoo.wow.client

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.result.FrameworkCodes
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.http.HttpTimeoutException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Streamed lists fail cleanly after [HttpTransport.streamIdleTimeout] when a peer goes silent after sending its head,
 * and reset that idle timer on every chunk or keep-alive comment so active long-running streams never truncate (#7997).
 */
class StreamIdleTimeoutTest {
    private val peer = FakePeer()

    @AfterEach
    fun close() {
        peer.close()
    }

    private fun client(
        idleTimeout: Duration = IDLE_BOUND,
        retry: RetryPolicy = RetryPolicy.NONE,
    ): WowClient = WowClient.openService(
        "reader-service",
        EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)),
        WowClientOptions(retry = retry),
        contracts = contractOf(BOX),
        streamIdleTimeout = idleTimeout,
    )

    @Test
    fun `a streamed list whose peer goes silent after a row fails after the idle timeout`(): Unit = runBlocking {
        peer.reply(
            Reply(
                200,
                mapOf("Content-Type" to "text/event-stream"),
                chunks = listOf("id: p-1\nevent: row\ndata: ${snapshot("b-1")}\n\n"),
                holdAfterChunks = true,
            ),
        )
        val emitted = mutableListOf<String>()
        val started = TimeSource.Monotonic.markNow()
        val failure = withTimeout(TEST_CEILING) {
            client().use { wow ->
                val boxes = wow.queries.of(Caller.ANONYMOUS).snapshots(BOX)
                caught<WowProblemException> {
                    boxes.stream(ListQuery(MatchAllFilter)).collect { emitted += it.row.ref.id }
                }
            }
        }
        val elapsed = started.elapsedNow()
        emitted.assert().containsExactly("b-1")
        failure.code.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
        failure.cause.assert().isInstanceOf(HttpTimeoutException::class.java)
        elapsed.assert().isGreaterThanOrEqualTo(IDLE_BOUND)
        elapsed.assert().isLessThan(TEST_CEILING)
    }

    @Test
    fun `a streamed list resumes from Last-Event-ID after a silent peer triggers the idle timeout`(): Unit = runBlocking {
        peer.reply(
            Reply(
                200,
                mapOf("Content-Type" to "text/event-stream"),
                chunks = listOf("id: p-1\nevent: row\ndata: ${snapshot("b-1")}\n\n"),
                holdAfterChunks = true,
            ),
            Reply.events(
                "id: p-2\nevent: row\ndata: ${snapshot("b-2")}\n\n",
                "event: end\ndata: {\"reason\":\"complete\",\"resumable\":false}\n\n",
            ),
        )
        val rows = withTimeout(TEST_CEILING) {
            client(retry = RetryPolicy.of(maxAttempts = 2, backoff = 1.milliseconds)).use { wow ->
                wow.queries.of(Caller.ANONYMOUS).snapshots(BOX).stream(ListQuery(MatchAllFilter)).toList()
            }
        }
        rows.map { it.row.ref.id }.assert().containsExactly("b-1", "b-2")
        peer.taken.size.assert().isEqualTo(2)
        peer.taken[1].headers["Last-Event-ID"].assert().isEqualTo("p-1")
    }

    @Test
    fun `an active streamed list running past the idle bound completes when chunks and keep-alives keep arriving`():
        Unit = runBlocking {
        // 4 pauses of 100ms = ~400ms total > IDLE_BOUND (250ms), each gap well within IDLE_BOUND.
        peer.reply(
            Reply(
                200,
                mapOf("Content-Type" to "text/event-stream"),
                chunks = listOf(
                    "id: p-1\nevent: row\ndata: ${snapshot("b-1")}\n\n",
                    ": keep-alive\n\n",
                    ": keep-alive\n\n",
                    "id: p-2\nevent: row\ndata: ${snapshot("b-2")}\n\n",
                    "event: end\ndata: {\"reason\":\"complete\",\"resumable\":false}\n\n",
                ),
                betweenChunksMillis = 100,
            ),
        )
        val started = TimeSource.Monotonic.markNow()
        val rows = withTimeout(TEST_CEILING) {
            client(idleTimeout = ACTIVE_IDLE_BOUND).use { wow ->
                wow.queries.of(Caller.ANONYMOUS).snapshots(BOX).stream(ListQuery(MatchAllFilter)).toList()
            }
        }
        val elapsed = started.elapsedNow()
        rows.map { it.row.ref.id }.assert().containsExactly("b-1", "b-2")
        elapsed.assert().isGreaterThan(ACTIVE_IDLE_BOUND)
    }

    @Test
    fun `non-positive stream idle timeout is refused by factory and transport`() {
        assertThrows<IllegalArgumentException> {
            WowClient.openService("reader-service", EndpointResolver.NONE, streamIdleTimeout = Duration.ZERO)
        }
        assertThrows<IllegalArgumentException> {
            HttpTransport(
                EndpointResolver.NONE,
                ClientMode.Service("reader-service"),
                HttpCommandCaller.client(),
                5.seconds,
                RetryPolicy.NONE,
                streamIdleTimeout = Duration.ZERO,
            )
        }
    }

    private fun snapshot(id: String): String =
        """{"tenantId":"t1","aggregateId":"$id","version":1,"deleted":false,""" +
            """"firstEventTime":1,"lastEventTime":2,"state":{"id":"$id"}}"""

    private companion object {
        val IDLE_BOUND = 200.milliseconds
        val ACTIVE_IDLE_BOUND = 250.milliseconds
        val TEST_CEILING = 5.seconds
    }
}
