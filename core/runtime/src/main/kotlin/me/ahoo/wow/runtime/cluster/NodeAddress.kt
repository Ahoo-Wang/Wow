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

import me.ahoo.wow.api.annotation.InternalWowApi
import java.net.URI
import java.net.URISyntaxException

/**
 * A node's internal address as its members read it ([me.ahoo.wow.spi.subscription.Member.address]) and the internal
 * port's clients join it into a URI: `host:port`, an IPv6 literal in brackets (RFC 3986), `[::1]:9090`, so that a
 * colon of the host is never read as the port's. The one place an address is built from a host and a port, its
 * host read back, or its shape checked ([isAddress]); everywhere else an address is compared as it is.
 */
@InternalWowApi
object NodeAddress {
    /** [host] and [port] as an address: `host:port`, `[ipv6]:port`. A host already in brackets stays as it is. */
    fun of(host: String, port: Int): String = "${literal(host)}:$port"

    /** The host of [address], `host:port` or `[ipv6]:port`, without the brackets of an IPv6 literal. */
    fun hostOf(address: String): String =
        if (address.startsWith("[")) {
            address.substringAfter('[').substringBefore(']')
        } else {
            address.substringBeforeLast(':')
        }

    /**
     * Whether [address] is the internal address of a node: a host and a port and nothing else, `host:port`, which the
     * internal port's clients join into `http://<address><path>` and dial. The host is a DNS name, an IPv4 literal or
     * an IPv6 literal in brackets (`[::1]`, RFC 3986), the port one from 1 to 65535. No path, query or fragment, no
     * user info, no scheme, no whitespace or control character, no bare IPv6 literal (whose colons a URI cannot tell
     * from the port's): a node posts signals and forwards there in its own name, and whatever follows the port would
     * choose what it posts to (#7788). This holds an address's shape, not whose it is: which hosts a node may reach is
     * the network's to restrict.
     */
    fun isAddress(address: String): Boolean = try {
        val uri = URI("http://$address")
        // Nothing before the host or after the port: the authority is the whole address.
        uri.rawAuthority == address && uri.rawUserInfo == null && uri.host != null && uri.port in 1..MAX_PORT
    } catch (_: URISyntaxException) {
        false
    }

    /** [host] as a URI writes it: an IPv6 literal in brackets. */
    private fun literal(host: String): String = if (':' in host && !host.startsWith("[")) "[$host]" else host

    /** The highest TCP port. */
    private const val MAX_PORT = 65_535
}

internal fun requireAddress(address: String): String {
    require(address.isNotBlank()) { "A node has an internal address." }
    return address
}

internal fun fixedAddress(address: String): () -> String {
    requireAddress(address)
    return { address }
}
