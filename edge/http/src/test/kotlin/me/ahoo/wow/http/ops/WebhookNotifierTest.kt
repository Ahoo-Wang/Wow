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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.http.json
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.runtime.node.ParkedView
import me.ahoo.wow.runtime.subscription.ParkedNotice
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.transport.EnvelopeCodec
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.Authenticator
import java.net.CookieHandler
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.ByteBuffer
import java.util.Optional
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** The webhook of parked entries, against a stub server on the loopback interface. */
class WebhookNotifierTest {
    private val received = CopyOnWriteArrayList<Pair<Map<String, String>, String>>()
    private val status = AtomicInteger(200)
    private val answer = AtomicReference("""{"errcode":0,"errmsg":"ok"}""")
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/hook") { exchange ->
            val headers = exchange.requestHeaders.mapValues { it.value.joinToString() }
            received += headers to exchange.requestBody.readAllBytes().decodeToString()
            val bytes = answer.get().toByteArray()
            exchange.sendResponseHeaders(status.get(), bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }
    private val uri = URI.create("http://127.0.0.1:${server.address.port}/hook")

    private val spec = ParkedRetrySpec(maxRetries = 10, initialBackoff = 3.minutes, claimTtl = 2.minutes)
    private val entry = ParkedAggregate(
        SubscriptionId("shop", "CartSaga.onOrderCreated"),
        AggregateType("shop", "cart").ref("t", "c-1"),
        0,
        2,
        "java.lang.IllegalStateException: down",
        FAILED_AT,
        fromPosition = 42,
    )
    private val group = CheckpointGroup.of(LeaseGroup.of("shop-service", "topic:wow.sales.order"), "inc-1")
    private val parked = ParkedNotice(ParkedNotice.Kind.PARKED, group, entry, spec, FAILED_AT)

    data class Card(val holder: String, val digits: Int)

    private fun failureOf(block: () -> Unit): Throwable = runCatching(block).exceptionOrNull()!!

    @AfterEach
    fun stop() {
        server.stop(0)
    }

    @Test
    fun `a notice is posted as Wow's JSON with its entry and a summary`(): Unit = runBlocking {
        WebhookNotifier(uri, headers = mapOf("X-Token" to "secret")).notify(parked)
        val (headers, body) = received.single()
        headers.getValue("Content-type").assert().isEqualTo("application/json")
        headers.getValue("X-token").assert().isEqualTo("secret")
        val posted = json.readTree(body)
        posted["event"].asString().assert().isEqualTo("parked")
        // The group the subscription runs in, by its parts: its service, its name and the topic's incarnation.
        posted["service"].asString().assert().isEqualTo("shop-service")
        posted["group"].asString().assert().isEqualTo("topic:wow.sales.order")
        posted["incarnation"].asString().assert().isEqualTo("inc-1")
        posted["entry"]["service"].asString().assert().isEqualTo("shop-service")
        posted["entry"]["group"].asString().assert().isEqualTo("topic:wow.sales.order")
        posted["entry"]["incarnation"].asString().assert().isEqualTo("inc-1")
        // Epoch milliseconds, as every time in the entry is; the summary writes it for people.
        posted["at"].isIntegralNumber.assert().isTrue()
        posted["at"].asLong().assert().isEqualTo(FAILED_AT)
        posted["entry"]["subscription"].asString().assert().isEqualTo("shop.CartSaga.onOrderCreated")
        posted["entry"]["aggregate"]["id"].asString().assert().isEqualTo("c-1")
        posted["entry"]["fromPosition"].asLong().assert().isEqualTo(42L)
        posted["entry"]["nextRetryAt"].asLong().assert().isEqualTo(FAILED_AT + 3.minutes.inWholeMilliseconds)
        val text = posted["text"].asString()
        text.assert().contains("**shop.CartSaga.onOrderCreated parked: shop.cart/t/c-1**")
        text.assert().contains("> service: shop-service\n> group: topic:wow.sales.order\n> incarnation: inc-1\n")
        text.assert().contains("> from version: 2, position 42")
        text.assert().contains("> reason: java.lang.IllegalStateException: down")
        text.assert().contains("> retries: 0 of 10, next retry at 2023-11-14T22:16:20Z")
        text.assert().endsWith("> at: 2023-11-14T22:13:20Z")
    }

