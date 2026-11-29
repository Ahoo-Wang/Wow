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
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.read.QueryApi
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.http.route.ServiceRoutes
import me.ahoo.wow.kernel.route.RouteRequest
import me.ahoo.wow.kernel.route.ServiceRouteHandler
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.copyWith
import org.junit.jupiter.api.Test
import org.springframework.http.HttpMethod

/**
 * #7331: a `POST` that executes a command or a service route takes `Content-Type: application/json` with no body
 * too, refused 415 as a body with no type is (#7215). A browser sends a `POST` cross-site without a preflight, with the
 * user's cookies and no type when it has no body; the route would read the empty body as an empty object. The other
 * methods always get a preflight, so a body-less `DELETE`, `PUT` or `PATCH` stays as it was.
 */
class PostContentTypeTest {
    private val node = HttpNode()

    private fun Answer.assertRefused(what: String) {
        status.assert().withFailMessage { body.toString() }.isEqualTo(415)
        contentType.assert().isEqualTo("application/problem+json")
        body!!["detail"].asString().assert()
            .isEqualTo("$what is sent with Content-Type application/json or application/*+json; none was given.")
    }

    private fun HttpNode.send(method: HttpMethod, path: String): Answer =
        client.method(method).uri(path).header("X-User", "alice").answer()

    @Test
    fun `a body-less POST of a command with no Content-Type should be 415 and the command not run`() {
        node.post("/shop/cart/c-1/add-item", """{"sku":"apple"}""").status.assert().isEqualTo(200)
        node.post("/shop/cart/c-1/checkout", body = null, type = null).assertRefused("A command")
        node.commands.assert().hasSize(1)
        node.post("/shop/cart/c-1/checkout", body = null).status.assert().isEqualTo(200)
        node.commands.assert().hasSize(2)
    }

    @Test
    fun `a body-less POST of a lifecycle command with no Content-Type should be 415, a body-less DELETE not`() {
        node.post("/shop/cart/c-1/add-item", """{"sku":"apple"}""").status.assert().isEqualTo(200)
        node.send(HttpMethod.DELETE, "/shop/cart/c-1").status.assert().isEqualTo(200)
        node.post("/shop/cart/c-1/wow.lifecycle.restore-aggregate", body = null, type = null)
            .assertRefused("A command")
        node.post("/shop/cart/c-1/wow.lifecycle.restore-aggregate", body = null).status.assert().isEqualTo(200)
    }

    @Test
    fun `a body-less POST of a job command with no Content-Type should be 415`() {
        val report = ScheduleJob("report", ScheduleRule.Cron("0 0 9 * * *"), JobScope.TENANT)
        val jobs = HttpNode(jobs = listOf(report), authorizer = operatorsOnly)
        val path = "/shop/schedule/report/wow.schedule.disable-job"
        val tenantLevel = mapOf("X-Tenant-Level" to "true")
        jobs.post(
            "/shop/schedule/report/wow.schedule.enable-job",
            """{"job":"report","rule":{"timeZone":"Asia/Shanghai"}}""",
            user = OPERATOR,
            headers = tenantLevel,
        ).status.assert().isEqualTo(200)
        jobs.post(path, body = null, user = OPERATOR, headers = tenantLevel, type = null).assertRefused("A command")
        jobs.post(path, body = null, user = OPERATOR, headers = tenantLevel).status.assert().isEqualTo(200)
    }

    @Test
    fun `a body-less POST of a service route with no Content-Type should be 415, a body-less PUT or DELETE not`() {
        val routes = HttpNode(
            manifest = cartManifest().let { manifest ->
                manifest.copyWith(
                    contexts = listOf(
                        manifest.contexts.single().copyWith(
                            routes = listOf("POST", "PUT", "DELETE").map { method ->
                                ServiceRouteManifest(method.lowercase(), RouteManifest(method, "/$CONTEXT/marks"))
                            } + ServiceRouteManifest(
                                "putNote",
                                RouteManifest("PUT", "/$CONTEXT/notes"),
                                request = Manifest.refSchema("Note"),
                            ),
                        ),
                    ),
                )
            },
            serviceRoutes = ServiceRoutes(
                listOf("post", "put", "delete", "putNote").map(::handler),
                emptyList(),
                mockk<CommandClient>(relaxed = true),
                mockk<QueryApi>(relaxed = true),
            ),
        )
        routes.post("/$CONTEXT/marks", body = null, type = null).assertRefused("A POST to a service route")
        handled.assert().isEmpty()
        routes.post("/$CONTEXT/marks", body = null).status.assert().isEqualTo(204)
        routes.send(HttpMethod.PUT, "/$CONTEXT/marks").status.assert().isEqualTo(204)
        routes.send(HttpMethod.DELETE, "/$CONTEXT/marks").status.assert().isEqualTo(204)
        // A body a PUT carries is JSON, as before (#7215).
        fun note(type: String) = routes.client.put().uri("/$CONTEXT/notes").header("X-User", "alice")
            .header("Content-Type", type).bodyValue("""{"text":"a"}""").answer()
        val plain = note("text/plain")
        plain.status.assert().isEqualTo(415)
        plain.body!!["detail"].asString().assert().startsWith("A route's body is sent as application/json")
        note("application/json").status.assert().isEqualTo(204)
        handled.assert().containsExactly("post", "put", "delete", "putNote")
    }

    private val handled = mutableListOf<String>()

    private fun handler(name: String) = object : ServiceRouteHandler {
        override val context: String = CONTEXT
        override val name: String = name
        override suspend fun handle(call: RouteCall, request: RouteRequest): Any? {
            handled += name
            return null
        }
    }
}
