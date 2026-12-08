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
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.QueryApi
import me.ahoo.wow.spi.read.TenantQueryApi

/**
 * The reads of a call of a service route: the query side asked as the call's caller in the tenant and scope the call
 * acts in, what that caller may see there and nothing more. The one rule of a call's reads, which the edge gives a
 * handler and the test DSL's call gives it too, beside [RouteCallCommands].
 */
@InternalWowApi
object RouteCallQueries {
    /**
     * [queryApi] as [caller] in the [target] its `Wow-Scope` named, which admission let it name, with [acting] the
     * caller in that tenant and scope. A [TenantQueryApi], the node's, reads in a target by the read side's one rule
     * of a target ([TenantQueryApi.of] a call's), so a type whose tenant is fixed refuses a target naming another and
     * a peer's model reads as [caller] in [target]; any other [QueryApi] reads in [target] directly via
     * [QueryApi.of] instead of forging [acting], and a call with no target reads as [caller].
     */
    fun of(queryApi: QueryApi, caller: Caller, acting: Caller, target: TargetScope?): Queries = when {
        target == null -> queryApi.of(caller)
        queryApi is TenantQueryApi -> queryApi.of(caller, acting, target)
        else -> queryApi.of(caller, target)
    }
}
