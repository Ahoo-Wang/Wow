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

import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.manifest.Manifest
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.mock.web.reactive.function.server.MockServerRequest
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.server.ServerRequest
import java.net.URI

/** The edges of the public routes: defaults, unreadable headers and the less common forms of the standard ones. */
class EdgeCasesTest {
    private val node = HttpNode()
    private val ref = AggregateType(CONTEXT, "cart").ref(TENANT, "c-1")

    private fun Answer.assertStatus(status: Int, code: String? = null): Answer {
        this.status.assert().isEqualTo(status)
        if (code != null) {
            body!!["code"].asString().assert().isEqualTo(code)
        }
        return this
    }

    private fun snapshot(scope: Scope) = runBlocking {
        node.snapshots.save(
            EventCodec().snapshotOf(cartModel, ref, Cart().apply { items = 1 }, 1, scope, 1L, 1L, appendId = "append-1")
        )
    }

    @Test
    fun `the defaults serve the anonymous caller and read no state`() {
        val client = WebTestClient.bindToRouterFunction(wowRoutes(cartManifest(), node.gateway)).build()
        client.post().uri("/shop/cart/c-1/add-item").header("Content-Type", "application/json")
            .bodyValue("""{"sku":"apple"}""").answer()
            .assertStatus(200).body!!["ref"]["tenantId"].asString().assert().isEqualTo(Caller.DEFAULT_TENANT)
        client.get().uri("/shop/cart/c-1/state").answer().assertStatus(404, FrameworkCodes.AGGREGATE_NOT_FOUND)
    }

    @Test
    fun `the anonymous resolver resolves every request to the anonymous caller`(): Unit = runBlocking {
        val request = mockk<ServerRequest>()
        CallerResolver.ANONYMOUS.resolve(request).assert().isEqualTo(Caller.ANONYMOUS)
        CallerResolver.ANONYMOUS.resolve(request).assert().isEqualTo(Caller.ANONYMOUS)
        CallerResolver.ANONYMOUS.toString().assert().isEqualTo("CallerResolver.ANONYMOUS")
    }

    @Test
    fun `an empty JSON body is an empty object`() {
        node.client.post().uri("/shop/cart/open-cart").header("X-User", "alice")
            .header("Content-Type", "application/json").bodyValue("").answer()
            .assertStatus(200).body!!["version"].asInt().assert().isEqualTo(1)
    }

    @Test
    fun `If-Match takes an entity tag, never a bare number`() {
        node.post("/shop/cart/c-1/add-item", """{"sku":"apple"}""").assertStatus(200)
        node.post("/shop/cart/c-1/add-item", """{"sku":"apple"}""", headers = mapOf(WowHeaders.IF_MATCH to "\"1\""))
            .assertStatus(200).body!!["version"].asInt().assert().isEqualTo(2)
        node.post("/shop/cart/c-1/add-item", """{"sku":"apple"}""", headers = mapOf(WowHeaders.IF_MATCH to "2"))
            .assertStatus(400, FrameworkCodes.REQUEST_MALFORMED).body!!.has("result").assert().isFalse()
    }

    @Test
    fun `a Content-Type or an Accept that does not parse is refused`() {
        node.client.post().uri("/shop/cart/c-1/add-item").header("X-User", "alice")
            .header("Content-Type", "json").answer()
            .assertStatus(415).body!!["detail"].asString().assert().isEqualTo("Content-Type does not parse.")
        node.client.post().uri("/shop/cart/c-1/add-item").header("X-User", "alice").header("Accept", "json")
            .header("Content-Type", "application/json").bodyValue("""{"sku":"apple"}""").answer()
            .assertStatus(406).body!!["detail"].asString().assert().isEqualTo("Accept does not parse.")
    }

    @Test
    fun `a state read answers JSON only`() {
        snapshot(Scope("alice"))
        node.get("/shop/cart/c-1/state", headers = mapOf("Accept" to "text/event-stream")).assertStatus(406)
        node.get("/shop/cart/c-1/state", headers = mapOf("Accept" to "application/*")).assertStatus(200)
    }

    /** A command's answer to a caller that sends [accept]: its status and its media type. */
    private fun commandAnswered(accept: String): Pair<Int, MediaType?> {
        val result = node.client.post().uri("/shop/cart/c-1/add-item").header("X-User", "alice")
            .header("Accept", accept).contentType(MediaType.APPLICATION_JSON).bodyValue("""{"sku":"apple"}""")
            .exchange().returnResult(String::class.java)
        return result.status.value() to result.responseHeaders.contentType?.let { MediaType(it.type, it.subtype) }
    }

