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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.http.HttpHeaders
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Flow.Publisher
import java.util.concurrent.Flow.Subscriber
import java.util.concurrent.Flow.Subscription
import java.util.concurrent.SubmissionPublisher
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** The `text/event-stream` reader (the HTML Standard), and the lines of a published body. */
class ServerSentEventsTest {
    private fun events(vararg lines: String) = runBlocking { lines.asList().asFlow().serverSentEvents().toList() }

    @Test
    fun `an event should end at a blank line, its data lines joined`() {
        val read = events("event: row", "id: 7", "data: {\"a\":", "data:1}", "", "data: plain", "")
        read.map { Triple(it.event, it.data, it.id) }.assert().containsExactly(
            Triple("row", "{\"a\":\n1}", "7"),
            Triple("message", "plain", null),
        )
    }

    @Test
    fun `a field's value should drop at most one space after the colon, so both spellings read the same`() {
        events("data:1", "").single().data.assert().isEqualTo("1")
        events("data: 1", "").single().data.assert().isEqualTo("1")
        events("data:  1", "").single().data.assert().isEqualTo(" 1")
        val spellings = listOf(
            events("event:row", "id:7", "data:{}", ""),
            events("event: row", "id: 7", "data: {}", ""),
        )
        spellings.forEach { read ->
            read.map { Triple(it.event, it.data, it.id) }.assert().containsExactly(Triple("row", "{}", "7"))
        }
    }

    @Test
    fun `an event should have the id its own field gives it, never one of an event before it`() {
        events("id: 1", "data: a", "", "data: b", "", "id: 3", "data: c", "").map { it.data to it.id }.assert()
            .containsExactly("a" to "1", "b" to null, "c" to "3")
        // Of an event that is not dispatched, neither.
        events("id: 1", "", "data: b", "").single().id.assert().isNull()
        // An empty one is none, however it is written, and takes back the one before it in the event.
        listOf("id", "id:", "id: ").forEach { empty ->
            events(empty, "data: a", "").single().id.assert().describedAs(empty).isNull()
            events("id: 1", empty, "data: a", "").single().id.assert().describedAs(empty).isNull()
        }
        // One that holds NUL is ignored: the event keeps what its other field gave it.
        events("id: 1", "id: a\u0000b", "data: a", "").single().id.assert().isEqualTo("1")
    }

    @Test
    fun `comments, unknown fields, events without data and a cut event should not be dispatched`() {
        val read = events(": keep-alive", "retry: 100", "event: end", "", "id", "data", "", "data: cut")
        read.map { it.data to it.id }.assert().containsExactly("" to null)
        events("id: a\u0000b", "data: x", "").single().id.assert().isNull()
        ServerSentEvent("row", "{}", "1").toString().assert().contains("row")
        // Its data, a result's or an event's values, is left out (#7658).
        ServerSentEvent("result", """{"results":{"pin":"1234"}}""", "1").toString().assert()
            .isEqualTo("ServerSentEvent(event=result, id=1)")
    }

    @Test
    fun `one byte order mark at the start of the stream should be dropped, any other kept`() {
        // The mark's three bytes split across chunks still decode as one character before the first field.
        val decoder = LineDecoder()
        val marked = "\uFEFFevent: row\ndata: \uFEFFx\n\n".toByteArray()
        val lines = decoder.feed(marked.copyOfRange(0, 2)) + decoder.feed(marked.copyOfRange(2, marked.size))
        val read = runBlocking { lines.asFlow().serverSentEvents().toList() }.single()
        read.event.assert().isEqualTo("row")
        read.data.assert().isEqualTo("\uFEFFx")
        // Only the first: a second mark is the field name's.
        events("\uFEFF\uFEFFevent: row", "data: y", "").single().event.assert().isEqualTo("message")
    }

    @Test
    fun `lines should split at LF, CRLF and CR across chunks, as UTF-8`() {
        val decoder = LineDecoder()
        decoder.feed("a\r".toByteArray()).assert().containsExactly("a")
        decoder.feed("\nb\nc\r\r\n".toByteArray()).assert().containsExactly("b", "c", "")
        val snowman = "☃".toByteArray()
        decoder.feed(snowman.copyOfRange(0, 1)).assert().isEmpty()
        decoder.feed(snowman.copyOfRange(1, snowman.size)).assert().isEmpty()
        decoder.rest().assert().isEqualTo("☃")
        decoder.rest().assert().isNull()
    }

    /**
     * Submits [chunks] on a background thread only after the consumer has subscribed to the underlying
     * [SubmissionPublisher], so [SubmissionPublisher.submit] never drops items before subscription registration.
     */
    private suspend fun <T> withAsyncPublisher(
        vararg chunks: List<ByteBuffer>,
        read: suspend (Publisher<List<ByteBuffer>>) -> T,
    ): T {
        val subscribed = CountDownLatch(1)
        val publisher = SubmissionPublisher<List<ByteBuffer>>()
        val writer = Thread {
            subscribed.await()
            chunks.forEach { publisher.submit(it) }
            publisher.close()
        }.apply { start() }
        val gated = Publisher<List<ByteBuffer>> { subscriber ->
            publisher.subscribe(subscriber)
            subscribed.countDown()
        }
        return try {
            read(gated)
        } finally {
            subscribed.countDown()
            writer.join()
        }
    }

