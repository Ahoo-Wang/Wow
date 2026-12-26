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

import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.spi.tenant.TenantPolicy

/**
 * What a reserved target of another tenant than its caller's opens of each model on the read side (#8499): whether an
 * access policy governs the model, and whether the owner the target names holds the acting caller's reads of it
 * ([TenantPolicy.restrictsTo]). `QueryTargets` asks it of every typed read under such a target from a caller without
 * reach, and no other: the policy's predicate is built for the answer then alone.
 */
@InternalWowApi
interface OwnerRestrictions {
    /**
     * Why [target], a reserved target of another tenant that does not hold the caller to its owner ([restricts]), opens
     * no [ref]: what the policy that governs its rows should say, or where that policy is decided; null when no policy
     * governs them.
     */
    fun refusalOf(ref: QueryModelRef, target: TargetScope): String?

    /**
     * Whether [acting]'s reads of [ref], with [ownership] as the Manifest says (or [Ownership.OWNER] for an unbound
     * dataset), are held to the owner [ownerId] its target names: by an aggregate's policy for [acting]; a dataset's by
     * the policy that decides the owner of its rows, its governed primary source's or that of the aggregate they are
     * bound to, and not at all when this node does not know what that policy reads; else by [ownership].
     */
    fun restricts(ref: QueryModelRef, ownership: Ownership, acting: Caller, ownerId: String): Boolean

    @InternalWowApi
    companion object {
        /** No access policy: a model's ownership alone decides, as the default rule does. */
        @JvmField
        val BY_OWNERSHIP: OwnerRestrictions = object : OwnerRestrictions {
            override fun refusalOf(ref: QueryModelRef, target: TargetScope): String? = null

            override fun restricts(ref: QueryModelRef, ownership: Ownership, acting: Caller, ownerId: String): Boolean =
                TenantPolicy.restrictsTo(ownerId, ownership, null)
        }
    }
}