    @Test
    fun `the Accept qualities decide between JSON and an event stream, and q=0 refuses a type`() {
        val json = 200 to MediaType.APPLICATION_JSON
        val stream = 200 to MediaType.TEXT_EVENT_STREAM
        commandAnswered("application/json, text/event-stream;q=0").assert().isEqualTo(json)
        commandAnswered("application/json, text/event-stream;q=0.5").assert().isEqualTo(json)
        commandAnswered("application/json;q=0.5, text/event-stream").assert().isEqualTo(stream)
        commandAnswered("application/json, text/event-stream").assert().isEqualTo(stream)
        // A wildcard alone never asks for a stream; a more specific range weighs a type over it.
        commandAnswered("*/*").assert().isEqualTo(json)
        commandAnswered("*/*;q=0, text/event-stream").assert().isEqualTo(stream)
        // Every type the route answers in refused: 406.
        commandAnswered("application/json;q=0, application/problem+json;q=0, text/event-stream;q=0").first.assert()
            .isEqualTo(406)
        commandAnswered("application/*;q=0, text/event-stream;q=0").first.assert().isEqualTo(406)
    }

    @Test
    fun `a state read weighs the most specific range of its Accept`() {
        snapshot(Scope("alice"))
        node.get("/shop/cart/c-1/state", headers = mapOf("Accept" to "application/*;q=0, application/json"))
            .assertStatus(200)
        // Of two ranges of a type, the one with parameters is the more specific, whichever comes first.
        node.get(
            "/shop/cart/c-1/state",
            headers = mapOf("Accept" to "application/json;q=0, application/json;charset=utf-8")
        )
            .assertStatus(200)
        node.get(
            "/shop/cart/c-1/state",
            headers = mapOf("Accept" to "*/*, application/json;q=0, application/problem+json;q=0")
        )
            .assertStatus(406)
    }

    @Test
    fun `If-None-Match takes a list, weak tags and any`() {
        snapshot(Scope("alice"))
        val current = node.get("/shop/cart/c-1/state").headers.eTag!!
        listOf("*", "W/$current", "\"7\", $current").forEach { tag ->
            node.get("/shop/cart/c-1/state", headers = mapOf("If-None-Match" to tag)).assertStatus(304)
                .headers.eTag.assert().isEqualTo(current)
        }
        node.get("/shop/cart/c-1/state", headers = mapOf("If-None-Match" to "\"7\", W/\"8\"")).assertStatus(200)
    }

    @Test
    fun `a reader in a space reads only the states of that space`() {
        val inHome = mapOf("X-Spaces" to "home", WowHeaders.SPACE to "home")
        snapshot(Scope("alice"))
        node.get("/shop/cart/c-1/state", headers = inHome).assertStatus(404, FrameworkCodes.AGGREGATE_NOT_FOUND)
    }

    @Test
    fun `a reader in a space reads the state of its space`() {
        runBlocking {
            node.snapshots.save(
                EventCodec().snapshotOf(
                    cartModel,
                    ref,
                    Cart(),
                    2,
                    Scope("alice", "home"),
                    1L,
                    2L,
                    appendId = "append-2",
                ),
            )
        }
        node.get("/shop/cart/c-1/state", headers = mapOf("X-Spaces" to "home", WowHeaders.SPACE to "home"))
            .assertStatus(200).body!!["spaceId"].asString().assert().isEqualTo("home")
        // A reader that names no space reads it too: Scope.NONE fields are not checked.
        node.get("/shop/cart/c-1/state").assertStatus(200)
        node.get("/shop/cart/c-1/state", user = "bob").assertStatus(404, FrameworkCodes.AGGREGATE_NOT_FOUND)
    }

    @Test
    fun `an SSE request refused at admission with If-Match is a problem`() {
        node.client.post().uri("/shop/cart/c-1/add-item").header("X-User", "alice")
            .header("Accept", "text/event-stream").header(WowHeaders.IF_MATCH, "\"0\"")
            .header("Content-Type", "application/json").bodyValue("""{"sku":1""").answer()
            .assertStatus(400, FrameworkCodes.COMMAND_MALFORMED)
    }

    @Test
    fun `wowFallbackRoutes on an empty manifest builds and routes no request`() {
        val fallback = wowFallbackRoutes(Manifest(), CallerResolver { Caller.ANONYMOUS })
        val request = MockServerRequest.builder().uri(URI("/any/path")).build()
        fallback.route(request).block().assert().isNull()
    }
}
