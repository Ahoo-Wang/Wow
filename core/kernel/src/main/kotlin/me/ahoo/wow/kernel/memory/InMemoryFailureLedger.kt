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

package me.ahoo.wow.kernel.memory

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.dueIn
import me.ahoo.wow.spi.subscription.SubscriptionId
import java.util.TreeMap

/**
 * A [FailureLedger] in memory, for tests and samples, keyed by subscription ([SubscriptionId]) and aggregate. Every
 * operation is serialized by one lock.
 */
@InternalWowApi
class InMemoryFailureLedger : FailureLedger {
    private val lock = Mutex()
    private val subscriptions = HashMap<SubscriptionId, TreeMap<AggregateRef, ParkedAggregate>>()

    override suspend fun row(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
        lock.withLock { subscriptions[subscription]?.get(ref) }

    override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
        require(before != null || after != null) {
            "A replace names the entry it expects, the one it stores, or both."
        }
        if (before != null && after != null) {
            require(before.subscription == after.subscription && before.ref == after.ref) {
                "A replace cannot move a parked entry from (${before.subscription}, ${before.ref}) " +
                    "to (${after.subscription}, ${after.ref})."
            }
        }
        return lock.withLock {
            when {
                before == null -> insert(after!!)
                after == null -> delete(before)
                else -> update(before, after)
            }
        }
    }

    private fun insert(after: ParkedAggregate): Boolean {
        val parked = subscriptions.getOrPut(after.subscription) { TreeMap(REF_ORDER) }
        if (parked.containsKey(after.ref)) return false
        parked[after.ref] = after
        return true
    }

    private fun delete(before: ParkedAggregate): Boolean {
        val parked = subscriptions[before.subscription] ?: return false
        val existing = parked[before.ref] ?: return false
        if (!existing.matchesGuard(before)) return false
        parked.remove(before.ref)
        return true
    }

    private fun update(before: ParkedAggregate, after: ParkedAggregate): Boolean {
        val parked = subscriptions[before.subscription] ?: return false
        val existing = parked[before.ref] ?: return false
        if (!existing.matchesGuard(before)) return false
        parked[before.ref] = after
        return true
    }

    override suspend fun hold(subscription: SubscriptionId, ref: AggregateRef, through: Long): Boolean {
        require(through >= 0) { "A partition's sequence is never negative: $through." }
        return lock.withLock {
            val parked = subscriptions[subscription] ?: return false
            val existing = parked[ref]?.takeIf { it.parked } ?: return false
            parked[ref] = existing.copyWith(
                revision = existing.revision + 1,
                heldThrough = maxOf(existing.heldThrough ?: through, through),
            )
            true
        }
    }

    override suspend fun list(
        subscription: SubscriptionId,
        after: AggregateRef?,
        limit: Int,
        tenantId: String?,
    ): List<ParkedAggregate> = page(subscription, after, limit) {
        it.parked && (tenantId == null || it.ref.tenantId == tenantId)
    }

    override suspend fun due(
        subscription: SubscriptionId,
        partitions: Collection<Int>,
        now: Long,
        after: DueCursor?,
        limit: Int,
    ): List<ParkedAggregate> {
        require(limit >= 1) { "A page holds at least one entry." }
        if (partitions.isEmpty()) {
            return emptyList()
        }
        return lock.withLock {
            val parked = subscriptions[subscription] ?: return emptyList()
            parked.values.asSequence()
                .filter { it.dueIn(partitions, now) }
                .sortedWith(DUE_ORDER)
                .let { entries -> if (after == null) entries else entries.filter { compareDue(it, after) > 0 } }
                .take(limit)
                .toList()
        }
    }

    override suspend fun count(subscription: SubscriptionId, max: Int): Int {
        require(max >= 1) { "At least one parked entry is counted." }
        return lock.withLock { minOf(subscriptions[subscription]?.values?.count { it.parked } ?: 0, max) }
    }

    override suspend fun parkedSubscriptions(subscriptions: Collection<SubscriptionId>): Set<SubscriptionId> {
        if (subscriptions.isEmpty()) {
            return emptySet()
        }
        return lock.withLock {
            subscriptions.filterTo(LinkedHashSet()) { this.subscriptions[it]?.isNotEmpty() == true }
        }
    }

    /** Up to [limit] of [subscription]'s entries after [after] that [admits], in the ledger's order. */
    private suspend fun page(
        subscription: SubscriptionId,
        after: AggregateRef?,
        limit: Int,
        admits: (ParkedAggregate) -> Boolean,
    ): List<ParkedAggregate> {
        require(limit >= 1) { "A page holds at least one entry." }
        return lock.withLock {
            val parked = subscriptions[subscription] ?: return emptyList()
            val page = if (after == null) parked else parked.tailMap(after, false)
            page.values.asSequence().filter(admits).take(limit).toList()
        }
    }

    private fun ParkedAggregate.matchesGuard(before: ParkedAggregate): Boolean =
        parkingId == before.parkingId && revision == before.revision

    private companion object {
        /** The ledger's aggregate order: context, aggregate name, tenant, id, each by code point (#7893). */
        val REF_ORDER: Comparator<AggregateRef> = Comparator { left, right ->
            compareCodePoints(left.type.context, right.type.context).takeIf { it != 0 }
                ?: compareCodePoints(left.type.name, right.type.name).takeIf { it != 0 }
                ?: compareCodePoints(left.tenantId, right.tenantId).takeIf { it != 0 }
                ?: compareCodePoints(left.id, right.id)
        }

        /** The due scan's order: partition ascending, nextAttemptAt ascending (null first), then [REF_ORDER]. */
        val DUE_ORDER: Comparator<ParkedAggregate> = Comparator { left, right ->
            compareDueKey(
                left.partition,
                left.nextAttemptAt,
                left.ref,
                right.partition,
                right.nextAttemptAt,
                right.ref,
            )
        }

        fun compareDue(entry: ParkedAggregate, cursor: DueCursor): Int = compareDueKey(
            entry.partition,
            entry.nextAttemptAt,
            entry.ref,
            cursor.partition,
            cursor.nextAttemptAt,
            cursor.ref,
        )

        fun compareDueKey(
            leftPartition: Int,
            leftNextAttemptAt: Long?,
            leftRef: AggregateRef,
            rightPartition: Int,
            rightNextAttemptAt: Long?,
            rightRef: AggregateRef,
        ): Int = leftPartition.compareTo(rightPartition).takeIf { it != 0 }
            ?: compareNullableDue(leftNextAttemptAt, rightNextAttemptAt).takeIf { it != 0 }
            ?: REF_ORDER.compare(leftRef, rightRef)

        /** Null (unscheduled) precedes every scheduled timestamp. */
        fun compareNullableDue(left: Long?, right: Long?): Int = when {
            left == right -> 0
            left == null -> -1
            right == null -> 1
            else -> left.compareTo(right)
        }
    }
}
