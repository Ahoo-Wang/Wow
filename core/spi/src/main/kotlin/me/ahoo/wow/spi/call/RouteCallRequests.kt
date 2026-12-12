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

package me.ahoo.wow.spi.call

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.spi.id.DerivedIds
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * The request ids of the commands a call of a service route sends through its commands with no request id of their
 * own (#8973): the [index]-th (from 0) takes [requestIdOf] the route, the call's [caller] and its [requestId]
 * (`Wow-Request-Id`). So a route called again with the request id of a call whose answer was lost sends the same
 * commands under the same request ids, and their aggregates answer them as the repeats they are, with the first
 * call's commits, rather than deciding them again: as a decide function's calls ([DecidingCommand]), as long as the
 * handler sends its commands in a fixed order.
 *
 * The ids are the call's, whichever caller a command is sent as: the route, the call's caller (its tenant and subject)
 * and the call's request id, so another route, or another caller, sending the same `Wow-Request-Id` derives others. A
 * caller with no subject (the anonymous caller) has no ids derived: two such callers are not told apart, and one would
 * be answered with the other's commit, so each command takes a new id, and the call is not deduplicated.
 */
@InternalWowApi
class RouteCallRequests(private val route: String, private val caller: Caller, private val requestId: String) {
    /** The index the next command of the call takes. */
    private val sent = AtomicInteger()

    /** The request id of the call's next command with no id of its own, or null when its caller has no subject. */
    fun next(): String? {
        val subject = caller.subject ?: return null
        return requestIdOf(route, caller.tenantId, subject, requestId, sent.getAndIncrement())
    }

    override fun toString(): String = "RouteCallRequests($route, $requestId)"

    @InternalWowApi
    companion object {
        private const val ROUTE = "route"

        /**
         * The request id of the [index]-th command (from 0) a call of [route] (`context.name`) by the caller [subject]
         * of [tenantId] sends under the call's [requestId]: a name-based UUID of them all, in [DerivedIds.encoded].
         */
        fun requestIdOf(route: String, tenantId: String, subject: String, requestId: String, index: Int): String =
            DerivedIds.idOf(DerivedIds.encoded(ROUTE, route, tenantId, subject, requestId, index.toString()))
    }
}

/**
 * The request id a route call gives the one command a client sends in this context ([RouteCallRequests]), taken once:
 * a command the sending itself leads to in the same coroutine (an action that runs before the client answers) takes
 * an id of its own, never this one.
 */
@InternalWowApi
class RouteCallRequest(private val requestId: String) : AbstractCoroutineContextElement(Key) {
    private val taken = AtomicBoolean()

    /** The request id, the first time it is asked for; null after. */
    fun take(): String? = requestId.takeIf { taken.compareAndSet(false, true) }

    override fun toString(): String = "RouteCallRequest($requestId)"

    @InternalWowApi
    companion object Key : CoroutineContext.Key<RouteCallRequest>
}
