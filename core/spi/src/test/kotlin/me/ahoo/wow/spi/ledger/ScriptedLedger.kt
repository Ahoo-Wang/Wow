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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.subscription.SubscriptionId

/**
 * A ledger of one entry, [stored], whose reads and writes a test interleaves: [onRead] runs after the entry was read
 * and before the reader sees it, with the read's number, and [onReplace] answers a write in its place, or null to let
 * it through. It has no [parked] of its own: the interface's goes through [row].
 */
internal class ScriptedLedger(
    var stored: ParkedAggregate? = null,
    var onRead: (Int) -> Unit = {},
    var onReplace: (ParkedAggregate?, ParkedAggregate?) -> Boolean? = { _, _ -> null },
) : FailureLedger {
    var reads = 0
    var replaces = 0
    var holds = 0

    override suspend fun row(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? {
        reads++
        val current = stored
        onRead(reads)
        return current
    }

    override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
        replaces++
        onReplace(before, after)?.let { return it }
        return when {
            before == null -> (stored == null).also { if (it) stored = after }
            after == null -> matches(stored, before).also { if (it) stored = null }
            else -> matches(stored, before).also { if (it) stored = after }
        }
    }

    override suspend fun hold(subscription: SubscriptionId, ref: AggregateRef, through: Long): Boolean {
        holds++
        val current = stored?.takeIf { it.parked } ?: return false
        val held = maxOf(current.heldThrough ?: through, through)
        stored = current.copyWith(revision = current.revision + 1, heldThrough = held)
        return true
    }

    override suspend fun list(
        subscription: SubscriptionId,
        after: AggregateRef?,
        limit: Int,
        tenantId: String?,
    ): List<ParkedAggregate> = listOfNotNull(stored?.takeIf { it.parked })

    override suspend fun due(
        subscription: SubscriptionId,
        partitions: Collection<Int>,
        now: Long,
        after: DueCursor?,
        limit: Int,
    ): List<ParkedAggregate> = listOfNotNull(stored?.takeIf { it.dueIn(partitions, now) })

    override suspend fun count(subscription: SubscriptionId, max: Int): Int = if (stored?.parked == true) 1 else 0

    override suspend fun parkedSubscriptions(subscriptions: Collection<SubscriptionId>): Set<SubscriptionId> =
        subscriptions.filterTo(LinkedHashSet()) { it == stored?.subscription }

    private fun matches(current: ParkedAggregate?, expected: ParkedAggregate): Boolean = current != null &&
        current.parkingId == expected.parkingId &&
        current.revision == expected.revision
}
