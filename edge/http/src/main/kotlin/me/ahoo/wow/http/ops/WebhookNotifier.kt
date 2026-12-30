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

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.http.HttpJson
import me.ahoo.wow.http.internal.BoundedHttpExchange
import me.ahoo.wow.runtime.node.ParkedView
import me.ahoo.wow.runtime.subscription.ParkedNotice
import me.ahoo.wow.runtime.subscription.ParkedNotifier
import me.ahoo.wow.spi.truncateUtf16
import tools.jackson.core.JacksonException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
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
 * [headers] are added to each request (a token, say). Without a [client] of the caller's own, the notifier dials the
 * webhook itself and never the JVM's system proxy; one behind a proxy takes a [client] that names it.
 *
 * It posts 4 notices at once, and 128 more wait for their turn, each at most [timeout] (#10656). A notice beyond them,
 * or whose turn does not come in time, is dropped with a warning in the log, one for a burst; its entry stays in the
 * ledger, where the operator's routes list it.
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

    /** The turns of the posts, whose drops are logged by the webhook's scheme, host and port alone ([targetOf]). */
    private val turns = PostTurns(patience = timeout) { dropped ->
        logger.warn {
            "Dropped $dropped ${if (dropped == 1L) "notice" else "notices"} of parked aggregates for the webhook " +
                "${targetOf(uri)}: it posts ${PostTurns.POSTING} at once, and ${PostTurns.WAITING} more wait at most " +
                "$timeout. The ledger still lists each entry."
        }
    }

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
        httpClient = client ?: HttpClient.newBuilder()
            .connectTimeout(timeout.toJavaDuration())
            .proxy(HttpClient.Builder.NO_PROXY)
            .build()
    }

    override suspend fun notify(notice: ParkedNotice) {
        // First, so that a notice nobody asked for takes no turn of one that is posted.
        if (notice.kind !in kinds) {
            return
        }
        turns.run {
            val request = HttpRequest.newBuilder(uri)
                .timeout(timeout.toJavaDuration())
                .header("Content-Type", "application/json")
                .apply { headers.forEach { (name, value) -> setHeader(name, value) } }
                .POST(HttpRequest.BodyPublishers.ofByteArray(HttpJson.write(bodyOf(notice))))
                .build()
            val response = post(request)
            check(response.statusCode() in SUCCESS) {
                "The webhook answered ${response.statusCode()} with a body of ${response.body().length} characters."
            }
            if (format == Format.WECOM) {
                val code = try {
                    HttpJson.peerMapper.readTree(response.body())[ERRCODE]?.asInt()
                } catch (_: JacksonException) {
                    null
                }
                check(code == null || code == 0) {
                    "The WeCom robot refused the message with errcode $code."
                }
            }
        }
    }

    /**
     * Posts [request] and reads its bounded response body within [timeout] via [BoundedHttpExchange.sendString].
     */
    @OptIn(InternalWowApi::class)
    private suspend fun post(request: HttpRequest): HttpResponse<String> = BoundedHttpExchange.sendString(
        client = httpClient,
        request = request,
        timeout = timeout,
        maxBytes = MAX_RESPONSE_BYTES,
    ) {
        "The webhook ${targetOf(uri)} did not answer within $timeout."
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
        private val logger = KotlinLogging.logger(WebhookNotifier::class.java.name)
        private val SUCCESS = 200..299
        private const val ERRCODE = "errcode"
        private const val MAX_REASON = 1_000
        private const val MAX_RESPONSE_BYTES = 64 * 1024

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
