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

package me.ahoo.wow.viewstore.domain

import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessPolicy
import me.ahoo.wow.api.access.AccessScope
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.viewstore.api.ViewStoreContext
import me.ahoo.wow.viewstore.domain.preferences.ViewPreferencesState
import me.ahoo.wow.viewstore.domain.preferences.ViewPreferencesStateAccess
import me.ahoo.wow.viewstore.domain.view.ViewState
import me.ahoo.wow.viewstore.domain.view.ViewStateAccess
import me.ahoo.wow.viewstore.domain.wording.DatasetWordingState
import me.ahoo.wow.viewstore.domain.wording.DatasetWordingStateAccess

/** What the view store's specifications send: owners, callers and configs. */
object ViewFixtures {
    const val APP = "orders-console"
    const val OTHER_APP = "other-console"
    const val ALICE = "alice"
    const val BOB = "bob"
    const val TENANT = "tenant"

    fun owner(ownerId: String): Scope = Scope(ownerId = ownerId)

    /**
     * The signed-in user [id] of [TENANT], in their own scope and in [space] (in none when it is null), calling from
     * [app] (from none when it is null).
     */
    fun user(id: String, app: String? = APP, space: String? = null): Caller =
        Caller.of(tenantId = TENANT, scope = Scope(id, space), subject = id, attributes = appOf(app))

    /** No user of [TENANT], calling in [scope] from [app] (from none when it is null). */
    fun nobody(scope: Scope = Scope.NONE, app: String? = APP): Caller =
        Caller.of(tenantId = TENANT, scope = scope, attributes = appOf(app))

    /**
     * [caller] as the view store's server admits a request of theirs whose `Wow-Scope` names the reserved [scope]
     * (`ReservedScopeCallers`): acting as that owner, not across scopes, the target being one the service reserves
     * (#7333), which the specification reserves too. A specification names [scope] beside it, as the request names it.
     */
    fun reserved(caller: Caller, scope: Scope): Caller = Caller.of(
        tenantId = caller.tenantId,
        scope = scope,
        subject = caller.subject,
        attributes = caller.attributes,
        service = caller.service,
    )

    /**
     * [caller], of the platform's tenant, acting as the owner `(system)` there ([reserved]): the stored system views
     * take commands only from a caller of that tenant (#7346).
     */
    fun system(caller: Caller): Caller = reserved(
        Caller.of(
            tenantId = ViewStoreContext.SYSTEM_TENANT_ID,
            subject = caller.subject,
            attributes = caller.attributes,
        ),
        SYSTEM,
    )

    /** The user [id] of [TENANT], in their own scope from [app], allowed to act across scopes (an operator's). */
    fun crossing(id: String, app: String? = APP): Caller =
        Caller.of(tenantId = TENANT, scope = owner(id), subject = id, crossScope = true, attributes = appOf(app))

    /** The saga's derived command, sent by no caller: an anonymous one of [TENANT], from no application. */
    val SAGA: Caller = Caller.of(tenantId = TENANT)

    private fun appOf(app: String?): Map<String, List<String>> = app?.let { mapOf(Caller.APP to listOf(it)) }.orEmpty()

    val SHARED: Scope = owner(ViewStoreContext.SHARED_OWNER_ID)
    val SYSTEM: Scope = owner(ViewStoreContext.SYSTEM_OWNER_ID)

    /** The view store's access policies, as `ViewStoreConfiguration` registers them on the server. */
    val viewAccess: AccessPolicy<ViewState> = accessPolicy {
        read { caller -> allOf(ViewStateAccess.APP_ID eq caller.app, ownerAndSpace(caller)) }
        write { caller -> ownerAndSpace(caller) }
    }

    val preferencesAccess: AccessPolicy<ViewPreferencesState> = accessPolicy {
        val space = ViewPreferencesStateAccess.SPACE
        read { caller ->
            allOf(ViewPreferencesStateAccess.APP_ID eq caller.app, ownerAndSpace(caller), exactSpace(space, caller))
        }
        write { caller -> allOf(ownerAndSpace(caller), exactSpace(space, caller)) }
    }

    val wordingAccess: AccessPolicy<DatasetWordingState> = accessPolicy {
        val space = DatasetWordingStateAccess.SPACE
        read { caller ->
            allOf(DatasetWordingStateAccess.APP_ID eq caller.app, ownerAndSpace(caller), exactSpace(space, caller))
        }
        write { caller -> allOf(ownerAndSpace(caller), exactSpace(space, caller)) }
    }

    /** The aggregates of [caller]'s exact space, or of none when it names none (#8976). */
    private fun <S : Any> AccessScope<S>.exactSpace(space: AccessAttribute.Single<S, String>, caller: Caller) =
        caller.scope.spaceId?.let { space eq it } ?: space.isNull()

    fun emptyFilter(): Map<String, Any?> = mapOf("op" to "and", "children" to emptyList<Any>())

    fun recordConfig(): Map<String, Any?> = mapOf(
        "kind" to "record",
        "filter" to emptyFilter(),
        "sort" to emptyList<Any>(),
        "table" to mapOf("columns" to listOf(mapOf("field" to "id"), mapOf("field" to "status"))),
        "card" to mapOf("title" to "id", "fields" to listOf("status")),
    )

    fun analysisConfig(): Map<String, Any?> = mapOf(
        "kind" to "analysis",
        "filter" to emptyFilter(),
        "groups" to listOf(mapOf("alias" to "status", "field" to "status")),
        "metrics" to listOf(mapOf("alias" to "orders", "type" to "count")),
        "sort" to listOf(mapOf("alias" to "orders", "direction" to "desc")),
        "table" to mapOf("columns" to listOf(mapOf("alias" to "status"))),
        "chart" to mapOf("type" to "bar"),
    )

    fun dashboardConfig(vararg views: String): Map<String, Any?> = mapOf(
        "kind" to "dashboard",
        "columns" to 24,
        "fixed" to emptyFilter(),
        "tabs" to emptyList<Any>(),
        "fields" to emptyList<Any>(),
        "panels" to views.map { mapOf("instanceId" to it, "click" to mapOf("instanceId" to it)) },
    )
}
