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

package me.ahoo.wow.spi.ledger

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.annotation.WowSpi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * How a parked entry is retried over the long horizon (9.x `RetrySpec`): at most [maxRetries] automatic
 * retries, the first [initialBackoff] after the failure and each next one twice as long after the previous one started;
 * [claimTtl] is how long a claim on the entry holds before another owner may act on it, such as the partition's next
 * owner: a retry's claim, before another retry may start, and the claim of an operator's request the owner took
 * ([ParkedAggregates.claimRequest]), before it is run again. It cancels nothing: the run goes on. A [maxRetries] of 0
 * turns automatic retries off.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow. Within the same `wow_format`,
 * any new persisted field on `retry_spec` must be optional/defaulted and tolerate being overwritten when an older node
 * replaces `retry_spec` during a mixed-minor rollout (or wait for a `wow_format` increment).
 */
@WowSpi
@Poko
class ParkedRetrySpec @InternalWowApi constructor(
    val maxRetries: Int = DEFAULT_MAX_RETRIES,
    val initialBackoff: Duration = DEFAULT_INITIAL_BACKOFF,
    val claimTtl: Duration = DEFAULT_CLAIM_TTL,
) {
    init {
        require(maxRetries >= 0) { "The retries of a parked entry are never negative." }
        require(!initialBackoff.isNegative() && initialBackoff.isFinite()) { "A backoff is finite and never negative." }
        require(!claimTtl.isNegative() && claimTtl.isFinite()) {
            "A retry's claim TTL is finite and never negative."
        }
    }

    /** The backoff after [retries] retries: [initialBackoff] doubled [retries] times, at most [Long.MAX_VALUE] ms. */
    fun backoff(retries: Int): Duration {
        val millis = initialBackoff.inWholeMilliseconds
        val doublings = retries.coerceIn(0, MAX_DOUBLINGS)
        val backoff = if (millis > Long.MAX_VALUE shr doublings) Long.MAX_VALUE else millis shl doublings
        return backoff.milliseconds
    }

    /** This ParkedRetrySpec with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        maxRetries: Int = this.maxRetries,
        initialBackoff: Duration = this.initialBackoff,
        claimTtl: Duration = this.claimTtl,
    ): ParkedRetrySpec = ParkedRetrySpec(maxRetries, initialBackoff, claimTtl)

    companion object {
        /**
         * 9.x `@Retry`'s defaults: ten retries, the first three minutes after the failure, each claiming the entry for
         * two minutes (9.x's execution timeout).
         */
        const val DEFAULT_MAX_RETRIES: Int = 10
        val DEFAULT_INITIAL_BACKOFF: Duration = 3.minutes
        val DEFAULT_CLAIM_TTL: Duration = 2.minutes
        private const val MAX_DOUBLINGS = Long.SIZE_BITS - 2

        /** A ParkedRetrySpec of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(
            maxRetries: Int = DEFAULT_MAX_RETRIES,
            initialBackoff: Duration = DEFAULT_INITIAL_BACKOFF,
            claimTtl: Duration = DEFAULT_CLAIM_TTL,
        ): ParkedRetrySpec = ParkedRetrySpec(maxRetries, initialBackoff, claimTtl)
    }
}