    @Test
    fun `restricted or malformed headers should be refused when constructing WebhookNotifier (#9898)`() {
        for (bad in listOf(
            mapOf("Host" to "evil.example"),
            mapOf("Content-Length" to "10"),
            mapOf("Connection" to "keep-alive"),
            mapOf("X-Token" to "ok\r\nX-Injected: bad"),
            mapOf("Bad Header" to "value"),
        )) {
            failureOf { WebhookNotifier(uri, headers = bad) }.assert()
                .isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    @Test
    fun `a failure on a value should leave the service without the value, by either format and the ops routes`(): Unit =
        runBlocking {
            // #6588: the probe's cases, a card number or an address where a number goes, with the reasons they park with.
            val failures = listOf(
                failureOf { WowJson.mapper.treeToValue(WowJson.mapper.readTree(CARD), Card::class.java) },
                failureOf {
                    val version = ENVELOPE.replaceFirst("\"version\":1", "\"version\":\"$NUMBER\"")
                    EnvelopeCodec.stateEventOf(version.toByteArray())
                },
                failureOf {
                    val commitTime = ENVELOPE.replace("\"commitTime\":1000", "\"commitTime\":\"$ADDRESS\"")
                    EnvelopeCodec.stateEventOf(commitTime.toByteArray())
                },
            )
            failures.forEach { failure ->
                val reasoned = entry.copyWith(reason = FailureReasons.DEFAULT.reasonOf(failure))
                WebhookNotifier(uri).notify(parked.copyWith(entry = reasoned))
                WebhookNotifier(uri, WebhookNotifier.Format.WECOM).notify(parked.copyWith(entry = reasoned))
                json.writeValueAsString(viewOf(ParkedView(reasoned, spec, group))).assert()
                    .doesNotContain(NUMBER, ADDRESS)
            }
            received.map { it.second }.assert().hasSize(6).allSatisfy { body ->
                body.assert().contains("MismatchedInputException: cannot read").doesNotContain(NUMBER, ADDRESS)
            }
        }

    @Test
    fun `a notice is posted as a WeCom robot's Markdown message`(): Unit = runBlocking {
        val exhausted = parked.copyWith(kind = ParkedNotice.Kind.EXHAUSTED, entry = entry.copyWith(retries = 10))
        WebhookNotifier(uri, WebhookNotifier.Format.WECOM).notify(exhausted)
        val posted = json.readTree(received.single().second)
        posted["msgtype"].asString().assert().isEqualTo("markdown")
        val content = posted["markdown"]["content"].asString()
        content.assert().contains("spent its retries")
        content.assert().contains("> retries: 10 of 10, no automatic retry left")
        // The group it ran in, by its parts: the service is the group's, not a setting of the hook's.
        content.assert().contains("> service: shop-service\n> group: topic:wow.sales.order\n> incarnation: inc-1\n")
    }

    @Test
    fun `a refusal fails the notification`(): Unit = runBlocking {
        status.set(500)
        answer.set("down")
        assertThrownBy<IllegalStateException> { runBlocking { WebhookNotifier(uri).notify(parked) } }
        status.set(200)
        answer.set("""{"errcode":93000,"errmsg":"invalid webhook url"}""")
        assertThrownBy<IllegalStateException> {
            runBlocking { WebhookNotifier(uri, WebhookNotifier.Format.WECOM).notify(parked) }
        }
        // A duplicate property in a WeCom refusal still fails the notification (lenient peer reader, not strict request reader).
        answer.set("""{"errcode":93000,"errmsg":"a","errmsg":"b"}""")
        assertThrownBy<IllegalStateException> {
            runBlocking { WebhookNotifier(uri, WebhookNotifier.Format.WECOM).notify(parked) }
        }
        // A generic hook's answer is not read; nor is a robot's that is not JSON, lacks errcode, or holds an overflowing float (#11207).
        WebhookNotifier(uri).notify(parked)
        answer.set("ok")
        WebhookNotifier(uri, WebhookNotifier.Format.WECOM).notify(parked)
        answer.set("{}")
        WebhookNotifier(uri, WebhookNotifier.Format.WECOM).notify(parked)
        answer.set("1e2147483648")
        WebhookNotifier(uri, WebhookNotifier.Format.WECOM).notify(parked)
        received.size.assert().isEqualTo(7)
    }

    @Test
    fun `only the kinds asked for are posted`(): Unit = runBlocking {
        val notifier = WebhookNotifier(uri, kinds = setOf(ParkedNotice.Kind.EXHAUSTED), timeout = 2.seconds)
        notifier.notify(parked)
        received.assert().isEmpty()
        notifier.notify(parked.copyWith(kind = ParkedNotice.Kind.EXHAUSTED))
        received.size.assert().isEqualTo(1)
        notifier.toString().assert().isEqualTo("WebhookNotifier(GENERIC, http://127.0.0.1:${uri.port})")
    }

    @Test
    fun `toString should print only scheme and host, never path, query, fragment or user info`() {
        val secret = "s3cret"
        listOf(
            URI.create("https://hooks.slack.com/services/T000/B000/$secret") to
                "WebhookNotifier(GENERIC, https://hooks.slack.com)",
            URI.create("https://user:$secret@qyapi.weixin.qq.com/cgi-bin/webhook/send?key=$secret#frag") to
                "WebhookNotifier(WECOM, https://qyapi.weixin.qq.com)",
            URI.create("http://user:$secret@[::1]:8080/hook?token=$secret") to
                "WebhookNotifier(GENERIC, http://[::1]:8080)",
        ).forEach { (target, expected) ->
            val format = if ("WECOM" in expected) WebhookNotifier.Format.WECOM else WebhookNotifier.Format.GENERIC
            WebhookNotifier(target, format = format).toString().assert()
                .isEqualTo(expected)
                .doesNotContain(secret)
        }
    }

    @Test
    fun `a webhook is an http URL with a positive timeout`() {
        val secret = "s3cret"
        assertThrownBy<IllegalArgumentException> { WebhookNotifier(URI.create("ftp://127.0.0.1/hook")) }
        assertThrownBy<IllegalArgumentException> { WebhookNotifier(URI.create("http:///hook")) }
        assertThrownBy<IllegalArgumentException> { WebhookNotifier(URI.create("http://:8080/hook")) }
        assertThrownBy<IllegalArgumentException> { WebhookNotifier(URI.create("http://user@/hook")) }
        assertThrownBy<IllegalArgumentException> {
            WebhookNotifier(URI.create("http://user:$secret@bad_host/services/$secret"))
        }.message().doesNotContain(secret)
        assertThrownBy<IllegalArgumentException> { WebhookNotifier(uri, timeout = 0.seconds) }
    }

    @Test
    fun `a webhook replaces Content-Type when configured, bounds large responses, and closes only an owned client`():
        Unit = runBlocking {
        val customContentType = "application/json; charset=utf-8"
        WebhookNotifier(uri, headers = mapOf("Content-Type" to customContentType)).use { notifier ->
            notifier.notify(parked)
        }
        received.single().first.getValue("Content-type").assert().isEqualTo(customContentType)

        // A huge response body is bounded and never buffers unboundedly.
        val huge = "x".repeat(256 * 1024)
        answer.set(huge)
        status.set(200)
        WebhookNotifier(uri).use { notifier -> notifier.notify(parked) }
        status.set(500)
        val failure = assertThrownBy<IllegalStateException> {
            runBlocking { WebhookNotifier(uri).use { it.notify(parked) } }
        }
        failure.message().isEqualTo("The webhook answered 500 with a body of ${64 * 1024} characters.")

        // Closing closes an owned client, while leaving a caller-provided client open.
        status.set(200)
        answer.set("ok")
        val owned = WebhookNotifier(uri)
        owned.close()
        assertThrownBy<Exception> { runBlocking { owned.notify(parked) } }

        val shared = java.net.http.HttpClient.newHttpClient()
        try {
            val borrowed = WebhookNotifier(uri, client = shared)
            borrowed.close()
            WebhookNotifier(uri, client = shared).notify(parked)
        } finally {
            shared.close()
        }

        // A server that drops the connection mid-body surfaces the stream error cleanly.
        server.createContext("/truncated") { exchange ->
            exchange.sendResponseHeaders(200, 1024)
            exchange.responseBody.close()
        }
        val truncated = URI.create("http://127.0.0.1:${server.address.port}/truncated")
        assertThrownBy<java.io.IOException> {
            runBlocking { WebhookNotifier(truncated).use { it.notify(parked) } }
        }
    }

    @Test
    fun `a webhook that answers nothing fails by the timeout and closes promptly`(): Unit = runBlocking {
        StallingWebhook(sendPartialBody = false).use { webhook ->
            val notifier = WebhookNotifier(webhook.uri, timeout = 200.milliseconds)
            val started = TimeSource.Monotonic.markNow()
            assertThrownBy<HttpTimeoutException> { runBlocking { notifier.notify(parked) } }
                .message().doesNotContain(WEBHOOK_SECRET)
            (started.elapsedNow() < 5.seconds).assert().isTrue()
            assertClosesPromptly { notifier.close() }
        }
    }

    @Test
    fun `a stalled response body fails by the timeout without leaking the exchange or blocking close`(): Unit =
        runBlocking {
            StallingWebhook(sendPartialBody = true).use { webhook ->
                val shared = HttpClient.newHttpClient()
                val notifier = WebhookNotifier(webhook.uri, timeout = 200.milliseconds, client = shared)
                val started = TimeSource.Monotonic.markNow()
                assertThrownBy<HttpTimeoutException> { runBlocking { notifier.notify(parked) } }
                    .message().doesNotContain(WEBHOOK_SECRET)
                (started.elapsedNow() < 5.seconds).assert().isTrue()
                // Plain HttpClient.close() proves notify() cancelled the abandoned body exchange itself.
                assertClosesPromptly { shared.close() }
            }
        }

    @Test
    fun `cancelling a stalled notification releases the exchange so close returns promptly`(): Unit = runBlocking {
        StallingWebhook(sendPartialBody = true).use { webhook ->
            val shared = HttpClient.newHttpClient()
            val notifier = WebhookNotifier(webhook.uri, timeout = 30.seconds, client = shared)
            val caller = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                notifier.notify(parked)
            }
            webhook.stalled.await(5, TimeUnit.SECONDS).assert().isTrue()
            caller.cancelAndJoin()
            caller.isCancelled.assert().isTrue()
            assertClosesPromptly { shared.close() }
        }
    }

    @Test
    fun `closing an owned notifier while a stalled response body is in flight returns promptly`(): Unit = runBlocking {
        StallingWebhook(sendPartialBody = true).use { webhook ->
            val notifier = WebhookNotifier(webhook.uri, timeout = 30.seconds)
            val caller = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                runCatching { notifier.notify(parked) }.exceptionOrNull()
            }
            webhook.stalled.await(5, TimeUnit.SECONDS).assert().isTrue()
            assertClosesPromptly { notifier.close() }
            val failure = caller.await()
            failure.assert().isNotNull()
            (failure is CancellationException).assert().isFalse()
        }
    }

