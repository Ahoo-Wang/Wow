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

package me.ahoo.wow.http

import io.netty.buffer.ByteBufAllocator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.command.Negotiation
import me.ahoo.wow.http.command.RequestHeaders
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.ProblemException
import org.junit.jupiter.api.Test
import org.springframework.core.codec.ByteArrayDecoder
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.core.io.buffer.DefaultDataBufferFactory
import org.springframework.core.io.buffer.NettyDataBuffer
import org.springframework.core.io.buffer.NettyDataBufferFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.codec.DecoderHttpMessageReader
import org.springframework.http.codec.HttpMessageReader
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.reactive.function.server.MockServerRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.support.ServerRequestWrapper
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.net.URI
import kotlin.time.Duration.Companion.seconds

class HttpHotPathOptimizationTest {
    private val statuses = ErrorStatuses(cartManifest(), emptyMap())

    private fun mockRequest(
        method: HttpMethod = HttpMethod.POST,
        uri: String = "/shop/cart/c-1/add-item",
        headers: List<Pair<String, String>> = emptyList(),
    ): ServerRequest = MockServerRequest.builder().apply {
        method(method)
        uri(URI.create(uri))
        headers.forEach { (name, value) -> header(name, value) }
    }.build()

    private fun exchangeRequest(
        httpRequest: MockServerHttpRequest,
        readers: List<HttpMessageReader<*>> = listOf(
            DecoderHttpMessageReader(ByteArrayDecoder().apply { maxInMemorySize = 1024 }),
        ),
    ): ServerRequest = ServerRequest.create(MockServerWebExchange.from(httpRequest), readers)

    @Test
    fun `Negotiation negotiateEventStream, wantsEventStream, and checkAcceptable should cover fast and parsed paths`() {
        val noAccept = mockRequest()
        Negotiation.negotiateEventStream(noAccept, allowEventStream = true).assert().isFalse()
        Negotiation.wantsEventStream(noAccept).assert().isFalse()
        Negotiation.checkAcceptable(noAccept, alsoEventStream = false)

        val jsonAccept = mockRequest(headers = listOf(HttpHeaders.ACCEPT to "APPLICATION/JSON"))
        Negotiation.negotiateEventStream(jsonAccept, allowEventStream = true).assert().isFalse()
        Negotiation.wantsEventStream(jsonAccept).assert().isFalse()
        Negotiation.checkAcceptable(jsonAccept, alsoEventStream = false)

        val anyAccept = mockRequest(headers = listOf(HttpHeaders.ACCEPT to "*/*"))
        Negotiation.negotiateEventStream(anyAccept, allowEventStream = true).assert().isFalse()
        Negotiation.wantsEventStream(anyAccept).assert().isFalse()
        Negotiation.checkAcceptable(anyAccept, alsoEventStream = false)

        val sseAccept = mockRequest(headers = listOf(HttpHeaders.ACCEPT to MediaType.TEXT_EVENT_STREAM_VALUE))
        Negotiation.negotiateEventStream(sseAccept, allowEventStream = true).assert().isTrue()
        Negotiation.negotiateEventStream(sseAccept, allowEventStream = false).assert().isFalse()
        Negotiation.wantsEventStream(sseAccept).assert().isTrue()
        Negotiation.checkAcceptable(sseAccept, alsoEventStream = true)
        val sseDisallowed = runCatching {
            Negotiation.negotiateEventStream(sseAccept, allowEventStream = false, alsoEventStream = false)
        }.exceptionOrNull() as ProblemException
        sseDisallowed.problem.status.assert().isEqualTo(HttpStatus.NOT_ACCEPTABLE.value())

        val sseCheckDisallowed = runCatching {
            Negotiation.checkAcceptable(sseAccept, alsoEventStream = false)
        }.exceptionOrNull() as ProblemException
        sseCheckDisallowed.problem.status.assert().isEqualTo(HttpStatus.NOT_ACCEPTABLE.value())

        val weightedSse = mockRequest(
            headers = listOf(HttpHeaders.ACCEPT to "application/json;q=0.5, text/event-stream;q=0.9"),
        )
        Negotiation.negotiateEventStream(weightedSse, allowEventStream = true).assert().isTrue()
        Negotiation.wantsEventStream(weightedSse).assert().isTrue()

        val weightedJson = mockRequest(
            headers = listOf(HttpHeaders.ACCEPT to "application/json;q=0.9, text/event-stream;q=0.5"),
        )
        Negotiation.negotiateEventStream(weightedJson, allowEventStream = true).assert().isFalse()
        Negotiation.wantsEventStream(weightedJson).assert().isFalse()

        val multiHeaders = mockRequest(
            headers = listOf(
                HttpHeaders.ACCEPT to MediaType.APPLICATION_JSON_VALUE,
                HttpHeaders.ACCEPT to MediaType.TEXT_EVENT_STREAM_VALUE,
            ),
        )
        Negotiation.negotiateEventStream(multiHeaders, allowEventStream = true).assert().isTrue()

        val htmlOnly = mockRequest(headers = listOf(HttpHeaders.ACCEPT to MediaType.TEXT_HTML_VALUE))
        val notAcceptable = runCatching {
            Negotiation.negotiateEventStream(htmlOnly, allowEventStream = true)
        }.exceptionOrNull() as ProblemException
        notAcceptable.problem.status.assert().isEqualTo(HttpStatus.NOT_ACCEPTABLE.value())

        val malformed = mockRequest(headers = listOf(HttpHeaders.ACCEPT to "not/a/valid/media"))
        val badAccept = runCatching {
            Negotiation.negotiateEventStream(malformed, allowEventStream = true)
        }.exceptionOrNull() as ProblemException
        badAccept.problem.status.assert().isEqualTo(HttpStatus.NOT_ACCEPTABLE.value())
    }

