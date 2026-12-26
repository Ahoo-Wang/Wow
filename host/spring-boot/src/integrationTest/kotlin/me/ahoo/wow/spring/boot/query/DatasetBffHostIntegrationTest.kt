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

@file:OptIn(InternalWowApi::class)

package me.ahoo.wow.spring.boot.query

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.DevelopmentHeaders
import me.ahoo.wow.client.AccessResolveClient
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.startHost
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * The host's dataset [DatasetBffAutoConfiguration] against an upstream over HTTP, and
 * [RemoteDatasetAccessSourceResolver]'s fail-closed decisions.
 */
class DatasetBffHostIntegrationTest {
    @Test
    fun `a BFF host lists an upstream's datasets and proxies their queries`() {
        val server = startUpstreamServer()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            startHost(
                "wow.log.partitions" to 2,
                "wow.bff.datasets.prefix" to "/bff/datasets",
                "wow.bff.datasets.upstreams.retail" to baseUrl,
                "wow.bff.datasets.timeout" to "10s",
                "wow.bff.datasets.connect-timeout" to "3s",
                sources = listOf(HostTestApp::class.java),
            ).use { host ->
                val t1 = mapOf(DevelopmentHeaders.USER to "reader", DevelopmentHeaders.TENANT to "t1")
                val directory = host.get("/wow/dataset?tag=retail", t1)
                directory.status.assert().isEqualTo(OK)
                directory.body!!["datasets"].values().map { it["name"].asString() }.toList()
                    .assert().contains("shop.orders")
                directory.body!!["datasets"].first()["path"].asString()
                    .assert().startsWith("/bff/datasets/retail/")

                val proxied = host.get("/bff/datasets/retail/wow/dataset/shop/orders/query", t1)
                proxied.status.assert().isEqualTo(OK)
                proxied.body!!["proxied"].asBoolean().assert().isTrue()
            }
        } finally {
            server.stop(0)
            (server.executor as? ExecutorService)?.shutdownNow()
        }
    }

    @Test
    fun `RemoteDatasetAccessSourceResolver propagates allowed predicates and fails closed on deny, omission, and errors`(): Unit =
        runBlocking {
            val customerType = AggregateType("crm", "customer")
            val source = QueryDatasetAccessSource(
                alias = "cust",
                aggregate = customerType,
                role = DatasetAccessSourceRole.LEFT,
                mode = DatasetJoinAccessMode.MASK_COLUMNS,
                accessColumnPrefix = "__access_cust_",
                rawAccessColumn = "__access_cust__raw",
                dependentColumns = setOf("tier"),
            )
            val caller = Caller.of(subject = "alice", tenantId = "t1")
            val nextStatus = AtomicReference(OK)
            val nextBody = AtomicReference("")
            val authServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext("/wow/internal/access/resolve") { exchange ->
                    val bytes = nextBody.get().toByteArray(StandardCharsets.UTF_8)
                    exchange.responseHeaders.add(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    exchange.sendResponseHeaders(nextStatus.get(), bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }
                start()
            }
            try {
                val baseUri = URI.create("http://127.0.0.1:${authServer.address.port}")
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build().use { http ->
                    fun newResolver(): RemoteDatasetAccessSourceResolver = RemoteDatasetAccessSourceResolver(
                        AccessResolveClient(
                            service = "host-it",
                            endpoints = { _, _ -> baseUri },
                            identityHeaders = { mapOf(HttpHeaders.AUTHORIZATION to "Bearer it-token") },
                            httpClient = http,
                        ),
                    )

                    nextStatus.set(OK)
                    nextBody.set(
                        """{"results":[{"aggregate":"crm.customer","authorized":true,""" +
                            """"predicate":{"type":"allowed"},"policyVersion":"v1","ttlSeconds":0}]}""",
                    )
                    val allowed = newResolver().resolve(caller, source, QueryType.LIST)
                    allowed.authorized.assert().isTrue()
                    allowed.predicate.assert().isSameAs(AccessPredicate.Allowed)

                    nextBody.set(
                        """{"results":[{"aggregate":"crm.customer","authorized":false,""" +
                            """"policyVersion":"v1","ttlSeconds":0}]}""",
                    )
                    val denied = newResolver().resolve(caller, source, QueryType.COUNT)
                    denied.authorized.assert().isFalse()
                    denied.denyCode.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                    denied.undecided.assert().isFalse()

                    nextBody.set("""{"results":[]}""")
                    val missing = newResolver().resolve(caller, source, QueryType.LIST)
                    missing.authorized.assert().isFalse()
                    missing.denyCode.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
                    missing.undecided.assert().isTrue()

                    nextStatus.set(503)
                    nextBody.set("""{"code":"wow.peer.unavailable","title":"down"}""")
                    val failed = newResolver().resolve(caller, source, QueryType.LIST)
                    failed.authorized.assert().isFalse()
                    failed.denyCode.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
                    failed.undecided.assert().isTrue()
                }
            } finally {
                authServer.stop(0)
            }
        }

    private fun startUpstreamServer(): HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newCachedThreadPool()
        createContext("/wow/dataset") { exchange ->
            exchange.use {
                val path = it.requestURI.rawPath
                val bytes = if (path == "/wow/dataset") {
                    WowJson.mapper.writeValueAsBytes(
                        mapOf(
                            "datasets" to listOf(
                                mapOf(
                                    "name" to "shop.orders",
                                    "context" to "shop",
                                    "dataset" to "orders",
                                    "title" to "Upstream Orders",
                                    "tags" to listOf("retail"),
                                    "path" to "/wow/dataset/shop/orders/query",
                                ),
                            ),
                        ),
                    )
                } else {
                    """{"proxied":true,"path":"$path"}""".toByteArray(StandardCharsets.UTF_8)
                }
                it.responseHeaders.add(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                it.sendResponseHeaders(OK, bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        start()
    }

    private companion object {
        const val OK = 200
    }
}