    @Test
    fun `a published body should be read as its lines, the last one without a break`(): Unit = runBlocking {
        withAsyncPublisher(
            listOf(ByteBuffer.wrap("one\ntw".toByteArray()), ByteBuffer.wrap("o\n".toByteArray())),
            listOf(ByteBuffer.wrap("three".toByteArray())),
        ) { publisher ->
            publisher.lines().toList().assert().containsExactly("one", "two", "three")
        }
    }

    @Test
    fun `cancelling before onSubscribe should cancel the late subscription without requesting chunks`(): Unit =
        runBlocking {
            val captured = AtomicReference<Subscriber<in List<ByteBuffer>>>()
            val subscribed = CountDownLatch(1)
            val publisher = Publisher<List<ByteBuffer>> { subscriber ->
                captured.set(subscriber)
                subscribed.countDown()
            }
            val job = launch(Dispatchers.Default) { publisher.bytes(maxBytes = 4) }
            subscribed.await()
            job.cancelAndJoin()

            val requested = AtomicBoolean(false)
            val cancelled = AtomicBoolean(false)
            captured.get().onSubscribe(
                object : Subscription {
                    override fun request(n: Long) {
                        requested.set(true)
                    }

                    override fun cancel() {
                        cancelled.set(true)
                    }
                },
            )
            requested.get().assert().isFalse()
            cancelled.get().assert().isTrue()
        }

    @Test
    fun `line decoder, body bytes and event data should enforce positive size bounds and cancel on overflow (#7792)`(): Unit =
        runBlocking {
            // LineDecoder: exact boundary allowed, +1 rejected, non-positive refused.
            assertThrows<IllegalArgumentException> { LineDecoder(0) }
            val decoder = LineDecoder(maxLineBytes = 4)
            decoder.feed("abcd\nef".toByteArray()).assert().containsExactly("abcd")
            decoder.rest().assert().isEqualTo("ef")
            assertThrows<ResponseTooLargeException> { decoder.feed("abcde".toByteArray()) }
                .message.assert().contains("4-byte")

            // Publisher.bytes: exact boundary allowed, +1 cancels publisher and throws, non-positive refused.
            assertThrows<IllegalArgumentException> {
                runBlocking { SubmissionPublisher<List<ByteBuffer>>().bytes(0) }
            }
            withAsyncPublisher(
                listOf(ByteBuffer.wrap("ab".toByteArray()), ByteBuffer.wrap("cd".toByteArray())),
            ) { exact ->
                exact.bytes(maxBytes = 4).decodeToString().assert().isEqualTo("abcd")
            }

            val cancelled = AtomicBoolean(false)
            val huge = Publisher<List<ByteBuffer>> { subscriber ->
                subscriber.onSubscribe(
                    object : Subscription {
                        override fun request(n: Long) {
                            subscriber.onNext(listOf(ByteBuffer.wrap("12345".toByteArray())))
                        }

                        override fun cancel() {
                            cancelled.set(true)
                        }
                    },
                )
            }
            assertThrows<ResponseTooLargeException> { runBlocking { huge.bytes(maxBytes = 4) } }
                .message.assert().contains("4-byte")
            cancelled.get().assert().isTrue()

            // serverSentEvents: multi-line data exact boundary allowed, +1 rejected, non-positive refused.
            assertThrows<IllegalArgumentException> {
                runBlocking { listOf("data: x", "").asFlow().serverSentEvents(maxEventChars = 0).toList() }
            }
            listOf("data: ab", "data: cd", "").asFlow().serverSentEvents(maxEventChars = 5).toList()
                .single().data.assert().isEqualTo("ab\ncd")
            val overflowLines = listOf("data: ab", "data: cde", "")
            assertThrows<ResponseTooLargeException> {
                runBlocking { overflowLines.asFlow().serverSentEvents(maxEventChars = 5).toList() }
            }.message.assert().contains("5-character")
        }

    @Test
    fun `reportedMediaTypeOf should not split a UTF-16 surrogate pair across MAX_MEDIA_TYPE (#9313)`() {
        val header = "m".repeat(63) + "\uD83D\uDE00tail"
        val headers = HttpHeaders.of(mapOf("Content-Type" to listOf(header))) { _, _ -> true }
        val reported = reportedMediaTypeOf(headers)!!
        reported.assert().isEqualTo("m".repeat(63))
        runCatching { reported.encodeToByteArray(throwOnInvalidSequence = true) }.isSuccess.assert().isTrue()
    }
}
