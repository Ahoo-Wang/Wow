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

package me.ahoo.wow.analytics.catalog.server

import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.runtime.admission.RouteAction
import me.ahoo.wow.runtime.admission.ServiceRouteAuthorizer
import me.ahoo.wow.spi.auth.Authorization

/**
 * Who calls the catalog's own service routes: a caller of `(platform)` with one of [AnalyticsCatalogRoles.READERS],
 * unless the route is one of [OPEN], which any authenticated caller calls. Any other route is the readers' alone, one
 * added later included, until it is listed in [OPEN]. [DatasetPublicationsRoute] is not listed: it answers with the
 * datasets' storage bindings.
 *
 * It decides whether or not CoSec decides the requests. Where `wow.cosec.authorizer.enabled` is on, CoSec's policies
 * decide each route too (`analytics-catalog:publications` on `route/publications`), and a call needs both. The edge
 * asks before it reads the request's parameters, so a caller refused here is answered 403 whatever they are. Routes of
 * other contexts (such as `/wow/ops/...`, whose context is `wow`) are left to their own authorizers.
 */
class CatalogRouteAuthorizer : ServiceRouteAuthorizer {
    override suspend fun authorize(caller: Caller, action: RouteAction): Authorization = when {
        action.context != AnalyticsCatalogContext.NAME || action.name in OPEN -> Authorization.Allowed
        caller.tenantId == AnalyticsCatalogContext.TENANT_ID &&
            caller.roles?.any { it in AnalyticsCatalogRoles.READERS } == true -> Authorization.Allowed
        else -> Authorization.Denied.of(
            "${caller.subject ?: "An anonymous caller"} may not call ${action.context}.${action.name}: it needs one " +
                "of ${AnalyticsCatalogRoles.READERS} in the tenant ${AnalyticsCatalogContext.TENANT_ID}.",
        )
    }

    companion object {
        /**
         * The routes any authenticated caller calls: what a console offers by (`settings`), and the actions on the rows
         * of a served dataset (`referenceActions`, `sendReferenceAction`). Those two decide by the dataset instead of by
         * the catalog's roles: each asks what a query of the dataset asks ([DatasetReads]: its visibility, the node's
         * read authorizers and its dataset policies), and answers a caller that may not read it as if there were none.
         * What is sent is sent as the caller, whom the owning service authorizes.
         */
        @JvmField
        val OPEN: Set<String> = setOf("settings", "referenceActions", "sendReferenceAction")
    }
}
