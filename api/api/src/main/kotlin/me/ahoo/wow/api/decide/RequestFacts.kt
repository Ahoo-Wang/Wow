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

package me.ahoo.wow.api.decide

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * The standard request facts: the keys of a [Command]'s [headers][Command.headers] the framework itself fills, beside
 * those the host lists, written into the committed event stream with them. No
 * request header sets one (the trust boundary): the edge records each from what it knows.
 *
 * - [APP_ID], the calling application, the [app][me.ahoo.wow.api.caller.Caller.app] of the caller its resolver
 *   authenticated; none for a caller without one.
 * - [REMOTE_IP] and [USER_AGENT], the client's address and `User-Agent`, on the public port alone.
 *
 * These three keys are the framework's unprefixed ones, and stay the only ones: a fact the framework records later is
 * keyed under `wow.`, never beside the headers a host lists (`wow.http.request-facts`), which may name neither a
 * `wow.`-prefixed key nor one of these three, in any case (the host refuses to start).
 *
 * A command a server derives (a saga's, an `@OnRejected` or `@OnCommitted` handler's compensation, a timer's)
 * has no request of its own: it inherits the facts of [PROPAGATED] from the event stream it derives
 * from, and only those, as 9.x propagated the application.
 */
object RequestFacts {
    /** The calling application, authenticated by the caller's resolver. */
    const val APP_ID: String = "app_id"

    /** The client's address, as the server knows it. */
    const val REMOTE_IP: String = "remote_ip"

    /** The client's `User-Agent`. */
    const val USER_AGENT: String = "user_agent"

    /** The facts the framework fills, which no request header sets. */
    @InternalWowApi
    @JvmField
    val STANDARD: Set<String> = setOf(APP_ID, REMOTE_IP, USER_AGENT)

    /**
     * The facts a derived command inherits from the event stream it derives from: what the request
     * was made for, not where it came from, so [REMOTE_IP] and [USER_AGENT] stay with the request that had them.
     */
    @InternalWowApi
    @JvmField
    val PROPAGATED: Set<String> = setOf(APP_ID)

    /** The facts of [headers] a command derived from them inherits ([PROPAGATED]). */
    @InternalWowApi
    @JvmStatic
    fun propagatedOf(headers: Map<String, String>): Map<String, String> =
        if (headers.isEmpty()) headers else headers.filterKeys { it in PROPAGATED }
}
