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

import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.access.AccessRule
import me.ahoo.wow.api.access.evaluateAccessRule
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller

/**
 * Pure zero-RPC local evaluator for declarative [AccessRule] IR exported from source services'
 * [me.ahoo.wow.api.access.AccessPolicy] beans.
 *
 * Evaluation is strictly fail-closed and matches [me.ahoo.wow.api.access.AccessPolicy.read] and
 * [AccessPredicate] three-valued logic:
 * - A missing, empty or blank caller claim, or a claim that cannot be coerced to the target attribute type, evaluates to
 *   [AccessPredicate.Unknown] (which denies even under negation).
 * - A missing caller role ([AccessRule.HasRole]) evaluates to [AccessPredicate.Denied].
 * - [AccessRule.OwnerAndSpace] narrows [Caller.scope] by [Ownership] identically to
 *   [me.ahoo.wow.api.access.AccessScope.ownerAndSpace].
 */
@WowSpi
object AccessRuleEvaluator {
    /**
     * Evaluates [rule] for [caller] (and [ownership], used by [AccessRule.OwnerAndSpace]) into an [AccessPredicate]
     * with zero RPC.
     */
    @JvmStatic
    @JvmOverloads
    fun evaluate(
        rule: AccessRule,
        caller: Caller,
        ownership: Ownership = Ownership.OWNER,
    ): AccessPredicate = evaluateAccessRule(rule, caller, ownership)
}
