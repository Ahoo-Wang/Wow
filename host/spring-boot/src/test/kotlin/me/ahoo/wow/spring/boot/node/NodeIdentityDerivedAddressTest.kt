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

import io.mockk.every
import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spring.boot.WowProperties
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.mock.env.MockEnvironment
import java.net.Inet6Address
import java.net.InetAddress

/**
 * The address a node advertises when neither `wow.internal.host` nor `wow.node.address` names one, derived from the
 * address this host's name resolves to (#7788): always an IP literal, held to what the node's peers dial, so a scoped
 * IPv6 literal whose zone names an interface with a `-` or a space stops the start, naming what was derived and why. A
 * development profile advertises `127.0.0.1` and is not affected.
 */
class NodeIdentityDerivedAddressTest {
    private fun environment(vararg profiles: String) = MockEnvironment()
        .withProperty("spring.application.name", "app")
        .apply { setActiveProfiles(*profiles) }

    private fun properties(block: WowProperties.() -> Unit = {}) =
        WowProperties().apply { internal.port = 9300 }.apply(block)

    /** A link-local IPv6 address this host's name resolves to, written with [zone] as its interface's name. */
    private fun scoped(zone: String): InetAddress = mockk<Inet6Address> {
        every { hostAddress } returns "fe80:0:0:0:0:0:0:1%$zone"
        every { hostName } returns "node-1"
        every { address } returns LINK_LOCAL
        every { isAnyLocalAddress } returns false
        every { isLoopbackAddress } returns false
        every { isSiteLocalAddress } returns false
        every { isLinkLocalAddress } returns true
    }

    @ParameterizedTest
    @ValueSource(strings = ["en0", "eth0.100", "enp0s31f6", "wlan_0", "utun4"])
    fun `a derived scoped address whose zone a URI reads should be advertised in brackets`(zone: String) {
        NodeIdentity.of(properties(), environment("prod"), scoped(zone)).address.assert()
            .isEqualTo("[fe80:0:0:0:0:0:0:1%$zone]:9300")
    }

    @Test
    fun `a derived scoped address of a numbered zone should be advertised in brackets`() {
        val numbered = Inet6Address.getByAddress("node-1", LINK_LOCAL, 2)
        NodeIdentity.of(properties(), environment("prod"), numbered).address.assert()
            .isEqualTo("[fe80:0:0:0:0:0:0:1%2]:9300")
    }

    @ParameterizedTest
    @ValueSource(strings = ["br-1a2b3c", "vEthernet (WSL)"])
    fun `a derived address the peers cannot dial should stop the start, naming it and why it was derived`(
        zone: String
    ) {
        val failure = assertThrows<WowConfigurationException> {
            NodeIdentity.of(properties(), environment("prod"), scoped(zone))
        }
        failure.key.assert().isEqualTo("wow.internal.host")
        failure.value.assert().isNull()
        failure.message.assert().contains("fe80:0:0:0:0:0:0:1%$zone")
            .contains("neither wow.internal.host nor wow.node.address is set")
        failure.fix.assert().contains("wow.internal.host", "wow.node.address")
    }

    @ParameterizedTest
    @ValueSource(strings = ["0.0.0.0", "::"])
    fun `a derived address for a host bound on every interface should stop the start, naming the wildcard`(
        wildcard: String,
    ) {
        val failure = assertThrows<WowConfigurationException> {
            NodeIdentity.of(properties { internal.host = wildcard }, environment("prod"), scoped("br-1a2b3c"))
        }
        failure.key.assert().isEqualTo("wow.internal.host")
        failure.value.assert().isEqualTo(wildcard)
        failure.message.assert().contains("binds every interface")
    }

    @Test
    fun `a development node should advertise the loopback address, whatever this host's name resolves to`() {
        NodeIdentity.of(properties(), environment("dev"), scoped("br-1a2b3c")).address.assert()
            .isEqualTo("127.0.0.1:9300")
    }

    @Test
    fun `a named address should be taken whatever this host's name resolves to`() {
        NodeIdentity.of(properties { node.address = "10.0.0.1:9191" }, environment("prod"), scoped("br-1a2b3c"))
            .address.assert().isEqualTo("10.0.0.1:9191")
        NodeIdentity.of(properties { internal.host = "10.0.0.1" }, environment("prod"), scoped("br-1a2b3c"))
            .address.assert().isEqualTo("10.0.0.1:9300")
    }

    private companion object {
        val LINK_LOCAL = byteArrayOf(0xFE.toByte(), 0x80.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1)
    }
}
