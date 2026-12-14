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
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.SubscriptionId

/**
 * The entries parked under the former names of a shared ordered saga's members, which no subscription of those names
 * is left to retry or to hold their aggregates' later commits with (#7453, #8841): a member that ran alone before it
 * moved in, or a node of the release before that still runs it alone in a rolling upgrade, parks under the member's
 * name. [adopt] takes them into the shared subscription's ledger identity wherever it runs: at every start of a
 * partition, whatever its checkpoint or an operator's `start` says of where it reads from, and at every scan of the
 * parked entries.
 */
internal class FormerMemberEntries(
    /** The group operator-facing messages name it by. */
    private val shown: () -> CheckpointGroup,
    private val source: EntrySource,
    private val ledger: FailureLedger,
) {
    /**
     * Parks every entry of [partitions] parked under a former member name of [subscription] under [subscription], then
     * resolves it under the member's name, naming the parking it took, so that one a node of the release before parked
     * there since stays for a later run, and returns how many each member left, those with none left out. Run twice,
     * it converges on one entry: a crash between the two writes leaves both, and the next run parks again, which the
     * ledger keeps from the earlier from version, then resolves. A failed resolve leaves the member's entry, which a
     * later run parks again: an aggregate retried and resolved meanwhile is parked once more, and its commits from the
     * member's version are handled again, which their request ids deduplicate. Reads one page of the ledger per member,
     * over all of [partitions] at once, and one more for each further page; logs only when it took any.
     *
     * Where a worker of [subscription] already runs an entry's partition ([workerOf]), an entry of an aggregate it
     * retries now is left to a later scan, without waiting, so that a retry whose handler does not return holds no
     * scan. A retry or skip that starts after that check does not erase what the park merged: its resolve names the
     * parking it ran from, and the ledger gives the merged parking a distinct failure time (#8988). The worker is told
     * of every entry taken, so it holds the aggregate's later commits at once, as a rejection receipt's park does
     * (#7456).
     */
    suspend fun adopt(
        subscription: Subscription,
        partitions: Collection<Int>,
        workerOf: (partition: Int) -> SubscriptionWorker? = { null },
    ): Map<String, Int> {
        if (subscription.memberNames.isEmpty() || partitions.isEmpty()) {
            return emptyMap()
        }
        val adopted = LinkedHashMap<String, Int>()
        subscription.memberNames.forEach { member ->
            val memberId = SubscriptionId(subscription.context, member)
            var count = 0
            var after: DueCursor? = null
            do {
                val page = ledger.due(memberId, partitions, ParkedAggregate.NEVER, after)
                // On a source whose partitions grow, re-home moved entries to their current partition (#8962).
                val targets: Map<AggregateRef, Int> = if (source.partitionsGrow) {
                    val own = page.filterNot { source.ofAnotherIncarnation(it) }
                    own.zip(source.partitionsOf(own)).associate { (entry, now) -> entry.ref to now }
                } else {
                    emptyMap()
                }
                page.forEach { entry ->
                    val now = targets[entry.ref] ?: entry.partition
                    val moved = now != entry.partition
                    val worker = workerOf(now)
                    if (worker?.retrying(entry.ref) != null) {
                        return@forEach
                    }
                    val adoptedEntry = (if (moved) rehomed(checkNotNull(source.topic), entry, now) else entry)
                        .copyWith(subscription = subscription.id, nextAttemptAt = null, revision = 0)
                    ledger.park(adoptedEntry)
                    ledger.resolve(memberId, entry.ref, entry.partition, entry.failedAt)
                    if (moved) {
                        logger.warn {
                            "${subscription.name} re-homes adopted ${entry.ref} to partition $now: " +
                                adoptedEntry.reason
                        }
                    }
                    worker?.let { ledger.parked(subscription.id, entry.ref)?.let(it::parkedExternally) }
                    count++
                }
                after = page.lastOrNull()?.let(DueCursor::of)
            } while (page.size == FailureLedger.DEFAULT_PAGE)
            if (count > 0) {
                adopted[member] = count
            }
        }
        if (adopted.isNotEmpty()) {
            logger.info {
                val counts = adopted.entries.joinToString { (member, count) -> "$member: $count" }
                "Subscription ${subscription.name} of group ${shown().display} takes over the entries parked under " +
                    "its members' former names in partitions ${partitions.sorted()} ($counts)."
            }
        }
        return adopted
    }

    /**
     * [adopt] for a scan of the parked entries: a failure is logged and left to the next scan, so the scan's retries
     * of every subscription still run.
     */
    @Suppress("TooGenericExceptionCaught") // A failed adoption is tried again on the next scan.
    suspend fun adoptQuietly(
        subscription: Subscription,
        partitions: Collection<Int>,
        workerOf: (partition: Int) -> SubscriptionWorker?,
    ) {
        try {
            adopt(subscription, partitions, workerOf)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn(failure) {
                "Failed to take over the entries parked under the former member names of ${subscription.name} " +
                    "of group ${shown().display}; retrying on the next scan."
            }
        }
    }
}

/** The runtime's: an adoption logs under its category. */
private val logger = KotlinLogging.logger(SubscriptionRuntime::class.java.name)
