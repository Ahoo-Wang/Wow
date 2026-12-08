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
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.http.route.ServiceRoutes
import me.ahoo.wow.kernel.route.RouteRequest
import me.ahoo.wow.kernel.route.ServiceRouteHandler
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.ServiceRouteAuthorizer
import me.ahoo.wow.spi.auth.Authorization
import org.junit.jupiter.api.Test

/**
 * Command, read, and service-route authorizers share one [Authorization] type and one denial-code rule (#8562):
 * giving the same [Authorization.Denied] with an application code to each produces the exact same problem response.
 */
class AuthorizationParityTest {
    private val summaryRoute = ServiceRouteManifest(
        name = "summary",
        route = RouteManifest("GET", "/$CONTEXT/summary"),
    )

    private val summaryHandler = object : ServiceRouteHandler {
        override val context: String = CONTEXT
        override val name: String = "summary"
        override suspend fun handle(call: RouteCall, request: RouteRequest): Any = mapOf("ok" to true)
    }

    private fun manifest(): Manifest {
        val base = queryManifest()
        val context = base.contexts.single()
        return base.copyWith(contexts = listOf(context.copyWith(routes = listOf(summaryRoute))))
    }

    private fun assertSameProblem(denial: Authorization.Denied, expectedStatus: Int, expectedTitle: String? = null) {
        val manifest = manifest()
        val node = HttpNode(
            manifest = manifest,
            authorizer = CommandAuthorizer { _, _ -> denial },
            serviceRoutes = ServiceRoutes(
                handlers = listOf(summaryHandler),
                authorizers = listOf(ServiceRouteAuthorizer { _, _ -> denial }),
            ),
            queries = {
                val engine = QueryEngine.Builder(manifest)
                    .snapshots(InMemoryQueryStorage())
                    .readAuthorizers(listOf(ReadAuthorizer { _, _ -> denial }))
                    .build()
                HttpQueries.of(engine, displayShared = true)
            },
        )

        val command = node.post("/$CONTEXT/cart/c-1/add-item", """{"sku":"s-1","quantity":1}""")
        val snapshotQuery = node.post(
            "/$CONTEXT/cart/${QueryRoutes.SNAPSHOT}/query",
            """{"kind":"list","filter":{"op":"match-all"}}""",
        )
        val describe = node.get("/$CONTEXT/cart/${QueryRoutes.SNAPSHOT}/query")
        val stateRead = node.get("/$CONTEXT/cart/c-1/state")
        val serviceRoute = node.get("/$CONTEXT/summary")

        val answers = listOf(command, snapshotQuery, describe, stateRead, serviceRoute)
        answers.forEach { answer ->
            answer.status.assert().withFailMessage { answer.body.toString() }.isEqualTo(expectedStatus)
            val body = checkNotNull(answer.body)
            body["code"].asString().assert().isEqualTo(denial.code)
            body["detail"].asString().assert().isEqualTo(denial.message)
            if (expectedTitle != null) {
                body["title"].asString().assert().isEqualTo(expectedTitle)
            }
        }
        val titles = answers.map { it.body!!["title"].asString() }
        titles.distinct().assert().hasSize(1)
    }

    @Test
    fun `an undeclared application denial code answers identically across commands, reads and service routes`() {
        assertSameProblem(
            denial = Authorization.Denied.of("Only clerks may access.", "shop.clerks-only"),
            expectedStatus = 422,
        )
    }

    @Test
    fun `a context-declared application denial code answers identically across commands, reads and service routes`() {
        assertSameProblem(
            denial = Authorization.Denied.of("Only clerks may access.", CART_EMPTY),
            expectedStatus = 409,
            expectedTitle = "The cart has no item.",
        )
    }
}
