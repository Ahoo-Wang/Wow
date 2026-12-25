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
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.HandlingRejectedException
import me.ahoo.wow.kernel.schedule.UnreadableScheduleRuleException
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.Parking
import me.ahoo.wow.spi.ledger.placedAs
import me.ahoo.wow.spi.subscription.FailureClass
import me.ahoo.wow.spi.subscription.SubscriptionId
import java.time.Clock

/**
 * What a [SubscriptionWorker] writes to the ledger: the park of an aggregate whose handler failed ([park]), and, when a
 * retry of a parked aggregate ends, where the aggregate is parked now and why, when it did not handle all of it, else
 * its resolution. A park and a repark wait for the partition to run again, a wait that ends a pause past its bound once
 * nothing holds it any more ([PartitionPause.awaitRunning]), and are retried until they are stored. So are the
 * resolution ([resolve]), that the worker holds an entry back ([holds]), and, from the partition's lanes, a parking put
 * back that went from the ledger behind the worker ([putBack]), which wait for no pause to end.
 *
 * Each is fenced by the partition the retry read the entry in ([ParkedAggregates.repark], [ParkedAggregates.resolve]): an
 * entry re-homed meanwhile to the partition its aggregate's key maps to now is no longer this retry's, and nothing of
 * it is written over nor resolved. Each also names the parking the retry ran from, by its failure time: a parking
 * another writer made while the retry ran (a cross-context rejection read on another node, #8834) stands, neither
 * written over nor resolved, and the aggregate stays parked by it.
 *
 * A write that threw may have been applied, its answer lost. Tried again, it finds its own work done: a parking gone is
 * resolved, and the entry it wrote ([isOf]) is this worker's, not another writer's (#10877, #10879).
 */
