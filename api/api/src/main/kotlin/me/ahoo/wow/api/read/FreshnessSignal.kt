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

package me.ahoo.wow.api.read

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * Internal five-step freshness signal ordered strictly by merge precedence:
 * [CURRENT] < [UNKNOWN] < [LAGGING] < [REBUILDING] < [HELD].
 *
 * [ReadFreshness.BEHIND] appears at two distinct precedence levels because lag behind an in-progress rebuild is still
 * [REBUILDING], whereas a parked entry or refused rewrite ([HELD]) overrides [REBUILDING] and reports
 * [ReadFreshness.BEHIND]. Merging with [merge] (`maxOf`) preserves that rule without losing the distinction.
 */
@InternalWowApi
enum class FreshnessSignal(val freshness: ReadFreshness) {
    CURRENT(ReadFreshness.CURRENT),
    UNKNOWN(ReadFreshness.UNKNOWN),
    LAGGING(ReadFreshness.BEHIND),
    REBUILDING(ReadFreshness.REBUILDING),
    HELD(ReadFreshness.BEHIND),
    ;

    /** The higher-precedence signal of `this` and [other]. */
    fun merge(other: FreshnessSignal): FreshnessSignal = if (ordinal >= other.ordinal) this else other

    @InternalWowApi
    companion object {
        /**
         * The highest-precedence signal among [signals], or [UNKNOWN] when empty (never silently [CURRENT]).
         */
        @JvmStatic
        fun merge(signals: Iterable<FreshnessSignal>): FreshnessSignal {
            var worst: FreshnessSignal? = null
            for (signal in signals) {
                worst = worst?.merge(signal) ?: signal
            }
            return worst ?: UNKNOWN
        }
    }
}
