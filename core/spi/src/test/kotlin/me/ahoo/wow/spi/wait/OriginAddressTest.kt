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

package me.ahoo.wow.spi.wait

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * An origin's address is a host and a port and nothing else (#7788): the target of a call, or the node that reads a
 * record, posts the wait's signals there in its own name, so a wait whose origin names anything else is refused or left
 * out where it is read, and never dialled.
 */
class OriginAddressTest {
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
            // An IPv6 literal scoped to an interface a URI's zone reads: by number, or by a name of letters, digits,
            // `.` and `_`, as a host's own address may be written.
            "[fe80:0:0:0:0:0:0:1%2]:9191",
            "[fe80::1%en0]:9191",
            "[fe80::1%eth0.100]:9191",
            "[fe80::1%enp0s31f6]:9191",
            "[fe80::1%wlan_0]:9191",
            "[fe80::1%utun4]:9191",
        ],
    )
    fun `a host and a port should be an origin's address`(address: String) {
        Origin.isAddress(address).assert().isTrue()
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            // The issue's: a path and a query after the port.
            "10.0.0.9:6379/x?",
            "10.0.0.9:6379/",
            "10.0.0.9:6379/wow/internal/signals",
            "10.0.0.9:6379?to=x",
            "10.0.0.9:6379#x",
            // User info, which a URI reads before the host.
            "user@10.0.0.9:6379",
            "user:secret@10.0.0.9:6379",
            "@10.0.0.9:6379",
            // A scheme of its own.
            "http://10.0.0.9:6379",
            // No port, or none that listens.
            "10.0.0.9",
            "10.0.0.9:",
            "[::1]",
            "10.0.0.9:0",
            "10.0.0.9:65536",
            "10.0.0.9:-1",
            ":9191",
            // A bare IPv6 literal, whose colons cannot be told from the port's.
            "::1:9191",
            "fd00::7:41234",
            // Whitespace and control characters.
            "a b:9191",
            " 10.0.0.9:9191",
            "10.0.0.9:9191 ",
            "10.0.0.9:9191\n",
            "10.0.0.9:9191\r\nX-Injected: 1",
            "10.0.0.9\t:9191",
            "10.0.0.9:9191\u0000",
            // A zone naming an interface with a `-` or a space, which a URI reads as no host.
            "[fe80::1%br-1a2b3c]:9191",
            "[fe80::1%vEthernet (WSL)]:9191",
            // No DNS name: an underscore, a character outside ASCII, an escape.
            "my_host:9191",
            "hôst:9191",
            "h%41:9191",
            "",
        ],
    )
    fun `anything else should not be an origin's address`(address: String) {
        Origin.isAddress(address).assert().isFalse()
    }

    @Test
    fun `a log line should name the wait, node and service without their control characters, nor the address`() {
        val origin = Origin("basket\r\nWARN forged", "basket-1\u0000\t", "user:secret@10.0.0.9:6379/x?")
        origin.logged("w-1\n").assert().isEqualTo("wait w-1 of node basket-1 of service basketWARN forged")
    }
}
