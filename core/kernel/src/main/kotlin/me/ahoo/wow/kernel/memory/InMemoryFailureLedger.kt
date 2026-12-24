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
import me.ahoo.wow.spi.ledger.ParkedAmendment
import me.ahoo.wow.spi.ledger.adoptedWith
import me.ahoo.wow.spi.ledger.amendByRevision
import me.ahoo.wow.spi.ledger.asAdopted
import me.ahoo.wow.spi.ledger.dueIn
import me.ahoo.wow.spi.ledger.placedAs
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

    override suspend fun park(entry: ParkedAggregate): Boolean = lock.withLock {
        val parked = subscriptions.getOrPut(entry.subscription) { TreeMap(REF_ORDER) }
        val existing = parked[entry.ref]
        if (existing != null && existing.fromVersion <= entry.fromVersion) {
            return false
        }
        parked[entry.ref] = existing?.let {
            it.placedAs(if (entry.failedAt == it.failedAt) entry.copyWith(failedAt = it.failedAt + 1) else entry)
        } ?: entry.copyWith(revision = 0)
        true
    }

    override suspend fun adopt(entry: ParkedAggregate): Boolean = lock.withLock {
        val parked = subscriptions.getOrPut(entry.subscription) { TreeMap(REF_ORDER) }
        val existing = parked[entry.ref]
        if (existing == null) {
            parked[entry.ref] = entry.asAdopted()
            return true
        }
        val merged = existing.adoptedWith(entry) ?: return false
        parked[entry.ref] = merged
        true
    }

    override suspend fun repark(entry: ParkedAggregate, from: Int, parking: Long?): Boolean = lock.withLock {
        val parked = subscriptions[entry.subscription] ?: return false
        val existing = parked[entry.ref]?.takeIf { it.partition == from && it.isParking(parking) } ?: return false
        parked[entry.ref] = existing.placedAs(entry)
        true
    }

    /** It has no statements: every amendment takes the generic path ([amendByRevision]), as a later one would. */
    override suspend fun amend(
        subscription: SubscriptionId,
        ref: AggregateRef,
        amendment: ParkedAmendment,
    ): ParkedAggregate? = amendByRevision(amendment, { parked(subscription, ref) }) { amended, current ->
        lock.withLock {
            val parked = subscriptions[subscription]?.takeIf { it[ref] == current } ?: return@withLock false
            parked[ref] = amended
            true
        }
    }

    override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
        lock.withLock { subscriptions[subscription]?.get(ref) }

    override suspend fun list(
        subscription: SubscriptionId,
        after: AggregateRef?,
        limit: Int,
        tenantId: String?,
    ): List<ParkedAggregate> = page(subscription, after, limit) { tenantId == null || it.ref.tenantId == tenantId }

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
        return lock.withLock { minOf(subscriptions[subscription]?.size ?: 0, max) }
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

    override suspend fun resolveAnywhere(
        subscription: SubscriptionId,
        ref: AggregateRef,
        parking: Long?,
    ): ParkedAggregate? = lock.withLock {
        val parked = subscriptions[subscription] ?: return null
        val existing = parked[ref]
        if (existing != null && existing.isParking(parking)) parked.remove(ref) else null
    }

    override suspend fun resolve(
        subscription: SubscriptionId,
        ref: AggregateRef,
        partition: Int,
        parking: Long?,
        revision: Long?,
    ): ParkedAggregate? = lock.withLock {
        val parked = subscriptions[subscription] ?: return null
        val existing = parked[ref]?.takeIf { it.partition == partition && it.isParking(parking) } ?: return null
        if (revision == null || existing.revision == revision) parked.remove(ref) else null
    }

    /** Whether this entry is the parking that failed at [parking]; any parking when null. */
    private fun ParkedAggregate.isParking(parking: Long?): Boolean = parking == null || failedAt == parking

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
