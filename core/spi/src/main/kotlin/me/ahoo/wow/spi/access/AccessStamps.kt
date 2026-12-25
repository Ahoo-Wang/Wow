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

package me.ahoo.wow.spi.access

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * The stamps of a store that keeps an aggregate's history with its access attributes ([AccessValues]): a log, or an
 * index of its streams. A stamp writes the aggregate's current attributes over its earlier streams, so that a query
 * of its history authorizes each stream by what the aggregate is now.
 *
 * Each stream keeps the pair `(accessVersion, accessEpoch)` its attributes are of: its own version and the writer's
 * claim epoch when appended, or the stamp's `(asOf, epoch)` after a stamp. A stamp writes only the streams that carry
 * no pair, or whose stored `(asOf, epoch)` is lower than or equal to `(stamp.asOf, stamp.epoch)` in lexicographical
 * order. So stamps of different versions or claims, in any order and however often retried, leave each stream with the
 * highest `(asOf, epoch)` pair, and a later claim's stamp at the same version advances the epoch even when the
 * attributes are equal.
 */
@InternalWowApi
interface AccessStamps {
    /**
     * Whether this store stamps every historical stream of an aggregate (a log, or an index of its event streams).
     * False for a store that stamps only the aggregate's current state (such as a warehouse `_state` table): an access
     * walk still targets it and waits for its writer subscription, without counting it as a history-stamping `events`
     * store or slicing its stamp ranges by historical stream count.
     */
    val stampsHistory: Boolean get() = true

    /**
     * Writes [stamp] over the streams of `stamp.ref` from `stamp.from` until `stamp.until` (exclusive) that carry no
     * stamp pair or whose stored `(asOf, epoch)` is lower than or equal to `(stamp.asOf, stamp.epoch)`; returns how
     * many streams it wrote. A version the store does not hold is passed over.
     */
    suspend fun stamp(stamp: AccessStamp): Int

    /**
     * Writes each of [stamps] as [stamp] writes it, in as few writes as the store makes of them: the access walk's
     * stamps of a page of aggregates. Returns how many streams they wrote. Each is one stamp: [stamp] one at a time,
     * unless the store writes them together.
     */
    suspend fun stampAll(stamps: List<AccessStamp>): Int = stamps.sumOf { stamp(it) }

    @InternalWowApi
    companion object {
        /** Whether no two of [stamps] cover one stream: a store may then write them in any order, or at once. */
        fun disjoint(stamps: List<AccessStamp>): Boolean = stamps.groupBy { it.ref }.values.all { ranges ->
            ranges.sortedBy { it.from }.zipWithNext().all { (before, after) -> before.until <= after.from }
        }
    }
}

/**
 * One stamp of [AccessStamps.stamp] / [AccessStamps.stampAll]: [access] as of version [asOf] and claim [epoch] over the
 * streams of [ref] from [from] until [until] (exclusive).
 */
@InternalWowApi
data class AccessStamp(
    val ref: AggregateRef,
    val access: Map<String, Any?>,
    val asOf: Int,
    val epoch: Int,
    val from: Int,
    val until: Int,
) {
    init {
        require(epoch >= 0) { "A claim epoch is never negative." }
    }

    // The attributes by name: their values are the domain's.
    override fun toString(): String =
        "AccessStamp(ref=$ref, access=${access.keys}, asOf=$asOf, epoch=$epoch, from=$from, until=$until)"
}
