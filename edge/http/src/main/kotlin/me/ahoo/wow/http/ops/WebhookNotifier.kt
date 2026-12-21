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

package me.ahoo.wow.http.ops

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.http.HttpJson
import me.ahoo.wow.runtime.node.ParkedView
import me.ahoo.wow.runtime.subscription.ParkedNotice
import me.ahoo.wow.runtime.subscription.ParkedNotifier
import me.ahoo.wow.spi.truncateUtf16
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.ByteBuffer
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.Flow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/**
 * Posts each [ParkedNotice] of [kinds] to the webhook at [uri], as JSON, through the JDK's HTTP
 * [client] within [timeout]: a response other than 2xx fails the notification, which the runtime logs.
 *
 * - [Format.GENERIC]: `{"event", "service", "group", "incarnation", "at", "entry", "text"}`, the group the subscription
 *   runs in by its parts as the operator's routes write it ([putGroup]: its service, its name, and the incarnation of
 *   the topic it reads, left out when none), `at` in epoch milliseconds as every time in `entry` is, `entry` as the
 *   operator's routes write it ([parkedRoutes]) and `text` a Markdown summary.
 * - [Format.WECOM]: a WeCom (企业微信) group robot's Markdown message, `{"msgtype": "markdown", "markdown": {"content"}}`,
 *   as 9.x's compensation webhook sent it; a robot that answers an `errcode` other than 0 fails the notification.
 *
 * [headers] are added to each request (a token, say).
 */
