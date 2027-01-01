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

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.spi.truncateUtf16
import java.io.ByteArrayOutputStream
import java.net.http.HttpHeaders
import java.net.http.HttpTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.Flow.Publisher
import java.util.concurrent.Flow.Subscriber
import java.util.concurrent.Flow.Subscription
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * One server-sent event (the HTML Standard's `text/event-stream`): its [event] type (`message` when the stream names
 * none), its [data], the lines of its `data` fields joined by `\n`, and its [id], the one its own `id` field gives it:
 * null when it has none, or an empty one, never the id of an event before it.
 */
internal class ServerSentEvent(val event: String, val data: String, val id: String?) {
    // Its type and id alone: the data holds a result's or an event's values.
    override fun toString(): String = "ServerSentEvent(event=$event, id=$id)"
}

/**
 * A peer's response body, event-stream line, or single server-sent event exceeded the client's configured bound
 * (#7792). Not an [java.io.IOException], so callers never retry it as a lost connection.
 */
internal class ResponseTooLargeException(override val message: String) : RuntimeException(message)

/**
 * The events of a `text/event-stream` read from [lines], as a browser's `EventSource` dispatches them, but for the
 * `id`, which is each event's own: one byte order mark at the start of the stream is dropped, as its UTF-8 decoding
 * drops it; an event ends at a blank line; a line `field: value` (one space after the colon dropped) sets `event`,
 * `data` (appended, up to [maxEventChars] characters) or `id` (one holding NUL is ignored), any other field and a line
 * that starts with a colon (a comment) are ignored; an event without data is not dispatched, and neither is one the
 * stream ends in the middle of.
 *
 * A browser keeps the last `id` for the events after it. Here that would give a row sent without a position the
 * position of the row before it, and hide that it has none.
 */
internal fun Flow<String>.serverSentEvents(maxEventChars: Int = DEFAULT_MAX_EVENT_CHARS): Flow<ServerSentEvent> = flow {
    require(maxEventChars > 0) { "An event's maximum size is positive." }
    var event: String? = null
    val data = StringBuilder()
    var hasData = false
    var id: String? = null
    var first = true
    collect { read ->
        val line = if (first) read.removePrefix(BYTE_ORDER_MARK) else read
        first = false
        if (line.isEmpty()) {
            if (hasData) emit(ServerSentEvent(event ?: "message", data.toString(), id))
            event = null
            data.setLength(0)
            hasData = false
            id = null
            return@collect
        }
        if (line.startsWith(':')) return@collect
        val colon = line.indexOf(':')
        val field = if (colon < 0) line else line.substring(0, colon)
        val value = if (colon < 0) "" else line.substring(colon + 1).removePrefix(" ")
        when (field) {
            "event" -> event = value
            "data" -> {
                appendData(data, hasData, value, maxEventChars)
                hasData = true
            }
            "id" -> if ('\u0000' !in value) id = value.ifEmpty { null }
        }
    }
}

private fun appendData(data: StringBuilder, hasData: Boolean, value: String, maxEventChars: Int) {
    val added = value.length + if (hasData) 1 else 0
    if (data.length.toLong() + added > maxEventChars) {
        throw ResponseTooLargeException("An event of the stream exceeded the $maxEventChars-character limit.")
    }
    if (hasData) data.append('\n')
    data.append(value)
}

private const val BYTE_ORDER_MARK = "\uFEFF"
private const val MAX_MEDIA_TYPE = 64
private const val ASCII_SPACE = 0x20
private const val DEL = 0x7F
private const val C1_END = 0x9F

/** Default maximum size of a single buffered response body or assembled server-sent event: 16 MiB. */
internal const val DEFAULT_MAX_RESPONSE_BYTES: Int = 16 * 1024 * 1024

/** Default maximum length of one UTF-8 line in a server-sent event stream (#7792): 1 MiB. */
internal const val DEFAULT_MAX_EVENT_LINE_BYTES: Int = 1024 * 1024

/** Default idle read timeout between chunks of an unbounded server-sent event stream (#7997): 60 seconds. */
internal val DEFAULT_STREAM_IDLE_TIMEOUT: Duration = 60.seconds