    @Test
    fun `replacing a body subscriber cancels the previous one and ignores late chunks`(): Unit = runBlocking {
        val firstSub = RecordingSubscription()
        val secondSub = RecordingSubscription()
        val client = StubHttpClient { request, handler ->
            val first = handler.apply(OK_RESPONSE_INFO)
            first.onSubscribe(firstSub)
            // A second BodyHandler invocation (e.g. redirect or retry) cancels the superseded subscriber.
            val second = handler.apply(OK_RESPONSE_INFO)
            firstSub.cancels.get().assert().isEqualTo(1)
            // Late chunks delivered after cancellation are dropped and re-cancel the subscription.
            first.onNext(listOf(ByteBuffer.wrap("stale".toByteArray())))
            firstSub.cancels.get().assert().isEqualTo(2)
            first.body.toCompletableFuture().isCancelled.assert().isTrue()

            second.onSubscribe(secondSub)
            second.onNext(listOf(ByteBuffer.wrap("ok".toByteArray())))
            second.onComplete()
            CompletableFuture.completedFuture(stubResponse(request, 200, second.body.toCompletableFuture().join()))
        }
        WebhookNotifier(uri, client = client).notify(parked)
        secondSub.requests.get().assert().isEqualTo(2)
        secondSub.cancels.get().assert().isEqualTo(0)
    }

