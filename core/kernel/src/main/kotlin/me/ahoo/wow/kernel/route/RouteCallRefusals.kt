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

package me.ahoo.wow.kernel.route

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.PlatformRoles
import me.ahoo.wow.kernel.AggregateIds
import me.ahoo.wow.spi.id.DerivedIds

/**
 * What a call of a service route on the public port is refused for before its handler runs, in the node's order: its
 * caller ([callerOf], 403 `wow.auth.forbidden`), then its target (the tenant policy's rule), then its request id
 * ([requestIdOf], 400 `wow.request.malformed`). A node's route and the test DSL's `routeCall` both read them here, so
 * the two answer alike (#10042).
 */
@InternalWowApi
object RouteCallRefusals {
    /**
     * Why [caller] may not call a service route on the public port, or null when it may: a service identity, which the
     * internal port alone takes; a subject the framework reserves ([Caller.reservedSubjectRefusal]); one of
     * [platformRoles] held outside the platform tenant ([PlatformRoles.refusalOf]).
     */
    fun callerOf(caller: Caller, platformRoles: PlatformRoles): String? = if (caller.service) {
        serviceIdentity(caller)
    } else {
        Caller.reservedSubjectRefusal(caller) ?: platformRoles.refusalOf(caller)
    }

    /** Why [caller], a service identity a resolver gave a request outside the internal port, is refused. */
    fun serviceIdentity(caller: Caller): String =
        "The caller resolved for this request is a service identity (${caller.subject}), which is taken on the " +
            "internal port alone: a client of this port is an ordinary caller, with its roles " +
            "(Caller.of(subject = ..., roles = ...))."

    /**
     * Why the request id [id] a caller gave is refused, as command admission refuses one, or null when it is taken:
     * blank, under the framework's `wow:` prefix, or longer than an id may be.
     */
    fun requestIdOf(id: String): String? = when {
        id.isBlank() -> "A request id, when given, is not blank."
        DerivedIds.isFrameworkRequestId(id) ->
            "A request id never starts with ${DerivedIds.PREFIX}: the framework gives those to its own commands."
        else -> AggregateIds.oversized("request id", id)
    }
}
