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

package me.ahoo.wow.spring.boot.node

import me.ahoo.test.asserts.assert
import me.ahoo.wow.http.internal.InternalHttp
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spring.boot.WowProperties
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.mock.env.MockEnvironment
import java.net.InetAddress
import java.net.http.HttpRequest
import java.util.concurrent.atomic.AtomicInteger

/** The node's internal address as the host builds it: an IPv6 host in brackets, as its peers' clients need it. */
class NodeIdentityTest {
    private val environment = MockEnvironment().withProperty("spring.application.name", "shop")

    private fun identity(host: String? = null, port: Int = 9191, address: String? = null): NodeIdentity =
        NodeIdentity.of(
            WowProperties().apply {
                internal.host = host
                internal.port = port
                node.address = address
            },
            environment,
        )

    @Test
    fun `an IPv6 internal host should be advertised in brackets, and bound bare`() {
        val identity = identity(host = "::1")
        identity.address.assert().isEqualTo("[::1]:9191")
        identity.bindHost.assert().isEqualTo("::1")
        // The address the peers forward commands and send wait signals to.
        val uri = InternalHttp.uri(identity.address!!, InternalHttp.FORWARD_PATH)
        HttpRequest.newBuilder(uri).build().uri().port.assert().isEqualTo(9191)
    }

    @Test
    fun `a port the system chooses should give an IPv6 host's address in brackets too`() {
        val identity = identity(host = "::1", port = 0)
        identity.address.assert().isNull()
        identity.addressAt(41234).assert().isEqualTo("[::1]:41234")
        identity(host = "127.0.0.1", port = 0).addressAt(41234).assert().isEqualTo("127.0.0.1:41234")
    }

    @Test
    fun `an IPv4 host and a configured address should be advertised as they are`() {
        identity(host = "127.0.0.1").address.assert().isEqualTo("127.0.0.1:9191")
        val named = identity(address = "ordering-0.ordering.shop.svc:9191")
        named.address.assert().isEqualTo("ordering-0.ordering.shop.svc:9191")
        named.bindHost.assert().isEqualTo("ordering-0.ordering.shop.svc")
        identity(address = "[::1]:9191").bindHost.assert().isEqualTo("::1")
    }

    @Test
    fun `a configured address that is a bare IPv6 literal should fail, naming the bracketed form`() {
        val failure = assertThrows<WowConfigurationException> { identity(address = "::1:9191") }
        failure.key.assert().isEqualTo("wow.node.address")
        failure.fix.assert().contains("[::1]:9191")
    }

    /**
     * #7042: an address without a port (which the other nodes would join as `http://host`, port 80), with port 0 or one
     * past 65535, which nothing listens on, started the node, which advertised it.
     */
    @Test
    fun `a configured address with no port that listens should fail, naming the key and the port's range`() {
        listOf("127.0.0.1", "127.0.0.1:0", "127.0.0.1:99999").forEach { address ->
            val failure = assertThrows<WowConfigurationException> { identity(address = address) }
            failure.key.assert().isEqualTo("wow.node.address")
            failure.value.assert().isEqualTo(address)
            failure.fix.assert().contains("1 to 65535")
        }
    }

    /**
     * #7788: an address with more than a host and a port, which the other nodes refuse as a wait's origin and never
     * dial: a path or a query after the port, user info before the host, a host that is no DNS name.
     */
    @Test
    fun `a configured address with more than a host and a port should fail, naming the key`() {
        listOf("10.0.0.5:9191/", "10.0.0.9:6379/x?", "user@10.0.0.5:9191", "my_host:9191").forEach { address ->
            val failure = assertThrows<WowConfigurationException> { identity(address = address) }
            failure.key.assert().isEqualTo("wow.node.address")
            // User info, a path or a query may hold a credential: such an address is refused without its value (#7640).
            failure.value.assert().isEqualTo(address.takeIf { it == "my_host:9191" })
        }
    }

    @Test
    fun `an internal host that is no host the other nodes reach should fail, naming the key, whatever the port`() {
        listOf(9191, 0).forEach { port ->
            val failure = assertThrows<WowConfigurationException> { identity(host = "my_host", port = port) }
            failure.key.assert().isEqualTo("wow.internal.host")
            failure.value.assert().isEqualTo("my_host")
            failure.fix.assert().contains("wow.node.address")
        }
    }

