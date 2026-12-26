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

package me.ahoo.wow.query.dataset

import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.policy.AccessPolicies
import me.ahoo.wow.query.policy.QueryOwnership

/**
 * Which datasets a caller sees: those `GET /wow/dataset` lists, and those whose routes answer it; the
 * routes of a dataset the caller does not see are a 404, as if it did not exist. It hides only what the caller could
 * not read anyway, and every query is still restricted by the gateway's policies.
 */
fun interface DatasetVisibility {
    /** Whether [caller] sees [dataset]. */
    @WowSpi
    fun visible(dataset: QueryDataset, caller: QueryCaller): Boolean

    companion object {
        /**
         * What the scope policy lets the caller read without aggregate access policies: a tenantless dataset is seen
         * only by callers of its fixed tenant ([Caller.DEFAULT_TENANT], not the platform tenant) or cross-tenant
         * callers covering it, since any other tenant's queries of it match nothing; and a caller the default rule holds
         * to an owner or a space, or to rows that record no owner, sees only datasets with that column — or datasets
         * whose governed primary source decides their rows' owner and space — since its queries of any other fail closed
         * (`UNKNOWN_FIELD`). A
         * [me.ahoo.wow.query.engine.QueryEngine] resolves visibility with its [AccessPolicies] and [QueryOwnership]
         * ([of]), so a dataset bound to an aggregate governed by a policy or owned by its tenant is visible when its
         * queries succeed and hidden when they would fail.
         */
        @JvmField
        val DEFAULT: DatasetVisibility = of()

        /**
         * What the scope policy lets the caller read under [access] and [ownerships], matching
         * [me.ahoo.wow.query.policy.ScopeQueryPolicy]: a dataset whose governed primary source decides its rows' owner
         * and space ([AccessPolicies.primarySources]) needs no literal `owner` or `space` column; any other dataset
         * needs the `owner` and `space` columns [AccessPolicies.defaultRuleOf] compares for its bound aggregate (or for
         * the dataset itself when unbound).
         */
        @InternalWowApi
        fun of(
            access: AccessPolicies = AccessPolicies.NONE,
            ownerships: QueryOwnership = QueryOwnership.OWNERS,
        ): DatasetVisibility = DatasetVisibility { dataset, caller ->
            val scope = dataset.scope
            val fixed = scope.fixedTenantId
            val tenant = fixed == null ||
                caller.crossTenant?.covers(fixed) ?: (caller.tenantId == null || caller.tenantId == fixed)
            if (!tenant) {
                false
            } else if (access.primarySources(dataset).isNotEmpty()) {
                true
            } else {
                val ownerType = scope.access?.aggregate ?: dataset.name
                val ownership = access.ownershipOrNull(ownerType) ?: ownerships.ownershipOf(ownerType)
                val rule = access.defaultRuleOf(ownerType, ownership, caller.caller)
                (scope.owner != null || !rule.compares(AccessAttribute.OWNER)) &&
                    (scope.space != null || !rule.compares(AccessAttribute.SPACE))
            }
        }
    }
}

/** Whether this default rule ([me.ahoo.wow.api.access.ScopeAccess]) compares [attribute], for a value or for none. */
private fun AccessPredicate.compares(attribute: AccessAttribute<*, *>): Boolean = when (this) {
    is AccessPredicate.Comparison -> this.attribute == attribute
    is AccessPredicate.AllOf -> predicates.any { it.compares(attribute) }
    else -> false
}
