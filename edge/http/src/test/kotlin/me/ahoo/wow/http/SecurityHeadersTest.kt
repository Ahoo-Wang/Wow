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
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.GlobalErrors
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.HttpHandlerConnector
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.server.RouterFunctions
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.coRouter
import org.springframework.web.server.adapter.WebHttpHandlerBuilder

/**
 * Default security response headers emitted on Wow's public HTTP responses and global error responses (#9268, D485).
 */
class SecurityHeadersTest {
    private fun HttpHeaders.assertDefaultSecurityHeaders() {
        SecurityHeaders.DEFAULTS.forEach { (name, value) ->
            getFirst(name).assert().describedAs(name).isEqualTo(value)
        }
        getFirst("Strict-Transport-Security").assert().isNull()
    }

    @Test
    fun `public routes should emit default security headers on commands, state reads, 304, documents, and problems`() {
        val node = HttpNode()
        val added = node.post("/shop/cart/c-1/add-item", """{"sku":"book","quantity":2}""")
        added.status.assert().isEqualTo(200)
        added.headers.assertDefaultSecurityHeaders()

        val state = node.get("/shop/cart/c-1/state")
        state.status.assert().isEqualTo(200)
        state.headers.assertDefaultSecurityHeaders()
        state.headers.getFirst(HttpHeaders.CACHE_CONTROL).assert().isEqualTo(EntityTags.CACHE_CONTROL)
        val etag = state.headers.eTag!!

        val notModified = node.get("/shop/cart/c-1/state", headers = mapOf(HttpHeaders.IF_NONE_MATCH to etag))
        notModified.status.assert().isEqualTo(304)
        notModified.headers.assertDefaultSecurityHeaders()
        notModified.headers.getFirst(HttpHeaders.CACHE_CONTROL).assert().isEqualTo(EntityTags.CACHE_CONTROL)

        val manifest = node.get("/wow/manifest")
        manifest.status.assert().isEqualTo(200)
        manifest.headers.assertDefaultSecurityHeaders()
        manifest.headers.getFirst(HttpHeaders.CACHE_CONTROL).assert().isEqualTo(EntityTags.CACHE_CONTROL)
        // A command's answer is kept by no cache without being told: nothing is added to it.
        added.headers.getFirst(HttpHeaders.CACHE_CONTROL).assert().isNull()

        val openApi = node.get("/wow/openapi")
        openApi.status.assert().isEqualTo(200)
        openApi.headers.assertDefaultSecurityHeaders()
        openApi.headers.getFirst(HttpHeaders.CACHE_CONTROL).assert().isEqualTo(EntityTags.CACHE_CONTROL)

        val rejected = node.post("/shop/cart/c-1/checkout", """{"note":"closed"}""")
        rejected.status.assert().isEqualTo(422)
        rejected.headers.assertDefaultSecurityHeaders()

        val unauthenticated = node.get("/shop/cart/c-1/state", user = null)
        unauthenticated.status.assert().isEqualTo(401)
        unauthenticated.headers.assertDefaultSecurityHeaders()
        unauthenticated.headers.getFirst(HttpHeaders.CACHE_CONTROL).assert().isEqualTo(EntityTags.CACHE_CONTROL)
        // An unknown path of the routes themselves asks for credentials as their known ones do.
        node.get("/shop/no-such-route", user = null).status.assert().isEqualTo(401)

        val refusedByFilter = node.post("/shop/cart/c-1/add-item", "{}", headers = mapOf("Wow-Unknown" to "1"))
        refusedByFilter.status.assert().isEqualTo(400)
        refusedByFilter.headers.assertDefaultSecurityHeaders()

        val notFound = node.get("/shop/no-such-route")
        notFound.status.assert().isEqualTo(404)
        notFound.headers.assertDefaultSecurityHeaders()
    }

    @Test
    fun `public SSE streams should emit default security headers without altering event-stream framing`() {
        val node = HttpNode()
        val result = node.client.post()
            .uri("/shop/cart/c-sse/add-item")
            .header("X-User", "alice")
            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
            .header(HttpHeaders.ACCEPT, MediaType.TEXT_EVENT_STREAM_VALUE)
            .bodyValue("""{"sku":"pen","quantity":1}""")
            .exchange()
            .expectStatus().isOk
            .expectBody(String::class.java)
            .returnResult()
        result.responseHeaders.contentType!!.isCompatibleWith(MediaType.TEXT_EVENT_STREAM).assert().isTrue()
        result.responseHeaders.assertDefaultSecurityHeaders()
        result.responseBody!!.assert().contains("event:")
    }