    @Test
    fun `Negotiation checkJsonBody should fast-path JSON variants and refuse non-JSON or missing types`() {
        Negotiation.checkJsonBody(mockRequest(headers = listOf(HttpHeaders.CONTENT_TYPE to "application/json")))
        Negotiation.checkJsonBody(
            mockRequest(headers = listOf(HttpHeaders.CONTENT_TYPE to "application/json;charset=UTF-8")),
        )
        Negotiation.checkJsonBody(
            mockRequest(headers = listOf(HttpHeaders.CONTENT_TYPE to "application/json; charset=utf-8")),
        )
        Negotiation.checkJsonBody(
            mockRequest(headers = listOf(HttpHeaders.CONTENT_TYPE to "application/merge-patch+json")),
        )

        val wrongType = runCatching {
            Negotiation.checkJsonBody(mockRequest(headers = listOf(HttpHeaders.CONTENT_TYPE to "text/plain")))
        }.exceptionOrNull() as ProblemException
        wrongType.problem.status.assert().isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE.value())

        val malformedType = runCatching {
            Negotiation.checkJsonBody(mockRequest(headers = listOf(HttpHeaders.CONTENT_TYPE to "not-a-type")))
        }.exceptionOrNull() as ProblemException
        malformedType.problem.status.assert().isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE.value())

        Negotiation.checkJsonBody(mockRequest(method = HttpMethod.GET), typeRequired = false)
        val missingRequired = runCatching {
            Negotiation.checkJsonBody(mockRequest(method = HttpMethod.POST), typeRequired = true)
        }.exceptionOrNull() as ProblemException
        missingRequired.problem.status.assert().isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE.value())
    }

    @Test
    fun `RequestBodies should read single, multi-chunk, empty, wrapped, and reject over-limit bodies without leaking`() =
        runBlocking {
            val nettyFactory = NettyDataBufferFactory(ByteBufAllocator.DEFAULT)
            fun pooled(text: String): NettyDataBuffer =
                nettyFactory.allocateBuffer(text.length).write(text.toByteArray())

            // Single pooled buffer: read and released deterministically.
            val singleBuf = pooled("""{"a":1}""")
            val singleReq = exchangeRequest(MockServerHttpRequest.post("/").body(Flux.just(singleBuf)))
            singleReq.awaitBytesOrNull()!!.toString(Charsets.UTF_8).assert().isEqualTo("""{"a":1}""")
            singleBuf.isAllocated.assert().isFalse()

            // Empty buffer followed by real buffer still uses single-buffer path, and all buffers are released.
            val zeroBuf = pooled("")
            val secondBuf = pooled("""{"b":2}""")
            val zeroThenReal = exchangeRequest(MockServerHttpRequest.post("/").body(Flux.just(zeroBuf, secondBuf)))
            zeroThenReal.awaitBytesOrNull()!!.toString(Charsets.UTF_8).assert().isEqualTo("""{"b":2}""")
            zeroBuf.isAllocated.assert().isFalse()
            secondBuf.isAllocated.assert().isFalse()

            // Multi-chunk payload across 3 buffers through an exact ServerRequestWrapper.
            val c1 = pooled("""{"x":""")
            val c2 = pooled("""123""")
            val c3 = pooled("""}""")
            val wrappedReq = ServerRequestWrapper(
                exchangeRequest(MockServerHttpRequest.post("/").body(Flux.just(c1, c2, c3))),
            )
            wrappedReq.awaitBytesOrNull()!!.toString(Charsets.UTF_8).assert().isEqualTo("""{"x":123}""")
            c1.isAllocated.assert().isFalse()
            c2.isAllocated.assert().isFalse()
            c3.isAllocated.assert().isFalse()

            // A ServerRequestWrapper subclass overriding bodyToMono must not be bypassed by reading raw exchange body.
            val rawDelegate = exchangeRequest(MockServerHttpRequest.post("/").body("""{"raw":true}"""))
            val customWrapper = object : ServerRequestWrapper(rawDelegate) {
                @Suppress("UNCHECKED_CAST")
                override fun <T : Any> bodyToMono(elementClass: Class<out T>): Mono<T> {
                    if (elementClass == ByteArray::class.java) {
                        return Mono.just("""{"cached":true}""".toByteArray() as T)
                    }
                    return super.bodyToMono(elementClass)
                }
            }
            customWrapper.awaitBytesOrNull()!!.toString(Charsets.UTF_8).assert().isEqualTo("""{"cached":true}""")

            // Empty flux returns null; single empty buffer returns ByteArray(0).
            val noBody = exchangeRequest(MockServerHttpRequest.post("/").body(Flux.empty()))
            noBody.awaitBytesOrNull().assert().isNull()
            val emptyDataBuffer = DefaultDataBufferFactory.sharedInstance.wrap(ByteArray(0))
            val emptyBufReq = exchangeRequest(MockServerHttpRequest.post("/").body(Flux.just(emptyDataBuffer)))
            emptyBufReq.awaitBytesOrNull()!!.size.assert().isEqualTo(0)

            // Chunked body exceeding maxInMemorySize releases buffer and throws DataBufferLimitException.
            val smallReaders = listOf(DecoderHttpMessageReader(ByteArrayDecoder().apply { maxInMemorySize = 4 }))
            val big1 = pooled("123")
            val big2 = pooled("456")
            val overLimit = exchangeRequest(MockServerHttpRequest.post("/").body(Flux.just(big1, big2)), smallReaders)
            val limitError = runCatching { overLimit.awaitBytesOrNull() }.exceptionOrNull()
            limitError.assert().isInstanceOf(DataBufferLimitException::class.java)
            big1.isAllocated.assert().isFalse()
            big2.isAllocated.assert().isFalse()

            // Upstream error propagates.
            val failing = exchangeRequest(
                MockServerHttpRequest.post("/").body(Flux.error(IllegalStateException("io-err"))),
            )
            runCatching { failing.awaitBytesOrNull() }.exceptionOrNull()
                .assert().isInstanceOf(IllegalStateException::class.java)

            // Cancelling coroutine cancels upstream subscription.
            val subscribed = CompletableDeferred<Unit>()
            val upstreamCancelled = CompletableDeferred<Unit>()
            val neverBody = Flux.never<DataBuffer>()
                .doOnSubscribe { subscribed.complete(Unit) }
                .doOnCancel { upstreamCancelled.complete(Unit) }
            val hanging = exchangeRequest(MockServerHttpRequest.post("/").body(neverBody))
            val readerJob = launch { hanging.awaitBytesOrNull() }
            withTimeout(5.seconds) { subscribed.await() }
            readerJob.cancel()
            withTimeout(5.seconds) { upstreamCancelled.await() }
        }

    @Test
    fun `PublicRequests, MatrixParameters, RouteQuery, and RequestHeaders should enforce all header and param rules`() {
        val filter = PublicRequests(statuses, listed = listOf("X-Custom"), spaceHeader = "X-Space")

        val clean = exchangeRequest(
            MockServerHttpRequest.post("/shop/cart/c-1/add-item")
                .header("Host", "example.com")
                .header(WowHeaders.REQUEST_ID, "req-1")
                .header(WowHeaders.SCOPE, "tenant=t1")
                .header(WowHeaders.SCOPE, "owner=o1")
                .build(),
        )
        filter.refusal(clean).assert().isNull()

        val duplicateReqId = exchangeRequest(
            MockServerHttpRequest.post("/shop/cart/c-1/add-item")
                .header(WowHeaders.REQUEST_ID, "r1", "r2")
                .build(),
        )
        filter.refusal(duplicateReqId)!!.code.assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)

        val wrongSpace = exchangeRequest(
            MockServerHttpRequest.post("/shop/cart/c-1/add-item")
                .header(WowHeaders.SPACE, "s1")
                .build(),
        )
        filter.refusal(wrongSpace)!!.code.assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)

        val forbiddenCall = exchangeRequest(
            MockServerHttpRequest.post("/shop/cart/c-1/add-item")
                .header(WowHeaders.CALL, "c1")
                .build(),
        )
        filter.refusal(forbiddenCall)!!.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)

        val matrixReq = exchangeRequest(MockServerHttpRequest.post("/shop/cart/c-1;x=1/add-item").build())
        MatrixParameters(statuses).refusal(matrixReq)!!.code.assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)

        val routeQuery = RouteQuery(statuses)
        routeQuery.scopeRefusal(clean).assert().isNull()
        val badScope = exchangeRequest(
            MockServerHttpRequest.post("/shop/cart/c-1/add-item").header(WowHeaders.SCOPE, "not-valid==").build(),
        )
        routeQuery.scopeRefusal(badScope)!!.code.assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
        routeQuery.parameterRefusal(clean, FrameworkCodes.REQUEST_MALFORMED).assert().isNull()
        val withParam = exchangeRequest(MockServerHttpRequest.post("/shop/cart/c-1/add-item?foo=bar").build())
        routeQuery.parameterRefusal(withParam, FrameworkCodes.REQUEST_MALFORMED)!!.code
            .assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)

        // Single-line and multi-line headers in RequestHeaders.
        val requestHeaders = RequestHeaders(statuses, publicPort = true, clientFacts = false)
        requestHeaders.expectedVersion(
            mockRequest(headers = listOf(WowHeaders.IF_MATCH to "\"3\"")),
            "shop",
            creates = false,
        ).assert().isEqualTo(3)
        requestHeaders.expectedVersion(
            mockRequest(headers = listOf(WowHeaders.IF_MATCH to "\"3\"", WowHeaders.IF_MATCH to "\"3\"")),
            "shop",
            creates = false,
        ).assert().isEqualTo(3)
        requestHeaders.facts(mockRequest(), setOf("X-Missing")).assert().isEmpty()
    }
}
