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

package me.ahoo.wow.http.bff

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.http.MediaType
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.server.HandlerStrategies
import org.springframework.web.reactive.function.server.ServerRequest
import reactor.core.publisher.Mono
import java.io.IOException
import java.net.URI
import java.time.Duration

/** Upstream name validation and fatal JVM error propagation on [FederatedDatasetBff]. */
class FederatedDatasetBffHardeningTest {
    @Test
    fun `upstream names outside RFC 3986 unreserved characters or dot segments are refused at construction`() {
        val base = URI.create("http://127.0.0.1:8080")
        listOf("", ".", "..", "a%b", "a?b", "a;b", "a#b", "a/b", "a\\b", "a b", "目录").forEach { bad ->
            val failure = assertThrows<IllegalArgumentException> {
                FederatedDatasetBffOptions(mapOf(bad to base))
            }
            failure.message.assert().describedAs(bad).contains(bad)
        }
        val valid = FederatedDatasetBffOptions(mapOf("catalog-1_a.b~2" to base))
        valid.upstreams.keys.assert().containsExactly("catalog-1_a.b~2")
    }

    @Test
    fun `BFF proxy propagates fatal JVM errors instead of translating to 503`() {
        val options = FederatedDatasetBffOptions(mapOf("live" to URI.create("http://upstream.test")))
        val oomClient = WebClient.builder()
            .exchangeFunction { Mono.error(OutOfMemoryError("bff-proxy-oom")) }
            .build()
        val request = ServerRequest.create(
            MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/datasets/live/wow/dataset/shop/orders/query")
                    .accept(MediaType.APPLICATION_JSON),
            ),
            HandlerStrategies.withDefaults().messageReaders(),
        )
        val proxyFatal = assertThrows<OutOfMemoryError> {
            federatedDatasetBffRoutes(options, webClient = oomClient)
                .route(request).flatMap { it.handle(request) }
                .block(Duration.ofSeconds(5))
        }
        proxyFatal.message.assert().isEqualTo("bff-proxy-oom")

        // Control: IOException on proxy still answers 503.
        val ioClient = WebClient.builder()
            .exchangeFunction { Mono.error(IOException("upstream down")) }
            .build()
        val control = federatedDatasetBffRoutes(options, webClient = ioClient)
            .route(request).flatMap { it.handle(request) }
            .block(Duration.ofSeconds(5))!!
        control.statusCode().value().assert().isEqualTo(503)
    }

    @Test
    fun `BFF directory listing propagates wrapped fatal JVM errors instead of translating to 503`() {
        val options = FederatedDatasetBffOptions(mapOf("live" to URI.create("http://upstream.test")))
        val listRouter = federatedDatasetBffRoutes(
            options = options,
            fetcher = DatasetDirectoryFetcher { _, _, _, _ ->
                throw IllegalStateException("wrapped", OutOfMemoryError("bff-list-oom"))
            },
        )
        val request = ServerRequest.create(
            MockServerWebExchange.from(
                MockServerHttpRequest.get("/wow/dataset").accept(MediaType.APPLICATION_JSON),
            ),
            HandlerStrategies.withDefaults().messageReaders(),
        )
        val listFatal = assertThrows<OutOfMemoryError> {
            listRouter.route(request).flatMap { it.handle(request) }
                .block(Duration.ofSeconds(5))
        }
        listFatal.message.assert().isEqualTo("bff-list-oom")
    }
}
