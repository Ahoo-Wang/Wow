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

package me.ahoo.wow.runtime.subscription

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.subscription.SubscriptionId
import java.util.concurrent.ConcurrentHashMap

/**
 * The aggregates a [SubscriptionRuntime]'s subscriptions hold back in the partitions it starts, with the ordinal each is
 * parked from: the ledger's entries of those partitions ([FailureLedger.due] at [ParkedAggregate.NEVER]).
 *
 * Of a source whose partitions grow ([EntrySource.partitionsGrow]), also the entries parked in another partition than
 * the one their aggregate's later entries are in now ([EntrySource.partitionOf] of the entry): the topic gained
 * partitions while they were parked, and their records were placed by their key's hash. A record its publisher placed
 * by its log's partition never moves. The owner of the partition the key maps to now holds back their later entries
 * there, and re-homes the entry to it ([rehomed], [FailureLedger.repark] from the partition it left), so its due scan,
 * an operator's request and a skip reach the owner that holds them; the entry cannot be retried, only skipped. Those
 * entries are looked for once per subscription in one run of the runtime, a start or a join again after the partitions
 * grew: one paged listing of the subscription's ledger, the first time a partition of it starts, and one
 * [EntrySource.partitionsOf] per page, which reads the records it needs of each partition together, never one entry at
 * a time. A run starts and stops partitions, but the number of partitions its source maps keys to does not change
 * during it, so no entry parked during the run is in another partition than its key's.
 *
 * The run owns each listing: it runs in the run's [scope], whichever start asks first, so a start that fails for a
 * reason of its own cancels only its own wait, and the other starts get the listing or its own failure. A listing that
 * fails is taken out, and the next start lists again.
 */
internal class ParkedAtStart(
    private val source: EntrySource,
    private val ledger: FailureLedger,
    private val scope: CoroutineScope,
) {
    /** Per subscription, its entries parked in another partition than its key's now, with that partition. */
    private val moved = ConcurrentHashMap<SubscriptionId, Deferred<List<Moved>>>()

    private class Moved(val entry: ParkedAggregate, val now: Int, val member: SubscriptionId? = null)

    /**
     * [subscription]'s parked aggregates in [partitions], by partition, with the entry each is parked by. An entry
     * parked in another incarnation of the topic ([EntrySource.ofAnotherIncarnation]) holds nothing back: it is marked
     * skip-only, its reason saying why after the one it parked for, and its skip drops nothing this incarnation's
     * partitions hold.
     */
    suspend fun parkedIn(
        subscription: Subscription,
        partitions: Collection<Int>,
    ): Map<Int, Map<AggregateRef, ParkedAggregate>> {
        val parked = HashMap<Int, HashMap<AggregateRef, ParkedAggregate>>()
        val earlier = ArrayList<ParkedAggregate>()
        var after: DueCursor? = null
        do {
            val page = ledger.due(subscription.id, partitions, ParkedAggregate.NEVER, after)
            page.forEach {
                if (source.ofAnotherIncarnation(it)) {
                    earlier += it
                } else {
                    parked.getOrPut(it.partition) { HashMap() }[it.ref] = it
                }
            }
            after = page.lastOrNull()?.let(DueCursor::of)
        } while (page.size == FailureLedger.DEFAULT_PAGE)
        earlier.filterNot { it.skipOnly }.forEach { entry ->
            // The failure it parked for stays readable: the operator skips it knowing what was not handled.
            val reason = "${source.anotherIncarnationOf(entry)} It parked for: ${entry.reason}"
            // A false repark: resolved, or moved by another start, since the listing.
            if (ledger.repark(entry.copyWith(reason = reason, skipOnly = true))) {
                logger.warn { "${subscription.name} can only skip ${entry.ref}: $reason" }
            }
        }
        if (source.partitionsGrow) {
            movedOf(subscription).filter { it.now in partitions }.forEach { moved ->
                if (moved.member == null) {
                    val entry = rehomed(checkNotNull(source.topic), moved.entry, moved.now)
                    // A false repark: resolved, or re-homed by another start, since the listing.
                    if (ledger.repark(entry, from = moved.entry.partition)) {
                        logger.warn {
                            "${subscription.name} re-homes ${entry.ref} to partition ${moved.now}: ${entry.reason}"
                        }
                        parked.getOrPut(moved.now) { HashMap() }[entry.ref] = entry
                    }
                } else {
                    val current = ledger.parked(moved.member, moved.entry.ref)
                        ?.takeIf { it.partition == moved.entry.partition && it.failedAt == moved.entry.failedAt }
                    if (current != null) {
                        val entry = rehomed(checkNotNull(source.topic), current, moved.now)
                            .copyWith(subscription = subscription.id)
                        ledger.adopt(entry)
                        ledger.resolve(moved.member, current.ref, current.partition, current.failedAt)
                        logger.warn {
                            "${subscription.name} re-homes adopted ${entry.ref} to partition ${moved.now}: " +
                                entry.reason
                        }
                        ledger.parked(subscription.id, entry.ref)?.let { standing ->
                            logDroppedAdoptedState(subscription.name, moved.member.name, current, standing)
                            parked.getOrPut(moved.now) { HashMap() }[entry.ref] = standing
                        }
                    }
                }
            }
        }
        return parked
    }

    /** [subscription]'s moved entries, listed once for this run; a listing that fails is listed again by the next start. */
    private suspend fun movedOf(subscription: Subscription): List<Moved> {
        val listing = moved.computeIfAbsent(subscription.id) {
            scope.async(start = CoroutineStart.LAZY) { listMoved(subscription) }
        }
        // Registered before the wait starts the listing: a failed one is always taken out.
        listing.invokeOnCompletion { failure -> if (failure != null) moved.remove(subscription.id, listing) }
        return listing.await()
    }

    private suspend fun listMoved(subscription: Subscription): List<Moved> = buildList {
        collectMoved(subscription.id, member = null)
        subscription.memberNames.forEach { member ->
            val memberId = SubscriptionId(subscription.context, member)
            collectMoved(memberId, member = memberId)
        }
    }

    private suspend fun MutableList<Moved>.collectMoved(id: SubscriptionId, member: SubscriptionId?) {
        var after: AggregateRef? = null
        do {
            val page = ledger.list(id, after)
            // An entry of another incarnation is not read again: its position names other records.
            val own = page.filterNot { source.ofAnotherIncarnation(it) }
            own.zip(source.partitionsOf(own)).forEach { (entry, now) ->
                if (now != entry.partition) {
                    add(Moved(entry, now, member))
                }
            }
            after = page.lastOrNull()?.ref
        } while (page.size == FailureLedger.DEFAULT_PAGE)
    }

    private companion object {
        private val logger = KotlinLogging.logger {}
    }
}
