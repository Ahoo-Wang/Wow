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
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.http.HttpHeaders
import java.nio.ByteBuffer
import java.util.concurrent.Flow.Publisher
import java.util.concurrent.Flow.Subscription
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A streamed list query answered 2xx with a content type other than `text/event-stream` is not that list's stream
 * (#8146): the client discards the body and fails immediately with a non-retryable `wow.query.failed` (502), never
 * reporting an empty or truncated complete list and never retrying or resuming it.
 */
class HttpQueryStreamContentTypeTest {
    data class DeliverItems(val items: List<String>)

    private lateinit var peer: FakePeer
    private lateinit var client: WowClient

    @BeforeEach
    fun setUp() {
        peer = FakePeer()
        client = WowClient.builder()
            .endpoints(EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)))
            .user(UserCredential.NONE)
            .contracts(contractOf(BOX, DeliverItems::class.java))
            .retry(RetryPolicy.of(maxAttempts = 3, backoff = 10.milliseconds))
            .timeout(5.seconds)
            .build()
    }

    @AfterEach
    fun tearDown() {
        client.close()
        peer.close()
    }

    private val boxes get() = client.queries.of(Caller.of(tenantId = "t1")).snapshots(BOX)
    private val ref = BOX.ref("t1", "b-1")

    private fun record(id: String, secret: String = "plain") = WowJson.mapper.writeValueAsString(
        mapOf(
            "aggregateId" to id,
            "tenantId" to "t1",
            "version" to 1,
            "deleted" to false,
            "firstEventTime" to 1,
            "lastEventTime" to 2,
            "state" to mapOf("items" to 1, "note" to secret),
        ),
    )

    private fun row(id: String) = "event: row\nid: p-$id\ndata: ${record(id)}\n\n"
    private val holdExpired = "event: end\ndata: {\"reason\":\"hold-expired\",\"resumable\":true}\n\n"
    private val complete = "event: end\ndata: {\"reason\":\"complete\",\"resumable\":false}\n\n"

    @Test
    fun `a 2xx non-event-stream answer to a streamed list should fail immediately without retrying or leaking the body`() {
        val secret = "SECRET-ROW-BODY-8146"
        val jsonList = "[${record("b-1", secret)}]".toByteArray()
        val realSse = (row("b-1") + complete).toByteArray()
        val cases = listOf(
            Triple(
                "application/json",
                Reply(200, mapOf("Content-Type" to "application/json"), jsonList),
                "application/json",
            ),
            Triple(
                "text/html",
                Reply(200, mapOf("Content-Type" to "text/html; charset=utf-8"), "<html>$secret</html>".toByteArray()),
                "text/html",
            ),
            Triple("text/plain carrying SSE", Reply(200, mapOf("Content-Type" to "text/plain"), realSse), "text/plain"),
            Triple("missing Content-Type carrying SSE", Reply(200, emptyMap(), realSse), "no content type"),
            Triple(
                "blank media type before parameter",
                Reply(200, mapOf("Content-Type" to "; charset=utf-8"), realSse),
                "no content type",
            ),
            Triple("204 No Content", Reply(204, emptyMap(), ByteArray(0)), "no content type"),
            Triple(
                "text/event-stream+json",
                Reply(200, mapOf("Content-Type" to "text/event-stream+json"), jsonList),
                "text/event-stream+json",
            ),
            Triple(
                "text/event-stream-v2",
                Reply(200, mapOf("Content-Type" to "text/event-stream-v2"), realSse),
                "text/event-stream-v2",
            ),
        )
        cases.forEach { (label, reply, expectedInMessage) ->
            peer.taken.clear()
            peer.reply(reply)
            val failure = caught<WowProblemException> {
                runBlocking { boxes.stream(ListQuery(MatchAllFilter)).toList() }
            }
            failure.code.assert().describedAs(label).isEqualTo(FrameworkCodes.QUERY_FAILED)
            failure.status.assert().describedAs(label).isEqualTo(502)
            failure.retry.assert().describedAs(label).isEqualTo(RetryAdvice.NONE)
            failure.retryAfter.assert().describedAs(label).isNull()
            failure.message.assert().describedAs(label).contains(expectedInMessage)
            failure.message.assert().describedAs(label).contains("text/event-stream")
            failure.message.assert().describedAs(label).doesNotContain(secret)
            peer.taken.assert().describedAs(label).hasSize(1)
        }
    }

    @Test
    fun `a resumed list stream answered 2xx non-event-stream should fail immediately after earlier rows without looping`() {
        peer.reply(
            Reply.events(row("b-1"), holdExpired),
            Reply(200, mapOf("Content-Type" to "application/json"), "[${record("b-2")}]".toByteArray()),
        )
        val emitted = ArrayList<String>()
        val failure = caught<WowProblemException> {
            runBlocking { boxes.stream(ListQuery(MatchAllFilter)).collect { emitted += it.row.ref.id } }
        }
        emitted.assert().containsExactly("b-1")
        failure.code.assert().isEqualTo(FrameworkCodes.QUERY_FAILED)
        failure.status.assert().isEqualTo(502)
        failure.retry.assert().isEqualTo(RetryAdvice.NONE)
        peer.taken.map { it.headers["Last-Event-ID"] }.assert().containsExactly(null, "p-b-1")
    }

    @Test
    fun `a 2xx non-event-stream body that stays open should be cancelled immediately without buffering or timing out`() {
        // holdAfterChunks leaves the HTTP response body open until peer.close(); buffering it would hit the 5s timeout.
        peer.reply(
            Reply(
                200,
                mapOf("Content-Type" to "application/json"),
                chunks = listOf("[{\"partial\":true}"),
                holdAfterChunks = true,
            ),
        )
        val failure = caught<WowProblemException> {
            runBlocking { boxes.stream(ListQuery(MatchAllFilter)).toList() }
        }
        failure.code.assert().isEqualTo(FrameworkCodes.QUERY_FAILED)
        failure.status.assert().isEqualTo(502)
        failure.retry.assert().isEqualTo(RetryAdvice.NONE)
        peer.taken.assert().hasSize(1)
    }

    @Test
    fun `a huge or control-bearing Content-Type header should be sanitized and bounded in the error detail`() {
        val huge = "application/" + "x".repeat(200)
        peer.reply(Reply(200, mapOf("Content-Type" to huge), "{}".toByteArray()))
        val hugeFailure = caught<WowProblemException> {
            runBlocking { boxes.stream(ListQuery(MatchAllFilter)).toList() }
        }
        hugeFailure.code.assert().isEqualTo(FrameworkCodes.QUERY_FAILED)
        hugeFailure.status.assert().isEqualTo(502)
        hugeFailure.message!!.assert().doesNotContain("x".repeat(100))

        // Direct unit check for C0, DEL, and C1 control characters that the JDK HTTP/1.1 parser rejects on the wire.
        val ctrlHeaders = HttpHeaders.of(
            mapOf("Content-Type" to listOf("text/plain\u0007\u001b\u007f\u0085[31m")),
        ) { _, _ -> true }
        reportedMediaTypeOf(ctrlHeaders).assert().isEqualTo("text/plain????[31m")
        // C0 controls around text/event-stream (before `;`, surviving HttpHeaders.of's outer trim) are not OWS.
        val c0Wrapped = HttpHeaders.of(
            mapOf("Content-Type" to listOf("text/event-stream\u0007; charset=utf-8")),
        ) { _, _ -> true }
        isEventStream(c0Wrapped).assert().isFalse()
        // Multiple or comma-folded Content-Type headers are ambiguous and must not match.
        val dupMismatch = HttpHeaders.of(
            mapOf("Content-Type" to listOf("text/event-stream", "application/json")),
        ) { _, _ -> true }
        isEventStream(dupMismatch).assert().isFalse()
        reportedMediaTypeOf(dupMismatch).assert().isEqualTo("text/event-stream, application/json")
        val dupWithParam = HttpHeaders.of(
            mapOf("Content-Type" to listOf("text/event-stream; charset=utf-8", "application/json")),
        ) { _, _ -> true }
        isEventStream(dupWithParam).assert().isFalse()
        val dupSame = HttpHeaders.of(
            mapOf("Content-Type" to listOf("text/event-stream", "text/event-stream")),
        ) { _, _ -> true }
        isEventStream(dupSame).assert().isFalse()
        val folded = HttpHeaders.of(
            mapOf("Content-Type" to listOf("text/event-stream; charset=utf-8, application/json")),
        ) { _, _ -> true }
        isEventStream(folded).assert().isFalse()
        reportedMediaTypeOf(folded).assert().isEqualTo("text/event-stream; charset=utf-8, application/json")
        // A comma inside a quoted parameter value is part of one Content-Type header, not multiple headers.
        val quotedComma = HttpHeaders.of(
            mapOf("Content-Type" to listOf("""text/event-stream; note="a\",b"""")),
        ) { _, _ -> true }
        isEventStream(quotedComma).assert().isTrue()
    }

    @Test
    fun `a 2xx non-event-stream answer should not fail over to another peer target`() {
        FakePeer().use { second ->
            peer.reply(Reply(200, mapOf("Content-Type" to "application/json"), "[${record("b-1")}]".toByteArray()))
            second.reply(Reply.events(row("b-1"), complete))
            val multi = WowClient.builder()
                .endpoints(
                    object : EndpointResolver {
                        override suspend fun resolve(context: String, port: Port) = peer.base
                        override suspend fun resolveAll(context: String, port: Port) = listOf(peer.base, second.base)
                    },
                )
                .user(UserCredential.NONE)
                .contracts(contractOf(BOX, DeliverItems::class.java))
                .retry(RetryPolicy.of(maxAttempts = 3, backoff = 10.milliseconds))
                .build()
            multi.use {
                val failure = caught<WowProblemException> {
                    runBlocking {
                        it.queries.of(Caller.of(tenantId = "t1")).snapshots(BOX)
                            .stream(ListQuery(MatchAllFilter)).toList()
                    }
                }
                failure.code.assert().isEqualTo(FrameworkCodes.QUERY_FAILED)
                failure.status.assert().isEqualTo(502)
                failure.retry.assert().isEqualTo(RetryAdvice.NONE)
                peer.taken.assert().hasSize(1)
                second.taken.assert().isEmpty()
            }
        }
    }

    @Test
    fun `discarding a body publisher should cancel without requesting and tolerate late signals`() {
        var cancelled = false
        var requested = false
        val publisher = Publisher<List<ByteBuffer>> { subscriber ->
            subscriber.onSubscribe(
                object : Subscription {
                    override fun request(n: Long) {
                        requested = true
                    }

                    override fun cancel() {
                        cancelled = true
                    }
                },
            )
            // Publishers may still deliver in-flight signals concurrently with cancel().
            subscriber.onNext(listOf(ByteBuffer.wrap("late".toByteArray())))
            subscriber.onError(IOException("late error"))
            subscriber.onComplete()
        }
        publisher.discard()
        cancelled.assert().isTrue()
        requested.assert().isFalse()
    }

    @Test
    fun `a list stream should accept text-event-stream regardless of case, whitespace or parameters`(): Unit =
        runBlocking {
            val validTypes = listOf(
                "text/event-stream",
                "TEXT/EVENT-STREAM",
                "Text/Event-Stream; charset=utf-8",
                "text/event-stream;charset=utf-8",
                "  text/event-stream ; charset=UTF-8",
                """text/event-stream; note="a,b"""",
            )
            validTypes.forEach { contentType ->
                peer.taken.clear()
                peer.reply(Reply(200, mapOf("Content-Type" to contentType), chunks = listOf(row("b-1"), complete)))
                val ids = boxes.stream(ListQuery(MatchAllFilter)).toList().map { it.row.ref.id }
                ids.assert().describedAs(contentType).containsExactly("b-1")
                peer.taken.assert().describedAs(contentType).hasSize(1)
            }
        }

    @Test
    fun `a user-mode command stream should use the same media-type check for uppercase SSE and non-SSE subtypes`(): Unit =
        runBlocking {
            val committed = resultOf(ref, hop = Hop.committed("mail"))
            val committedJson = WowJson.mapper.writeValueAsString(committed)
            // Uppercase TEXT/EVENT-STREAM is a valid SSE stream.
            peer.reply(
                Reply(
                    200,
                    mapOf("Content-Type" to "TEXT/EVENT-STREAM; charset=utf-8"),
                    chunks = listOf(
                        "id: 0\nevent: committed\ndata: $committedJson\n\n",
                        "event: end\ndata: {\"reason\":\"complete\",\"resumable\":false}\n\n",
                    ),
                ),
            )
            client.commands.stream(CommandRequest.to(ref, DeliverItems(emptyList())))
                .toList().single().hop.stage.assert().isEqualTo(Stage.COMMITTED)

            // text/event-stream+json is not text/event-stream: command stream reads it whole as a JSON result.
            peer.reply(Reply(200, mapOf("Content-Type" to "text/event-stream+json"), committedJson.toByteArray()))
            client.commands.stream(CommandRequest.to(ref, DeliverItems(emptyList())))
                .toList().single().hop.stage.assert().isEqualTo(Stage.COMMITTED)

            // And text/event-stream+json carrying SSE text is not valid JSON -> wow.command.unknown.
            peer.reply(
                Reply(
                    200,
                    mapOf("Content-Type" to "text/event-stream+json"),
                    "id: 0\nevent: committed\ndata: $committedJson\n\n".toByteArray(),
                ),
            )
            caught<WowProblemException> {
                runBlocking { client.commands.stream(CommandRequest.to(ref, DeliverItems(emptyList()))).toList() }
            }.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        }
}
