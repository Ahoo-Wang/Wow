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

package me.ahoo.wow.platform.console

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.wire.DevelopmentHeaders
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.test.server.Answer
import me.ahoo.wow.test.server.WowHttp
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.net.ServerSocket
import java.util.UUID

/**
 * The shared console `/view-store/...` relay against the view store service of this build ([ViewStoreService]):
 * what it forwards (the method, path, query and body, the caller's `Wow-*` identity, scope and wait, `If-Match`), what
 * it passes back unchanged (the service's answers and refusals), and what it hides (the service's URL). The relay's
 * timeouts and a stalled stream are held by `ConsoleViewStoreRoutesTest`, against a server that stalls on purpose.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ConsoleViewStoreRelayIntegrationTest {
    private val service = ViewStoreService.start()
    private val node = startConsole(service.url)
    private val console: WowHttp = node.http

    @AfterAll
    fun close() {
        node.close()
        service.close()
    }

    /** The console relay host with its relay on, to [upstreamUrl]. */
    private fun startConsole(upstreamUrl: String) = startConsoleRelay(
        "wow.console.view-store.enabled" to true,
        "wow.console.view-store.upstream-url" to upstreamUrl,
    )

    private fun definition(): String = "orders-${UUID.randomUUID()}"

    private fun create(http: WowHttp, who: Map<String, String>, definition: String): Answer =
        http.post(VIEWS, """{"definitionId":"$definition","title":"Orders","config":$RECORD}""", who)

    private fun list(http: WowHttp, who: Map<String, String>, definition: String): List<String> = http.post(
        VIEW_QUERY,
        """{"kind":"list","filter":{"op":"eq","field":"state.definitionId","value":"$definition"}}""",
        who,
    ).assertOk().json["list"].values().map { it["aggregateId"].asString() }

    /** The relay's answer is the service's own: the status, the content type, and the problem's code and detail. */
    private fun Answer.assertSameAs(direct: Answer): Answer {
        status.assert().isEqualTo(direct.status)
        header(CONTENT_TYPE).assert().isEqualTo(direct.header(CONTENT_TYPE))
        json["code"].asString().assert().isEqualTo(direct.json["code"].asString())
        json["detail"].asString().assert().isEqualTo(direct.json["detail"].asString())
        return this
    }

    @Test
    fun `console-config should name the relay on at the console's own path, never the service's URL`() {
        val answer = console.get(CONFIG).assertOk()
        answer.json["viewStore"]["enabled"].asBoolean().assert().isTrue()
        answer.json["viewStore"]["basePath"].asString().assert().isEmpty()
        answer.text.assert().doesNotContain(service.url.substringAfter("//"))
    }

    @Test
    fun `a view created through the relay should be read back through it as the service answers it`() {
        val definition = definition()
        val id = create(console, ALICE, definition).assertOk().json["ref"]["id"].asString()
        val single = """{"kind":"single","filter":{"op":"id","value":"$id"}}"""
        val relayed = console.post(VIEW_QUERY, single, ALICE).assertOk()
        relayed.json["ownerId"].asString().assert().isEqualTo("alice")
        relayed.json["state"]["title"].asString().assert().isEqualTo("Orders")
        relayed.text.assert().isEqualTo(service.http.post(VIEW_QUERY, single, ALICE).assertOk().text)
    }

    @Test
    fun `the caller's user, owner and tenant should reach the service, and its refusals come back unchanged`() {
        val definition = definition()
        val id = create(console, ALICE, definition).assertOk().json["ref"]["id"].asString()
        list(console, ALICE, definition).assert().containsExactly(id)
        list(console, BOB, definition).assert().isEmpty()
        list(console, ALICE_ELSEWHERE, definition).assert().isEmpty()
        val rename = "/view-store/view/$id/rename-view"
        console.post(rename, """{"title":"Mine"}""", BOB)
            .assertSameAs(service.http.post(rename, """{"title":"Mine"}""", BOB))
            .status.assert().isEqualTo(NOT_FOUND)
    }

    @Test
    fun `If-Match should reach the service, which refuses a stale version through the relay as it does itself`() {
        val id = create(console, ALICE, definition()).assertOk().json["ref"]["id"].asString()
        val rename = "/view-store/view/$id/rename-view"
        console.post(rename, """{"title":"Renamed"}""", ALICE + ifMatch(1)).assertOk()
            .json["version"].asInt().assert().isEqualTo(2)
        console.post(rename, """{"title":"Late"}""", ALICE + ifMatch(1))
            .assertSameAs(service.http.post(rename, """{"title":"Late"}""", ALICE + ifMatch(1)))
            .status.assert().isEqualTo(PRECONDITION_FAILED)
    }

    @Test
    fun `the caller's roles, scope and wait should reach the service`() {
        val definition = definition()
        val id = create(console, ALICE, definition).assertOk().json["ref"]["id"].asString()
        val share = "/view-store/view/$id/share-view"
        // Sharing takes the shared writer's role, which Alice is not sent with here.
        console.post(share, "{}", ALICE).assertSameAs(service.http.post(share, "{}", ALICE))
            .status.assert().isEqualTo(FORBIDDEN)
        list(console, SHARED_BOB, definition).assert().isEmpty()
        // With the role, and waiting until the view moved to (shared): Bob sees it in the shared scope at once.
        console.post(share, "{}", ALICE_SHARING + MOVED).assertOk()
        list(console, SHARED_BOB, definition).assert().containsExactly(id)
        list(console, ALICE, definition).assert().isEmpty()
    }

    @Test
    fun `GET capabilities should relay caller permissions and private no-cache header unchanged`() {
        val directMember = service.http.get(CAPABILITIES, ALICE).assertOk()
        val relayedMember = console.get(CAPABILITIES, ALICE).assertOk()
        relayedMember.text.assert().isEqualTo(directMember.text)
        relayedMember.header(CACHE_CONTROL).assert().contains("private").contains("no-cache")
        relayedMember.json["available"].asBoolean().assert().isTrue()
        relayedMember.json["audiences"]["personal"]["create"].asBoolean().assert().isTrue()
        relayedMember.json["audiences"]["shared"]["create"].asBoolean().assert().isFalse()

        val directShared = service.http.get(CAPABILITIES, ALICE_SHARING).assertOk()
        val relayedShared = console.get(CAPABILITIES, ALICE_SHARING).assertOk()
        relayedShared.text.assert().isEqualTo(directShared.text)
        relayedShared.json["audiences"]["shared"]["create"].asBoolean().assert().isTrue()
        relayedShared.json["changeAudience"].asBoolean().assert().isTrue()
    }

    @Test
    fun `an unreachable service should be answered 502 without its URL, and an unsafe path 400 without calling it`() {
        val closed = ServerSocket(0).use { it.localPort }
        startConsole("http://127.0.0.1:$closed").use {
            val http = it.http
            val answer = http.post(VIEW_QUERY, """{"kind":"list"}""", ALICE)
            answer.status.assert().isEqualTo(BAD_GATEWAY)
            answer.header(CONTENT_TYPE).assert().isEqualTo(PROBLEM_JSON)
            answer.json["detail"].asString().assert().isEqualTo("The view store service is unreachable.")
            answer.text.assert().doesNotContain(":$closed")
            // Refused before any call: a call would have answered 502.
            val unsafe = http.get("/view-store/%2e%2e/actuator/health", ALICE)
            unsafe.status.assert().isEqualTo(BAD_REQUEST)
            unsafe.json["detail"].asString().assert().isEqualTo("Invalid view store path.")
        }
    }

    private companion object {
        const val CONFIG = "/console-config.json"
        const val CAPABILITIES = "/view-store/capabilities"
        const val VIEWS = "/view-store/view/create-view"
        const val VIEW_QUERY = "/view-store/view/snapshot/query"
        const val RECORD =
            """{"kind":"record","filter":{"op":"and","children":[]},"sort":[],"table":{"columns":[{"field":"id"}]},"card":{"title":"id","fields":[]}}"""
        const val CONTENT_TYPE = "Content-Type"
        const val CACHE_CONTROL = "Cache-Control"
        const val PROBLEM_JSON = "application/problem+json"
        const val BAD_REQUEST = 400
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        const val PRECONDITION_FAILED = 412
        const val BAD_GATEWAY = 502

        /** The view store's development caller [user] of [tenant], with [roles], in its console application. */
        fun caller(user: String, tenant: String? = null, roles: String? = null): Map<String, String> = listOfNotNull(
            DevelopmentHeaders.USER to user,
            DevelopmentHeaders.OWNER to user,
            DevelopmentHeaders.APP to "orders-console",
            tenant?.let { DevelopmentHeaders.TENANT to it },
            roles?.let { DevelopmentHeaders.ROLES to it },
        ).toMap()

        fun ifMatch(version: Int): Map<String, String> = mapOf(WowHeaders.IF_MATCH to "\"$version\"")

        val ALICE = caller("alice")
        val ALICE_SHARING = caller("alice", roles = "view-store.shared-writer")
        val ALICE_ELSEWHERE = caller("alice", tenant = "tenant-2")
        val BOB = caller("bob")
        val SHARED_BOB = BOB + (WowHeaders.SCOPE to """owner="(shared)"""")
        val MOVED = mapOf(WowHeaders.WAIT to "handled(ViewAudienceSaga.onAudienceChanged)>snapshot")
    }
}
