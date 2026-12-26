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

package me.ahoo.wow.api.access

import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller

/**
 * The default rule: who reads and changes an aggregate that no access policy of its own governs ([AccessPolicy]), by the
 * owner and the space of the scope its caller acts in.
 *
 * - **Owner.** Not compared for an aggregate that belongs to its tenant ([Ownership.TENANT]). For one that belongs to
 *   its owner, a scope that names an owner reaches that owner's. A scope that names none reaches every one only when
 *   the caller reaches the whole tenant: its resolver states so ([Caller.tenantLevel]), or it is a service acting as
 *   itself or a caller that may act across scopes. Any other caller without an owner reaches the aggregates that record
 *   none.
 * - **Space.** Compared only when the scope names one.
 *
 * It is one rule on every path, over the built-in attributes [AccessAttribute.OWNER] and [AccessAttribute.SPACE]: the
 * kernel evaluates it on the aggregate a command changes ([allows]), a state read on the state it reads, and the
 * query side compiles it to a filter of the records it reads.
 */
object ScopeAccess {
    /** The rule of [caller], acting in its own [Caller.scope], on the aggregates of [ownership]. */
    @JvmStatic
    fun of(caller: Caller, ownership: Ownership): AccessPredicate =
        of(caller.scope, ownership, caller.reachesWholeTenant())

    /**
     * The rule of a command sent in [scope] on the aggregates of [ownership], [wholeTenant] when it reaches every owner's
     * where [scope] names none ([Caller.reachesWholeTenant], or a command the server's own code derived).
     */
    @InternalWowApi
    @JvmStatic
    fun of(scope: Scope, ownership: Ownership, wholeTenant: Boolean): AccessPredicate {
        val ownerId = scope.ownerId
        val owner = when {
            ownership == Ownership.TENANT -> null
            ownerId != null -> equal(AccessAttribute.OWNER, ownerId)
            wholeTenant -> null
            else -> AccessPredicate.Comparison(AccessAttribute.OWNER, AccessOperator.IS_NULL)
        }
        val space = scope.spaceId?.let { equal(AccessAttribute.SPACE, it) }
        return when {
            owner == null && space == null -> AccessPredicate.Allowed
            owner == null -> space!!
            space == null -> owner
            else -> AccessPredicate.AllOf(listOf(owner, space))
        }
    }

    /** Whether [predicate], of the built-in attributes alone, grants access to an aggregate in [aggregate]. */
    @InternalWowApi
    @JvmStatic
    fun allows(predicate: AccessPredicate, aggregate: Scope): Boolean = predicate.allows { valueOf(it, aggregate) }

    /** The value of a built-in [attribute] of an aggregate in [aggregate]; null for any other attribute. */
    @InternalWowApi
    @JvmStatic
    fun valueOf(attribute: AccessAttribute<*, *>, aggregate: Scope): String? = when (attribute) {
        AccessAttribute.OWNER -> aggregate.ownerId
        AccessAttribute.SPACE -> aggregate.spaceId
        else -> null
    }

    private fun equal(attribute: AccessAttribute<*, *>, value: String): AccessPredicate =
        AccessPredicate.Comparison(attribute, AccessOperator.EQUAL, listOf(value))
}