internal class ParkWrites(
    private val subscription: SubscriptionId,
    private val partition: Int,
    private val source: EntrySource,
    private val ledger: FailureLedger,
    private val pause: PartitionPause,
    private val readRetry: RetryPolicy,
    private val clock: Clock,
    /** How the handler's failures are classified: an unrecoverable one parks marked so. */
    private val classification: FailureClassification,
    /** The handler's own retry budget, which its classification reads. */
    private val handlerRetry: HandlerRetry?,
    /** The budget the handler was retried by before it parked, which the park's warning names. */
    private val retry: RetryPolicy,
    private val backpressure: BackpressureOptions,
    /** Whether a [HandlingRejectedException] parked here is marked [Recoverable.UNRECOVERABLE] (#7456). */
    private val rejectionsUnrecoverable: Boolean = false,
) {
    private val entries = ParkedAggregates(ledger)

    /**
     * Parks [sourced]'s aggregate at [fromVersion] (its own, or the one a gap before it misses), and at [fromPosition]
     * in a topic (defaults to [sourced]'s own position), after [failure], once the partition
     * runs again ([PartitionPause]), retried until it is stored. Returns the entry, and whether the ledger changed
     * ([ParkedAggregates.park]): the worker then holds the aggregate back and tells of the parking.
     */
    suspend fun park(
        sourced: SourcedEntry,
        failure: Throwable,
        fromVersion: Int,
        fromPosition: Long? = source.sourcePosition(sourced),
    ): Pair<ParkedAggregate, Boolean> {
        val stream = sourced.stream
        val kind = classOf(failure)
        val unrecoverable = isUnrecoverable(failure, kind)
        val entry = ParkedAggregate(
            subscription,
            stream.ref,
            partition,
            fromVersion,
            classification.reasonOf(failure),
            clock.millis(),
            fromPosition,
            // As 9.x records its RecoverableType: an unrecoverable failure is not retried automatically either.
            recoverable = if (unrecoverable) Recoverable.UNRECOVERABLE else Recoverable.UNKNOWN,
            fromIncarnation = source.incarnation,
        )
        val after = when {
            failure is VersionGapException -> "the topic did not deliver it (${VersionGapException.CODE})"
            failure is HandlingRejectedException -> if (unrecoverable) {
                "an unrecoverable rejection, which it does not retry automatically"
            } else {
                "a rejection"
            }
            failure is UndecodableEntryException -> "an undecodable message"
            unrecoverable -> "an unrecoverable failure, which it does not retry automatically"
            kind == FailureClass.BACKPRESSURE ->
                "${backpressure.maxAttempts} attempts its downstream pushed back"
            else -> "${retry.maxAttempts} attempts"
        }
        if (failure is UnreadableScheduleRuleException) {
            // The throwable's message/cause quotes the schedule rule; detailed failure was logged at DEBUG (#8200).
            workerLogger.warn {
                "Subscription $subscription parks ${stream.ref} from version $fromVersion after $after: " +
                    "the ${failure.part} of schedule ${failure.key} cannot be read on this node."
            }
        } else {
            workerLogger.warn(failure) {
                "Subscription $subscription parks ${stream.ref} from version $fromVersion after $after."
            }
        }
        // The ledger may sit on what paused the partition: it is written once the partition runs again. With no lane
        // left to end the pause, this wait does, at its bound (#10762); the write is then retried until it is stored.
        pause.awaitRunning()
        replaceEarlierIncarnation(stream.ref)
        val tries = ParkTries(clock, entry.failedAt)
        var stored: ParkedAggregate?
        do {
            stored = retryForever(readRetry, { "park ${stream.ref} for $subscription" }) { parks(entry, tries) }
            // Unchanged, another parking holds the failed entry back, unless it was resolved since: then it parks anew.
        } while (stored == null && !holds(stream.ref))
        return (stored ?: entry) to (stored != null)
    }

    /**
     * Whether the ledger parks [ref], told in the same write that this worker holds an entry back behind that parking
     * ([FailureLedger.hold]): whoever resolves it then reads that entry first ([resolve]), so the checkpoint may pass
     * it. False when the ledger parks it no more: nothing but this worker knows of the entry (#10760).
     *
     * Unlike a park, it does not wait for a paused partition to run: the entry keeps its place in the window until the
     * ledger is told, and a window full of such entries would let none in whose handling ends the pause.
     */
    suspend fun holds(ref: AggregateRef): Boolean = retryForever(readRetry, { "hold back $ref for $subscription" }) {
        ledger.hold(subscription, ref)
    }

    /**
     * Parks [parked]'s aggregate again from there, for its reason: this worker holds it back by [parked], and the ledger
     * parks it no more ([holds]), resolved behind the worker (#10760). At a failure time of its own, later than the one
     * resolved: whoever reads both takes an earlier one for a late record of that. Its automatic retries start anew, and
     * a request left for the one resolved went with it. Returns the entry stored; null when another writer's parks the
     * aggregate by now.
     *
     * Retried until it is stored; or tried [once], its failure thrown, for a caller that a stop of the partition does
     * not cancel, and that must not go on writing for it.
     */
    suspend fun putBack(parked: ParkedAggregate, once: Boolean = false): ParkedAggregate? {
        val entry = parked.copyWith(
            failedAt = maxOf(clock.millis(), parked.failedAt + 1),
            retries = 0,
            lastRetryAt = null,
            request = null,
            unknownRequest = null,
            nextAttemptAt = null,
            revision = 0,
        )
        val tries = ParkTries(clock, entry.failedAt)
        val stored = if (once) {
            ledger.parkOnce(entry)
        } else {
            retryForever(readRetry, { "park ${entry.ref} again for $subscription" }) { parks(entry, tries) }
        } ?: return null
        workerLogger.warn {
            "Subscription ${subscription.name} in partition $partition has no ledger entry of ${stored.ref} any more, " +
                "parked from version ${stored.fromVersion}: resolved elsewhere. It is replayed from there, as a retry, " +
                "with the entries it held back, and parked again until then."
        }
        return stored
    }

    /**
     * Resolves [ref]'s entry when it is of another incarnation of the topic (#7410). The start re-parks such an entry as
     * skip-only, holding nothing back, so the aggregate's records of this incarnation are handled; left there, it would
     * keep the ledger from taking this parking ([ParkedAggregates.park] keeps the entry there), which no operator would see
     * and nothing would retry. Asked only of a source that tells incarnations: one read before each of its parks,
     * parks being rare. Not atomic with the park that follows: a park of another writer that lands between the two is
     * kept, and a stop between them leaves the failing record before the checkpoint, for the next owner to park.
     */
    private suspend fun replaceEarlierIncarnation(ref: AggregateRef) {
        if (source.incarnation == null) {
            return
        }
        val earlier = retryForever(readRetry, { "read the entry of $ref for $subscription" }) {
            ledger.parked(subscription, ref)
        }?.takeIf { source.ofAnotherIncarnation(it) } ?: return
        retryForever(readRetry, { "resolve the earlier incarnation's entry of $ref for $subscription" }) {
            entries.resolve(subscription, ref, earlier.partition, earlier.failedAt)
        }
        workerLogger.warn {
            "Subscription $subscription parks $ref again, in incarnation ${source.incarnation} of ${source.name}: " +
                "its entry of the earlier incarnation ${earlier.fromIncarnation ?: "none named"}, parked from version " +
                "${earlier.fromVersion} for ${earlier.reason}, is replaced; what it held back of that topic went with it."
        }
    }

    /**
     * Records in the ledger that a retry failed again at [sourced], from where the aggregate is now parked, at
     * [fromVersion] and, in a topic, [fromPosition], while it is parked in partition [from], the one the retry read
     * it in, by the parking that failed at [parking]; returns the entry that parks the aggregate now, and whether it is
     * this one, or the one another writer parked it by meanwhile ([standing]).
     */
    suspend fun repark(
        sourced: SourcedEntry,
        failure: Throwable,
        from: Int,
        parking: Long,
        fromVersion: Int,
        fromPosition: Long?,
    ): Pair<ParkedAggregate, Boolean> {
        val stream = sourced.stream
        if (failure is UnreadableScheduleRuleException) {
            logger.warn {
                "Subscription $subscription keeps ${stream.ref} parked, now from version $fromVersion: " +
                    "the ${failure.part} of schedule ${failure.key} cannot be read on this node."
            }
        } else {
            logger.warn(failure) {
                "Subscription $subscription keeps ${stream.ref} parked, now from version $fromVersion."
            }
        }
        val unrecoverable = isUnrecoverable(failure, classOf(failure))
        val entry = ParkedAggregate(
            subscription,
            stream.ref,
            partition,
            fromVersion,
            classification.reasonOf(failure),
            clock.millis(),
            fromPosition,
            fromIncarnation = source.incarnation,
        )
        val standing = standing(entry, from, parking)
        if (!unrecoverable || standing !== entry) {
            return standing to (standing === entry)
        }
        // A repark keeps the entry's recoverability ([ParkedAggregates.repark]); a failure no retry changes is marked as a
        // park marks it, so the parked retries leave it to an operator (#9784). Fenced by this repark's failure time:
        // a parking another writer made since is left as it is.
        val marked = retryForever(readRetry, { "mark ${entry.ref} unrecoverable for $subscription" }) {
            entries.markRecoverable(subscription, entry.ref, Recoverable.UNRECOVERABLE, entry.failedAt).afterOrNull
        }
        return (marked ?: entry) to true
    }

    /**
     * Whether [failure], classified [kind], is one no automatic retry changes: classified unrecoverable, or a
     * [HandlingRejectedException] on a subscription whose rejections are unrecoverable (#7456). A park and a repark
     * mark it alike (#9784).
     */
    private fun isUnrecoverable(failure: Throwable, kind: FailureClass?): Boolean =
        kind == FailureClass.UNRECOVERABLE || (failure is HandlingRejectedException && rejectionsUnrecoverable)

    /** How [failure] is classified; a rejection is a business outcome, not classified. */
    private fun classOf(failure: Throwable): FailureClass? =
        if (failure is HandlingRejectedException) null else classification.classify(failure, handlerRetry)

    /**
     * Moves [parked]'s position in the ledger to [next] after an earlier entry in the retry ended unrecorded, so a
     * crash before resolve never replays the unrecorded entry behind [next] (#7816). Keeps [parked]'s reason and
     * failure time; writes no new record when the entry is already gone, re-homed, or parked anew by another writer
     * (which then parks it from where that writer did, and the retry's later writes, naming [parked]'s failure time,
     * leave it standing).
     */
    suspend fun advance(parked: ParkedAggregate, next: SourcedEntry): ParkedAggregate =
        parked.copyWith(
            fromVersion = next.stream.version,
            fromPosition = source.sourcePosition(next),
        ).also { standing(it, parked.partition, parked.failedAt) }

    /**
     * Records in the ledger that [parked]'s aggregate can no longer be retried, only skipped: the source does not
     * hold what it is parked from any more ([gone]). Its reason is [gone]'s message as it is, not a failure's reason
     * (`FailureReasons`): Wow writes that message from positions alone, so it holds no value ([UnrecoverableException]).
     */
    suspend fun unrecoverable(parked: ParkedAggregate, gone: UnrecoverableException): ParkedAggregate {
        logger.error {
            "Subscription $subscription cannot retry ${parked.ref}: ${gone.message} It can only be skipped."
        }
        val skipOnly = parked.copyWith(reason = gone.message.orEmpty(), failedAt = clock.millis(), skipOnly = true)
        return standing(skipOnly, parked.partition, parked.failedAt)
    }

    /**
     * Resolves [parked]'s entry after a retry handled every parked stream it read in its partition; null when it is
     * resolved, or was resolved meanwhile, by a skip. Otherwise the entry that still parks the aggregate: one re-homed
     * to another partition meanwhile, its entries there never handled by this retry, or one another writer parked it
     * by while the retry ran, at another failure time (#8834); either stands. So does the parking itself when it is no
     * longer at [revision], the one read before the source was last read (null for any): an entry may be held back
     * behind it since ([holds]). [removed] is told the entry the ledger removed, as it held it, when it removed one.
     * Retried until the ledger answers: a retry that ended with the write's failure would handle everything again.
     */
    suspend fun resolve(
        parked: ParkedAggregate,
        revision: Long?,
        removed: (ParkedAggregate) -> Unit,
    ): ParkedAggregate? = retryForever(readRetry, { "resolve ${parked.ref} for $subscription" }) {
        when (val outcome = entries.resolve(subscription, parked.ref, parked.partition, parked.failedAt, revision)) {
            is Parking.Changed -> {
                outcome.removedOrNull?.let(removed)
                null
            }
            Parking.Absent -> null
            is Parking.Refused -> outcome.held
        }
    }

    /**
     * Writes [entry] in place of the parking that failed at [parking] in partition [from]; returns [entry], or, when
     * the ledger holds another parking of the aggregate in [from] (parked anew by another writer meanwhile), that one.
     */
    private suspend fun standing(entry: ParkedAggregate, from: Int, parking: Long): ParkedAggregate {
        pause.awaitRunning()
        return retryForever(readRetry, { "repark ${entry.ref} for $subscription" }) {
            when (val outcome = entries.repark(entry, from, parking)) {
                is Parking.Changed, Parking.Absent -> entry
                is Parking.Refused -> outcome.held.takeIf { it.partition == from && !it.isOf(entry) } ?: entry
            }
        }
    }

    /** Parks [entry]'s aggregate across lost answers and concurrent resolutions: the stored entry if parked by it. */
    private suspend fun parks(entry: ParkedAggregate, tries: ParkTries): ParkedAggregate? =
        tries.park(entries) { entry.copyWith(failedAt = it) }.afterOrNull

    private companion object {
        /** Named as before the rename, so that the lines a retry writes keep their log category. */
        private val logger = KotlinLogging.logger("me.ahoo.wow.runtime.subscription.RetryWrites")
    }
}