private const val DEFAULT_MAX_EVENT_CHARS: Int = DEFAULT_MAX_RESPONSE_BYTES

/**
 * Whether [headers] say the response is a server-sent event stream: a single `Content-Type` header whose media type
 * (before any `;` parameter, RFC 9110 OWS trimmed) is `text/event-stream`, case ignored (RFC 9110 §8.3.1). Multiple
 * or comma-folded `Content-Type` values are ambiguous and never match.
 */
internal fun isEventStream(headers: HttpHeaders): Boolean =
    mediaTypeOf(headers).equals(HttpTransport.EVENT_STREAM, ignoreCase = true)

/**
 * The `Content-Type` media type of [headers], before any `;` parameter with OWS (`' '`, `'\t'`) trimmed; null when
 * absent, blank, or carrying multiple/comma-folded values.
 */
private fun mediaTypeOf(headers: HttpHeaders): String? {
    val values = headers.allValues(HttpTransport.CONTENT_TYPE)
    if (values.size != 1) return null
    val raw = values[0]
    if (hasUnquotedComma(raw)) return null
    return raw.substringBefore(';').trimOws().takeIf { it.isNotEmpty() }
}

/** The media type of [headers] safe for a problem detail: capped first, then control chars replaced. */
internal fun reportedMediaTypeOf(headers: HttpHeaders): String? {
    val values = headers.allValues(HttpTransport.CONTENT_TYPE)
    if (values.isEmpty()) return null
    val raw = if (values.size == 1 && !hasUnquotedComma(values[0])) {
        values[0].substringBefore(';').trimOws()
    } else {
        values.joinToString(", ").trimOws()
    }
    if (raw.isEmpty()) return null
    return raw.truncateUtf16(MAX_MEDIA_TYPE)
        .map { if (it.code < ASCII_SPACE || it.code in DEL..C1_END) '?' else it }
        .joinToString("")
}

/** Whether [value] contains `,` outside a quoted-string parameter (a folded multi-value header). */
private fun hasUnquotedComma(value: String): Boolean {
    var quoted = false
    var escaped = false
    for (ch in value) {
        when {
            escaped -> escaped = false
            quoted && ch == '\\' -> escaped = true
            ch == '"' -> quoted = !quoted
            !quoted && ch == ',' -> return true
        }
    }
    return false
}

/** Trims RFC 9110 optional whitespace (SP and HTAB) alone, leaving C0 controls intact. */
private fun String.trimOws(): String = trim { it == ' ' || it == '\t' }

/** Cancels the body publisher immediately without buffering bytes, releasing the HTTP connection. */
internal fun Publisher<List<ByteBuffer>>.discard() {
    subscribe(
        object : Subscriber<List<ByteBuffer>> {
            override fun onSubscribe(subscription: Subscription) = subscription.cancel()
            override fun onNext(item: List<ByteBuffer>) = Unit
            override fun onError(throwable: Throwable) = Unit
            override fun onComplete() = Unit
        },
    )
}

/**
 * The whole body this publishes, up to [maxBytes] bytes; cancels the subscription and throws
 * [ResponseTooLargeException] as soon as more bytes arrive (#7792).
 */
internal suspend fun Publisher<List<ByteBuffer>>.bytes(maxBytes: Int = DEFAULT_MAX_RESPONSE_BYTES): ByteArray {
    require(maxBytes > 0) { "A response's maximum size is positive." }
    val subscriber = ChunkSubscriber()
    subscribe(subscriber)
    val out = ByteArrayOutputStream()
    try {
        for (chunk in subscriber.chunks) {
            if (out.size().toLong() + chunk.size > maxBytes) {
                throw ResponseTooLargeException("The peer's answer exceeded the $maxBytes-byte limit.")
            }
            out.write(chunk)
            subscriber.next()
        }
        return out.toByteArray()
    } finally {
        subscriber.cancel()
    }
}

