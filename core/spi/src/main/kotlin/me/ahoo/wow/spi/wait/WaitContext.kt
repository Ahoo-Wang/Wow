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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.wire.WaitWire
import java.net.URI
import java.net.URISyntaxException

/**
 * The node a wait started on: its [service], its [node] id and its internal [address] (`host:port` of the internal
 * signal entry, never the public one), in the order a membership record names them. A signal goes straight to it, not through a load balancer.
 * Every reader of an origin from a wire asks whether its address is one ([isAddress]).
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
class Origin @InternalWowApi constructor(val service: String, val node: String, val address: String) {
    init {
        require(node.isNotBlank()) { "An origin names its node." }
        require(service.isNotBlank()) { "An origin names its service." }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is Origin && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String = "Origin(service=$service, node=$node, address=$address)"

    private fun valueFields(): List<Any?> = listOf(service, node, address)

    /**
     * The wait [waitId] of this origin as a log line names it: the wait, the node and the service, never the address,
     * which may be any text, user info among it. Each is text a record or a call gave, so a control character in it, a
     * line break that would forge a log line among them, is left out (#7788).
     */
    @InternalWowApi
    fun logged(waitId: String): String =
        "wait ${waitId.printable()} of node ${node.printable()} of service ${service.printable()}"

    companion object {
        /** What a log line says of an origin whose address is no host and port ([isAddress]). */
        @InternalWowApi
        const val NO_ADDRESS: String = "its origin names no host and port as its address"

        /** An Origin of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        fun of(service: String, node: String, address: String): Origin = Origin(service, node, address)

        /**
         * Whether [address] is one an origin names, the internal address of a node: a host and a port and nothing else,
         * `host:port`, which the internal port's clients join into `http://<address><path>` and dial. The host is a DNS
         * name, an IPv4 literal or an IPv6 literal in brackets (`[::1]`, RFC 3986), the port one from 1 to 65535. No
         * path, query or fragment, no user info, no scheme, no whitespace or control character, no bare IPv6 literal
         * (whose colons a URI cannot tell from the port's): a node posts signals and forwards there in its own name, and
         * whatever follows the port would choose what it posts to (#7788). This holds an address's shape, not whose it
         * is: which hosts a node may reach is the network's to restrict.
         *
         * The one rule of what a node's internal address is: the node's own address is held to it before the node
         * starts, a call whose wait's origin names another address is refused at the internal port, every other reader
         * of a wait from a wire (a topic's record, a forward) leaves such a wait out, and the internal port's clients
         * dial no other.
         */
        @InternalWowApi
        fun isAddress(address: String): Boolean = try {
            val uri = URI("http://$address")
            // Nothing before the host or after the port: the authority is the whole address.
            uri.rawAuthority == address && uri.rawUserInfo == null && uri.host != null && uri.port in 1..MAX_PORT
        } catch (_: URISyntaxException) {
            false
        }

        /** The highest TCP port. */
        private const val MAX_PORT = 65_535
    }
}

/**
 * What travels with a command's messages and its log entry while its caller waits beyond COMMITTED:
 * transport metadata, never a fact, invisible to domain code.
 *
 * - [waitId] identifies the wait on its [origin].
 * - [remaining] are the hops not reached yet. On a log entry they start after COMMITTED, so the first one, a
 *   HANDLED hop, names the subscription that signals once it has handled the entry.
 * - [deadline] is when the wait gives up, in epoch milliseconds; past it no one signals.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
class WaitContext @InternalWowApi constructor(
    val waitId: String,
    val origin: Origin,
    val remaining: List<Hop>,
    val deadline: Long,
) {
    init {
        require(waitId.isNotBlank()) { "A wait context names its wait." }
    }

    /** Whether the wait is over at [now]. */
    fun expiredAt(now: Long): Boolean = now > deadline

    /** The HANDLED hop an entry carrying this context waits for next, if any. */
    val nextHandled: Hop? get() = remaining.firstOrNull()?.takeIf { it.stage == Stage.HANDLED }

    /**
     * This context for the commands a saga derives at the hop [remaining] starts with: the hops after it, or null
     * when there are none (the chain ends at the saga).
     */
    fun derived(): WaitContext? = remaining.drop(1).takeIf { it.isNotEmpty() }?.let { copyWith(remaining = it) }

    /** This context once its command is committed: without the leading ACCEPTED and COMMITTED hops. */
    fun afterCommitted(): WaitContext = copyWith(remaining = remaining.dropWhile { it.stage != Stage.HANDLED })

    /** This WaitContext with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        waitId: String = this.waitId,
        origin: Origin = this.origin,
        remaining: List<Hop> = this.remaining,
        deadline: Long = this.deadline,
    ): WaitContext = WaitContext(waitId, origin, remaining, deadline)

    override fun equals(other: Any?): Boolean =
        this === other || other is WaitContext && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "WaitContext(waitId=$waitId, origin=$origin, remaining=$remaining, deadline=$deadline)"

    private fun valueFields(): List<Any?> = listOf(waitId, origin, remaining, deadline)

    companion object {
        /** A WaitContext of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        fun of(waitId: String, origin: Origin, remaining: List<Hop>, deadline: Long): WaitContext =
            WaitContext(waitId, origin, remaining, deadline)
    }
}

/** This text without its control characters, as a log line repeats text a wire gave. */
private fun String.printable(): String = filterNot(Char::isISOControl)

/** This context on the wire, as `Wow-Call` and the cluster channel carry it. */
@InternalWowApi
fun WaitContext.toWire(): WaitWire =
    WaitWire(waitId, WaitWire.Origin(origin.node, origin.address, origin.service), remaining, deadline)

/**
 * The context this wire form carries, as it is: its reader decides what a wait whose origin's address is no host and
 * port ([Origin.isAddress]) comes to, the internal port refusing the call, every other reader leaving the wait out.
 */
@InternalWowApi
fun WaitWire.toContext(): WaitContext =
    WaitContext(waitId, Origin(origin.service, origin.node, origin.address), remaining, deadline)
