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

import me.ahoo.wow.api.wire.WireNames

/**
 * How fresh the data behind a query answer is, carried by every query response and descriptor, and by the answer of a
 * service route that reports it ([RouteCall.freshness][me.ahoo.wow.api.route.RouteCall.freshness]), in
 * [WowHeaders.FRESHNESS][me.ahoo.wow.api.wire.WowHeaders.FRESHNESS]:
 *
 * - [CURRENT]: the projections or sinks feeding the read are caught up (within the node's lag window), have no
 *   parked entries for the queried type, and (for snapshots) hold no snapshots in an older state schema shape.
 * - [REBUILDING]: the read model is being rebuilt, backfilled, cold-starting before its warehouse table exists, or
 *   rewriting earlier Elasticsearch documents for a newly mapped field.
 * - [BEHIND]: the read is known to be missing committed data or newer state fields — a feeding subscription lags past
 *   the node's lag window, an aggregate of the queried type is parked in a feeding subscription, backfill, or rewrite
 *   ledger, an Elasticsearch mapping rewrite skipped refused documents and stays owed, or a snapshot table still holds
 *   snapshots written in an older state schema shape.
 * - [UNKNOWN]: the node cannot tell whether the read is current — reads go to a replica, the read comes from an
 *   outside table or a sink this node does not run, or the freshness sampler has no fresh sample yet.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
enum class ReadFreshness {
    CURRENT,
    REBUILDING,
    BEHIND,
    UNKNOWN,
    ;

    /** The lowercase wire token written in `Wow-Freshness`. */
    val wire: String
        get() = WireNames.of(this)

    /**
     * The worse of this and [other] for a reader, which is what an answer read from both is:
     * [CURRENT] < [UNKNOWN] < [REBUILDING] < [BEHIND], the worst last. The order the cases are declared in says nothing
     * of it. Whichever of the two is asked, the answer is the same, and a freshness with itself is itself.
     */
    fun worse(other: ReadFreshness): ReadFreshness = if (other.badness > badness) other else this

    /** How bad this is for a reader, the worst the highest. */
    private val badness: Int
        get() = when (this) {
            CURRENT -> 0
            UNKNOWN -> 1
            REBUILDING -> 2
            BEHIND -> 3
        }

    companion object {
        /**
         * Parses a `Wow-Freshness` header value into a [ReadFreshness], answering [UNKNOWN] when absent, blank, or
         * unrecognized (a value a newer minor release wrote).
         */
        @JvmStatic
        fun parse(value: String?): ReadFreshness {
            val token = value?.trim()?.takeIf { it.isNotEmpty() } ?: return UNKNOWN
            return WireNames.entryOf<ReadFreshness>(token) ?: UNKNOWN
        }
    }
}
