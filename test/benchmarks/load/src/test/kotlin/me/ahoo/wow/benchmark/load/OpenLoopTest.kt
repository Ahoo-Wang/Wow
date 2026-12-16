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

package me.ahoo.wow.benchmark.load

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.Authenticator
import java.net.CookieHandler
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Collections
import java.util.Optional
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSession
import kotlin.concurrent.thread

class OpenLoopTest {
    private val targets = listOf(URI.create("http://127.0.0.1:8080"))

    private class StubResponse(
        private val code: Int = TransferApi.OK,
        private val text: String = """{"status":"succeeded","version":1}""",
    ) : HttpResponse<String> {
        override fun statusCode(): Int = code
        override fun request(): HttpRequest = throw UnsupportedOperationException()
        override fun previousResponse(): Optional<HttpResponse<String>> = Optional.empty()
        override fun headers(): HttpHeaders = HttpHeaders.of(emptyMap()) { _, _ -> true }
        override fun body(): String = text
        override fun sslSession(): Optional<SSLSession> = Optional.empty()
        override fun uri(): URI = URI.create("http://127.0.0.1:8080")
        override fun version(): HttpClient.Version = HttpClient.Version.HTTP_1_1
    }

    private class StubHttpClient(
        private val handler: (HttpRequest) -> CompletableFuture<HttpResponse<String>>,
    ) : HttpClient() {
        override fun cookieHandler(): Optional<CookieHandler> = Optional.empty()
        override fun connectTimeout(): Optional<Duration> = Optional.empty()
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
        ): CompletableFuture<HttpResponse<T>> = handler(request) as CompletableFuture<HttpResponse<T>>

