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

package me.ahoo.wow.analytics.insights.server

import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.RouterFunctions
import org.springframework.web.reactive.function.server.ServerResponse
import reactor.netty.DisposableServer
import reactor.netty.http.server.HttpServer
import java.net.ServerSocket
import java.net.URI

/** Lightweight in-process Reactor Netty HTTP server stand-in for BFF unit tests (supports streaming and SSE). */
internal class TestUpstreamServer(routes: RouterFunction<ServerResponse>) : AutoCloseable {
    private val server: DisposableServer = HttpServer.create()
        .host("127.0.0.1")
        .port(0)
        .handle(ReactorHttpHandlerAdapter(RouterFunctions.toHttpHandler(routes)))
        .bindNow()

    val address: String
        get() = "127.0.0.1:${server.port()}"

    val baseUri: URI
        get() = URI.create("http://$address")

    override fun close() {
        server.disposeNow()
    }
}

/** Runs [block] with an ephemeral local port that actively refuses TCP connections. */
internal fun <T> withRefusingPort(block: (Int) -> T): T {
    val port = ServerSocket(0).use { it.localPort }
    return block(port)
}
