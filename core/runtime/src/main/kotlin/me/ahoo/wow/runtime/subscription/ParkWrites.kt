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
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.HandlingRejectedException
import me.ahoo.wow.kernel.schedule.UnreadableScheduleRuleException
import me.ahoo.wow.spi.id.GlobalIdGenerator
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkAttempt
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.Parking
import me.ahoo.wow.spi.ledger.ParkingToken
import me.ahoo.wow.spi.ledger.placedAs
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.ledger.tokenInPartition
import me.ahoo.wow.spi.redacted
import me.ahoo.wow.spi.subscription.FailureClass
import me.ahoo.wow.spi.subscription.SubscriptionId
import java.time.Clock
import kotlin.time.Duration.Companion.days

/**
 * What a [SubscriptionWorker] writes to the ledger: the park of an aggregate whose handler failed ([park]), and, when a
 * retry of a parked aggregate ends, where the aggregate is parked now and why, when it did not handle all of it, else
 * its resolution. A park and a repark wait for the partition to run again, a wait that ends a pause past its bound once
 * nothing holds it any more ([PartitionPause.awaitRunning]), and are retried until they are stored. So are the
 * resolution ([resolve]), that the worker holds an entry back ([holds]), and, from the partition's lanes, a parking put
 * back that went from the ledger behind the worker ([putBack]), which wait for no pause to end.
 *
 * Each is fenced by a [ParkingToken] naming the partition and `parkingId` the retry read the entry with
 * ([ParkedAggregates.repark], [ParkedAggregates.handOver]): an entry parked in another partition meanwhile is no longer
 * this retry's, and nothing of it is written over nor resolved. A parking
 * another writer made while the retry ran (a cross-context rejection read on another node, #8834) carries another
 * `parkingId` and stands, neither written over nor resolved, and the aggregate stays parked by it.
 *
 * A write that threw may have been applied, its answer lost. Tried again, [ParkAttempt] recognizes the writer's own
 * earlier `parkingId` without inspecting wall-clock timestamps (#10877, #10879, #10958). The count of a retry mints no
 * `parkingId`: it is recognized by the start it stamped ([countRetry]).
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
     * runs again ([PartitionPause]), retried until it is stored. What completes with this write ends at the sequence
     * [through] (defaults to [sourced]'s own). An entry of another incarnation of the topic gives way to it in the same
     * write ([placedOver]). Returns the entry, and whether the ledger changed ([ParkedAggregates.parkOver]): the worker
     * then holds the aggregate back and tells of the parking.
     */
    suspend fun park(
        sourced: SourcedEntry,
        failure: Throwable,
        fromVersion: Int,
        fromPosition: Long? = source.sourcePosition(sourced),
        through: Long = sourced.position.sequence,
    ): Pair<ParkedAggregate, Boolean> {
        val stream = sourced.stream
        val kind = classOf(failure)
        val unrecoverable = isUnrecoverable(failure, kind)
        val template = ParkedAggregate.of(
            subscription = subscription,
            ref = stream.ref,
            partition = partition,
            fromVersion = fromVersion,
            reason = classification.reasonOf(failure),
            failedAt = clock.millis(),
            fromPosition = fromPosition,
            // As 9.x records its RecoverableType: an unrecoverable failure is not retried automatically either.
            recoverable = if (unrecoverable) Recoverable.UNRECOVERABLE else Recoverable.UNKNOWN,
            fromIncarnation = source.incarnation,
            // An earlier parking that takes this one's place holds all of it back too.
            heldThrough = through,
        )
        val after = parkAfter(failure, kind, unrecoverable)
        if (failure is UnreadableScheduleRuleException) {
            // The throwable's message/cause quotes the schedule rule; detailed failure was logged at DEBUG (#8200).
            workerLogger.warn {
                "Subscription $subscription parks ${stream.ref} from version $fromVersion after $after: " +
                    "the ${failure.part} of schedule ${failure.key} cannot be read on this node."
            }
        } else {
            workerLogger.warn(classification.forLog(failure)) {
                "Subscription $subscription parks ${stream.ref} from version $fromVersion after $after: " +
                    "${template.reason}."
            }
        }
        // The ledger may sit on what paused the partition: it is written once the partition runs again. With no lane
        // left to end the pause, this wait does, at its bound (#10762); the write is then retried until it is stored.
        pause.awaitRunning()
        val attempt = ParkAttempt()
        val replacedById = HashMap<String, ParkedAggregate>()
        var stored: ParkedAggregate?
        do {
            stored = retryForever(readRetry, { "park ${stream.ref} for $subscription" }) {
                var currentId = ""
                val outcome = attempt.run { id ->
                    currentId = id
                    val entry = template.copyWith(parkingId = id, failedAt = attempt.nextFailedAt(clock.millis()))
                    entries.parkOver(entry) { current, incoming -> placedOver(current, incoming, replacedById) }
                }
                earlierReplaced(outcome, attempt, currentId, replacedById)?.let(::warnReplaced)
                outcome.afterOrNull
            }
            // Unchanged, another parking holds the failed entry back, unless it was resolved since: then it parks anew.
        } while (stored == null && !holds(stream.ref, through))
        return (stored ?: template) to (stored != null)
    }

    /**
     * Whether the ledger parks [ref], told in the same write that this worker holds entries back behind that parking,
     * the last at the sequence [through] ([FailureLedger.hold]): whoever resolves it then reads them first ([resolve]),
     * and whoever skips it discards them, so the checkpoint may pass them. False when the ledger parks it no more:
     * nothing but this worker knows of them (#10760).
     *
     * Unlike a park, it does not wait for a paused partition to run: the entry keeps its place in the window until the
     * ledger is told, and a window full of such entries would let none in whose handling ends the pause.
     */
    suspend fun holds(ref: AggregateRef, through: Long): Boolean =
        retryForever(readRetry, { "hold back $ref for $subscription" }) { ledger.hold(subscription, ref, through) }

    /** Waits for a paused partition to run again, as a park and a repark do ([PartitionPause.awaitRunning]). */
    suspend fun awaitRunning() = pause.awaitRunning()

    /**
     * Counts the automatic retry of [parked], as leased [until], as started now ([ParkedAggregates.countRetry]): the
     * entry as counted, or null when it is not this owner's to start any more, since another owner leased or counted
     * one, an operator changed the entry, or it was resolved or parked anew. Its token names no revision, so what a
     * worker holds back behind the parking meanwhile ([holds]) does not refuse it.
     *
     * A count that threw may have landed, its answer lost: left at that, a last retry would be spent with no handler
     * run and nobody told. So it is asked once more, for the same start: it counts now when the first did not land, and
     * is refused when it did, by the entry that carries that count ([carries]). The retry then goes on, and a last one
     * that fails is told as exhausted as any other. It is asked no more than that, since the caller holds a place under
     * the partition's throttle, its probe while it is paused, and, for a sink's, the room of one record, which all the
     * sink's partitions share ([RecordBudget]): a second failure is thrown, and the entry is due again when the lease
     * ends, or, had a count landed all the same, that retry is spent. No handler's timeout runs yet, so what bounds how
     * long all that is held is the time the ledger's store gives each of its calls (its `operation-timeout`), twice.
     */
    suspend fun countRetry(parked: ParkedAggregate, until: Long): ParkedAggregate? {
        val token = parked.tokenInPartition
        val at = clock.millis()
        val counted = try {
            entries.countRetry(token, until, at)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // Whatever the write threw, it may have landed.
            failure: Exception,
        ) {
            workerLogger.warn(failure.redacted()) {
                "Subscription $subscription got no answer to its count of a retry of ${parked.ref}; asking once more."
            }
            val again = entries.countRetry(token, until, at)
            // The first landed and took the lease off: that is what refuses the second.
            if (again is Parking.Refused && again.held.carries(parked, at)) return again.held
            again
        }
        return counted.afterOrNull
    }

    /**
     * Whether this entry carries this owner's count of a retry of [parked] started [at]: the same parking, one retry
     * more, started then. Another owner's count is stamped otherwise: it leases the entry only once this lease has
     * ended by its clock, and counts later still. Only one made in the very millisecond [at], this lease having ended
     * by then, could be taken for this one: the handler would run on both, as deliveries at least once allow.
     */
    private fun ParkedAggregate.carries(parked: ParkedAggregate, at: Long): Boolean =
        parkingId == parked.parkingId && retries == parked.retries + 1 && lastRetryAt == at

    /**
     * Has [parked] await the receipts of [commands] ([ParkedAggregates.awaitCommands]), which a retry of its execution
     * at [version] is about to send to other contexts, [retries] automatic retries made. Returns the entry that awaits
     * them, stored now or by an earlier try whose answer was lost; null when the parking is not this retry's any more,
     * parked anew or resolved meanwhile: what stands instead is left as it is.
     *
     * A write that fails is thrown, before anything is sent: it fails the handling, which is then tried again as after
     * any failure of what the handler depends on.
     */
    suspend fun awaitCommands(
        parked: ParkedAggregate,
        version: Int,
        retries: Int,
        automatic: Boolean,
        commands: Set<String>,
    ): ParkedAggregate? {
        val token = parked.tokenInPartition
        return when (val outcome = entries.awaitCommands(token, version, retries, automatic, commands)) {
            is Parking.Changed -> outcome.after
            // Of the parking itself, it says that the commands are awaited already.
            is Parking.Refused -> outcome.held.takeIf { token.matches(it) }
            Parking.Absent -> null
        }
    }

    /**
     * Parks [parked]'s aggregate again from there, for its reason: this worker holds it back by [parked], and the ledger
     * parks it no more ([holds]), resolved behind the worker (#10760). Mints a fresh `parkingId`, starts automatic
     * retries anew, and drops any request left for the resolved parking. What the ledger was told is held back went with
     * that parking, so this one says anew how far the worker holds entries back: through the sequence [held], 0 for none
     * ([ParkStates.heldThrough]). Returns the entry stored; null when another writer's parks the aggregate by now.
     *
     * Retried until it is stored; or tried [once], its failure thrown, for a caller that a stop of the partition does
     * not cancel, and that must not go on writing for it.
     */
    suspend fun putBack(parked: ParkedAggregate, held: Long, once: Boolean = false): ParkedAggregate? {
        val template = parked.copyWith(
            failedAt = maxOf(clock.millis(), parked.failedAt + 1),
            retries = 0,
            lastRetryAt = null,
            request = null,
            unknownRequest = null,
            nextAttemptAt = null,
            // As read when the retry was queued: the ledger's own entry says what is skipped and awaited by now.
            skipped = null,
            awaited = null,
            heldThrough = held.takeIf { it > 0L && parked.partition == partition },
            revision = 0,
        )
        val stored = if (once) {
            val entry = template.copyWith(parkingId = GlobalIdGenerator.UUID_V7.next())
            try {
                entries.park(entry).afterOrNull
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (
                @Suppress("TooGenericExceptionCaught") // Whatever the write threw, check whether our parkingId landed.
                failure: Exception,
            ) {
                runCatching { ledger.parked(entry.subscription, entry.ref)?.takeIf { it.parkingId == entry.parkingId } }
                    .getOrNull() ?: throw failure
            }
        } else {
            val attempt = ParkAttempt()
            retryForever(readRetry, { "park ${template.ref} again for $subscription" }) {
                attempt.run { id ->
                    val at = attempt.nextFailedAt(maxOf(clock.millis(), parked.failedAt + 1))
                    entries.park(template.copyWith(parkingId = id, failedAt = at))
                }.afterOrNull
            }
        } ?: return null
        workerLogger.warn {
            "Subscription ${subscription.name} in partition $partition has no ledger entry of ${stored.ref} any more, " +
                "parked from version ${stored.fromVersion}: resolved elsewhere. It is replayed from there, as a retry, " +
                "with the entries it held back, and parked again until then."
        }
        return stored
    }

    /**
     * What [incoming] makes of [current], the parking there: as [ParkedAggregates.park], unless [current] is of another
     * incarnation of the topic (#7410). The start re-parks such an entry as skip-only, holding nothing back, so the
     * aggregate's records of this incarnation are handled; left there, it would keep the ledger from taking this
     * parking, which no operator would see and nothing would retry. [incoming] takes its place whole then, failed later
     * and at the next revision: nothing [current] skipped, held back or was asked counts in this incarnation.
     *
     * [replacedById] keeps, by [incoming]'s `parkingId`, the entry of the other incarnation it is to replace, for
     * [earlierReplaced]; a write that lost its race asks again, and one that meets another writer's parking forgets it.
     */
    private fun placedOver(
        current: ParkedAggregate,
        incoming: ParkedAggregate,
        replacedById: MutableMap<String, ParkedAggregate>,
    ): ParkedAggregate? {
        if (source.ofAnotherIncarnation(current)) {
            replacedById[incoming.parkingId] = current
            return incoming.copyWith(
                failedAt = maxOf(incoming.failedAt, current.failedAt + 1),
                revision = current.revision + 1,
            )
        }
        replacedById.remove(incoming.parkingId)
        return if (current.fromVersion <= incoming.fromVersion) null else current.placedAs(incoming)
    }

    /**
     * The entry of another incarnation that [outcome], of the try [currentId] of [attempt], replaced; null when it
     * replaced none. An earlier try whose answer was lost comes back without what it replaced: [replacedById] tells it
     * then, unless that try inserted its entry, at revision 0, the other one gone by the time it wrote.
     */
    private fun earlierReplaced(
        outcome: Parking,
        attempt: ParkAttempt,
        currentId: String,
        replacedById: Map<String, ParkedAggregate>,
    ): ParkedAggregate? {
        if (outcome !is Parking.Changed) return null
        val before = outcome.before
        val after = outcome.after ?: return null
        return when {
            before != null -> before.takeIf { it.parked && source.ofAnotherIncarnation(it) }
            after.revision > 0L && attempt.isEarlierTry(after.parkingId, currentId) -> replacedById[after.parkingId]
            else -> null
        }
    }

    /** Warns that a park replaced [earlier], the aggregate's entry of an earlier incarnation of the topic. */
    private fun warnReplaced(earlier: ParkedAggregate) {
        workerLogger.warn {
            "Subscription $subscription parks ${earlier.ref} again, in incarnation ${source.incarnation} of " +
                "${source.name}: its entry of the earlier incarnation ${earlier.fromIncarnation ?: "none named"}, " +
                "parked from version ${earlier.fromVersion} for ${earlier.reason}, is replaced; what it held back of " +
                "that topic went with it."
        }
    }

    /**
     * Records in the ledger that a retry of [ref] failed again, from where the aggregate is now parked, at
     * [fromVersion] and, in a topic, [fromPosition], while it still matches [target]; returns the entry that parks the
     * aggregate now, and whether it is this one, or the one another writer parked it by meanwhile ([standing]). A break
     * in the log's history gives its reason itself, from versions alone ([LogHistoryGapException.reason]).
     */
    suspend fun repark(
        ref: AggregateRef,
        failure: Throwable,
        target: ParkingToken,
        fromVersion: Int,
        fromPosition: Long?,
    ): Pair<ParkedAggregate, Boolean> {
        val reason = (failure as? LogHistoryGapException)?.reason ?: classification.reasonOf(failure)
        if (failure is UnreadableScheduleRuleException) {
            logger.warn {
                "Subscription $subscription keeps $ref parked, now from version $fromVersion: " +
                    "the ${failure.part} of schedule ${failure.key} cannot be read on this node."
            }
        } else {
            logger.warn(classification.forLog(failure)) {
                "Subscription $subscription keeps $ref parked, now from version $fromVersion: $reason."
            }
        }
        val unrecoverable = isUnrecoverable(failure, classOf(failure))
        val entry = ParkedAggregate.of(
            subscription = subscription,
            ref = ref,
            partition = partition,
            fromVersion = fromVersion,
            reason = reason,
            failedAt = clock.millis(),
            fromPosition = fromPosition,
            fromIncarnation = source.incarnation,
        )
        val standing = standing(entry, target)
        val own = standing.parkingId == entry.parkingId
        if (!unrecoverable || !own) {
            return standing to own
        }
        // A repark keeps the entry's recoverability ([ParkedAggregates.repark]); a failure no retry changes is marked as a
        // park marks it, so the parked retries leave it to an operator (#9784). Fenced by this repark's parkingId:
        // a parking another writer made since is left as it is.
        val marked = retryForever(readRetry, { "mark ${entry.ref} unrecoverable for $subscription" }) {
            entries.markRecoverable(standing.token, Recoverable.UNRECOVERABLE).afterOrNull
        }
        return (marked ?: standing) to true
    }

    /** Human-readable description of what led to parking [failure], used in the park's warning log. */
    private fun parkAfter(failure: Throwable, kind: FailureClass?, unrecoverable: Boolean): String = when {
        failure is VersionGapException -> "the topic did not deliver it (${VersionGapException.CODE})"
        failure is HandlingRejectedException -> if (unrecoverable) {
            "an unrecoverable rejection, which it does not retry automatically"
        } else {
            "a rejection"
        }
        failure is UndecodableEntryException -> "an undecodable message"
        unrecoverable -> "an unrecoverable failure, which it does not retry automatically"
        kind == FailureClass.BACKPRESSURE -> if (retry.maxInPlace.isFinite()) {
            "its backpressure attempts in place (at most ${backpressure.maxAttempts}, within ${retry.maxInPlace})"
        } else {
            "${backpressure.maxAttempts} attempts its downstream pushed back"
        }
        kind == FailureClass.SYSTEMIC -> "its systemic retries in place (within ${retry.maxInPlace})"
        else -> if (retry.maxInPlace.isFinite()) {
            "its attempts in place (at most ${retry.maxAttempts}, within ${retry.maxInPlace})"
        } else {
            "${retry.maxAttempts} attempts"
        }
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
     * crash before resolve never replays the unrecorded entry behind [next] (#7816). Keeps [parked]'s `parkingId`,
     * reason, and failure time; writes no new record when the entry is already gone, or parked anew or in another
     * partition by another writer.
     */
    suspend fun advance(parked: ParkedAggregate, next: SourcedEntry): ParkedAggregate =
        parked.copyWith(
            fromVersion = next.stream.version,
            fromPosition = source.sourcePosition(next),
        ).also { standing(it, parked.tokenInPartition) }

    /**
     * Records in the ledger that [parked]'s aggregate can no longer be retried, only skipped: the source does not
     * hold what it is parked from any more ([gone]). Mints a new `parkingId` so any standing operator retry request is
     * cleared. Its reason is [gone]'s message as it is, not a failure's reason (`FailureReasons`): Wow writes that
     * message from positions alone, so it holds no value ([UnrecoverableException]).
     */
    suspend fun unrecoverable(parked: ParkedAggregate, gone: UnrecoverableException): ParkedAggregate {
        logger.error {
            "Subscription $subscription cannot retry ${parked.ref}: ${gone.message} It can only be skipped."
        }
        val skipOnly = parked.copyWith(
            parkingId = GlobalIdGenerator.UUID_V7.next(),
            reason = gone.message.orEmpty(),
            failedAt = clock.millis(),
            skipOnly = true,
        )
        return standing(skipOnly, parked.tokenInPartition)
    }

    /**
     * Resolves [parked]'s entry after a retry handled every parked stream it read in its partition; null when it is
     * resolved, or was resolved meanwhile, by a skip. Otherwise the entry that still parks the aggregate: one another
     * writer parked it by while the retry ran (#8834), or one in another partition, its entries there never handled by
     * this retry; either stands. So does the parking itself when it is no longer at [revision], the
     * one read before the source was last read (null for any): an entry may be held back behind it since ([holds]).
     *
     * What was skipped of the aggregate before stays in the ledger ([ParkedAggregates.handOver]): a restart below it
     * still passes over it (#10763). So does what the retry awaits the receipts of, for [AWAIT_TTL_MS] at most: the
     * rejection of one of them then goes on with the retries made ([ParkedAggregates.takeOverRejection]). Where
     * [receiptsPark] the subscription's aggregates ([parkedByReceipts]), what was skipped is kept that long at least.
     * [removed] is told the parking that ended, as the ledger held it, when one did. Retried until the ledger answers: a
     * retry that ended with the write's failure would handle everything again.
     */
    suspend fun resolve(
        parked: ParkedAggregate,
        revision: Long?,
        receiptsPark: Boolean = false,
        removed: (ParkedAggregate) -> Unit,
    ): ParkedAggregate? = retryForever(readRetry, { "resolve ${parked.ref} for $subscription" }) {
        val token = parked.tokenInPartition.let { if (revision != null) it.atRevision(revision) else it }
        val until = clock.millis() + AWAIT_TTL_MS
        when (val outcome = entries.handOver(token, until, skippedUntil = until.takeIf { receiptsPark })) {
            is Parking.Changed -> {
                outcome.before?.let(removed)
                null
            }
            Parking.Absent -> null
            is Parking.Refused -> outcome.held
        }
    }

    /**
     * Writes [entry] in place of [target]; returns [entry], or, when the ledger holds another parking of the aggregate
     * in [target]'s partition (parked anew by another writer meanwhile), that one.
     */
    private suspend fun standing(entry: ParkedAggregate, target: ParkingToken): ParkedAggregate {
        pause.awaitRunning()
        return retryForever(readRetry, { "repark ${entry.ref} for $subscription" }) {
            when (val outcome = entries.repark(target, entry)) {
                is Parking.Changed -> outcome.after ?: entry
                Parking.Absent -> entry
                is Parking.Refused ->
                    outcome.held.takeIf { it.partition == target.partition && it.parkingId != entry.parkingId } ?: entry
            }
        }
    }

    companion object {
        /**
         * How long an entry whose parking ended waits for the receipts of what its last retry sent to other contexts,
         * and keeps what was skipped of the aggregate of a saga they may park again ([parkedByReceipts]). A target
         * answers once it reads the command, so one silent for this long is not expected to answer any more; a rejection
         * that comes later still parks the aggregate, its retries counted anew and what was skipped forgotten.
         */
        val AWAIT_TTL_MS: Long = 7.days.inWholeMilliseconds

        /** Named as before the rename, so that the lines a retry writes keep their log category. */
        private val logger = KotlinLogging.logger("me.ahoo.wow.runtime.subscription.RetryWrites")
    }
}

/** The worker's: the park's warning is logged as it was. */
private val workerLogger = KotlinLogging.logger(SubscriptionWorker::class.java.name)