@ExperimentalWowApi
class WebhookNotifier(
    private val uri: URI,
    private val format: Format = Format.GENERIC,
    private val kinds: Set<ParkedNotice.Kind> = ParkedNotice.Kind.entries.toSet(),
    private val headers: Map<String, String> = emptyMap(),
    private val timeout: Duration = DEFAULT_TIMEOUT,
    client: HttpClient? = null,
) : ParkedNotifier, AutoCloseable {
    private val ownsClient: Boolean = client == null
    private val httpClient: HttpClient

    init {
        require((uri.scheme == "http" || uri.scheme == "https") && uri.host != null) {
            "A webhook is an http or https URL; it is not shown, as a URL may hold a credential."
        }
        require(timeout.isPositive()) { "A webhook's timeout is positive." }
        if (headers.isNotEmpty()) {
            HttpRequest.newBuilder(uri)
                .apply { headers.forEach { (name, value) -> setHeader(name, value) } }
                .build()
        }
        httpClient = client ?: HttpClient.newBuilder().connectTimeout(timeout.toJavaDuration()).build()
    }

    override suspend fun notify(notice: ParkedNotice) {
        if (notice.kind !in kinds) {
            return
        }
        val request = HttpRequest.newBuilder(uri)
            .timeout(timeout.toJavaDuration())
            .header("Content-Type", "application/json")
            .apply { headers.forEach { (name, value) -> setHeader(name, value) } }
            .POST(HttpRequest.BodyPublishers.ofByteArray(HttpJson.write(bodyOf(notice))))
            .build()
        val response = post(request)
        check(response.statusCode() in SUCCESS) {
            "The webhook answered ${response.statusCode()}: ${response.body().truncateUtf16(MAX_ANSWER)}"
        }
        if (format == Format.WECOM) {
            val code = runCatching { HttpJson.mapper.readTree(response.body())[ERRCODE]?.asInt() }.getOrNull()
            check(
                code == null || code == 0
            ) { "The WeCom robot refused the message: ${response.body().truncateUtf16(MAX_ANSWER)}" }
        }
    }

    /**
     * Posts [request] and reads its bounded response body within [timeout]: the JDK's request timeout ends once the
     * response's headers arrive (#9203), so the coroutine bound caps the body read as well and cancels any abandoned
     * exchange and body subscription on timeout or cancellation.
     */
    private suspend fun post(request: HttpRequest): HttpResponse<String> {
        val aborted = AtomicBoolean(false)
        val subscriber = AtomicReference<BoundedStringSubscriber?>()
        val exchange = httpClient.sendAsync(request) {
            val next = BoundedStringSubscriber(MAX_RESPONSE_BYTES)
            subscriber.getAndSet(next)?.cancel()
            if (aborted.get()) {
                next.cancel()
            }
            next
        }
        var completed = false
        try {
            val outcome = withTimeoutOrNull(timeout) { outcomeOf { exchange.await() } }
                ?: throw HttpTimeoutException("The webhook ${targetOf(uri)} did not answer within $timeout.")
            return outcome.getOrThrow().also { completed = true }
        } finally {
            if (!completed) {
                aborted.set(true)
                subscriber.get()?.cancel()
                exchange.cancel(true)
            }
        }
    }

    override fun close() {
        if (ownsClient) {
            httpClient.shutdownNow()
            httpClient.close()
        }
    }

    /** What is posted for [notice]. */
    fun bodyOf(notice: ParkedNotice): Map<String, Any?> = when (format) {
        Format.GENERIC -> linkedMapOf<String, Any?>("event" to WireNames.of(notice.kind)).apply {
            putGroup(notice.group)
            put("at", notice.at)
            put("entry", viewOf(ParkedView(notice.entry, notice.spec, notice.group)))
            put("text", textOf(notice))
        }

        Format.WECOM -> mapOf("msgtype" to "markdown", "markdown" to mapOf("content" to textOf(notice)))
    }

    /**
     * A Markdown summary of [notice]. What a client can reach, the aggregate's ref and the parked reason (which may
     * quote a rejection's message as it is), is written as text ([markdownText]): it writes no line, link or markup of
     * its own into the alert.
     */
    fun textOf(notice: ParkedNotice): String {
        val title = when (notice.kind) {
            ParkedNotice.Kind.PARKED -> "parked"
            ParkedNotice.Kind.EXHAUSTED -> "spent its retries"
        }
        val next = notice.nextRetryAt?.let { "next retry at ${Instant.ofEpochMilli(it)}" } ?: "no automatic retry left"
        return buildString {
            append("**${notice.context}.${notice.subscription} $title: ${markdownText(notice.ref.toString())}**\n")
            val group = notice.group
            group.group.service.takeIf { it.isNotEmpty() }?.let { append("> service: $it\n") }
            append("> group: ${group.group.name}\n")
            group.incarnation.takeIf { it.isNotEmpty() }?.let { append("> incarnation: $it\n") }
            append("> from version: ${notice.fromVersion}")
            notice.entry.fromPosition?.let { append(", position $it") }
            append('\n')
            append("> reason: ${markdownText(notice.reason.truncateUtf16(MAX_REASON))}\n")
            append("> retries: ${notice.retries} of ${notice.maxRetries}, $next\n")
            append("> at: ${Instant.ofEpochMilli(notice.at)}")
        }
    }

    override fun toString(): String = "WebhookNotifier($format, ${targetOf(uri)})"

    /**
     * The shape of the message posted.
     *
     * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
     */
    enum class Format {
        /** Wow's own JSON. */
        GENERIC,

        /** A WeCom group robot's Markdown message. */
        WECOM,
    }

    companion object {
        val DEFAULT_TIMEOUT: Duration = 5.seconds
        private val SUCCESS = 200..299
        private const val ERRCODE = "errcode"
        private const val MAX_ANSWER = 200
        private const val MAX_REASON = 1_000
        private const val MAX_RESPONSE_BYTES = 64 * 1024

        @Suppress("TooGenericExceptionCaught") // Every failure is rethrown, as itself, once out of the timeout scope.
        private inline fun <T> outcomeOf(block: () -> T): Result<T> = try {
            Result.success(block())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }

        /** Reads at most [maxBytes] UTF-8 bytes of a webhook response, cancelling the rest once the cap is reached. */
        private class BoundedStringSubscriber(private val maxBytes: Int) : HttpResponse.BodySubscriber<String> {
            private val result = CompletableFuture<String>()
            private val out = ByteArrayOutputStream()

            @Volatile
            private var subscription: Flow.Subscription? = null
            private val cancelled = AtomicBoolean(false)

            override fun getBody(): CompletionStage<String> = result

            override fun onSubscribe(subscription: Flow.Subscription) {
                this.subscription = subscription
                if (cancelled.get()) {
                    subscription.cancel()
                } else {
                    subscription.request(1)
                }
            }

            override fun onNext(items: List<ByteBuffer>) {
                if (cancelled.get()) {
                    subscription?.cancel()
                    return
                }
                val iterator = items.iterator()
                while (iterator.hasNext() && out.size() < maxBytes) {
                    val buffer = iterator.next()
                    val chunk = ByteArray(minOf(buffer.remaining(), maxBytes - out.size()))
                    buffer.get(chunk)
                    out.write(chunk)
                }
                if (out.size() >= maxBytes) {
                    result.complete(out.toString(Charsets.UTF_8))
                    subscription?.cancel()
                } else {
                    subscription?.request(1)
                }
            }

            override fun onError(throwable: Throwable) {
                result.completeExceptionally(throwable)
            }

            override fun onComplete() {
                result.complete(out.toString(Charsets.UTF_8))
            }

            fun cancel() {
                if (cancelled.compareAndSet(false, true)) {
                    subscription?.cancel()
                    result.cancel(true)
                }
            }
        }

        /** What CommonMark reads as markup within a line: escapes, code, emphasis, links, autolinks and HTML. */
        private const val INLINE_MARKUP = "\\`*_~[]<"

        /**
         * [value] as Markdown text on one line: each control character and line separator a space, so it starts no line
         * of its own, and each character of [INLINE_MARKUP] escaped with a backslash, so it opens no code, emphasis,
         * link or HTML of its own. A `<` is also followed by a zero-width space, so it opens no tag of a renderer that
         * reads no backslash escape either: WeCom's, whose mentions (`<@userid>`, `<@all>`) and `<font color="…">`
         * start with `<` and would otherwise reach the group as markup.
         */
        internal fun markdownText(value: String): String = buildString(value.length) {
            value.forEach { char ->
                when {
                    char.isISOControl() || char == LINE_SEPARATOR || char == PARAGRAPH_SEPARATOR -> append(' ')
                    char == '<' -> append('\\').append(char).append(ZERO_WIDTH_SPACE)
                    char in INLINE_MARKUP -> append('\\').append(char)
                    else -> append(char)
                }
            }
        }

        /** Scheme, host and explicit port of [uri] alone, leaving out user info, path, query and fragment (#8058). */
        private fun targetOf(uri: URI): String =
            if (uri.port == -1) "${uri.scheme}://${uri.host}" else "${uri.scheme}://${uri.host}:${uri.port}"

        private const val LINE_SEPARATOR = '\u2028'
        private const val PARAGRAPH_SEPARATOR = '\u2029'
        private const val ZERO_WIDTH_SPACE = '\u200B'
    }
}
