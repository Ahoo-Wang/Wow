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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.FrameworkCodes
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.Authenticator
import java.net.CookieHandler
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.time.Duration
import java.util.Optional
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSession
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Late or abandoned `ofPublisher()` responses in [HttpTransport.within] (#9302): a response arriving during
 * [HttpTransport.VERDICT_GRACE] or racing with timeout/cancellation must have its body publisher discarded so the
 * underlying JDK connection is released and [HttpClient.close] returns promptly, while a normal [HttpTransport.stream]
 * response keeps its lazy SSE [kotlinx.coroutines.flow.Flow] intact until collected.
 */
class HttpTransportLateResponseTest {
    private val peers = CopyOnWriteArrayList<FakePeer>()

    @AfterEach
    fun tearDown() {
        peers.forEach(FakePeer::close)
    }

    private fun peer(vararg replies: Reply): FakePeer = FakePeer().reply(*replies).also { peers += it }

    private fun transport(base: URI, client: HttpClient, timeout: kotlin.time.Duration = 200.milliseconds) =
        HttpTransport(
            EndpointResolver.of(emptyMap(), mapOf("mail" to base)),
            ClientMode.Service("basket-service"),
            client,
            timeout = timeout,
            retry = RetryPolicy.NONE,
        )

    private fun request(body: ByteArray? = "{}".toByteArray()) =
        PeerRequest("mail", "/mail/box/x", Caller.ANONYMOUS, null, emptyMap(), body)

    private fun assertClosesCleanly(realClient: HttpClient) {
        val closedCleanly = AtomicBoolean(false)
        val done = CountDownLatch(1)
        val closer = Executors.newSingleThreadExecutor()
        try {
            closer.submit {
                realClient.close()
                closedCleanly.set(true)
                done.countDown()
            }
            val finished = done.await(CLOSE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            (finished && closedCleanly.get()).assert()
                .describedAs(
                    "HttpClient.close() must return cleanly (finished=$finished, closed=${closedCleanly.get()})",
                )
                .isTrue()
        } finally {
            closer.shutdownNow()
        }
    }

    @Test
    fun `exchange discards late ofPublisher response arriving during VERDICT_GRACE and lets HttpClient close`() {
        val peer = peer(
            Reply(
                status = 200,
                headers = mapOf("Content-Type" to "application/json"),
                body = """{"ok":true}""".toByteArray(),
                afterMillis = 450,
            ),
        )
        val realClient = HttpCommandCaller.client()
        val probe = PublisherProbe()
        val client = SkewedTimeoutHttpClient(realClient, Duration.ofMillis(1_200), probe::wrap)
        try {
            val answer = runBlocking {
                transport(peer.base, client, timeout = 400.milliseconds).exchange(request(), Exchange.COMMAND)
            }
            (answer as Answer.Problem).problem.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            probe.subscriptions.get().assert().isEqualTo(1)
            probe.cancellations.get().assert().isEqualTo(1)
            assertClosesCleanly(realClient)
        } finally {
            realClient.shutdownNow()
        }
    }

    @Test
    fun `stream discards late SSE ofPublisher response arriving during VERDICT_GRACE and lets HttpClient close`() {
        val peer = peer(
            Reply(
                status = 200,
                headers = mapOf("Content-Type" to "text/event-stream"),
                chunks = listOf("data: one\n\n"),
                holdAfterChunks = true,
                afterMillis = 450,
            ),
        )
        val realClient = HttpCommandCaller.client()
        val probe = PublisherProbe()
        val client = SkewedTimeoutHttpClient(realClient, Duration.ofMillis(1_200), probe::wrap)
        try {
            val answer = runBlocking { transport(peer.base, client).stream(request(body = null), Exchange.QUERY) }
            (answer as Answer.Problem).problem.code.assert().isEqualTo(FrameworkCodes.QUERY_TIMEOUT)
            probe.subscriptions.get().assert().isEqualTo(1)
            probe.cancellations.get().assert().isEqualTo(1)
            assertClosesCleanly(realClient)
        } finally {
            realClient.shutdownNow()
        }
    }

    @Test
    fun `stream keeps lazy SSE publisher intact on normal return until collected`() {
        val peer = peer(Reply.events("data: first\n\n", "data: second\n\n"))
        val realClient = HttpCommandCaller.client()
        val probe = PublisherProbe()
        val client = SkewedTimeoutHttpClient(realClient, Duration.ZERO, probe::wrap)
        try {
            runBlocking {
                val answer = transport(peer.base, client, timeout = 5.seconds)
                    .stream(request(body = null), Exchange.QUERY)
                val lines = (answer as Answer.Ok).value
                // Returning the cold Flow must not prematurely subscribe to or discard the body publisher.
                probe.subscriptions.get().assert().isEqualTo(0)
                probe.cancellations.get().assert().isEqualTo(0)
                lines.serverSentEvents().toList().map { it.data }.assert().containsExactly("first", "second")
                probe.subscriptions.get().assert().isEqualTo(1)
            }
            assertClosesCleanly(realClient)
        } finally {
            realClient.shutdownNow()
        }
    }

    @Test
    fun `exchange does not double-subscribe when slow body times out after head arrived`() {
        val peer = peer(Reply(200, chunks = listOf("{"), holdAfterChunks = true))
        val realClient = HttpCommandCaller.client()
        val probe = PublisherProbe()
        val client = SkewedTimeoutHttpClient(realClient, Duration.ZERO, probe::wrap)
        try {
            val answer = runBlocking {
                transport(peer.base, client, timeout = 400.milliseconds).exchange(request(), Exchange.COMMAND)
            }
            (answer as Answer.Problem).problem.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            probe.subscriptions.get().assert().isEqualTo(1)
            probe.cancellations.get().assert().isEqualTo(1)
            assertClosesCleanly(realClient)
        } finally {
            realClient.shutdownNow()
        }
    }

    @Test
    fun `exchange discards response completing concurrently with caller coroutine cancellation`(): Unit = runBlocking {
        val sent = CompletableDeferred<Unit>()
        val cancelObserved = CompletableDeferred<Unit>()
        val racingFuture = object : CompletableFuture<HttpResponse<Flow.Publisher<List<ByteBuffer>>>>() {
            override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
                // Simulate the JDK completing the exchange on its selector thread concurrently with cancel(true).
                cancelObserved.complete(Unit)
                return false
            }
        }
        val subscribed = AtomicInteger(0)
        val cancelled = AtomicInteger(0)
        val fakePublisher = Flow.Publisher<List<ByteBuffer>> { subscriber ->
            subscribed.incrementAndGet()
            subscriber.onSubscribe(
                object : Flow.Subscription {
                    override fun request(n: Long) = Unit

                    override fun cancel() {
                        cancelled.incrementAndGet()
                    }
                },
            )
        }
        val racingClient = RacingHttpClient(racingFuture, sent)
        val job = launch(Dispatchers.Default) {
            transport(URI.create("http://127.0.0.1:1"), racingClient, timeout = 5.seconds)
                .exchange(request(), Exchange.COMMAND)
        }
        withTimeout(2.seconds) { sent.await() }
        job.cancel(CancellationException("caller abandoned"))
        withTimeout(2.seconds) { cancelObserved.await() }
        job.join()

        // Complete after cancellation raced with cancel(true): the whenComplete hook registered in finally discards it.
        racingFuture.complete(StubResponse(URI.create("http://127.0.0.1:1/mail/box/x"), fakePublisher))
        subscribed.get().assert().isEqualTo(1)
        cancelled.get().assert().isEqualTo(1)
    }

    @Test
    fun `stream discards SSE response completing concurrently with caller coroutine cancellation`(): Unit = runBlocking {
        val sent = CompletableDeferred<Unit>()
        val cancelObserved = CompletableDeferred<Unit>()
        val racingFuture = object : CompletableFuture<HttpResponse<Flow.Publisher<List<ByteBuffer>>>>() {
            override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
                cancelObserved.complete(Unit)
                return false
            }
        }
        val subscribed = AtomicInteger(0)
        val cancelled = AtomicInteger(0)
        val fakePublisher = Flow.Publisher<List<ByteBuffer>> { subscriber ->
            subscribed.incrementAndGet()
            subscriber.onSubscribe(
                object : Flow.Subscription {
                    override fun request(n: Long) = Unit

                    override fun cancel() {
                        cancelled.incrementAndGet()
                    }
                },
            )
        }
        val racingClient = RacingHttpClient(racingFuture, sent)
        val job = launch(Dispatchers.Default) {
            transport(URI.create("http://127.0.0.1:1"), racingClient, timeout = 5.seconds)
                .stream(request(body = null), Exchange.QUERY)
        }
        withTimeout(2.seconds) { sent.await() }
        job.cancel(CancellationException("caller abandoned"))
        withTimeout(2.seconds) { cancelObserved.await() }
        job.join()

        racingFuture.complete(
            StubResponse(
                URI.create("http://127.0.0.1:1/mail/box/x"),
                fakePublisher,
                contentType = HttpTransport.EVENT_STREAM,
            ),
        )
        subscribed.get().assert().isEqualTo(1)
        cancelled.get().assert().isEqualTo(1)
    }

    private class PublisherProbe {
        val subscriptions = AtomicInteger(0)
        val cancellations = AtomicInteger(0)

        fun wrap(publisher: Flow.Publisher<List<ByteBuffer>>): Flow.Publisher<List<ByteBuffer>> =
            Flow.Publisher { subscriber ->
                subscriptions.incrementAndGet()
                publisher.subscribe(
                    object : Flow.Subscriber<List<ByteBuffer>> {
                        override fun onSubscribe(subscription: Flow.Subscription) {
                            subscriber.onSubscribe(
                                object : Flow.Subscription {
                                    override fun request(n: Long) = subscription.request(n)

                                    override fun cancel() {
                                        cancellations.incrementAndGet()
                                        subscription.cancel()
                                    }
                                },
                            )
                        }

                        override fun onNext(item: List<ByteBuffer>) = subscriber.onNext(item)

                        override fun onError(throwable: Throwable) = subscriber.onError(throwable)

                        override fun onComplete() = subscriber.onComplete()
                    },
                )
            }
    }

    private class SkewedTimeoutHttpClient(
        private val delegate: HttpClient,
        private val extraTimeout: Duration,
        private val wrapPublisher: (Flow.Publisher<List<ByteBuffer>>) -> Flow.Publisher<List<ByteBuffer>>,
    ) : HttpClient() {
        override fun <T : Any?> sendAsync(
            request: HttpRequest,
            handler: HttpResponse.BodyHandler<T>,
        ): CompletableFuture<HttpResponse<T>> {
            val skewed = if (extraTimeout.isZero) {
                request
            } else {
                HttpRequest.newBuilder(request) { _, _ -> true }
                    .timeout(request.timeout().orElse(Duration.ofSeconds(1)).plus(extraTimeout))
                    .build()
            }
            return delegate.sendAsync(skewed, handler).thenApply { response ->
                val body = response.body()
                if (body is Flow.Publisher<*>) {
                    @Suppress("UNCHECKED_CAST")
                    val wrapped = wrapPublisher(body as Flow.Publisher<List<ByteBuffer>>) as T
                    object : HttpResponse<T> by response {
                        override fun body(): T = wrapped
                    }
                } else {
                    response
                }
            }
        }

        override fun <T : Any?> sendAsync(
            request: HttpRequest,
            handler: HttpResponse.BodyHandler<T>,
            pushPromiseHandler: HttpResponse.PushPromiseHandler<T>?,
        ): CompletableFuture<HttpResponse<T>> = sendAsync(request, handler)

        override fun <T : Any?> send(request: HttpRequest, handler: HttpResponse.BodyHandler<T>): HttpResponse<T> =
            sendAsync(request, handler).get()

        override fun cookieHandler(): Optional<CookieHandler> = delegate.cookieHandler()

        override fun connectTimeout(): Optional<Duration> = delegate.connectTimeout()

        override fun followRedirects(): Redirect = delegate.followRedirects()

        override fun proxy(): Optional<ProxySelector> = delegate.proxy()

        override fun sslContext(): SSLContext = delegate.sslContext()

        override fun sslParameters(): SSLParameters = delegate.sslParameters()

        override fun authenticator(): Optional<Authenticator> = delegate.authenticator()

        override fun version(): Version = delegate.version()

        override fun executor(): Optional<Executor> = delegate.executor()
    }

    private class RacingHttpClient(
        private val future: CompletableFuture<HttpResponse<Flow.Publisher<List<ByteBuffer>>>>,
        private val sent: CompletableDeferred<Unit>,
    ) : HttpClient() {
        @Suppress("UNCHECKED_CAST")
        override fun <T : Any?> sendAsync(
            request: HttpRequest,
            handler: HttpResponse.BodyHandler<T>,
        ): CompletableFuture<HttpResponse<T>> {
            sent.complete(Unit)
            return future as CompletableFuture<HttpResponse<T>>
        }

        override fun <T : Any?> sendAsync(
            request: HttpRequest,
            handler: HttpResponse.BodyHandler<T>,
            pushPromiseHandler: HttpResponse.PushPromiseHandler<T>?,
        ): CompletableFuture<HttpResponse<T>> = sendAsync(request, handler)

        override fun <T : Any?> send(request: HttpRequest, handler: HttpResponse.BodyHandler<T>): HttpResponse<T> =
            sendAsync(request, handler).get()

        override fun cookieHandler(): Optional<CookieHandler> = Optional.empty()

        override fun connectTimeout(): Optional<Duration> = Optional.empty()

        override fun followRedirects(): Redirect = Redirect.NEVER

        override fun proxy(): Optional<ProxySelector> = Optional.empty()

        override fun sslContext(): SSLContext = SSLContext.getDefault()

        override fun sslParameters(): SSLParameters = SSLParameters()

        override fun authenticator(): Optional<Authenticator> = Optional.empty()

        override fun version(): Version = Version.HTTP_1_1

        override fun executor(): Optional<Executor> = Optional.empty()
    }

    private class StubResponse(
        private val uri: URI,
        private val publisher: Flow.Publisher<List<ByteBuffer>>,
        private val contentType: String = HttpTransport.JSON,
    ) : HttpResponse<Flow.Publisher<List<ByteBuffer>>> {
        override fun statusCode(): Int = 200

        override fun request(): HttpRequest = HttpRequest.newBuilder(uri).GET().build()

        override fun previousResponse(): Optional<HttpResponse<Flow.Publisher<List<ByteBuffer>>>> = Optional.empty()

        override fun headers(): HttpHeaders =
            HttpHeaders.of(mapOf("Content-Type" to listOf(contentType))) { _, _ -> true }

        override fun body(): Flow.Publisher<List<ByteBuffer>> = publisher

        override fun sslSession(): Optional<SSLSession> = Optional.empty()

        override fun uri(): URI = uri

        override fun version(): HttpClient.Version = HttpClient.Version.HTTP_1_1
    }

    private companion object {
        const val CLOSE_TIMEOUT_MS = 3_000L
    }
}
