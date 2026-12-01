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

package me.ahoo.wow.spi.read

import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.QueryApi
import me.ahoo.wow.api.read.SubscriptionQueries

/**
 * A [NodeQueryApi] that builds the reads of a subscription handler itself ([tenant]), which the node asks of every
 * [QueryApi] it hands its handlers, and those of a caller acting in a target its entry admitted ([of] a target), which
 * a service route's call asks of the [QueryApi] it reads through: a provider's side of the read API, not an entry
 * point of an application, which reads as a caller ([QueryApi.of]) or as trusted code ([NodeQueryApi.trusted]).
 *
 * The node's own API implements it, pinning the tenant of the commit as trusted code, and so does a test's
 * [QueryApi] that must read as the node does (`:test-query`'s memory queries). Any other [QueryApi], a test's fake
 * say, serves a handler as a caller of the commit's tenant with no owner, space or subject, the rest
 * [NodeQueryApi.trusted].
 */
@WowSpi
interface TenantQueryApi : NodeQueryApi {
    /**
     * The queries of a subscription handler of a commit of [tenantId], which its context hands it: they read in
     * [tenantId] alone, and answer [SubscriptionQueries.tenantId] with it.
     */
    fun tenant(tenantId: String): SubscriptionQueries

    /**
     * The queries of [caller], acting in the [target] scope its entry admitted for it (a service route's call, whose
     * `Wow-Scope` names it), and already in that target's tenant and scope: read as [QueryApi.of] reads [caller], each
     * read of a type held to the read side's one rule of a target, as a query route's is, so a type whose tenant is
     * fixed refuses a target naming another (`wow.query.malformed`) instead of reading in the fixed one. A peer's model,
     * where an implementation reads one, is read in [target] too, which the peer's read side decides by its own rules
     * (#7665).
     */
    fun of(caller: Caller, target: TargetScope): Queries

    /**
     * The queries of a call whose entry authenticated [caller] and admitted it in the [target] scope, [acting] being
     * [caller] in that target's tenant and scope (a service route's call): the node's own models read as [of]
     * ([acting], [target]) reads them; a peer's model, where an implementation reads one, as [caller] in [target], the
     * caller as its entry authenticated it, whose request the peer admits by its own rules (#7509). Differs from [of] a
     * target only for such a peer: by default, [of] ([acting], [target]).
     */
    fun of(caller: Caller, acting: Caller, target: TargetScope): Queries = of(acting, target)
}