/**
 * The lines of a response body the JDK client publishes ([java.net.http.HttpResponse.BodyHandlers.ofPublisher]),
 * decoded as UTF-8 and split at `\n`, `\r\n` or `\r`, read without blocking a thread: each chunk is asked for once
 * the one before it is read, so the peer's stream waits for the collector. Each line is bounded by [maxLineBytes]
 * UTF-8 bytes (#7792); when [idleTimeout] is set, waiting longer than that for the next chunk (including keep-alive
 * comments) throws [HttpTimeoutException] and cancels the body (#7997). A last line without a line break is emitted
 * too; cancelling the collection cancels the body.
 */
internal fun Publisher<List<ByteBuffer>>.lines(
    maxLineBytes: Int = DEFAULT_MAX_EVENT_LINE_BYTES,
    idleTimeout: Duration? = null,
): Flow<String> = flow {
    val subscriber = ChunkSubscriber()
    subscribe(subscriber)
    val decoder = LineDecoder(maxLineBytes)
    try {
        while (true) {
            val received = if (idleTimeout == null) {
                subscriber.chunks.receiveCatching()
            } else {
                withTimeoutOrNull(idleTimeout) { subscriber.chunks.receiveCatching() }
                    ?: throw HttpTimeoutException("The event stream went silent for $idleTimeout.")
            }
            if (received.isClosed) {
                received.exceptionOrNull()?.let { throw it }
                break
            }
            decoder.feed(received.getOrThrow()).forEach { emit(it) }
            subscriber.next()
        }
        decoder.rest()?.let { emit(it) }
    } finally {
        subscriber.cancel()
    }
}

/** Hands the chunks of a body to a channel, one asked for at a time. */
private class ChunkSubscriber : Subscriber<List<ByteBuffer>> {
    val chunks = Channel<ByteArray>(Channel.UNLIMITED)

    @Volatile
    private var subscription: Subscription? = null
    private val cancelled = AtomicBoolean(false)

    override fun onSubscribe(subscription: Subscription) {
        this.subscription = subscription
        if (cancelled.get()) {
            subscription.cancel()
        } else {
            subscription.request(1)
        }
    }

    override fun onNext(item: List<ByteBuffer>) {
        val bytes = ByteArray(item.sumOf { it.remaining() })
        var at = 0
        item.forEach { buffer ->
            val length = buffer.remaining()
            buffer.get(bytes, at, length)
            at += length
        }
        chunks.trySend(bytes)
    }

    override fun onError(throwable: Throwable) {
        chunks.close(throwable)
    }

    override fun onComplete() {
        chunks.close()
    }

    fun next() {
        subscription?.request(1)
    }

    fun cancel() {
        cancelled.set(true)
        subscription?.cancel()
        chunks.close()
    }
}

/** Splits UTF-8 bytes into lines across chunks: a line ends at `\n`, `\r\n` or `\r` and is at most [maxLineBytes]. */
internal class LineDecoder(private val maxLineBytes: Int = DEFAULT_MAX_EVENT_LINE_BYTES) {
    init {
        require(maxLineBytes > 0) { "A line's maximum size is positive." }
    }

    private val line = ByteArrayOutputStream()
    private var afterCarriageReturn = false

    /** The lines [chunk] completes. */
    fun feed(chunk: ByteArray): List<String> {
        val lines = ArrayList<String>()
        chunk.forEach { byte ->
            val skip = afterCarriageReturn && byte == LF
            afterCarriageReturn = false
            when {
                skip -> Unit
                byte == LF -> lines += take()
                byte == CR -> {
                    lines += take()
                    afterCarriageReturn = true
                }
                else -> {
                    if (line.size() >= maxLineBytes) {
                        throw ResponseTooLargeException(
                            "A line of the event stream exceeded the $maxLineBytes-byte limit.",
                        )
                    }
                    line.write(byte.toInt())
                }
            }
        }
        return lines
    }

    /** The last line, when the body ends without a line break after it. */
    fun rest(): String? = if (line.size() > 0) take() else null

    private fun take(): String = line.toString(Charsets.UTF_8).also { line.reset() }

    private companion object {
        const val LF: Byte = '\n'.code.toByte()
        const val CR: Byte = '\r'.code.toByte()
    }
}
