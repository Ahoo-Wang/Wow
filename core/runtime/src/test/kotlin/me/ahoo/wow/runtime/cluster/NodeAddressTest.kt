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

package me.ahoo.wow.runtime.cluster

import me.ahoo.test.asserts.assert
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI

/**
 * A node's internal address is `host:port`, an IPv6 literal in brackets, read back to the host it was built of
 * (RFC 3986), and checked by [NodeAddress.isAddress] (#7788).
 */
class NodeAddressTest {
    @ParameterizedTest
    @CsvSource(
        "::1, 9191, [::1]:9191",
        "fd00:0:0:0:0:0:0:7, 41234, [fd00:0:0:0:0:0:0:7]:41234",
        "[::1], 9191, [::1]:9191",
        "127.0.0.1, 9191, 127.0.0.1:9191",
        "ordering-0.ordering.shop.svc, 9191, ordering-0.ordering.shop.svc:9191",
    )
    fun `an address built of a host and a port should round-trip, and be a URI's authority`(
        host: String,
        port: Int,
        address: String,
    ) {
        NodeAddress.of(host, port).assert().isEqualTo(address)
        NodeAddress.hostOf(address).assert().isEqualTo(host.removePrefix("[").removeSuffix("]"))
        NodeAddress.isAddress(address).assert().isTrue()
        val uri = URI("http://$address/wow/internal/forward")
        uri.port.assert().isEqualTo(port)
        uri.host.removePrefix("[").removeSuffix("]").assert().isEqualTo(NodeAddress.hostOf(address))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "10.0.0.7:9191",
            "127.0.0.1:1",
            "127.0.0.1:65535",
            "localhost:9090",
            "node-1:9090",
            "ordering-0.ordering.shop.svc:9191",
            "ordering-0.ordering.shop.svc.:9191",
            "[::1]:9191",
            "[fd00:0:0:0:0:0:0:7]:41234",
            "[::ffff:10.0.0.1]:9191",
            "[fe80:0:0:0:0:0:0:1%2]:9191",
            "[fe80::1%en0]:9191",
            "[fe80::1%eth0.100]:9191",
            "[fe80::1%enp0s31f6]:9191",
            "[fe80::1%wlan_0]:9191",
            "[fe80::1%utun4]:9191",
        ],
    )
    fun `a host and a port should be a node's internal address`(address: String) {
        NodeAddress.isAddress(address).assert().isTrue()
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "10.0.0.9:6379/x?",
            "10.0.0.9:6379/",
            "10.0.0.9:6379/wow/internal/signals",
            "10.0.0.9:6379?to=x",
            "10.0.0.9:6379#x",
            "user@10.0.0.9:6379",
            "user:secret@10.0.0.9:6379",
            "@10.0.0.9:6379",
            "http://10.0.0.9:6379",
            "10.0.0.9",
            "10.0.0.9:",
            "[::1]",
            "10.0.0.9:0",
            "10.0.0.9:65536",
            "10.0.0.9:-1",
            ":9191",
            "::1:9191",
            "fd00::7:41234",
            "a b:9191",
            " 10.0.0.9:9191",
            "10.0.0.9:9191 ",
            "10.0.0.9:9191\n",
            "10.0.0.9:9191\r\nX-Injected: 1",
            "10.0.0.9\t:9191",
            "10.0.0.9:9191\u0000",
            "[fe80::1%br-1a2b3c]:9191",
            "[fe80::1%vEthernet (WSL)]:9191",
            "my_host:9191",
            "hôst:9191",
            "h%41:9191",
            "",
        ],
    )
    fun `anything else should not be a node's internal address`(address: String) {
        NodeAddress.isAddress(address).assert().isFalse()
    }
}
