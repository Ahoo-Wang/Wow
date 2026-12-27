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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.tokenInPartition
import me.ahoo.wow.spi.subscription.SubscriptionId

/**
 * The aggregates a [SubscriptionRuntime]'s subscriptions hold back in the partitions it starts, with the ordinal each is
 * parked from: the ledger's entries of those partitions ([FailureLedger.due] at [ParkedAggregate.NEVER]). An aggregate's
 * later entries are in the partition it parked in: every record is placed by its log's partitioner, never by the count
 * of a topic's partitions, so none moves when a topic gains partitions. With them come the entries that park nothing
 * but keep what an operator skipped ([ParkedAggregate.skipped]): a partition that starts below it passes over it again
 * (#10763), which [ParkStates] tells apart from a parking.
 *
 * The run owns each probe of which subscriptions hold any parked entry: it runs in the run's [scope], whichever start
 * asks first, so a start that fails for a reason of its own cancels only its own wait, and the other starts get the
 * probe's answer or its own failure.
 */
internal class ParkedAtStart(
    private val source: EntrySource,
    private val ledger: FailureLedger,
    private val scope: CoroutineScope,
) {
    private val entries = ParkedAggregates(ledger)

    /**
     * Serializes leader-follower coalescing of concurrent [FailureLedger.parkedSubscriptions] probes across a
     * startup/rebalance wave while keeping each partition's own [FailureLedger.due] read independent so one stalled
     * partition never head-of-line blocks other partitions.
     */
    private val probeLock = Any()
    private var probeRunning = false
    private var pendingProbe: PendingProbe? = null

    private class PendingProbe {
        val subscriptions = LinkedHashSet<SubscriptionId>()
        val result = CompletableDeferred<Set<SubscriptionId>>()
    }

    /**
     * [subscription]'s parked aggregates in [partitions], by partition, with the entry each is parked by, and those no
     * longer parked of which something was skipped, with the entry that says what. An entry parked in another
     * incarnation of the topic ([EntrySource.ofAnotherIncarnation]) holds nothing back: it is marked skip-only, its
     * reason saying why after the one it parked for, and its skip drops nothing this incarnation's partitions hold.
     */
    suspend fun parkedIn(
        subscription: Subscription,
        partitions: Collection<Int>,
    ): Map<Int, Map<AggregateRef, ParkedAggregate>> =
        parkedIn(listOf(subscription), partitions)[subscription.id].orEmpty()

    /**
     * Each of [subscriptions]' parked aggregates in [partitions], by subscription and partition. Coalesces concurrent
     * startup probes through [FailureLedger.parkedSubscriptions] and skips per-subscription [FailureLedger.due] queries
     * for subscriptions with nothing parked, while each caller's own partition `due` reads stay isolated.
     */
    suspend fun parkedIn(
        subscriptions: Collection<Subscription>,
        partitions: Collection<Int>,
    ): Map<SubscriptionId, Map<Int, Map<AggregateRef, ParkedAggregate>>> {
        if (subscriptions.isEmpty() || partitions.isEmpty()) {
            return emptyMap()
        }
        val partitionSet = if (partitions is Set<Int>) partitions else partitions.toSet()
        val active = activeSubscriptions(subscriptions, partitionSet)
        val result = HashMap<SubscriptionId, Map<Int, Map<AggregateRef, ParkedAggregate>>>(subscriptions.size)
        for (subscription in subscriptions) {
            val parked = HashMap<Int, HashMap<AggregateRef, ParkedAggregate>>()
            if (subscription in active) {
                val earlier = readInto(parked, subscription.id, partitionSet)
                earlier.filterNot { it.skipOnly }.forEach { entry ->
                    // The failure it parked for stays readable: the operator skips it knowing what was not handled.
                    val reason = "${source.anotherIncarnationOf(entry)} It parked for: ${entry.reason}"
                    // A refused repark: resolved, or moved by another start, since the listing.
                    val updated = entry.copyWith(reason = reason, skipOnly = true)
                    if (entries.repark(entry.tokenInPartition, updated).changed) {
                        logger.warn { "${subscription.name} can only skip ${entry.ref}: $reason" }
                    }
                }
            }
            if (parked.isNotEmpty()) {
                result[subscription.id] = parked
            }
        }
        return result
    }

    /**
     * Reads [subscription]'s entries in [partitions] into [parked], by partition: those that park their aggregate, and
     * those that keep what was skipped of one no longer parked. Returns those parked in another incarnation of the
     * topic. What an entry of another incarnation skipped, and what an entry that parks nothing awaits alone, says
     * nothing of what is read here: it is left to the scan that takes it off ([collectRemains]).
     */
    private suspend fun readInto(
        parked: HashMap<Int, HashMap<AggregateRef, ParkedAggregate>>,
        subscription: SubscriptionId,
        partitions: Set<Int>,
    ): List<ParkedAggregate> {
        val earlier = ArrayList<ParkedAggregate>()
        var after: DueCursor? = null
        do {
            val page = ledger.due(subscription, partitions, ParkedAggregate.NEVER, after)
            for (entry in page) {
                val another = source.ofAnotherIncarnation(entry)
                when {
                    another && entry.parked -> earlier += entry
                    !another && (entry.parked || entry.skipped != null) ->
                        parked.getOrPut(entry.partition) { HashMap() }[entry.ref] = entry
                }
            }
            after = page.lastOrNull()?.let(DueCursor::of)
        } while (page.size == FailureLedger.DEFAULT_PAGE)
        return earlier
    }

    private suspend fun activeSubscriptions(
        subscriptions: Collection<Subscription>,
        partitions: Set<Int>,
    ): Set<Subscription> {
        if (subscriptions.size == 1 && partitions.size == 1) {
            return subscriptions.toSet()
        }
        val activeIds = probeParkedSubscriptions(subscriptions.map { it.id })
        return subscriptions.filterTo(HashSet(activeIds.size)) { it.id in activeIds }
    }

    /**
     * Probes [ledger] for which [subscriptionIds] hold any parked entries using leader-follower coalescing: starts
     * immediately when idle (zero delay), while callers arriving during an in-flight probe share the next strictly
     * fresh probe whose query starts after every participating caller arrived.
     */
    private suspend fun probeParkedSubscriptions(
        subscriptionIds: Collection<SubscriptionId>,
    ): Set<SubscriptionId> {
        var toLaunch: PendingProbe? = null
        val wait = synchronized(probeLock) {
            if (!probeRunning) {
                probeRunning = true
                PendingProbe().also { probe ->
                    probe.subscriptions.addAll(subscriptionIds)
                    toLaunch = probe
                }.result
            } else {
                val probe = pendingProbe ?: PendingProbe().also { pendingProbe = it }
                probe.subscriptions.addAll(subscriptionIds)
                probe.result
            }
        }
        toLaunch?.let { launchProbe(it) }
        return wait.await()
    }

    private fun launchProbe(first: PendingProbe) {
        val job = scope.launch {
            var current: PendingProbe? = first
            while (current != null) {
                val probe = current
                try {
                    probe.result.complete(ledger.parkedSubscriptions(probe.subscriptions))
                } catch (cancelled: CancellationException) {
                    probe.result.completeExceptionally(cancelled)
                    if (!scope.isActive) {
                        cancelPendingProbe(cancelled)
                        throw cancelled
                    }
                } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
                    val fatal = Fatals.fatalIn(failure)
                    probe.result.completeExceptionally(fatal ?: failure)
                    if (fatal != null) {
                        throw fatal
                    }
                }
                current = nextPendingProbe()
            }
        }
        job.invokeOnCompletion { cause ->
            if (cause != null) {
                first.result.completeExceptionally(cause)
                cancelPendingProbe(cause)
            }
        }
    }

    private fun nextPendingProbe(): PendingProbe? = synchronized(probeLock) {
        val next = pendingProbe
        if (next != null) {
            pendingProbe = null
            next
        } else {
            probeRunning = false
            null
        }
    }

    private fun cancelPendingProbe(cause: Throwable) {
        val orphaned = synchronized(probeLock) {
            probeRunning = false
            pendingProbe.also { pendingProbe = null }
        }
        orphaned?.result?.completeExceptionally(cause)
    }

    private companion object {
        private val logger = KotlinLogging.logger {}
    }
}