    @Test
    fun `a body handler invoked after timeout immediately cancels the late subscriber`(): Unit = runBlocking {
        val captured = AtomicReference<HttpResponse.BodyHandler<*>>()
        val pending = CompletableFuture<HttpResponse<Any>>()
        val client = StubHttpClient { _, handler ->
            captured.set(handler)
            pending
        }
        val notifier = WebhookNotifier(uri, timeout = 50.milliseconds, client = client)
        assertThrownBy<HttpTimeoutException> { runBlocking { notifier.notify(parked) } }
        pending.isCancelled.assert().isTrue()

        val handler = captured.get()!!
        // A late response arriving after abort is cancelled immediately; onNext before onSubscribe is ignored.
        val late = handler.apply(OK_RESPONSE_INFO)
        late.onNext(listOf(ByteBuffer.wrap("late".toByteArray())))
        val lateSub = RecordingSubscription()
        late.onSubscribe(lateSub)
        lateSub.cancels.get().assert().isEqualTo(1)
        lateSub.requests.get().assert().isEqualTo(0)
        late.body.toCompletableFuture().isCancelled.assert().isTrue()

        // Invoking the handler again after abort cancels the already-cancelled previous subscriber idempotently.
        val another = handler.apply(OK_RESPONSE_INFO)
        lateSub.cancels.get().assert().isEqualTo(1)
        another.body.toCompletableFuture().isCancelled.assert().isTrue()
    }

