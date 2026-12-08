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
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.result.FrameworkCodes
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The Kotlin client bounds buffered response bodies, SSE lines, and single SSE events (#7792): an answer larger than
 * the configured limit fails immediately with a non-retryable 502 problem instead of buffering without bound.
 */
class ResponseSizeBoundTest {
    data class DeliverItems(val items: List<String>)

    private lateinit var peer: FakePeer

    @BeforeEach
    fun setUp() {
        peer = FakePeer()
    }

    @AfterEach
    fun tearDown() {
        peer.close()
    }

    private fun client(maxResponseBytes: Int = 64, maxEventLineBytes: Int = 64): WowClient = WowClient.openUser(
        UserCredential.NONE,
        EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)),
        WowClientOptions(
            retry = RetryPolicy.of(maxAttempts = 3, backoff = 10.milliseconds),
            timeout = 5.seconds,
        ),
        contracts = contractOf(BOX, DeliverItems::class.java),
        maxResponseBytes = maxResponseBytes,
        maxEventLineBytes = maxEventLineBytes,
    )

    private val ref = BOX.ref("t1", "b-1")
    private val command = CommandRequest.to(ref, DeliverItems(listOf("a")))

    @Test
    fun `an oversized JSON response to a query or command fails once with a non-retryable 502 problem`() {
        client(maxResponseBytes = 32).use { client ->
            val oversizedJson = """{"pad":"${"x".repeat(64)}"}""".toByteArray()
            peer.reply(Reply(200, mapOf("Content-Type" to "application/json"), oversizedJson))
            val queryFailure = assertThrows<WowProblemException> {
                runBlocking {
                    client.queries.of(Caller.of(tenantId = "t1")).snapshots(BOX)
                        .list(ListQuery(MatchAllFilter))
                        .toList()
                }
            }
            queryFailure.status.assert().isEqualTo(502)
            queryFailure.code.assert().isEqualTo(FrameworkCodes.QUERY_FAILED)
            queryFailure.retry.assert().isEqualTo(RetryAdvice.NONE)
            queryFailure.message.assert().contains("32-byte")
            peer.taken.assert().hasSize(1)

            peer.taken.clear()
            peer.reply(Reply(200, mapOf("Content-Type" to "application/json"), oversizedJson))
            val commandFailure = assertThrows<WowProblemException> {
                runBlocking { client.commands.send(command) }
            }
            commandFailure.status.assert().isEqualTo(502)
            commandFailure.code.assert().isEqualTo(FrameworkCodes.COMMAND_FAILED)
            commandFailure.retry.assert().isEqualTo(RetryAdvice.NONE)
            peer.taken.assert().hasSize(1)
        }
    }

    @Test
    fun `an oversized error or whole-body answer on a stream fails once with a non-retryable 502 problem`() {
        client(maxResponseBytes = 32).use { client ->
            // Non-2xx stream error body larger than maxResponseBytes.
            peer.reply(Reply(500, mapOf("Content-Type" to "text/plain"), "E".repeat(64).toByteArray()))
            val errorBody = assertThrows<WowProblemException> {
                runBlocking {
                    client.queries.of(Caller.of(tenantId = "t1")).snapshots(BOX)
                        .stream(ListQuery(MatchAllFilter))
                        .toList()
                }
            }
            errorBody.status.assert().isEqualTo(502)
            errorBody.code.assert().isEqualTo(FrameworkCodes.QUERY_FAILED)
            errorBody.retry.assert().isEqualTo(RetryAdvice.NONE)
            peer.taken.assert().hasSize(1)

            // allowWhole 200 JSON body on a command stream larger than maxResponseBytes.
            peer.taken.clear()
            val oversizedWhole = """{"pad":"${"y".repeat(64)}"}""".toByteArray()
            peer.reply(Reply(200, mapOf("Content-Type" to "application/json"), oversizedWhole))
            val wholeBody = assertThrows<WowProblemException> {
                runBlocking { client.commands.stream(command).toList() }
            }
            wholeBody.status.assert().isEqualTo(502)
            wholeBody.code.assert().isEqualTo(FrameworkCodes.COMMAND_FAILED)
            wholeBody.retry.assert().isEqualTo(RetryAdvice.NONE)
            peer.taken.assert().hasSize(1)
        }
    }

    @Test
    fun `an oversized SSE line or multi-line event fails query and command streams once without retrying`() {
        // Endless / oversized single SSE line in query stream.
        client(maxResponseBytes = 256, maxEventLineBytes = 32).use { client ->
            val sseLine = "event: row\ndata: ${"a".repeat(80)}\n\n".toByteArray()
            peer.reply(Reply(200, mapOf("Content-Type" to "text/event-stream"), sseLine))
            val lineOverflow = assertThrows<WowProblemException> {
                runBlocking {
                    client.queries.of(Caller.of(tenantId = "t1")).snapshots(BOX)
                        .stream(ListQuery(MatchAllFilter))
                        .toList()
                }
            }
            lineOverflow.status.assert().isEqualTo(502)
            lineOverflow.code.assert().isEqualTo(FrameworkCodes.QUERY_FAILED)
            lineOverflow.retry.assert().isEqualTo(RetryAdvice.NONE)
            lineOverflow.message.assert().contains("32-byte")
            peer.taken.assert().hasSize(1)

            // Oversized SSE line in user-mode command stream.
            peer.taken.clear()
            peer.reply(Reply(200, mapOf("Content-Type" to "text/event-stream"), sseLine))
            val commandStreamOverflow = assertThrows<WowProblemException> {
                runBlocking { client.commands.stream(command).toList() }
            }
            commandStreamOverflow.status.assert().isEqualTo(502)
            commandStreamOverflow.code.assert().isEqualTo(FrameworkCodes.COMMAND_FAILED)
            commandStreamOverflow.retry.assert().isEqualTo(RetryAdvice.NONE)
            peer.taken.assert().hasSize(1)
        }

        // Multi-line SSE event whose individual lines fit maxEventLineBytes but combined data exceeds maxResponseBytes.
        peer.taken.clear()
        client(maxResponseBytes = 32, maxEventLineBytes = 24).use { client ->
            val multiLine = buildString {
                append("event: row\n")
                repeat(4) { append("data: 1234567890\n") }
                append("\n")
            }
            peer.reply(Reply(200, mapOf("Content-Type" to "text/event-stream"), multiLine.toByteArray()))
            val eventOverflow = assertThrows<WowProblemException> {
                runBlocking {
                    client.queries.of(Caller.of(tenantId = "t1")).snapshots(BOX)
                        .stream(ListQuery(MatchAllFilter))
                        .toList()
                }
            }
            eventOverflow.status.assert().isEqualTo(502)
            eventOverflow.code.assert().isEqualTo(FrameworkCodes.QUERY_FAILED)
            eventOverflow.retry.assert().isEqualTo(RetryAdvice.NONE)
            eventOverflow.message.assert().contains("32-character")
            peer.taken.assert().hasSize(1)
        }
    }

    @Test
    fun `non-positive response and line size bounds are refused`() {
        assertThrows<IllegalArgumentException> {
            WowClient.openService("svc", EndpointResolver.NONE, maxResponseBytes = 0)
        }
        assertThrows<IllegalArgumentException> {
            WowClient.openService("svc", EndpointResolver.NONE, maxEventLineBytes = 0)
        }
        assertThrows<IllegalArgumentException> {
            HttpTransport(
                EndpointResolver.NONE,
                ClientMode.Service("svc"),
                HttpCommandCaller.client(),
                5.seconds,
                RetryPolicy.NONE,
                maxResponseBytes = 0,
            )
        }
        assertThrows<IllegalArgumentException> {
            HttpTransport(
                EndpointResolver.NONE,
                ClientMode.Service("svc"),
                HttpCommandCaller.client(),
                5.seconds,
                RetryPolicy.NONE,
                maxEventLineBytes = 0,
            )
        }
    }
}