/**
 * Parks [entry]'s aggregate in one attempt, its failure thrown, unless the ledger parks the aggregate by [entry] all
 * the same, the attempt's answer lost: then returns the stored entry too.
 */
@Suppress("TooGenericExceptionCaught") // Whatever the write threw, the ledger says whether it was applied.
private suspend fun FailureLedger.parkOnce(entry: ParkedAggregate): ParkedAggregate? = try {
    val initial = entry.copyWith(revision = 0)
    if (replace(null, initial)) {
        initial
    } else {
        val current = parked(entry.subscription, entry.ref)
        when {
            current == null -> null
            current.isOf(entry) -> current
            current.fromVersion <= entry.fromVersion -> null
            else -> {
                val bumped = if (entry.failedAt == current.failedAt) {
                    entry.copyWith(failedAt = current.failedAt + 1)
                } else {
                    entry
                }
                val next = current.placedAs(bumped)
                if (replace(current, next)) next else null
            }
        }
    }
} catch (failure: Exception) {
    runCatching { parked(entry.subscription, entry.ref)?.takeIf { it.isOf(entry) } }.getOrNull() ?: throw failure
}

/**
 * Whether this, read from the ledger, is [entry] as its writer wrote it: of its failure time, which tells parkings
 * apart, its version and its reason.
 */
internal fun ParkedAggregate.isOf(entry: ParkedAggregate): Boolean =
    failedAt == entry.failedAt && fromVersion == entry.fromVersion && reason == entry.reason

/** The worker's: the park's warning is logged as it was. */
private val workerLogger = KotlinLogging.logger(SubscriptionWorker::class.java.name)