    @Test
    fun `webhook answer and reason truncation should not split UTF-16 surrogate pairs (#9313)`(): Unit = runBlocking {
        val longReason = "r".repeat(999) + "\uD83D\uDE00tail"
        val longEntry = ParkedAggregate(
            entry.subscription,
            entry.ref,
            entry.partition,
            entry.fromVersion,
            longReason,
            entry.failedAt,
            fromPosition = entry.fromPosition,
        )
        val notice = ParkedNotice(ParkedNotice.Kind.PARKED, group, longEntry, spec, FAILED_AT)
        val notifier = WebhookNotifier(uri)
        val text = notifier.textOf(notice)
        runCatching { text.encodeToByteArray(throwOnInvalidSequence = true) }.isSuccess.assert().isTrue()
        text.assert().contains("> reason: ${"r".repeat(999)}\n")
        WowJson.mapper.writeValueAsBytes(notifier.bodyOf(notice)).decodeToString().assert().doesNotContain("\\uD83D")

        status.set(500)
        val httpBody = "e".repeat(199) + "\uD83D\uDE00tail"
        answer.set(httpBody)
        val httpMessage = failureOf { runBlocking { WebhookNotifier(uri).use { it.notify(parked) } } }.message!!
        httpMessage.assert().isEqualTo("The webhook answered 500 with a body of ${httpBody.length} characters.")
        runCatching { httpMessage.encodeToByteArray(throwOnInvalidSequence = true) }.isSuccess.assert().isTrue()

        status.set(200)
        val wecomPrefix = """{"errcode":40001,"errmsg":""""
        val wecomBody = wecomPrefix + "w".repeat(199 - wecomPrefix.length) + "\uD83D\uDE00\"}"
        answer.set(wecomBody)
        val wecomMessage = failureOf {
            runBlocking { WebhookNotifier(uri, format = WebhookNotifier.Format.WECOM).use { it.notify(parked) } }
        }.message!!
        wecomMessage.assert().isEqualTo("The WeCom robot refused the message with errcode 40001.")
        runCatching { wecomMessage.encodeToByteArray(throwOnInvalidSequence = true) }.isSuccess.assert().isTrue()
    }

