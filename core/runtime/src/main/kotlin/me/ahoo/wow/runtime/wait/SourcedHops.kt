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

package me.ahoo.wow.runtime.wait

/**
 * A node's subscription directory that knows which of its own subscriptions it knows only as sourced ones: they read
 * another context's published streams and run apart from its log, so its contract answers for them and its runtime
 * does not ([me.ahoo.wow.runtime.contract.ContractDirectory.over], #7857). [WaitChain] asks it of the command's own
 * HANDLED hop, which such a subscription never reaches.
 */
internal interface SourcedHops {
    /** Whether [subscription] of [context] is one the node knows only as a sourced subscription. */
    fun isSourcedOnly(context: String, subscription: String): Boolean
}
