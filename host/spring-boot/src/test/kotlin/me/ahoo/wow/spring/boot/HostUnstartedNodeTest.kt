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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.internal.InternalPort
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.spring.boot.node.WowLifecycles
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.context.ApplicationContext
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * #7310: the host serves the internal port before it starts the node ([WowLifecycles.INTERNAL_SERVER_PHASE] precedes
 * [WowLifecycles.NODE_PHASE]), and its public port only after the node ([WowLifecycles.PUBLIC_SERVER_PHASE]). In
 * between, a command on any open path is refused `wow.node.starting`, as one a node that is closing refuses, since the
 * node has not decided whether it is on standby nor readied its stores and topics; once the node has started, the same
 * command is admitted.
 * The window is held on the test's side, by a lifecycle of the phase between the internal port and the node.
 */
class HostUnstartedNodeTest {
    /** Holds the host's start between its internal port and its node, until the test lets it go on ([closing]). */
    class Window(private val context: ApplicationContext) : SmartLifecycle {
        @Volatile
        private var running = false

        override fun start() {
            context.getBean(ServiceNode::class.java).state.assert().isEqualTo(ServiceNode.State.NEW)
            opened.complete(context)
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
        fun window(context: ApplicationContext): Window = Window(context)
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

    /** Whether something listens at [port] on the loopback. */
    private fun listening(port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 1_000) }
        true
    } catch (_: java.io.IOException) {
        false
    }

    @Test
    fun `a command before the node started is refused as starting on every open path, and admitted once it has`() {
        val public = ServerSocket(0).use { it.localPort }
        val starting = CompletableFuture.supplyAsync {
            startHost(
                "server.port" to public,
                sources = listOf(HostTestApp::class.java, WindowConfiguration::class.java),
            )
        }
        try {
            val context = opened.get(30, TimeUnit.SECONDS)
            val internal = context.getBean(InternalPort::class.java).boundPort
            val commands = context.getBean(CommandClient::class.java).of(Caller.ofService("host-test"))
            // The public port is not open yet: the host starts it after the node.
            listening(public).assert().isFalse()
            // The internal port is: a peer's call is refused, nothing of it decided.
            call(internal, "early").assert().isEqualTo(503 to FrameworkCodes.NODE_STARTING)
            // So is the application's own command through the in-process client.
            assertThrows<WowProblemException> {
                runBlocking { commands.wait(CommandRequest.of(OpenAccount("early"))) }
            }.let {
                it.code.assert().isEqualTo(FrameworkCodes.NODE_STARTING)
                it.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
            }

            closing.countDown()
            val host = starting.get(60, TimeUnit.SECONDS)
            host.node.state.assert().isEqualTo(ServiceNode.State.RUNNING)
            call(internal, "late").first.assert().isEqualTo(200)
            runBlocking { commands.wait(CommandRequest.of(OpenAccount("late"))) }.status.assert()
                .isEqualTo(CommandResult.Status.SUCCEEDED)
            host.post("/bank/account/open-account", """{"owner":"public"}""").status.assert().isEqualTo(200)
        } finally {
            closing.countDown()
            starting.get(60, TimeUnit.SECONDS).close()
        }
    }

    private companion object {
        /** The host's context, once the window holds its start between the internal port and the node. */
        val opened = CompletableFuture<ApplicationContext>()

        /** Lets the host's start go on past the window. */
        val closing = CountDownLatch(1)
    }
}