    @Test
    fun `webhook and WeCom failure messages never echo response body text`(): Unit = runBlocking {
        val secret = "SECRET-WEBHOOK-ECHO-771"
        val errorBody = """{"error":"bad token $secret"}"""
        status.set(400)
        answer.set(errorBody)
        val httpFailure = failureOf { runBlocking { WebhookNotifier(uri).use { it.notify(parked) } } }
        httpFailure.message.assert()
            .isEqualTo("The webhook answered 400 with a body of ${errorBody.length} characters.")
            .doesNotContain(secret)

        status.set(200)
        answer.set("""{"errcode":93000,"errmsg":"refused $secret"}""")
        val wecomFailure = failureOf {
            runBlocking { WebhookNotifier(uri, format = WebhookNotifier.Format.WECOM).use { it.notify(parked) } }
        }
        wecomFailure.message.assert()
            .isEqualTo("The WeCom robot refused the message with errcode 93000.")
            .doesNotContain(secret)

        // Non-JSON 200 WeCom response is treated as absent errcode (narrow JacksonException catch).
        answer.set("not-json-$secret")
        WebhookNotifier(uri, format = WebhookNotifier.Format.WECOM).use { it.notify(parked) }
    }

    @Test
    fun `default WebhookNotifier HTTP client explicitly disables JVM system proxies`(): Unit = runBlocking {
        val previous = ProxySelector.getDefault()
        val consulted = AtomicBoolean(false)
        ProxySelector.setDefault(
            object : ProxySelector() {
                override fun select(target: URI): MutableList<java.net.Proxy> {
                    if (target == uri) {
                        consulted.set(true)
                    }
                    return previous?.select(target)?.toMutableList() ?: mutableListOf(java.net.Proxy.NO_PROXY)
                }

                override fun connectFailed(target: URI, sa: java.net.SocketAddress, ioe: java.io.IOException) {
                    previous?.connectFailed(target, sa, ioe)
                }
            },
        )
        try {
            WebhookNotifier(uri).use { notifier ->
                notifier.notify(parked)
            }
            received.assert().hasSize(1)
            consulted.get().assert().isFalse()
        } finally {
            ProxySelector.setDefault(previous)
        }
    }

