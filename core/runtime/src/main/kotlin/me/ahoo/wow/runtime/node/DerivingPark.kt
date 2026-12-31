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
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.kernel.HandlingRejectedException
import me.ahoo.wow.runtime.cluster.ClusterChannel
import me.ahoo.wow.runtime.cluster.ClusterChannelException
import me.ahoo.wow.runtime.cluster.NodeAddress
import me.ahoo.wow.runtime.cluster.ParkedNotification
import me.ahoo.wow.runtime.subscription.ParkedNotice
import me.ahoo.wow.runtime.subscription.ParkedNotifier
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.RetryPolicy
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.VersionGaps
import me.ahoo.wow.runtime.subscription.notifyIsolated
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkAttempt
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.Parking
import me.ahoo.wow.spi.ledger.ReceiptMark
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.redacted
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
 * same command so the target decides it anew once its prerequisite has committed. That retry ends its parking once
 * sending to the target's topic succeeds, before the target decides, so what it sent stays awaited in the ledger
 * ([me.ahoo.wow.spi.ledger.AwaitedReceipts]), with the retries made: another rejection of the same execution goes on
 * with them ([ParkedAggregates.takeOverRejection]), whichever node reads it and however often it restarted, so the
 * exponential backoff and [ParkedRetrySpec.maxRetries] still hold. Any other receipt [settle]s what is awaited. All it
 * knows is in the ledger: nothing is remembered here.
 *
 * A rejection that finds the aggregate already parked, at its execution's version or an earlier one, parks it anew in
 * that entry's place with a fresh `parkingId` and later `failedAt`: its retry state kept, an operator's request made
 * for the earlier parking cleared. A retry of the aggregate running on another node, whose hand-over or repark names
 * the parking it ran from by its token, then leaves it parked (#8834); on this node the park waits for that retry to
 * end first. A copy of a rejection it answered, read again where the entry says one was answered or before it
 * ([ReceiptMark]), changes nothing. An entry that can only be skipped is left as it is: no retry of it runs. So is one
 * that says an operator skipped this version (either as the parking's own version, or as a later parked version
 * displaced when an earlier rejection moved that parking back), whichever of its commands is rejected later: it is not
 * handled again. An execution handled before that parking, or between two skips, parks as any other.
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
    /** How often the ledger is asked before the receipt's handling fails ([asked]). */
    private val asking: RetryPolicy = ASKING,
) {
    /** The live log saga [subscription] whose execution derived a command, in its source aggregate's [partition]. */
    private class Deriving(
        val runtime: SubscriptionRuntime,
        val subscription: SubscriptionId,
        val partition: Int,
    )

    /** The saga subscription of [context]'s own logs that made [execution], null when none does here any more. */
    private fun derivingOf(execution: ExecutionId): Deriving? {
        if (execution.context != context.context) return null
        val type = execution.ref.type
        val group = context.logGroups.firstOrNull { type in it.types } ?: return null
        val runtime = group.subscriptions
        val name = runtime.subscriptionNameOf(execution.subscription) ?: return null
        if (runtime.kindOf(type.context, name) != FunctionKind.SAGA || !runtime.covers(name, type)) return null
        return Deriving(
            runtime,
            SubscriptionId(context.context, name),
            Partitioner.partitionOf(execution.ref, group.log.partitions),
        )
    }

    /**
     * Has the subscription that derived the command of [receipt] await it no more: it committed, or a handler took its
     * rejection. True when it awaited it ([ParkedAggregates.settleCommand]). False after one read when it did not, as
     * for every command no parked retry sent, and when no live log saga subscription of [context] derived it.
     */
    suspend fun settle(receipt: CommandReceipt<*>): Boolean {
        val execution = receipt.executionId
        val deriving = derivingOf(execution) ?: return false
        return ParkedAggregates(deriving.runtime.ledger)
            .settleCommand(deriving.subscription, execution.ref, receipt.commandId).changed
    }

    /**
     * Parks [rejected]'s source aggregate under its deriving saga subscription for [failure], the receipt read at
     * [mark] of the receipts topic (null when that is not known: a copy is then not told); returns true when parked (or
     * already parked at an equal or earlier version, then parked anew unless the receipt is a copy), false when no live
     * log saga subscription of [context] takes it.
     *
     * It is told of ([ParkedNotifier]) when it parks an aggregate that was not parked, or from an earlier version: not
     * when it parks one anew in its place, which its retry goes on to tell of. The ledger is asked again here when it
     * does not answer ([asked]), so what it was told is told once; a receipt that comes back after more than that finds
     * its park made and tells nobody, only holding the aggregate back as before.
     */
    suspend fun park(
        rejected: CommandReceipt.Rejected<*>,
        failure: HandlingRejectedException,
        mark: ReceiptMark? = null,
    ): Boolean {
        val execution = rejected.executionId
        val deriving = derivingOf(execution) ?: return false
        // Wait for an active retry on this node to settle before writing: it handles the entries this parks anew.
        deriving.runtime.awaitRetry(deriving.subscription.name, deriving.partition, execution.ref)
        val reason = classification.reasonOf(failure)
        when (val outcome = takeOver(deriving, execution, reason, mark)) {
            is Parking.Changed -> {
                val before = outcome.before
                val after = checkNotNull(outcome.after) { "A rejection parks its aggregate." }
                logger.warn(classification.forLog(failure)) {
                    "Subscription ${after.subscription} parks ${after.ref} from version ${after.fromVersion} after a " +
                        "rejection from ${rejected.ref}: $reason."
                }
                if (before == null || !before.parked || after.fromVersion < before.fromVersion) {
                    val stored = holdBack(deriving, after.ref) ?: after
                    val spent = before?.awaited?.takeIf { it.version == execution.version && it.automatic } != null
                    tell(deriving.runtime, stored, after, spent)
                }
            }
            is Parking.Refused -> leftAsItIs(deriving, rejected, outcome.held, mark)
            Parking.Absent -> error("ParkedAggregates.takeOverRejection never returns Parking.Absent.")
        }
        return true
    }

    /**
     * The ledger's entry [held] did not change for [rejected], read at [mark]: a copy of one answered, of an execution
     * skipped, or beside a parking that can only be skipped, which an operator sees as it is.
     */
    private suspend fun leftAsItIs(
        deriving: Deriving,
        rejected: CommandReceipt.Rejected<*>,
        held: ParkedAggregate,
        mark: ReceiptMark?,
    ) {
        val answered = held.awaited?.receipt
        if (mark != null && answered?.covers(mark) == true) {
            // This very receipt parked it: the worker may not have been told before its handling was cut short.
            if (held.parked && answered == mark) holdBack(deriving, held.ref)
            return
        }
        val version = rejected.executionId.version
        if (version in held.awaited?.skippedVersions.orEmpty()) {
            logger.warn {
                "Subscription ${held.subscription} does not park ${held.ref} from version $version after a rejection " +
                    "from ${rejected.ref}: an operator skipped that version, which is not handled again."
            }
        }
    }

    /**
     * Writes the park of [execution]'s aggregate for [reason] ([ParkedAggregates.takeOverRejection]), as a parking with
     * no retry spent: the ledger's own entry says how many the execution did. A try whose answer was lost is told by
     * its `parkingId` ([ParkAttempt]), and the entry it took over by what [Tries] noted of it. Each try has an id of its
     * own and fails later than the one before, so one resolved in between does not come back as it was (#10958).
     *
     * A later parking it displaces is still owed its version, but for one a retry made where the log lost a version an
     * operator skipped ([VersionGaps.isSkippedHistoryPark]): that one is passed over once the log holds it again.
     */
    private suspend fun takeOver(
        deriving: Deriving,
        execution: ExecutionId,
        reason: String,
        mark: ReceiptMark?,
    ): Parking {
        val tries = Tries(deriving.runtime.ledger)
        val entries = ParkedAggregates(tries)
        val attempt = ParkAttempt()
        val outcome = asked({ "park ${execution.ref} for ${deriving.subscription}" }) {
            attempt.run { id ->
                val entry = ParkedAggregate.of(
                    subscription = deriving.subscription,
                    ref = execution.ref,
                    partition = deriving.partition,
                    fromVersion = execution.version,
                    reason = reason,
                    failedAt = attempt.nextFailedAt(maxOf(clock.millis(), tries.latest + 1)),
                    recoverable = Recoverable.UNKNOWN,
                    parkingId = id,
                )
                entries.takeOverRejection(entry, mark, displacedOwed = { !VersionGaps.isSkippedHistoryPark(it) })
            }
        }
        val after = (outcome as? Parking.Changed)?.after ?: return outcome
        val recorded = tries.recorded(after.parkingId)
        return Parking.Changed(recorded?.first, recorded?.second ?: after)
    }

    /** [ledger] as one park writes to it, noting what each of its parkings replaced and wrote, landed or not. */
    private class Tries(private val ledger: FailureLedger) : FailureLedger by ledger {
        private val writes = HashMap<String, Pair<ParkedAggregate?, ParkedAggregate>>()

        /** The latest failure time written: a parking made after it, even once that one is resolved, fails later. */
        var latest: Long = Long.MIN_VALUE
            private set

        fun recorded(parkingId: String): Pair<ParkedAggregate?, ParkedAggregate>? = writes[parkingId]

        override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
            if (after != null) {
                writes[after.parkingId] = before to after
                latest = maxOf(latest, after.failedAt)
            }
            return ledger.replace(before, after)
        }
    }

    /**
     * Has the worker that reads [ref]'s partition hold its later entries back, here or on the node that owns it; returns
     * the entry that parks it, null when it was resolved since.
     */
    private suspend fun holdBack(deriving: Deriving, ref: AggregateRef): ParkedAggregate? {
        // Read and parked in this node's worker under the runtime's marks: a parking an operator resolved since it was
        // placed is not parked in memory again (#9781).
        val (stored, elsewhere) = asked({ "read the parking of $ref for ${deriving.subscription}" }) {
            deriving.runtime.parkedStanding(deriving.subscription, ref)
        }
        if (stored != null && elsewhere) {
            notifyOwner(stored)
        }
        return stored
    }

    /**
     * What [ask] answers, asked again after a failure, at most as often as [asking] says: its last failure is thrown,
     * and the receipt's handling classifies it, pausing the partition while the ledger is down, and tries again.
     */
    private suspend fun <T> asked(action: () -> String, ask: suspend () -> T): T {
        for (failures in 1 until asking.maxAttempts) {
            try {
                return ask()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (
                @Suppress("TooGenericExceptionCaught") // Whatever it threw, it is asked again up to asking.maxAttempts.
                failure: Exception,
            ) {
                Fatals.fatalIn(failure)?.let { throw it }
                logger.warn(failure.redacted()) { "Failed to ${action()} (attempt $failures); asking again." }
            }
            delay(asking.backoff(failures))
        }
        return ask()
    }

    /**
     * Tells of [stored], just parked as [placed]: parked the first time, or its retries spent. Only an automatic retry
     * [spent] one of them: a rejection of what an operator's retry sent exhausts none.
     */
    private suspend fun tell(
        runtime: SubscriptionRuntime,
        stored: ParkedAggregate,
        placed: ParkedAggregate,
        spent: Boolean,
    ) {
        val spec = options.specOf(stored)
        when {
            placed.retries == 0 -> notify(ParkedNotice.Kind.PARKED, runtime, stored, spec, stored.failedAt)
            spent && spec.maxRetries > 0 && placed.retries == spec.maxRetries -> {
                logger.warn {
                    "Subscription ${stored.subscription} spent the ${spec.maxRetries} retries of ${stored.ref}: it " +
                        "waits for an operator."
                }
                notify(ParkedNotice.Kind.EXHAUSTED, runtime, stored, spec, placed.failedAt)
            }
        }
    }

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
            logger.debug(classification.forLog(failure)) {
                "Could not notify ${owner.node} at ${owner.address} that ${entry.subscription} parked ${entry.ref} " +
                    "(${classification.reasonOf(failure)}); its next parked scan will pick it up."
            }
        }
    }

    private fun ownerOf(partition: Int): Member? =
        context.ownership.forwardTarget(partition) ?: context.ownership.assignedOwner(partition)

    private suspend fun notify(
        kind: ParkedNotice.Kind,
        runtime: SubscriptionRuntime,
        entry: ParkedAggregate,
        spec: ParkedRetrySpec,
        at: Long,
    ) {
        if (notifier === ParkedNotifier.NONE) {
            return
        }
        notifier.notifyIsolated(ParkedNotice(kind, runtime.shown(), entry, spec, at))
    }

    private companion object {
        /** Aligned with `HttpClusterChannel.DEFAULT_NOTIFY_TIMEOUT` (3 s), strictly above the 2 s connect timeout. */
        private val DEFAULT_NOTIFY_TIMEOUT = 3.seconds

        /** A few tries within two seconds: past an answer lost with its connection, not through an outage. */
        private val ASKING = RetryPolicy(maxAttempts = 5)

        private val NO_CHANNEL = ClusterChannel { _, _ -> error("No cluster channel.") }
        private val logger = KotlinLogging.logger {}
    }
}
