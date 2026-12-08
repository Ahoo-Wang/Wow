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

package me.ahoo.wow.query.policy

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.spi.tenant.TenantPolicy

/**
 * What a reserved target of another tenant than its caller's opens of each type on the read side (#8499): whether an
 * access policy governs the type, and whether the owner the target names holds the acting caller's reads of it
 * ([TenantPolicy.restrictsTo]). `QueryTargets` asks it of every typed read under such a target from a caller without
 * reach, and no other: the policy's predicate is built for the answer then alone.
 */
@InternalWowApi
interface OwnerRestrictions {
    /**
     * The ownership of the aggregate whose access policy governs [type]: [type]'s own, or a dataset's rows'
     * aggregate's; null when no policy governs it.
     */
    fun governedOwnership(type: AggregateType): Ownership?

    /**
     * Whether [acting]'s reads of [type], an aggregate of [ownership] as the Manifest says, are held to the owner
     * [ownerId] its target names: by [type]'s policy for [acting], a dataset's by its rows' aggregate's; else by
     * [ownership].
     */
    fun restricts(type: AggregateType, ownership: Ownership, acting: Caller, ownerId: String): Boolean

    @InternalWowApi
    companion object {
        /** No access policy: a type's ownership alone decides, as the default rule does. */
        @JvmField
        val BY_OWNERSHIP: OwnerRestrictions = object : OwnerRestrictions {
            override fun governedOwnership(type: AggregateType): Ownership? = null

            override fun restricts(type: AggregateType, ownership: Ownership, acting: Caller, ownerId: String): Boolean =
                TenantPolicy.restrictsTo(ownerId, ownership, null)
        }
    }
}