    @Test
    fun `a burst to an unresponsive webhook bounds concurrency and queue and logs one WARN (#10656)`(): Unit =
        runBlocking {
            val logger = LoggerFactory.getLogger(WebhookNotifier::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(appender)
            val inFlight = AtomicInteger(0)
            val maxInFlight = AtomicInteger(0)
            val started = AtomicInteger(0)
            val gate = CompletableFuture<HttpResponse<String>>()
            val client = StubHttpClient { _, _ ->
                val current = inFlight.incrementAndGet()
                maxInFlight.accumulateAndGet(current, ::maxOf)
                started.incrementAndGet()
                CompletableFuture<HttpResponse<String>>().apply {
                    whenComplete { _, _ -> inFlight.decrementAndGet() }
                }
            }
            val secretUri = URI.create("http://127.0.0.1:1/hook/$WEBHOOK_SECRET?key=$WEBHOOK_SECRET")
            val notifier = WebhookNotifier(secretUri, timeout = 200.milliseconds, client = client)
            try {
                val jobs = (1..200).map { i ->
                    val notice = parked.copyWith(
                        entry = entry.copyWith(ref = AggregateType("shop", "cart").ref("t", "c-$i")),
                    )
                    async(Dispatchers.Default) {
                        runCatching { notifier.notify(notice) }
                    }
                }
                jobs.awaitAll()
                // At most 4 concurrent posts in flight at any point, and excess notices dropped cleanly.
                maxInFlight.get().assert().isLessThanOrEqualTo(4)
                started.get().assert().isLessThan(200)
                val warnings = appender.list.filter { it.level == Level.WARN }
                warnings.assert().hasSize(1)
                val message = warnings.single().formattedMessage
                val dropped = 200 - started.get()
                message.assert()
                    .contains("Dropped $dropped")
                    .contains("http://127.0.0.1:1")
                    .doesNotContain(WEBHOOK_SECRET)
            } finally {
                gate.cancel(true)
                logger.detachAppender(appender)
            }
        }

    @Test
    fun `a burst to a webhook that never answers should hold four connections and end (#10656)`(): Unit = runBlocking {
        val webhook = StallingWebhook(sendPartialBody = false)
        webhook.use {
            WebhookNotifier(webhook.uri, timeout = 1.seconds).use { notifier ->
                val outcomes = withTimeout(30.seconds) {
                    List(40) { async(Dispatchers.Default) { runCatching { notifier.notify(parked) } } }.awaitAll()
                }
                // Four time out, then at most four more whose turn came just in time; the rest is dropped.
                val failures = outcomes.mapNotNull { it.exceptionOrNull() }
                failures.assert().hasSizeBetween(4, 8).hasOnlyElementsOfType(HttpTimeoutException::class.java)
            }
        }
        webhook.mostOpen.get().assert().isEqualTo(4)
    }

    @Test
    fun `a notice of a kind not asked for should return at once and be no drop, however full the queue (#10656)`():
        Unit = runBlocking {
        val logger = LoggerFactory.getLogger(WebhookNotifier::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        val started = AtomicInteger(0)
        val client = StubHttpClient { _, _ ->
            started.incrementAndGet()
            CompletableFuture<HttpResponse<String>>()
        }
        val kinds = setOf(ParkedNotice.Kind.PARKED)
        val notifier = WebhookNotifier(uri, kinds = kinds, timeout = 1.minutes, client = client)
        try {
            val jobs = List(PostTurns.POSTING + PostTurns.WAITING) {
                launch(start = CoroutineStart.UNDISPATCHED) { notifier.notify(parked) }
            }
            withTimeout(5.seconds) {
                notifier.notify(parked.copyWith(kind = ParkedNotice.Kind.EXHAUSTED))
                // Every turn and place is taken: one more that is asked for is dropped, the only drop told.
                notifier.notify(parked)
            }
            jobs.forEach { it.isActive.assert().isTrue() }
            // All before any gives its turn back, so that none that waits takes it.
            jobs.forEach { it.cancel() }
            jobs.joinAll()
            started.get().assert().isEqualTo(PostTurns.POSTING)
            val warnings = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
            warnings.assert().hasSize(1)
            warnings.single().assert().startsWith("Dropped 1 notice of parked aggregates")
        } finally {
            logger.detachAppender(appender)
        }
    }

    private fun assertClosesPromptly(close: () -> Unit) {
        val closed = AtomicBoolean(false)
        val closer = thread(isDaemon = true, name = "webhook-close-check") {
            close()
            closed.set(true)
        }
        closer.join(5_000)
        closed.get().assert().describedAs("close() returned within 5 s").isTrue()
    }

    /** A loopback webhook that reads the request, optionally sends 2xx headers plus 1 byte, and holds the socket. */
    private class StallingWebhook(private val sendPartialBody: Boolean) : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        private val sockets = CopyOnWriteArrayList<Socket>()
        val stalled = CountDownLatch(1)

        /** The most connections that were open at once, asked as each came. */
        val mostOpen = AtomicInteger(0)
        val uri: URI = URI.create("http://127.0.0.1:${server.localPort}/hook/$WEBHOOK_SECRET?key=$WEBHOOK_SECRET")
        private val thread = thread(isDaemon = true, name = "stalling-webhook") {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                mostOpen.accumulateAndGet(1 + sockets.count { !closedByPeer(it) }, ::maxOf)
                sockets += socket
                runCatching {
                    val input = socket.getInputStream()
                    val buffer = ByteArray(8 * 1024)
                    var read = 0
                    while (read < buffer.size) {
                        val n = input.read(buffer, read, buffer.size - read)
                        if (n < 0 || String(buffer, 0, read + n, Charsets.US_ASCII).contains("\r\n\r\n")) {
                            break
                        }
                        read += n
                    }
                    if (sendPartialBody) {
                        socket.getOutputStream().apply {
                            write(
                                "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 64\r\n\r\n"
                                    .toByteArray(Charsets.US_ASCII),
                            )
                            write('x'.code)
                            flush()
                        }
                    }
                    stalled.countDown()
                }
            }
        }

        /** Whether the client closed [socket], whose request was read: it reads to its end within a moment. */
        private fun closedByPeer(socket: Socket): Boolean = try {
            socket.soTimeout = 50
            val rest = ByteArray(1024)
            while (socket.getInputStream().read(rest) >= 0) {
                // The rest of the request's body.
            }
            true
        } catch (_: SocketTimeoutException) {
            false
        } catch (_: IOException) {
            true
        }

        override fun close() {
            sockets.forEach { runCatching { it.close() } }
            runCatching { server.close() }
            thread.join(5_000)
        }
    }

