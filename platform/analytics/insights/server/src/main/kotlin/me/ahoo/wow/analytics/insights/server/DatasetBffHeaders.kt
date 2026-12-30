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

package me.ahoo.wow.analytics.insights.server

import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.platform.console.relay.IdentityTrust

/**
 * The request headers the dataset BFF forwards to an upstream, on its directory calls and its proxy alike: the `Wow-`
 * headers a client may send ([WowHeaders.CLIENT]), the caller's credential and CoSec context, content negotiation,
 * conditional and resumed reads, and the W3C trace context. Any other header stays here: an upstream trusts what the
 * BFF sends, and would take a cookie or an address, a path or a user the client wrote for a fact the BFF vouches for.
 */
internal object DatasetBffHeaders {
    private val FORWARDED: Set<String> = WowHeaders.CLIENT.mapTo(HashSet()) { it.lowercase() } + setOf(
        "authorization",
        "cosec-device-id",
        "cosec-space-id",
        "cosec-request-id",
        "accept",
        "content-type",
        "if-none-match",
        "last-event-id",
        "traceparent",
        "tracestate",
    )
    private val IDENTITY: String = IdentityTrust.IDENTITY_HEADER.lowercase()

    /**
     * Whether the request header [name], in any case, goes to an upstream. `CoSec-Identity` does only when
     * [forwardsIdentity]: this server takes its own callers from it, or its operator lists it to be forwarded.
     */
    fun forwards(name: String, forwardsIdentity: Boolean): Boolean {
        val header = name.lowercase()
        return header in FORWARDED || (forwardsIdentity && header == IDENTITY)
    }
}