    @Test
    fun `an internal host beside a configured address should allow valid bind hosts and refuse credentials`() {
        listOf("0.0.0.0", "::", "127.0.0.1", "::1", "internal.local").forEach { bindHost ->
            val resolved = identity(host = bindHost, address = "node:9191")
            resolved.address.assert().isEqualTo("node:9191")
            resolved.bindHost.assert().isEqualTo(bindHost)
        }
        val secret = "s3cret"
        listOf("admin:$secret@node", "node/path?token=$secret", "node#$secret").forEach { invalid ->
            val failure = assertThrows<WowConfigurationException> {
                identity(host = invalid, address = "node:9191")
            }
            failure.key.assert().isEqualTo("wow.internal.host")
            failure.value.assert().isNull()
            failure.reason.assert().doesNotContain(secret)
        }
    }

    private fun named(service: String?, application: String?): NodeIdentity = NodeIdentity.of(
        WowProperties().apply {
            this.service = service
            internal.host = "127.0.0.1"
        },
        MockEnvironment().apply { application?.let { setProperty("spring.application.name", it) } },
    )

    @Test
    fun `the service's key should be the property that named it, a blank one naming nothing`() {
        named(null, "shop").let { it.service to it.serviceKey }.assert()
            .isEqualTo("shop" to "spring.application.name")
        named(" ", "shop").serviceKey.assert().isEqualTo("spring.application.name")
        named("ordering", "shop").let { it.service to it.serviceKey }.assert()
            .isEqualTo("ordering" to "wow.service")
        assertThrows<WowConfigurationException> { named(null, " ") }.reason.assert()
            .isEqualTo("The service has no name.")
        assertThrows<WowConfigurationException> { named(null, null) }.key.assert().isEqualTo("wow.service")
        // A name no node can state is refused under the key that gave it.
        assertThrows<WowConfigurationException> { named(null, "a shop") }.key.assert()
            .isEqualTo("spring.application.name")
    }

    @Test
    fun `local host resolution is skipped when node id and address or dev profile decide identity (#9809)`() {
        val calls = AtomicInteger(0)
        val probe: () -> InetAddress = {
            calls.incrementAndGet()
            InetAddress.getByAddress("node-a", byteArrayOf(10, 0, 0, 5))
        }
        val devEnv = MockEnvironment().withProperty("spring.application.name", "shop")
            .apply { setActiveProfiles("dev") }
        val prodEnv = MockEnvironment().withProperty("spring.application.name", "shop")
            .apply { setActiveProfiles("prod") }

        NodeIdentity.of(
            WowProperties().apply {
                node.id = "pod-0"
                internal.host = "10.0.0.5"
            },
            prodEnv,
            probe,
        ).bindHost.assert().isEqualTo("10.0.0.5")
        NodeIdentity.of(
            WowProperties().apply {
                node.id = "pod-0"
                node.address = "10.0.0.5:9191"
            },
            prodEnv,
            probe,
        ).also {
            it.host.assert().isEqualTo("10.0.0.5")
            it.bindHost.assert().isEqualTo("10.0.0.5")
        }
        NodeIdentity.of(
            WowProperties().apply {
                node.id = "pod-0"
                internal.host = "0.0.0.0"
                node.address = "10.0.0.5:9191"
            },
            prodEnv,
            probe,
        ).also {
            it.host.assert().isEqualTo("10.0.0.5")
            it.bindHost.assert().isEqualTo("0.0.0.0")
        }
        NodeIdentity.of(WowProperties().apply { node.id = "dev-0" }, devEnv, probe).host.assert().isEqualTo("127.0.0.1")
        calls.get().assert().isEqualTo(0)

        // Outside development without explicit host or address, local resolution runs once and is cached.
        val derived = NodeIdentity.of(WowProperties(), prodEnv, probe)
        derived.host.assert().isEqualTo("10.0.0.5")
        derived.node.assert().startsWith("node-a-")
        calls.get().assert().isEqualTo(1)
    }
}