    private class RecordingSubscription : Flow.Subscription {
        val requests = AtomicInteger(0)
        val cancels = AtomicInteger(0)

        override fun request(n: Long) {
            requests.incrementAndGet()
        }

        override fun cancel() {
            cancels.incrementAndGet()
        }
    }

    private class StubHttpClient(
        private val onSendAsync: (
            HttpRequest,
            HttpResponse.BodyHandler<*>,
        ) -> CompletableFuture<out HttpResponse<*>>,
    ) : HttpClient() {
        override fun cookieHandler(): Optional<CookieHandler> = Optional.empty()
        override fun connectTimeout(): Optional<java.time.Duration> = Optional.empty()
        override fun followRedirects(): Redirect = Redirect.NEVER
        override fun proxy(): Optional<ProxySelector> = Optional.empty()
        override fun sslContext(): SSLContext = SSLContext.getDefault()
        override fun sslParameters(): SSLParameters = SSLParameters()
        override fun authenticator(): Optional<Authenticator> = Optional.empty()
        override fun version(): Version = Version.HTTP_1_1
        override fun executor(): Optional<Executor> = Optional.empty()

        override fun <T : Any?> send(
            request: HttpRequest,
            responseBodyHandler: HttpResponse.BodyHandler<T>,
        ): HttpResponse<T> = throw UnsupportedOperationException()

        @Suppress("UNCHECKED_CAST")
        override fun <T : Any?> sendAsync(
            request: HttpRequest,
            responseBodyHandler: HttpResponse.BodyHandler<T>,
        ): CompletableFuture<HttpResponse<T>> =
            onSendAsync(request, responseBodyHandler) as CompletableFuture<HttpResponse<T>>

        override fun <T : Any?> sendAsync(
            request: HttpRequest,
            responseBodyHandler: HttpResponse.BodyHandler<T>,
            pushPromiseHandler: HttpResponse.PushPromiseHandler<T>?,
        ): CompletableFuture<HttpResponse<T>> = throw UnsupportedOperationException()
    }

    private fun <T> stubResponse(request: HttpRequest, code: Int, body: T): HttpResponse<T> =
        object : HttpResponse<T> {
            override fun statusCode(): Int = code
            override fun request(): HttpRequest = request
            override fun previousResponse(): Optional<HttpResponse<T>> = Optional.empty()
            override fun headers(): HttpHeaders = HttpHeaders.of(emptyMap()) { _, _ -> true }
            override fun body(): T = body
            override fun sslSession(): Optional<javax.net.ssl.SSLSession> = Optional.empty()
            override fun uri(): URI = request.uri()
            override fun version(): HttpClient.Version = HttpClient.Version.HTTP_1_1
        }

    private companion object {
        val OK_RESPONSE_INFO: HttpResponse.ResponseInfo = object : HttpResponse.ResponseInfo {
            override fun statusCode(): Int = 200
            override fun headers(): HttpHeaders = HttpHeaders.of(emptyMap()) { _, _ -> true }
            override fun version(): HttpClient.Version = HttpClient.Version.HTTP_1_1
        }
        const val FAILED_AT = 1_700_000_000_000L
        const val WEBHOOK_SECRET = "s3cret"
        const val NUMBER = "4111 1111 1111 1111"
        const val ADDRESS = "alice.smith@example.com"
        const val CARD = """{"holder":"Alice Smith","digits":"$NUMBER"}"""

        /** A state event's envelope, as a topic holds it. */
        const val ENVELOPE = """{"format":1,"kind":"state-event","id":"shop.cart/t/c-1@1","type":"shop.cart",""" +
            """"payload":{"ref":{"type":{"context":"shop","name":"cart"},"tenantId":"t","id":"c-1"},"version":1,""" +
            """"appendId":"a","commandId":"c","requestId":"r","commandType":"shop.cart.Open","commitTime":1000,""" +
            """"events":[{"name":"shop.cart.Opened","revision":1,"body":{}}],"state":null,""" +
            """"scope":{"ownerId":null,"spaceId":null},"deleted":false,"access":null,"accessVersion":null,""" +
            """"causation":null,"headers":{},"operator":null},"transport":null}"""
    }
}
