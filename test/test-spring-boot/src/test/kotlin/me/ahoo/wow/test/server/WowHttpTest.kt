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

package me.ahoo.wow.test.server

import com.sun.net.httpserver.HttpServer
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.wire.DevelopmentHeaders
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList

/**
 * [WowHttp] sends a `POST` as `application/json` with no body too, as a command's or a service route's `POST` must be
 * sent (#7331), a `PUT` and a `PATCH` alike, and leaves a body-less `GET` and `DELETE` untyped; a type the caller gives
 * is the one sent, and explicit headers override a caller's identity headers regardless of case.
 */
class WowHttpTest {
    /** Each request's method and headers, as the server read them. */
    private val received = CopyOnWriteArrayList<Pair<String, Map<String, List<String>>>>()
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { exchange ->
            received += exchange.requestMethod to exchange.requestHeaders.mapValues { it.value.toList() }
            exchange.sendResponseHeaders(204, -1)
            exchange.close()
        }
        start()
    }
    private val http = WowHttp(URI.create("http://127.0.0.1:${server.address.port}"))

    @AfterEach
    fun close() {
        http.close()
        server.stop(0)
    }

    private fun receivedContentTypes(): List<Pair<String, List<String>>> =
        received.map { (method, headers) -> method to headerValues(headers, "Content-Type") }

    private fun headerValues(headers: Map<String, List<String>>, name: String): List<String> =
        headers.entries.filter { it.key.equals(name, ignoreCase = true) }.flatMap { it.value }

    @Test
    fun `a body-less POST, PUT or PATCH should go as JSON, a body-less GET or DELETE untyped`() {
        http.post("/shop/cart/c-1/checkout", json = null)
        http.request("PUT", "/shop/marks")
        http.request("PATCH", "/shop/marks")
        http.request("DELETE", "/shop/cart/c-1")
        http.get("/shop/cart/c-1/state")
        receivedContentTypes().assert().containsExactly(
            "POST" to listOf("application/json"),
            "PUT" to listOf("application/json"),
            "PATCH" to listOf("application/json"),
            "DELETE" to emptyList(),
            "GET" to emptyList(),
        )
    }

    @Test
    fun `a Content-Type the caller gives should be the one sent, with a body or without`() {
        http.post("/shop/cart/c-1/add-item", """{"sku":"apple"}""", headers = mapOf("content-type" to "text/plain"))
        http.post("/shop/cart/c-1/checkout", json = null, headers = mapOf("Content-Type" to "text/plain"))
        http.post("/shop/cart/c-1/add-item", """{"sku":"apple"}""")
        receivedContentTypes().assert().containsExactly(
            "POST" to listOf("text/plain"),
            "POST" to listOf("text/plain"),
            "POST" to listOf("application/json"),
        )
    }

    @Test
    fun `explicit headers should override a caller's identity headers regardless of case`() {
        val alice = Caller.owner("alice", "acme")
        http.get("/shop/cart/c-1/state", headers = mapOf(DevelopmentHeaders.USER to "exact"), caller = alice)
        http.get("/shop/cart/c-1/state", headers = mapOf("wow-user" to "lower"), caller = alice)
        http.get(
            "/shop/cart/c-1/state",
            headers = mapOf("WOW-USER" to "upper", "wow-tenant" to "other"),
            caller = alice,
        )

        val exact = received[0].second
        headerValues(exact, DevelopmentHeaders.USER).assert().containsExactly("exact")
        headerValues(exact, DevelopmentHeaders.TENANT).assert().containsExactly("acme")

        val lower = received[1].second
        headerValues(lower, DevelopmentHeaders.USER).assert().containsExactly("lower")
        headerValues(lower, DevelopmentHeaders.TENANT).assert().containsExactly("acme")

        val upper = received[2].second
        headerValues(upper, DevelopmentHeaders.USER).assert().containsExactly("upper")
        headerValues(upper, DevelopmentHeaders.TENANT).assert().containsExactly("other")
    }
}
