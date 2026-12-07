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
 * A node's subscription directory that exposes hop metadata [WaitChain] needs beyond the `@WowSpi`
 * [SubscriptionDirectory] contract: which own subscriptions are sourced-only (#7857), which remote source context a
 * sourced subscription reads, and which subscriptions are `@OnCommitted` receipt handlers (#8054).
 */
internal interface SourcedHops {
    /** Whether [subscription] of [context] is one the node knows only as a sourced subscription. */
    fun isSourcedOnly(context: String, subscription: String): Boolean

    /**
     * The source context of [subscription] in [context] when it reads another context's published streams; null when
     * it reads its own context or is not sourced.
     */
    fun sourceContextOf(context: String, subscription: String): String? = null

    /** Whether [subscription] of [context] is an `@OnCommitted` receipt handler. */
    fun isReceiptHandler(context: String, subscription: String): Boolean = false
}
