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

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.codec.HttpMessageWriter
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.result.view.ViewResolver

class BytesResponseTest {
    private val emptyContext = object : ServerResponse.Context {
        override fun messageWriters(): List<HttpMessageWriter<*>> = emptyList()
        override fun viewResolvers(): List<ViewResolver> = emptyList()
    }

    @Test
    fun `jsonBytesResponse should write status, content type, content length, and body bytes`() {
        val payload = """{"ok":true}""".toByteArray()
        val response = jsonBytesResponse(HttpStatus.ACCEPTED, payload)

        response.statusCode().assert().isEqualTo(HttpStatus.ACCEPTED)
        response.headers().contentType.assert().isEqualTo(MediaType.APPLICATION_JSON)
        response.cookies().assert().isEmpty()

        val exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/cmd").build())
        response.writeTo(exchange, emptyContext).block()

        exchange.response.statusCode.assert().isEqualTo(HttpStatus.ACCEPTED)
        exchange.response.headers.contentType.assert().isEqualTo(MediaType.APPLICATION_JSON)
        exchange.response.headers.contentLength.assert().isEqualTo(payload.size.toLong())
        exchange.response.bodyAsString.block().assert().isEqualTo("""{"ok":true}""")
    }

    @Test
    fun `problemBytesResponse should emit problem+json and optional Retry-After header`() {
        val payload = """{"status":503,"title":"Unavailable"}""".toByteArray()
        val plain = problemBytesResponse(HttpStatus.BAD_REQUEST, payload)
        plain.headers().contentType.assert().isEqualTo(MediaType.APPLICATION_PROBLEM_JSON)
        plain.headers().getFirst(HttpHeaders.RETRY_AFTER).assert().isNull()

        val withRetry = problemBytesResponse(
            HttpStatus.SERVICE_UNAVAILABLE,
            payload,
            extraHeaderName = HttpHeaders.RETRY_AFTER,
            extraHeaderValue = "5",
        )
        withRetry.headers().contentType.assert().isEqualTo(MediaType.APPLICATION_PROBLEM_JSON)
        withRetry.headers().getFirst(HttpHeaders.RETRY_AFTER).assert().isEqualTo("5")

        val exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/err").build())
        withRetry.writeTo(exchange, emptyContext).block()

        exchange.response.statusCode.assert().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
        exchange.response.headers.contentType.assert().isEqualTo(MediaType.APPLICATION_PROBLEM_JSON)
        exchange.response.headers.getFirst(HttpHeaders.RETRY_AFTER).assert().isEqualTo("5")
        exchange.response.headers.contentLength.assert().isEqualTo(payload.size.toLong())
        exchange.response.bodyAsString.block().assert().isEqualTo("""{"status":503,"title":"Unavailable"}""")
    }

    @Test
    fun `problemBytesResponse should emit optional second header alongside or without Retry-After`() {
        val payload = """{"status":503,"title":"Node on standby"}""".toByteArray()
        val both = problemBytesResponse(
            HttpStatus.SERVICE_UNAVAILABLE,
            payload,
            extraHeaderName = HttpHeaders.RETRY_AFTER,
            extraHeaderValue = "1",
            secondHeaderName = "Wow-Route-Hint",
            secondHeaderValue = "state=unavailable",
        )
        both.headers().getFirst(HttpHeaders.RETRY_AFTER).assert().isEqualTo("1")
        both.headers().getFirst("Wow-Route-Hint").assert().isEqualTo("state=unavailable")

        val secondOnly = problemBytesResponse(
            HttpStatus.SERVICE_UNAVAILABLE,
            payload,
            secondHeaderName = "Wow-Route-Hint",
            secondHeaderValue = "state=unavailable",
        )
        secondOnly.headers().getFirst(HttpHeaders.RETRY_AFTER).assert().isNull()
        secondOnly.headers().getFirst("Wow-Route-Hint").assert().isEqualTo("state=unavailable")
        val secondExchange = MockServerWebExchange.from(MockServerHttpRequest.post("/cmd").build())
        secondOnly.writeTo(secondExchange, emptyContext).block()
        secondExchange.response.headers.getFirst("Wow-Route-Hint").assert().isEqualTo("state=unavailable")

        val missingValue = problemBytesResponse(
            HttpStatus.SERVICE_UNAVAILABLE,
            payload,
            secondHeaderName = "Wow-Route-Hint",
            secondHeaderValue = null,
        )
        missingValue.headers().getFirst("Wow-Route-Hint").assert().isNull()
        val missingExchange = MockServerWebExchange.from(MockServerHttpRequest.post("/cmd").build())
        missingValue.writeTo(missingExchange, emptyContext).block()
        missingExchange.response.headers.getFirst("Wow-Route-Hint").assert().isNull()
    }

    @Test
    fun `BytesServerResponse should write headers without body on HEAD or empty payload`() {
        val payload = """{"hello":"world"}""".toByteArray()
        val headExchange = MockServerWebExchange.from(MockServerHttpRequest.head("/doc").build())
        jsonBytesResponse(HttpStatus.OK, payload).writeTo(headExchange, emptyContext).block()

        headExchange.response.statusCode.assert().isEqualTo(HttpStatus.OK)
        headExchange.response.headers.contentLength.assert().isEqualTo(payload.size.toLong())
        headExchange.response.bodyAsString.block().assert().isEqualTo("")

        val emptyExchange = MockServerWebExchange.from(MockServerHttpRequest.get("/empty").build())
        jsonBytesResponse(HttpStatus.OK, ByteArray(0)).writeTo(emptyExchange, emptyContext).block()
        emptyExchange.response.headers.contentLength.assert().isEqualTo(0L)
        emptyExchange.response.bodyAsString.block().assert().isEqualTo("")
    }

    @Test
    fun `SecurityHeaders wrap should apply defaults on BytesServerResponse`() {
        val wrapped = SecurityHeaders.wrap(jsonBytesResponse(HttpStatus.OK, """{"ok":1}""".toByteArray()))
        val headers = wrapped.headers()
        headers.contentType.assert().isEqualTo(MediaType.APPLICATION_JSON)
        SecurityHeaders.DEFAULTS.forEach { (name, value) ->
            headers.getFirst(name).assert().isEqualTo(value)
        }

        val exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/sec").build())
        wrapped.writeTo(exchange, emptyContext).block()
        SecurityHeaders.DEFAULTS.forEach { (name, value) ->
            exchange.response.headers.getFirst(name).assert().isEqualTo(value)
        }
    }
}
