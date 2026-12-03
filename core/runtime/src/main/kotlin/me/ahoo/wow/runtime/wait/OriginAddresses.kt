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

package me.ahoo.wow.runtime.wait

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.wait.Origin

/**
 * What a node does with a wait read from a record whose origin names no host and port ([Origin.isAddress]): a record of
 * a command topic, a receipts topic or a published stream, and a forward (#7788). The record is read and handled; its
 * wait is left out, with one WARN naming the origin's service and node, never the address. Nothing is signalled to it,
 * and its waiter, if any, ends at its deadline.
 *
 * A wait is transport metadata, not a fact, and an address is only where to signal: such a wait does not make its record
 * one this version cannot read, as a wait that names no node does. A node of the release before took an address with a
 * path after its port (`10.0.0.5:9191/`), and its records are still handled. The internal port refuses a call whose
 * wait names such an address instead ([me.ahoo.wow.runtime.admission.CallHeaders.parse]): its caller is told at once.
 */
@InternalWowApi
object OriginAddresses {
    private val logger = KotlinLogging.logger {}

    /**
     * [transport] as read [at] (where, for the WARN: a topic's offset, a forward), without its wait when the wait's
     * origin names no address: logged once at WARN.
     */
    fun addressed(transport: Transport?, at: () -> String): Transport? {
        val wait = transport?.wait ?: return transport
        if (Origin.isAddress(wait.origin.address)) {
            return transport
        }
        logger.warn {
            "Left out the ${named(wait.waitId, wait.origin)} of a record read at ${at()}: $NO_ADDRESS, so nothing " +
                "is signalled to it and its waiter ends at its deadline; the record is handled without it."
        }
        return Transport(
            wait = null,
            reservations = transport.reservations,
            trace = transport.trace,
            releases = transport.releases,
        )
    }

    /**
     * The wait [waitId] of [origin] as a WARN names it: its id, and its origin's node and service, never the address,
     * which may be any text (user info among it).
     */
    fun named(waitId: String, origin: Origin): String =
        "wait $waitId of node ${origin.node} of service ${origin.service}"

    /** What a WARN says of an origin whose address is no host and port. */
    const val NO_ADDRESS: String = "its origin names no host and port as its address"
}