    @Test
    fun `fallback routes and global error handler should emit default security headers`() {
        val fallback = WebTestClient.bindToRouterFunction(wowFallbackRoutes(cartManifest(), headerCallers)).build()
        val missed = fallback.get().uri("/shop/missing").header("X-User", "alice").answer()
        missed.status.assert().isEqualTo(404)
        missed.headers.assertDefaultSecurityHeaders()
        missed.headers.getFirst("Cache-Control").assert().isEqualTo("private, no-cache")
        // Which routes a context has is an authenticated caller's to ask, as the documents that list them.
        fallback.get().uri("/shop/missing").answer().status.assert().isEqualTo(401)

        val appRoutes = coRouter {
            GET("/app/boom") { throw IllegalStateException("internal failure") }
        }
        val globalClient = WebTestClient.bindToServer(
            HttpHandlerConnector(
                WebHttpHandlerBuilder.webHandler(RouterFunctions.toWebHandler(appRoutes))
                    .exceptionHandler(GlobalErrors(cartManifest()))
                    .build(),
            ),
        ).build()
        val boom = globalClient.get().uri("/app/boom").answer()
        boom.status.assert().isEqualTo(500)
        boom.headers.assertDefaultSecurityHeaders()
        val noResource = globalClient.get().uri("/other/missing").answer()
        noResource.status.assert().isEqualTo(404)
        noResource.headers.assertDefaultSecurityHeaders()
        // A problem of a read is its caller's as Wow's own are; HEAD is a read as GET is, POST is none.
        listOf(boom, noResource, globalClient.head().uri("/other/missing").answer()).forEach {
            it.headers.getFirst(HttpHeaders.CACHE_CONTROL).assert().isEqualTo(EntityTags.CACHE_CONTROL)
        }
        globalClient.post().uri("/other/missing").answer().headers.getFirst(HttpHeaders.CACHE_CONTROL).assert().isNull()
    }

    @Test
    fun `explicit security headers on a response should be preserved while missing defaults are filled`() {
        val customRouter = coRouter {
            GET("/custom") {
                ServerResponse.ok()
                    .header(SecurityHeaders.FRAME_OPTIONS, "SAMEORIGIN")
                    .header(HttpHeaders.CACHE_CONTROL, "public, max-age=60")
                    .header(SecurityHeaders.CONTENT_SECURITY_POLICY, "default-src 'self'")
                    .bodyValueAndAwait("ok")
            }
        }.filter(PublicRequests.of(ErrorStatuses(cartManifest()), WowHttpOptions()))

        val client = WebTestClient.bindToRouterFunction(customRouter).build()
        val result = client.get()
            .uri("/custom")
            .exchange()
            .expectStatus().isOk
            .expectBody(String::class.java)
            .returnResult()
        val headers = result.responseHeaders
        headers.getFirst(SecurityHeaders.FRAME_OPTIONS).assert().isEqualTo("SAMEORIGIN")
        headers.getFirst(HttpHeaders.CACHE_CONTROL).assert().isEqualTo("public, max-age=60")
        headers.getFirst(SecurityHeaders.CONTENT_SECURITY_POLICY).assert().isEqualTo("default-src 'self'")
        headers.getFirst(SecurityHeaders.CONTENT_TYPE_OPTIONS)
            .assert()
            .isEqualTo(SecurityHeaders.CONTENT_TYPE_OPTIONS_VALUE)
        headers.getFirst(SecurityHeaders.REFERRER_POLICY)
            .assert()
            .isEqualTo(SecurityHeaders.REFERRER_POLICY_VALUE)

        val base = ServerResponse.ok().header(SecurityHeaders.REFERRER_POLICY, "strict-origin").build().block()!!
        val wrapped = SecurityHeaders.wrap(base)
        SecurityHeaders.wrap(wrapped).assert().isSameAs(wrapped)
        val wrappedHeaders = wrapped.headers()
        wrappedHeaders.getFirst(SecurityHeaders.REFERRER_POLICY).assert().isEqualTo("strict-origin")
        wrappedHeaders.getFirst(SecurityHeaders.CONTENT_TYPE_OPTIONS)
            .assert()
            .isEqualTo(SecurityHeaders.CONTENT_TYPE_OPTIONS_VALUE)
        wrappedHeaders.getFirst(SecurityHeaders.FRAME_OPTIONS)
            .assert()
            .isEqualTo(SecurityHeaders.FRAME_OPTIONS_VALUE)
        wrappedHeaders.getFirst(SecurityHeaders.CONTENT_SECURITY_POLICY)
            .assert()
            .isEqualTo(SecurityHeaders.CONTENT_SECURITY_POLICY_VALUE)
    }
}
