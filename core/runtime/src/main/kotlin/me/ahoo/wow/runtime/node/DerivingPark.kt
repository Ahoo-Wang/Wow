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

package me.ahoo.wow.runtime.node

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.kernel.HandlingRejectedException
import me.ahoo.wow.runtime.cluster.ClusterChannel
import me.ahoo.wow.runtime.cluster.ClusterChannelException
import me.ahoo.wow.runtime.cluster.NodeAddress
import me.ahoo.wow.runtime.cluster.ParkedNotification
import me.ahoo.wow.runtime.subscription.ParkedNotice
import me.ahoo.wow.runtime.subscription.ParkedNotifier
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.notifyIsolated
import me.ahoo.wow.spi.id.GlobalIdGenerator
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkAttempt
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.Parking
import me.ahoo.wow.spi.ledger.tokenInPartition
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.Member
import me.ahoo.wow.spi.subscription.SubscriptionId
import java.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Parks the source aggregate of an unhandled or unaccepted cross-context rejection under the saga subscription whose
 * execution derived the command, at that execution's version, instead of under `wow.receipts.<context>` (#7456).
 *
 * The deriving subscription's automatic retry then runs the deriving handler again from that version, deriving the
 * same command so the target decides it anew once its prerequisite has committed. Because the deriving subscription's
 * retry resolves its ledger entry once sending to the target's topic succeeds, another rejection of the same execution
 * re-parks it with its accumulated retry count so exponential backoff and [ParkedRetrySpec.maxRetries] still hold.
 *
 * A rejection that finds the aggregate already parked, at its execution's version or an earlier one, parks it anew in
 * that entry's place with a fresh `parkingId` and later `failedAt` ([ParkedAggregates.repark] naming the standing
 * token): its retry state kept, an operator's request made for the earlier parking cleared. A retry of the aggregate
 * running on another node, whose resolve or repark names the parking it ran from by its token, then leaves it parked
 * (#8834); on this node the park waits for that retry to end first. A copy of a rejection it answered, read again at
 * the same position of the receipts topic, changes nothing; the positions it answered are remembered here, the last
 * [REMEMBERED] of them, so a copy read after a restart, or after its position was forgotten, parks the aggregate anew
 * as a new rejection would. An entry that can only be skipped is left as it is: no retry of it runs.
 *
 * Returns false when the deriving subscription cannot be parked here (its handler is gone, its filter no longer covers
 * the source aggregate, or its source is not one of [context]'s logs), leaving the receipt to park under
 * `wow.receipts.<context>` as [Recoverable.UNRECOVERABLE].
 */
internal class DerivingPark(
    private val context: ContextNode,
    private val options: ParkedRetryOptions,
    private val classification: FailureClassification,
    private val clock: Clock,
    private val notifier: ParkedNotifier,
    private val channel: ClusterChannel = NO_CHANNEL,
    private val notifyTimeout: Duration = DEFAULT_NOTIFY_TIMEOUT,
) {
    private val attempts = Remembered<Key, Int>()

    /** The receipts' positions answered, per execution: a rejection read again at one of them is a copy. */
    private val answered = Remembered<Pair<Key, LogPosition?>, Unit>()

    /**
     * The tries made for each receipt not answered yet, by the same key: the ledger may have applied an earlier try
     * and not said so. Each retry of the receipt parks with a fresh `parkingId` (#10958) while remembering its earlier
     * ids so it still tells its own standing entry from another writer's (#10879). A restart forgets it, as it does
     * [answered].
     */
    private val unanswered = Remembered<Pair<Key, LogPosition?>, ParkAttempt>()

    private data class Key(val subscription: SubscriptionId, val ref: AggregateRef, val version: Int)

    /** The last [REMEMBERED] entries used. */
    private class Remembered<K, V> : LinkedHashMap<K, V>(REMEMBERED, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > REMEMBERED
    }

    /**
     * Parks [rejected]'s source aggregate under its deriving saga subscription for [failure], the receipt read at
     * [position] of the receipts topic; returns true when parked (or already parked at an equal or earlier version,
     * then parked anew unless the receipt is a copy), false when no live log saga subscription of [context] takes it.
     */
    suspend fun park(
        rejected: CommandReceipt.Rejected<*>,
        failure: HandlingRejectedException,
        position: LogPosition? = null,
    ): Boolean {
        val execution = rejected.executionId
        if (execution.context != context.context) {
            return false
        }
        val source = execution.ref
        val group = context.logGroups.firstOrNull { source.type in it.types } ?: return false
        val runtime = group.subscriptions
        val targetSubscription = runtime.subscriptionNameOf(execution.subscription) ?: return false
        if (runtime.kindOf(source.type.context, targetSubscription) != FunctionKind.SAGA ||
            !runtime.covers(targetSubscription, source.type)
        ) {
            return false
        }
        val subscription = SubscriptionId(context.context, targetSubscription)
        val partition = Partitioner.partitionOf(source, group.log.partitions)
        // Wait for an active retry on this node to settle before writing, so its resolve cannot erase this park.
        runtime.awaitRetry(targetSubscription, partition, source)
        val key = Key(subscription, source, execution.version)
        val receipt = key to position
        val retries = synchronized(attempts) { attempts[key] ?: 0 }
        val reason = classification.reasonOf(failure)
        val entryWith = { parkingId: String, failedAt: Long ->
            ParkedAggregate.of(
                subscription = subscription,
                ref = source,
                partition = partition,
                fromVersion = execution.version,
                reason = reason,
                failedAt = failedAt,
                retries = retries,
                lastRetryAt = if (retries > 0) failedAt else null,
                recoverable = Recoverable.UNKNOWN,
                parkingId = parkingId,
            )
        }
        logger.warn(failure) {
            "Subscription $subscription parks $source from version ${execution.version} after a rejection from " +
                "${rejected.ref}."
        }
        val placed = placed(runtime.ledger, entryWith, receipt)
        if (placed == null) {
            remember(receipt)
            return true
        }
        // Read and parked in this node's worker under the runtime's marks: a parking an operator resolved since it was
        // placed is not parked in memory again (#9781).
        val (read, elsewhere) = runtime.parkedStanding(subscription, source)
        remember(receipt)
        val stored = read ?: placed
        if (elsewhere) {
            notifyOwner(stored)
        }
        synchronized(attempts) { attempts[key] = retries + 1 }
        tell(runtime.shown(), stored, retries, placed.failedAt)
        return true
    }

    /** Tells of [stored], parked at [now] after [retries] retries: parked the first time, or its retries spent. */
    private suspend fun tell(group: CheckpointGroup, stored: ParkedAggregate, retries: Int, now: Long) {
        val spec = options.specOf(stored)
        when {
            retries == 0 -> notify(ParkedNotice.Kind.PARKED, group, stored, spec, stored.failedAt)
            spec.maxRetries > 0 && retries == spec.maxRetries -> {
                logger.warn {
                    "Subscription ${stored.subscription} spent the ${spec.maxRetries} retries of ${stored.ref}: it " +
                        "waits for an operator."
                }
                notify(ParkedNotice.Kind.EXHAUSTED, group, stored, spec, now)
            }
        }
    }

    /** Whether [receipt] is a copy of one answered here. One of no known position is never taken for a copy. */
    private fun isCopy(receipt: Pair<Key, LogPosition?>): Boolean =
        receipt.second != null && synchronized(answered) { answered.containsKey(receipt) }

    /** Remembers [receipt] as answered, once the ledger has said that it holds its park. */
    private fun remember(receipt: Pair<Key, LogPosition?>) {
        synchronized(unanswered) { unanswered -= receipt }
        synchronized(answered) { answered[receipt] = Unit }
    }

    /**
     * Parks the aggregate of [entryWith] in [ledger]: returns the placed entry when the ledger took it (the aggregate
     * was not parked, or is now parked from its earlier version), now or as [receipt] was handled before ([unanswered]),
     * and null when another writer's parking stood. When the ledger kept an entry that parks it from the same version
     * or an earlier one, a receipt that is no copy parks it anew in its place with a fresh `parkingId` (and strictly
     * later `failedAt`), written while the entry is still that parking ([ParkedAggregates.repark] naming its token), so
     * a retry's resolve or repark naming the parking it ran from leaves it standing (#8834). Its reason is
     * [entryWith]'s at its version, its own at an earlier one; its retry state stays, and an operator's request made
     * for the parking it replaces is cleared. It is tried again when another writer changed or resolved it first. An
     * entry that can only be skipped is left as it is.
     */
    private suspend fun placed(
        ledger: FailureLedger,
        entryWith: (String, Long) -> ParkedAggregate,
        receipt: Pair<Key, LogPosition?>,
    ): ParkedAggregate? {
        val entries = ParkedAggregates(ledger)
        val attempt = synchronized(unanswered) { unanswered.getOrPut(receipt) { ParkAttempt() } }
        while (true) {
            val stored = when (
                val parked = attempt.run { id -> entries.park(entryWith(id, attempt.nextFailedAt(clock.millis()))) }
            ) {
                is Parking.Changed -> return checkNotNull(parked.after)
                is Parking.Refused -> parked.held
                Parking.Absent -> error("ParkedAggregates.park never returns Parking.Absent.")
            }
            if (isCopy(receipt) || stored.skipOnly) {
                return null
            }
            val anew = entryWith(GlobalIdGenerator.UUID_V7.next(), attempt.nextFailedAt(clock.millis()))
            if (stored.fromVersion <= anew.fromVersion &&
                entries.repark(stored.tokenInPartition, stored.reparkedAnew(anew)).changed
            ) {
                return null
            }
        }
    }

    private fun ParkedAggregate.reparkedAnew(entry: ParkedAggregate): ParkedAggregate = copyWith(
        parkingId = entry.parkingId,
        reason = if (fromVersion == entry.fromVersion) entry.reason else reason,
        failedAt = entry.failedAt,
    )

    /**
     * Tells the node holding [entry]'s log partition that [entry] is parked (#8940), so its worker holds later commits
     * back without waiting for its next parked scan. Best-effort: an unreachable or unknown owner degrades to that scan.
     */
    @Suppress("TooGenericExceptionCaught") // Best-effort push; never fails or rolls back the ledger write.
    private suspend fun notifyOwner(entry: ParkedAggregate) {
        val owner = ownerOf(entry.partition) ?: return
        if (!NodeAddress.isAddress(owner.address)) {
            return
        }
        val notification = ParkedNotification(
            subscription = entry.subscription,
            ref = entry.ref,
            partition = entry.partition,
        )
        try {
            val sent = withTimeoutOrNull(notifyTimeout) {
                channel.notifyParked(owner.address, notification)
                true
            }
            if (sent == null) {
                logger.debug {
                    "Timed out notifying ${owner.node} at ${owner.address} that ${entry.subscription} parked " +
                        "${entry.ref}; its next parked scan will pick it up."
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if ((failure as? ClusterChannelException)?.unsent == true) {
                context.ownership.refreshSoon()
            }
            logger.debug(failure) {
                "Could not notify ${owner.node} at ${owner.address} that ${entry.subscription} parked ${entry.ref}; " +
                    "its next parked scan will pick it up."
            }
        }
    }

    private fun ownerOf(partition: Int): Member? =
        context.ownership.forwardTarget(partition) ?: context.ownership.assignedOwner(partition)

    private suspend fun notify(
        kind: ParkedNotice.Kind,
        group: CheckpointGroup,
        entry: ParkedAggregate,
        spec: ParkedRetrySpec,
        at: Long,
    ) {
        if (notifier === ParkedNotifier.NONE) {
            return
        }
        notifier.notifyIsolated(ParkedNotice(kind, group, entry, spec, at))
    }

    private companion object {
        const val REMEMBERED: Int = 4_096
        private const val LOAD_FACTOR = 0.75f

        /** Aligned with `HttpClusterChannel.DEFAULT_NOTIFY_TIMEOUT` (3 s), strictly above the 2 s connect timeout. */
        private val DEFAULT_NOTIFY_TIMEOUT = 3.seconds

        private val NO_CHANNEL = ClusterChannel { _, _ -> error("No cluster channel.") }
        private val logger = KotlinLogging.logger {}
    }
}
