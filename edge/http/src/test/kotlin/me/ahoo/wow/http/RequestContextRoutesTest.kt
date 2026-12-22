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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.reactor.ReactorContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.client.ForwardedHeaders
import me.ahoo.wow.http.bff.DatasetDirectoryFetcher
import me.ahoo.wow.http.bff.FederatedDatasetBffOptions
import me.ahoo.wow.http.bff.federatedDatasetBffRoutes
import me.ahoo.wow.query.policy.QueryPolicy
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.spi.auth.Authorization
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.server.CoWebFilter
import org.springframework.web.server.WebFilter
import reactor.core.publisher.Mono
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * What the host's filters state about a request is there for whatever decides on it, however it is answered: a request
 * answered as an event stream runs apart from its handler, in the routes' own scope, and reads the same context.
 */
class RequestContextRoutesTest {
    /** An element of a host's own filter, which the edge knows nothing of. */
    private class HostElement(val value: String) : AbstractCoroutineContextElement(HostElement) {
        companion object Key : CoroutineContext.Key<HostElement>
    }

    /** What a decision reads of the request: the credential headers, the Reactor context, and the host's element. */
    private data class Seen(val forwarded: Map<String, String>?, val reactor: String?, val host: String?)

    private val seen = CopyOnWriteArrayList<Seen>()

    private suspend fun look() {
        val context = currentCoroutineContext()
        seen += Seen(
            context[ForwardedHeaders]?.headers,
            context[ReactorContext]?.context?.getOrDefault<String>(REACTOR_KEY, null),
            context[HostElement]?.value,
        )
    }

    /** The host's filters: elements beside the request's dispatcher, and a key of its Reactor context. */
    private val hostFilter = WebFilter { exchange, chain ->
        exchange.attributes[CoWebFilter.COROUTINE_CONTEXT_ATTRIBUTE] =
            Dispatchers.Unconfined + ForwardedHeaders(CREDENTIAL) + HostElement("host")
        chain.filter(exchange).contextWrite { it.put(REACTOR_KEY, "reactor") }
    }

    private fun client(routes: RouterFunction<ServerResponse>): WebTestClient =
        WebTestClient.bindToRouterFunction(routes).webFilter<WebTestClient.RouterFunctionSpec>(hostFilter).build()

    private val commands = client(
        HttpNode(
            authorizer = CommandAuthorizer { _, _ ->
                look()
                Authorization.Allowed
            },
        ).routes,
    )

    private val queries = client(
        QueryNode(
            policies = listOf(
                QueryPolicy { _, _ ->
                    look()
                    MatchAllFilter
                },
            ),
            readAuthorizer = ReadAuthorizer { _, _ ->
                look()
                Authorization.Allowed
            },
        ).also { it.save("c-1") }.http.routes,
    )

    private fun row(name: String, client: WebTestClient, path: String, body: String, accept: MediaType) =
        DynamicTest.dynamicTest("$name as $accept") {
            seen.clear()
            client.post().uri(path).header("X-User", "alice")
                .accept(accept).contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                .exchange().expectStatus().isOk.expectBody().returnResult()
            seen.toSet().assert().containsExactly(Seen(CREDENTIAL, "reactor", "host"))
        }

    @TestFactory
    fun `a decision reads the request's whole context, whatever the request is answered as`(): List<DynamicTest> =
        listOf(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM).flatMap { accept ->
            listOf(
                row("a command", commands, "/shop/cart/c-1/add-item", """{"sku":"apple"}""", accept),
                row("a list without positions", queries, "/shop/cart/snapshot/query", LIMITED, accept),
                row("a resumable list", queries, "/shop/cart/snapshot/query", RESUMABLE, accept),
                row("a list of events", queries, "/shop/cart/events/query", RESUMABLE, accept),
            )
        }

    @Test
    fun `the dataset proxy's call to its upstream reads the request's Reactor context`() {
        val read = CopyOnWriteArrayList<String>()
        val upstream = WebClient.builder().filter { _, _ ->
            Mono.deferContextual { context ->
                read += context.getOrDefault(REACTOR_KEY, "none")!!
                Mono.just(ClientResponse.create(HttpStatus.OK).body("[]").build())
            }
        }.build()
        val routes = federatedDatasetBffRoutes(
            FederatedDatasetBffOptions(mapOf("ordering" to URI.create("http://ordering.test"))),
            DatasetDirectoryFetcher { _, _, _, _ -> emptyList() },
            upstream,
        )
        client(routes).get().uri("/api/datasets/ordering/wow/dataset/shop/orders/query")
            .exchange().expectStatus().isOk.expectBody().returnResult()
        read.assert().containsExactly("reactor")
    }

    private companion object {
        const val REACTOR_KEY = "host.user"
        val CREDENTIAL = mapOf("Authorization" to "Bearer alice")
        const val LIMITED = """{"kind":"list","filter":{"op":"match-all"},"limit":10,""" +
            """"sort":[{"field":"state.items","direction":"desc"}]}"""
        const val RESUMABLE = """{"kind":"list","filter":{"op":"match-all"}}"""
    }
}
