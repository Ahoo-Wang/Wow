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

import kotlinx.coroutines.launch
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.internal.InternalHttp
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.cluster.ForwardCommand
import me.ahoo.wow.runtime.health.HealthStatus
import me.ahoo.wow.runtime.health.NodeHealth
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spring.boot.node.RoutesScope
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import tools.jackson.databind.node.JsonNodeFactory
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * A fatal [VirtualMachineError] thrown on the owner side of a forwarded cluster command outside the aggregate
 * executor must be recorded on the host node's `NodeFatals`, moving liveness `DOWN` and stepping out of lease
 * ownership whether the HTTP sender stays connected or disconnects (#11179).
 */
class HostForwardFatalTest {
    class ForwardFault {
        val failure = AtomicReference<(() -> Unit)?>(null)
    }

    @Configuration(proxyBeanMethods = false)
    class ForwardFaultConfiguration {
        @Bean
        fun forwardFault(): ForwardFault = ForwardFault()

        @Bean
        fun forwardFaultObserver(fault: ForwardFault): Observer = object : Observer {
            override fun resuming(trace: Map<String, String>): CoroutineContext {
                fault.failure.get()?.invoke()
                return EmptyCoroutineContext
            }
        }
    }

    private fun forwardBytes(): ByteArray = ClusterCodec.encode(
        ForwardCommand(
            command = CommandWire(
                type = "open-account",
                id = "c-fatal-1",
                requestId = "r-fatal-1",
                ref = AggregateType("bank", "account").ref("t", "acc-1"),
                body = JsonNodeFactory.instance.objectNode().put("owner", "alice"),
            ),
            deadline = System.currentTimeMillis() + 10_000,
        ),
    )

    private fun awaitUntil(timeoutMs: Long = 10_000, description: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!condition() && System.nanoTime() < deadline) {
            Thread.sleep(20)
        }
        condition().assert().describedAs(description).isTrue()
    }

    @Test
    fun `a fatal error on a forwarded command with connected caller moves host liveness DOWN and steps out of leases`() {
        startHost(
            sources = listOf(HostTestApp::class.java, ForwardFaultConfiguration::class.java),
        ).use { host ->
            val node = host.node
            val health = host.context.getBean(NodeHealth::class.java)
            val ownerships = node.contexts.values.map { it.ownership }
            awaitUntil(description = "node owns partitions before fatal") {
                ownerships.isNotEmpty() && ownerships.all { it.owned.isNotEmpty() }
            }
            health.liveness().status.assert().isEqualTo(HealthStatus.UP)

            host.context.getBean(ForwardFault::class.java).failure.set {
                throw OutOfMemoryError("connected forward oom")
            }
            val uri = URI.create("http://127.0.0.1:${host.internalPort}${InternalHttp.FORWARD_PATH}")
            runCatching {
                InternalHttp.client().send(
                    HttpRequest.newBuilder(uri)
                        .header("Content-Type", InternalHttp.JSON)
                        .header(WowHeaders.SERVICE, "bank-service")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(forwardBytes()))
                        .build(),
                    HttpResponse.BodyHandlers.ofByteArray(),
                )
            }

            awaitUntil(description = "node records fatal from connected forward") { node.fatals.isFatal }
            node.fatals.first!!.component.assert().isEqualTo(Component.NODE)
            node.fatals.first!!.name.assert().isEqualTo("routes")
            node.fatals.first!!.error.assert().isEqualTo(OutOfMemoryError::class.java.name)
            health.liveness().status.assert().isEqualTo(HealthStatus.DOWN)
            awaitUntil(description = "node steps out of all lease ownerships") {
                ownerships.all { it.owned.isEmpty() } && health.readiness().status == HealthStatus.DOWN
            }
        }
    }

    @Test
    fun `a fatal error on a forwarded command after caller disconnects moves host liveness DOWN and steps out of leases`() {
        startHost(
            sources = listOf(HostTestApp::class.java, ForwardFaultConfiguration::class.java),
        ).use { host ->
            val node = host.node
            val health = host.context.getBean(NodeHealth::class.java)
            val ownerships = node.contexts.values.map { it.ownership }
            awaitUntil(description = "node owns partitions before fatal") {
                ownerships.isNotEmpty() && ownerships.all { it.owned.isNotEmpty() }
            }

            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            host.context.getBean(ForwardFault::class.java).failure.set {
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
                throw OutOfMemoryError("disconnected forward oom")
            }

            val body = forwardBytes()
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", host.internalPort), 2_000)
                val raw = buildString {
                    append("POST ${InternalHttp.FORWARD_PATH} HTTP/1.1\r\n")
                    append("Host: 127.0.0.1\r\n")
                    append("Content-Type: ${InternalHttp.JSON}\r\n")
                    append("${WowHeaders.SERVICE}: bank-service\r\n")
                    append("Content-Length: ${body.size}\r\n")
                    append("Connection: close\r\n\r\n")
                }
                socket.getOutputStream().apply {
                    write(raw.toByteArray())
                    write(body)
                    flush()
                }
                entered.await(10, TimeUnit.SECONDS).assert().describedAs("forward entered observer.resuming").isTrue()
            }
            // Give Reactor Netty a moment to observe the peer TCP close before releasing the fatal error.
            Thread.sleep(100)
            release.countDown()

            awaitUntil(description = "node records fatal from disconnected forward") { node.fatals.isFatal }
            node.fatals.first!!.component.assert().isEqualTo(Component.NODE)
            node.fatals.first!!.name.assert().isEqualTo("routes")
            node.fatals.first!!.error.assert().isEqualTo(OutOfMemoryError::class.java.name)
            health.liveness().status.assert().isEqualTo(HealthStatus.DOWN)
            awaitUntil(description = "node steps out of all lease ownerships") {
                ownerships.all { it.owned.isEmpty() } && health.readiness().status == HealthStatus.DOWN
            }
        }
    }

    @Test
    fun `a host with dataset BFF upstreams configured uses the single node-wired RoutesScope bean`() {
        startHost(
            "wow.bff.datasets.upstreams.ordering" to "http://127.0.0.1:8080",
        ).use { host ->
            val scopes = host.context.getBeansOfType(RoutesScope::class.java)
            scopes.size.assert().isEqualTo(1)
            val routes = scopes.values.single()
            routes.scope.launch { throw OutOfMemoryError("routes scope oom") }
            awaitUntil(description = "single RoutesScope records fatal on host node") { host.node.fatals.isFatal }
            host.node.fatals.first!!.component.assert().isEqualTo(Component.NODE)
            host.node.fatals.first!!.name.assert().isEqualTo("routes")
        }
    }
}
