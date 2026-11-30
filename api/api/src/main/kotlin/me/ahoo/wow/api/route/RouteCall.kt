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
import me.ahoo.wow.api.read.Queries

/**
 * A call of a service route ([me.ahoo.wow.api.annotation.ServiceRoute]) as admission let it through: who calls, in
 * which tenant and scope, under which request id, and the commands the handler may send and the queries it may run
 * as that caller, in that tenant and scope. A handler sees no HTTP request, as a decide function sees none: it is
 * tested by calling it with a call of its own.
 *
 * A caller that may act across scopes names another tenant or scope in `Wow-Scope`, as on a command route: [caller]
 * stays the caller in its own tenant and scope, and [tenantId] and [scope] are the ones it named.
 *
 * Wow implements it and an application calls it: implementing it needs an opt-in to [InternalWowApi], which an
 * application does not give, so members may be added in a minor release.
 * A test builds one with `routeCall(...)` of `wow-test`; a test that writes its own fake opts in with
 * `@OptIn(InternalWowApi::class)` on its class, and breaks when Wow adds a member.
 */
@SubclassOptInRequired(InternalWowApi::class)
interface RouteCall {
    /** The authenticated caller, in its own tenant and scope whichever the call acts in. */
    val caller: Caller

    /** The tenant the call acts in: the caller's own, or the one its `Wow-Scope` targets when it may act elsewhere. */
    val tenantId: String

    /** The scope the call acts in: the caller's own, or the one its `Wow-Scope` targets when it may act elsewhere. */
    val scope: Scope

    /** The request's id (`Wow-Request-Id`), or a new one. */
    val requestId: String

    /**
     * The commands the handler sends as [caller], such as a relay of the caller's command to the service of it, in
     * [tenantId] and [scope]: as the command route sends a command under the same `Wow-Scope`, so admission records
     * [caller] as its operator, acting elsewhere when the call does, and refuses what it refuses there. A request that
     * names a target of its own ([me.ahoo.wow.api.client.CommandRequest.targetScope]) replaces the tenant and the
     * scope it names; what it leaves out stays the call's. A client of another caller ([CommandClient.of]) sends in
     * them too.
     */
    val commands: CommandClient

    /**
     * The queries the handler runs as [caller] in [tenantId] and [scope], the caller it acts for
     * ([me.ahoo.wow.api.read.QueryApi.of]): what that caller may see there, of this node's models in process and of a
     * peer's over HTTP, never more.
     */
    val queries: Queries
}
