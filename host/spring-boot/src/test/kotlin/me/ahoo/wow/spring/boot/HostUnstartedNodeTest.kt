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

package me.ahoo.wow.spring.boot

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.internal.InternalPort
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.spring.boot.node.WowLifecycles
import org.junit.jupiter.api.Test
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * #7310: the host serves the internal port before it starts the node ([WowLifecycles.INTERNAL_SERVER_PHASE] precedes
 * [WowLifecycles.NODE_PHASE]). A call that lands on the internal port in between is refused as a node on standby
 * refuses one, since the node holds no lease yet nor knows whether it is on standby; once the node has started, the
 * same call is admitted. The window is held on the test's side, by a lifecycle of the phase between the two.
 */
class HostUnstartedNodeTest {
    /** Holds the host's start between its internal port and its node, until the test lets it go on ([closing]). */
    class Window(private val port: InternalPort, private val node: ServiceNode) : SmartLifecycle {
        @Volatile
        private var running = false

        override fun start() {
            node.state.assert().isEqualTo(ServiceNode.State.NEW)
            opened.complete(port.boundPort)
            closing.await(30, TimeUnit.SECONDS)
            running = true
        }

        override fun stop() {
            running = false
        }

        override fun isRunning(): Boolean = running

        override fun getPhase(): Int = WowLifecycles.INTERNAL_SERVER_PHASE + 1
    }

    @Configuration(proxyBeanMethods = false)
    class WindowConfiguration {
        @Bean
        fun window(port: InternalPort, node: ServiceNode): Window = Window(port, node)
    }

    /** A call of an account's opening on the internal port at [port], from the ledger service: its status and code. */
    private fun call(port: Int, owner: String): Pair<Int, String?> {
        val root = Causation("root-1", "ledger/(0)/l-1@1")
        val context = CallContext("call-$owner", Caller.DEFAULT_TENANT, Scope("dave"), root)
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/bank/account/open-account"))
            .header("Content-Type", "application/json")
            .header(WowHeaders.SERVICE, "ledger-service")
            .header(WowHeaders.CALL, CallHeaders.format(context))
            .POST(HttpRequest.BodyPublishers.ofString("""{"owner":"$owner"}"""))
            .build()
        val response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
        val code = response.body().takeIf { it.isNotBlank() }?.let { JsonMapper.builder().build().readTree(it)["code"] }
        return response.statusCode() to code?.asString()
    }

    @Test
    fun `a call on the internal port before the node started is refused as on standby, and admitted once it has`() {
        val starting = CompletableFuture.supplyAsync {
            startHost(sources = listOf(HostTestApp::class.java, WindowConfiguration::class.java))
        }
        try {
            // The internal port is up and the node has not started: nothing of the call is decided.
            val port = opened.get(30, TimeUnit.SECONDS)
            call(port, "early").assert().isEqualTo(503 to FrameworkCodes.NODE_STANDBY)

            closing.countDown()
            val host = starting.get(60, TimeUnit.SECONDS)
            host.node.state.assert().isEqualTo(ServiceNode.State.RUNNING)
            call(port, "late").first.assert().isEqualTo(200)
        } finally {
            closing.countDown()
            starting.get(60, TimeUnit.SECONDS).close()
        }
    }

    private companion object {
        /** The internal port, once the window holds the start between it and the node. */
        val opened = CompletableFuture<Int>()

        /** Lets the host's start go on past the window. */
        val closing = CountDownLatch(1)
    }
}
