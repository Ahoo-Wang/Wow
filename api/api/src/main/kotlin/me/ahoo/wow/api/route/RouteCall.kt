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

package me.ahoo.wow.api.route

import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.read.FreshnessListener
import me.ahoo.wow.api.read.Queries

/**
 * A call of a service route ([me.ahoo.wow.api.annotation.ServiceRoute]) as admission let it through: who calls, in
 * which tenant and scope, under which request id, and the commands the handler may send and the queries it may run
 * as that caller, in that tenant and scope. A handler sees no HTTP request, as a decide function sees none: it is
 * tested by calling it with a call of its own.
 *
 * A caller that may act across scopes, or any caller for a target the service reserves, names another tenant or scope
 * in `Wow-Scope`, as on a command route: [caller] stays the caller in its own tenant and scope, and [tenantId] and
 * [scope] are the ones it named.
 *
 * Wow implements it and an application calls it: implementing it needs an opt-in to [InternalWowApi], which an
 * application does not give, so members may be added in a minor release.
 * A test builds one with `routeCall(...)` of `wow-test`; a test that writes its own fake opts in with
 * `@OptIn(InternalWowApi::class)` on its class, and breaks when Wow adds a member.
 */
@SubclassOptInRequired(InternalWowApi::class)
interface RouteCall {
    /**
     * Who calls: the authenticated caller, in its own tenant and scope whichever the call acts in. It says who, not
     * where: a command client or a query API of the application's own given this caller (`of(call.caller)`) acts in
     * the caller's own tenant and scope, not in [tenantId] and [scope]. A handler sends through [commands] and reads
     * through [queries], which act where the call acts.
     */
    val caller: Caller

    /** The tenant the call acts in: the caller's own, or the one its `Wow-Scope` targets when it may act elsewhere. */
    val tenantId: String

    /** The scope the call acts in: the caller's own, or the one its `Wow-Scope` targets when it may act elsewhere. */
    val scope: Scope

    /**
     * The request's id (`Wow-Request-Id`), or a new one. A caller retries a call under it, and the commands the handler
     * sends through [commands] with no request id of their own take ids derived from it (#8973).
     */
    val requestId: String

    /**
     * The commands the handler sends as [caller], such as a relay of the caller's command to the service of it, in
     * [tenantId] and [scope]. Admission records [caller] as their operator, in its own tenant, acting elsewhere when
     * the call does; its right to act there, the platform tenant's backstop and the authorizers are asked of [caller]
     * itself, for a command this node admits. A request that names a target of its own
     * ([me.ahoo.wow.api.client.CommandRequest.targetScope]) replaces the tenant and the scope it names; what it leaves
     * out stays the call's.
     *
     * The tenant and scope `Wow-Scope` named are [caller]'s: admission let that caller name them, and no other. So a
     * client of [caller] ([CommandClient.of]) still sends in them, and a client of another caller, such as a service
     * identity, sends in that caller's own tenant and scope.
     *
     * A request that names no request id of its own takes one derived from the route, [caller], [tenantId] and [scope],
     * [requestId], and its target (its aggregate type and id, its command's stable wire name — first `@Alias`, else
     * current wire name, or system name — and any target scope) with its place among the call's requests to that
     * target, whichever caller it is sent as (#8973, #11094): a call retried under its request id sends the same
     * commands under the same ids, even after a command class is moved or renamed with `@Name` or `@Alias`, and their
     * aggregates answer with their first commits.
     *
     * That holds only while each request names the aggregate it named in the first call, or again names none, and sends
     * the same command type (#10899). Otherwise the retry takes another id and commits on two aggregates, such as when
     * a query finds another one by then, or on one aggregate twice, such as when a first call that named none created
     * an aggregate and a query finds that one at the retry. There are two ways to keep the id:
     *
     * - The handler finds a target by something that is the same at the retry, whoever may change it, such as an id the
     *   caller gives. A query another request can move before the retry is not that.
     * - It names no aggregate and leaves the target to a `CommandTransformer`, for a command this service admits or
     *   sends to a peer over HTTP in service mode: admission answers the retry with its first commit, within the
     *   transformer's rules. A command sent over a peer's command topic runs no transformer: with no aggregate id, one
     *   that creates no aggregate is refused as malformed, and a creation gets a new aggregate.
     *
     * The handler sends in a fixed order the commands of one type to one aggregate, and those of one type whose request
     * names no aggregate (one whose body names it, one a transformer finds it for, or a creation). A [caller] with no
     * subject takes new ids, as does a command sent to a peer in user mode.
     */
    val commands: CommandClient

    /**
     * The queries the handler runs as [caller] in [tenantId] and [scope], the caller it acts for
     * ([me.ahoo.wow.api.read.QueryApi.of]): what that caller may see there, of this node's models in process and of a
     * peer's over HTTP, never more.
     */
    val queries: Queries

    /**
     * Where the handler reports how fresh the data behind its answer is. It passes this listener to the queries the
     * answer is read from ([Queries.observing]), such as `call.queries.observing(call.freshness)`, or reports the
     * freshness of a query to it itself.
     *
     * The edge keeps the worst value reported ([me.ahoo.wow.api.read.ReadFreshness.worse]), by queries run one after
     * another or in parallel, and writes it in `Wow-Freshness` on the route's `200` or `204`. It sends no such header
     * when nothing was reported, which says nothing of how fresh the answer is, nor on a refusal or a failure.
     */
    val freshness: FreshnessListener
}
