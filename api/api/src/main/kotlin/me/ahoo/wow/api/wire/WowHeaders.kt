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

package me.ahoo.wow.api.wire

/**
 * The request and response headers of the public port. A request header that is neither one of these
 * nor a request fact the host lists (`wow.http.request-facts`) is ignored, but for `User-Agent`, which the public
 * port records as the default request fact `user_agent` beside the client's address, `remote_ip`, and a header under
 * the prefix `Wow-`, which is Wow's: one the public port does not take, and a Wow header given in more than one line
 * but [SCOPE], is refused (400 `wow.request.malformed`). Nodes are upgraded before the clients that send a header they
 * do not know; the internal port keeps reading what a peer of the next minor version sends, ignoring unknown `Wow-`
 * headers, and header names are only added within 10.x (#8637).
 */
object WowHeaders {
    /** The caller's id of the request, kept as the command's request id: a retry with the same one is deduplicated. */
    const val REQUEST_ID: String = "Wow-Request-Id"

    /** The wait plan, in the grammar of [WaitHeader]. */
    const val WAIT: String = "Wow-Wait"

    /** How long to wait: `500ms`, `10s` or an ISO-8601 duration (`PT10S`). */
    const val WAIT_TIMEOUT: String = "Wow-Wait-Timeout"

    /** The scope to act in, for a caller allowed to act across scopes: an RFC 8941 dictionary. */
    const val SCOPE: String = "Wow-Scope"

    /** The space, among the caller's own, to act in; the caller resolver checks the membership. */
    const val SPACE: String = "Wow-Space"

    /**
     * The root command a service's synchronous call acts for, in the form of
     * [CallHeader]: taken on the internal port alone, from a service that names itself in [SERVICE] (the call
     * routes of `wow-http`); refused (403) on the public port whatever else the request carries.
     */
    const val CALL: String = "Wow-Call"

    /**
     * The service a request to the internal port comes from, by name: every node states its own,
     * `spring.application.name`, on its forwards, wait signals, synchronous calls and peer reads. It is a statement,
     * not a credential: the internal port is reachable by the platform's own pods alone (a NetworkPolicy), and the
     * name serves to catch a misconfiguration, such as a call a service does not list or a forward to another
     * service's node. Refused (403) on the public port, as [CALL] and [REVEAL] are: no service's request is taken
     * there.
     */
    const val SERVICE: String = "Wow-Service"

    /**
     * A service's read of another service's model asking for the raw value of its `@Sensitive(DISPLAY)` fields,
     * [REVEAL_DISPLAY]: a subscription handler's revealing queries (`context.queries.revealed()`) send it with their
     * peer reads. Taken on the internal port alone, for a read whose root context is a service's own (its operator a
     * service or a framework component, never an end user), and only while the owner shares its `DISPLAY` values
     * (`wow.query.sensitivity.display-shared`); refused (403) otherwise, and on the public port. A `CONFIDENTIAL` value
     * is masked whatever it says.
     */
    const val REVEAL: String = "Wow-Reveal"

    /** The one value of [REVEAL]: the `DISPLAY` values. */
    const val REVEAL_DISPLAY: String = "display"

    /** The expected version of the aggregate, as an entity tag: `If-Match: "3"`. */
    const val IF_MATCH: String = "If-Match"

    /** The entity tag the client already holds, for conditional reads (`304 Not Modified`). */
    const val IF_NONE_MATCH: String = "If-None-Match"

    /** The version of a state read, or of a query descriptor, as an entity tag: `ETag: "3"`. */
    const val ETAG: String = "ETag"

    /** The seconds after which a failed request may be retried. */
    const val RETRY_AFTER: String = "Retry-After"

    /** The position a resumable streamed list resumes strictly after: the `id` of the last `row` event read. */
    const val LAST_EVENT_ID: String = "Last-Event-ID"

    /**
     * On the answer of a snapshot or dataset query or its descriptor, `true` while the aggregate type's snapshots are
     * being rebuilt or backfilled, or while a cold-start dataset's warehouse table has not been created yet even
     * though its backing aggregate's event log already holds commits: the query answers from what is there so far.
     */
    const val REBUILDING: String = "Wow-Rebuilding"

    /**
     * The `Wow-` headers a client may send on the public port, including the development identity headers of
     * [DevelopmentHeaders] and excluding gateway-only headers such as `Wow-Partition-Key`. An [INTERNAL] header is
     * refused (403) whatever the host lists; any other `Wow-` header is refused (400) unless the host lists it;
     * [SPACE] is refused (400) too on a host that reads the space from another header.
     */
    val CLIENT: Set<String> = setOf(
        REQUEST_ID,
        WAIT,
        WAIT_TIMEOUT,
        SCOPE,
        SPACE,
        DevelopmentHeaders.USER,
        DevelopmentHeaders.OWNER,
        DevelopmentHeaders.ROLES,
        DevelopmentHeaders.TENANT,
        DevelopmentHeaders.APP,
    )

    /** The `Wow-` headers taken on the internal port alone, refused (403) on every public route and relay. */
    val INTERNAL: Set<String> = setOf(
        CALL,
        REVEAL,
        SERVICE,
    )

    /**
     * The client-visible `Wow-` headers standing on an answer of the public port, excluding node-to-gateway affinity
     * hints (`Wow-Route-Hint`, stripped by the gateway).
     */
    val RESPONSE: Set<String> = setOf(
        REBUILDING,
    )
}