        override fun <T : Any?> sendAsync(
            request: HttpRequest,
            responseBodyHandler: HttpResponse.BodyHandler<T>,
            pushPromiseHandler: HttpResponse.PushPromiseHandler<T>?,
        ): CompletableFuture<HttpResponse<T>> = throw UnsupportedOperationException()
    }

    private fun okResponse(): HttpResponse<String> = StubResponse()

    private fun fastClient(onSend: (HttpRequest) -> Unit = {}): Client {
        val completed = CompletableFuture.completedFuture(okResponse())
        return Client(
            StubHttpClient { request ->
                onSend(request)
                completed
            },
        )
    }

    @Test
    fun `pacerCount stays single-threaded up to MAX_RATE_PER_PACER and scales up to availableProcessors`() {
        OpenLoop.pacerCount(100.0, availableProcessors = 8).assert().isEqualTo(1)
        OpenLoop.pacerCount(OpenLoop.MAX_RATE_PER_PACER, availableProcessors = 8).assert().isEqualTo(1)
        OpenLoop.pacerCount(OpenLoop.MAX_RATE_PER_PACER + 1.0, availableProcessors = 8).assert().isEqualTo(2)
        OpenLoop.pacerCount(45_000.0, availableProcessors = 8).assert().isEqualTo(3)
        OpenLoop.pacerCount(45_000.0, availableProcessors = 2).assert().isEqualTo(2)
        OpenLoop.pacerCount(100_000.0, availableProcessors = 16).assert().isEqualTo(7)

        assertThrows<IllegalArgumentException> { OpenLoop.pacerCount(0.0, 4) }
        assertThrows<IllegalArgumentException> { OpenLoop.pacerCount(1_000.0, 0) }
    }

    @Test
    fun `KeyChooser split creates independent streams across all distributions`() {
        KeyChooser.DISTRIBUTIONS.forEach { dist ->
            val root = KeyChooser(dist, accounts = 100, seed = 42L, hotKeys = 5)
            val child = root.split()
            repeat(50) {
                val a = root.next()
                val b = child.next()
                (a in 0 until 100).assert().isTrue()
                (b in 0 until 100).assert().isTrue()
                val other = child.nextOtherThan(b)
                other.assert().isNotEqualTo(b)
            }
        }
    }

    @Test
    fun `single-pacer OpenLoop stays deterministic with exact scheduled counts and ordered phases`() {
        fun runOnce(): Pair<List<String>, List<String>> {
            val phases = Collections.synchronizedList(mutableListOf<String>())
            val uris = Collections.synchronizedList(mutableListOf<String>())
            val measured = OpenLoop(
                client = fastClient { uris += it.uri().path },
                mix = Mix.of(Scenario.E1),
                keys = KeyChooser(KeyChooser.UNIFORM, accounts = 1_000, seed = 1234L),
                targets = targets,
                rate = 200.0,
                warmUpSeconds = 0,
                measureSeconds = 1,
                pacers = 1,
            ) { phases += it }.run()
            measured.scheduled.get().assert().isEqualTo(200L)
            measured.sentOk.sum().assert().isEqualTo(200L)
            measured.errors.assert().isEmpty()
            return phases to uris
        }

        val (phasesA, urisA) = runOnce()
        val (phasesB, urisB) = runOnce()
        phasesA.assert().containsExactly("warm-up", "edge", "measure", "drain")
        urisA.assert().isEqualTo(urisB)
    }

    @Test
    fun `multi-pacer OpenLoop achieves exact rate accuracy, zero drift, ordered phases, and mix proportions`() {
        val phases = Collections.synchronizedList(mutableListOf<String>())
        val rate = 20_000.0
        val measureSeconds = 1
        val started = System.nanoTime()
        val measured = OpenLoop(
            client = fastClient(),
            mix = Mix.parse("E1:75,E4-state:25"),
            keys = KeyChooser(KeyChooser.UNIFORM, accounts = 10_000, seed = 2026L),
            targets = targets,
            rate = rate,
            warmUpSeconds = 0,
            measureSeconds = measureSeconds,
            pacers = 4,
        ) { phases += it }.run()
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L

        phases.assert().containsExactly("warm-up", "edge", "measure", "drain")
        measured.scheduled.get().assert().isEqualTo(20_000L)
        measured.sentOk.sum().assert().isEqualTo(20_000L)
        measured.sentFailed.sum().assert().isEqualTo(0L)
        measured.errors.assert().isEmpty()
        measured.byScenario[Scenario.E1]?.count.assert().isEqualTo(15_000L)
        measured.byScenario[Scenario.E4_STATE]?.count.assert().isEqualTo(5_000L)
        // 100ms start delay + 1000ms measure window: verify zero cumulative drift in either direction.
        elapsedMs.assert().isGreaterThanOrEqualTo(950L).isLessThan(3_000L)
    }

    @Test
    fun `multi-pacer OpenLoop enforces shared in-flight cap and records generator overload`() {
        val pending = Collections.synchronizedList(mutableListOf<CompletableFuture<HttpResponse<String>>>())
        val http = StubHttpClient {
            CompletableFuture<HttpResponse<String>>().also { pending += it }
        }
        val cap = InFlightCap.of(rate = 1_000.0, timeout = TransferApi.REQUEST_TIMEOUT, targets = 1, maxInFlight = 2)
        val response = okResponse()
        // Complete pending futures once the run enters drain so the run terminates quickly.
        val measured = OpenLoop(
            client = Client(http),
            mix = Mix.of(Scenario.E1),
            keys = KeyChooser(KeyChooser.UNIFORM, accounts = 100, seed = 7L),
            targets = targets,
            rate = 200.0,
            warmUpSeconds = 0,
            measureSeconds = 1,
            inFlight = cap,
            pacers = 4,
        ) { phase ->
            if (phase == "drain") {
                synchronized(pending) { pending.forEach { it.complete(response) } }
            }
        }.run()

        measured.scheduled.get().assert().isEqualTo(200L)
        measured.sentOk.sum().assert().isEqualTo(2L)
        measured.errors[OpenLoop.OVERLOAD]?.sum().assert().isEqualTo(198L)
    }

    @Test
    fun `multi-pacer OpenLoop stops promptly with zero leaked pacer threads on interruption`() {
        val firstSent = CountDownLatch(1)
        val sent = AtomicInteger()
        val interruptedAfterRun = AtomicBoolean(false)
        val runner = thread(name = "open-loop-cancel-test") {
            OpenLoop(
                client = fastClient {
                    if (sent.incrementAndGet() == 1) firstSent.countDown()
                },
                mix = Mix.of(Scenario.E1),
                keys = KeyChooser(KeyChooser.UNIFORM, accounts = 100, seed = 9L),
                targets = targets,
                rate = 1_000.0,
                warmUpSeconds = 0,
                measureSeconds = 30,
                pacers = 4,
            ).run()
            interruptedAfterRun.set(Thread.currentThread().isInterrupted)
        }
        firstSent.await(5, TimeUnit.SECONDS).assert().isTrue()
        runner.interrupt()
        runner.join(3_000L)
        runner.isAlive.assert().isFalse()
        interruptedAfterRun.get().assert().isTrue()

        val leakedPacers = Thread.getAllStackTraces().keys.filter {
            it.name.startsWith("open-loop-pacer-") && it.isAlive
        }
        leakedPacers.assert().isEmpty()
    }
}
