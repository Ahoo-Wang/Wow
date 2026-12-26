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
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.spi.id.GlobalIdGenerator
import me.ahoo.wow.spi.subscription.SubscriptionId
import kotlin.time.Duration

/**
 * One parked aggregate: [subscription] stopped handling [ref], in its source's [partition], at its stream
 * [fromVersion], at [failedAt] (epoch milliseconds), because of [reason]. The owner of [partition] retries it.
 *
 * [parkingId] identifies this parking instance (minted as a UUIDv7 on each new failure), separating parking identity
 * from wall-clock [failedAt] so re-parkings in the same millisecond or across clock steps never collide. Re-home,
 * advance, hold, mark, retry spec, request, claim, count, schedule, adopt, and restate keep [parkingId]; every new
 * failure mints a new one, and so does a shared subscription that takes a former member's entry over.
 *
 * [fromPosition] is where that stream lies in the subscription's source when the source cannot be read by aggregate:
 * the offset of its record in another context's topic, whose partition the ref's key always maps to. A retry re-scans
 * that partition from it, keeping the records keyed by [ref]. Null for a subscription of the log, which reads an
 * aggregate's streams by version. A topic of commands or receipts commits nothing, so its subscription parks at
 * [fromVersion] 1 and goes by [fromPosition] alone.
 *
 * [skipOnly] is set when the source no longer holds what the entry is parked from: its [fromPosition] is not retained
 * any more, or the aggregate's records are now in another partition. Such an entry is never retried, automatically or
 * by an operator, whatever it is marked ([recoverable]): it can only be skipped. [reason] is then the text that says
 * why, nothing more.
 *
 * Its long-horizon retry state: the owner of the aggregate's partition retries the entry automatically by a
 * [ParkedRetrySpec] ([retrySpec] when an operator applied one, else the subscription's), [retries] times so far, the
 * last one started at [lastRetryAt] (epoch milliseconds). [recoverable] is what an operator marked it: an entry marked
 * [Recoverable.UNRECOVERABLE] is not retried automatically, though it can still be retried by hand;
 * [unknownRecoverable] holds a wire name stored by a later version that this one does not know. [request] is an
 * operator's retry or skip that the partition's owner has not taken yet; [unknownRequest] is one that a later version
 * stored and this one does not know, left for an owner that does.
 *
 * [nextAttemptAt] (epoch milliseconds) is when the owner next looks at the entry: the next automatic retry it computed
 * by the spec, the end of the lease or claim it took on a retry or a request, [NEVER] for one that is not retried
 * automatically, null until it has looked. Only the owner sets it; a retry counted as it starts, and an operator's
 * change of the entry, clear it, so the owner looks at the entry again on its next scan ([FailureLedger.due]). A retry
 * spec changed in the host's configuration applies to an entry from the retry after the one it is scheduled for.
 *
 * [revision] is the ledger's concurrency token, not an operator's fact: the number of stored changes of the entry
 * since it parked ([FailureLedger]). A new entry parked by Wow starts at 0.
 *
 * [fromIncarnation] is the incarnation of the topic whose offset [fromPosition] is
 * ([me.ahoo.wow.spi.transport.PartitionedSource.incarnation]): null for a log, and for a source that tells none. The
 * ledger stores and returns it; what an entry of another incarnation means is its subscription's to decide.
 *
 * [parked] is whether the entry holds its aggregate back. One that does not is what remains of a parking that ended:
 * what an operator skipped ([skipped]), what is awaited of the commands a retry sent ([awaited]), or both. It holds
 * nothing back and no operator sees it, and the partition's owner takes it off once it is of no more use: what was
 * skipped, once the stored checkpoint has passed it and [nextAttemptAt] is over; what is awaited, at [nextAttemptAt] at
 * the latest, for receipts that never come. [nextAttemptAt] is null when neither waits for a time: only a saga of the
 * log keeps what was skipped for one, since a late receipt may park its aggregate below that, long after the checkpoint
 * passed it. The entry keeps the [parkingId] of the parking that ended; the aggregate's next failure parks it under
 * another. An entry that parks its aggregate may carry both as well.
 *
 * [heldThrough] is how far the parking held its aggregate's entries back, as the ledger was told ([FailureLedger.hold]):
 * a skip discards them through there, also on an owner that has not read as far since it started.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
@Poko
class ParkedAggregate @InternalWowApi constructor(
    val subscription: SubscriptionId,
    val ref: AggregateRef,
    val partition: Int,
    val fromVersion: Int,
    val reason: String,
    val failedAt: Long,
    val fromPosition: Long? = null,
    val skipOnly: Boolean = false,
    val retries: Int = 0,
    val lastRetryAt: Long? = null,
    val retrySpec: ParkedRetrySpec? = null,
    val recoverable: Recoverable = Recoverable.UNKNOWN,
    val request: LedgerRequest? = null,
    val nextAttemptAt: Long? = null,
    val revision: Long = 0,
    val fromIncarnation: String? = null,
    /**
     * The wire name of a request stored by a later version that this node does not recognize (`null` when there is
     * none or [request] holds the known value): kept apart from [request] so an unrecognized request is never treated
     * as absent.
     *
     * A store reads the name it stored by `WireNames.entryOf`: a request it gives goes in [request], and a name it
     * gives none for goes here, never both. It writes this name back unchanged wherever it would write [request]'s.
     * Only a name this version does not know belongs here: a known one would never be acted on.
     */
    val unknownRequest: String? = null,
    /**
     * The wire name of a recoverability mark stored by a later version that this node does not recognize (`null` when
     * [recoverable] holds the known value): kept apart from [Recoverable.UNKNOWN] so an unrecognized mark is never
     * treated as unset during adoption or overwritten by unrelated updates.
     *
     * A store reads the name it stored by `WireNames.entryOf`: a mark it gives goes in [recoverable], and a name it
     * gives none for sets [recoverable] to [Recoverable.UNKNOWN] and goes here. It writes this name back unchanged
     * wherever it would write [recoverable]'s. Only a name this version does not know belongs here.
     */
    val unknownRecoverable: String? = null,
    val parkingId: String = GlobalIdGenerator.UUID_V7.next(),
    /** Whether the entry holds its aggregate back; false for what remains of a parking that ended. */
    val parked: Boolean = true,
    /** What an operator skipped of the aggregate in [partition], of the topic's [fromIncarnation]. */
    val skipped: SkippedRange? = null,
    /**
     * What is awaited of the commands a retry of the aggregate sent to other contexts, and what tells a rejection that
     * parks nothing: the last one answered, and the versions an operator skipped.
     */
    val awaited: AwaitedReceipts? = null,
    /**
     * The highest sequence this parking holds back in its [partition], of the topic's [fromIncarnation]; null when the
     * ledger was told of none, and once the entry parks nothing.
     */
    val heldThrough: Long? = null,
) {
    init {
        require(parkingId.isNotBlank()) { "A parking id is never blank." }
        require(partition >= 0) { "A partition is never negative." }
        require(fromVersion >= 1) { "An event stream's version starts at 1." }
        require(fromPosition == null || fromPosition >= 0) { "A source position is never negative." }
        require(retries >= 0) { "The retries of a parked aggregate are never negative." }
        require(revision >= 0) { "A ledger revision is never negative." }
        require(request == null || unknownRequest == null) {
            "A parked entry cannot carry both a known request ($request) and an unknown one ($unknownRequest)."
        }
        require(
            unknownRequest == null ||
                (unknownRequest.isNotBlank() && WireNames.entryOf<LedgerRequest>(unknownRequest) == null),
        ) {
            "An unknown request must be a non-blank wire name not in LedgerRequest, not \"$unknownRequest\"."
        }
        require(recoverable == Recoverable.UNKNOWN || unknownRecoverable == null) {
            "A parked entry cannot carry both a known recoverable ($recoverable) and an unknown one ($unknownRecoverable)."
        }
        require(
            unknownRecoverable == null ||
                (unknownRecoverable.isNotBlank() && WireNames.entryOf<Recoverable>(unknownRecoverable) == null),
        ) {
            "An unknown recoverable must be a non-blank wire name not in Recoverable, not \"$unknownRecoverable\"."
        }
        require(parked || skipped != null || awaited != null) {
            "An entry that does not park its aggregate holds what was skipped, what is awaited, or both."
        }
        require(heldThrough == null || heldThrough >= 0) { "A partition's sequence is never negative." }
        require(parked || heldThrough == null) { "Only a parking holds entries back." }
    }

    /** Whether [spec]'s retries are spent: the entry is not retried automatically any more (9.x: not retryable). */
    fun exhausted(spec: ParkedRetrySpec): Boolean = retries >= spec.maxRetries

    /**
     * Whether the entry is retried automatically under [spec]: it is not [skipOnly], no operator marked it
     * unrecoverable, and [spec]'s retries are not spent.
     */
    fun retryable(spec: ParkedRetrySpec): Boolean =
        !skipOnly && recoverable != Recoverable.UNRECOVERABLE && !exhausted(spec)

    /**
     * When the next automatic retry under [spec] is due (epoch milliseconds), as 9.x computes it: [spec]'s minimum
     * backoff, doubled per retry made, after the last retry started (after the failure, before the first one), and
     * not before the last retry's claim expired ([ParkedRetrySpec.claimTtl]), so a retry that may still run on the
     * partition's former owner is not started twice. Null when the entry is not [retryable].
     */
    fun nextRetryAt(spec: ParkedRetrySpec): Long? {
        if (!retryable(spec)) {
            return null
        }
        val next = plus(lastRetryAt ?: failedAt, spec.backoff(retries))
        val claimed = lastRetryAt?.let { plus(it, spec.claimTtl) } ?: next
        return maxOf(next, claimed)
    }

    /** This ParkedAggregate with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    @Suppress("LongParameterList")
    fun copyWith(
        subscription: SubscriptionId = this.subscription,
        ref: AggregateRef = this.ref,
        parkingId: String = this.parkingId,
        partition: Int = this.partition,
        fromVersion: Int = this.fromVersion,
        reason: String = this.reason,
        failedAt: Long = this.failedAt,
        fromPosition: Long? = this.fromPosition,
        skipOnly: Boolean = this.skipOnly,
        retries: Int = this.retries,
        lastRetryAt: Long? = this.lastRetryAt,
        retrySpec: ParkedRetrySpec? = this.retrySpec,
        recoverable: Recoverable = this.recoverable,
        request: LedgerRequest? = this.request,
        nextAttemptAt: Long? = this.nextAttemptAt,
        revision: Long = this.revision,
        fromIncarnation: String? = this.fromIncarnation,
        unknownRequest: String? = this.unknownRequest,
        unknownRecoverable: String? = this.unknownRecoverable,
        parked: Boolean = this.parked,
        skipped: SkippedRange? = this.skipped,
        awaited: AwaitedReceipts? = this.awaited,
        heldThrough: Long? = this.heldThrough,
    ): ParkedAggregate =
        ParkedAggregate(
            subscription,
            ref,
            partition,
            fromVersion,
            reason,
            failedAt,
            fromPosition,
            skipOnly,
            retries,
            lastRetryAt,
            retrySpec,
            recoverable,
            request,
            nextAttemptAt,
            revision,
            fromIncarnation,
            unknownRequest,
            unknownRecoverable,
            parkingId,
            parked,
            skipped,
            awaited,
            heldThrough,
        )

    override fun toString(): String =
        "ParkedAggregate(subscription=$subscription, ref=$ref, parkingId=$parkingId, partition=$partition, " +
            "fromVersion=$fromVersion, reason=$reason, failedAt=$failedAt, fromPosition=$fromPosition, " +
            "skipOnly=$skipOnly, retries=$retries, lastRetryAt=$lastRetryAt, retrySpec=$retrySpec, " +
            "recoverable=$recoverable, request=$request, nextAttemptAt=$nextAttemptAt, revision=$revision, " +
            "fromIncarnation=$fromIncarnation" +
            (unknownRequest?.let { ", unknownRequest=$it" }.orEmpty()) +
            (unknownRecoverable?.let { ", unknownRecoverable=$it" }.orEmpty()) +
            (if (parked) "" else ", parked=false") +
            (skipped?.let { ", skipped=$it" }.orEmpty()) +
            (awaited?.let { ", awaited=$it" }.orEmpty()) +
            (heldThrough?.let { ", heldThrough=$it" }.orEmpty()) + ")"

    companion object {
        /** The [nextAttemptAt] of an entry that is not retried automatically: never due until it changes. */
        const val NEVER: Long = Long.MAX_VALUE

        /** [at] plus [duration] in epoch milliseconds, [Long.MAX_VALUE] when it overflows. */
        private fun plus(at: Long, duration: Duration): Long {
            val millis = duration.inWholeMilliseconds
            return if (at > Long.MAX_VALUE - millis) Long.MAX_VALUE else at + millis
        }

        /** A ParkedAggregate of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        @Suppress("LongParameterList")
        fun of(
            subscription: SubscriptionId,
            ref: AggregateRef,
            partition: Int,
            fromVersion: Int,
            reason: String,
            failedAt: Long,
            fromPosition: Long? = null,
            skipOnly: Boolean = false,
            retries: Int = 0,
            lastRetryAt: Long? = null,
            retrySpec: ParkedRetrySpec? = null,
            recoverable: Recoverable = Recoverable.UNKNOWN,
            request: LedgerRequest? = null,
            nextAttemptAt: Long? = null,
            revision: Long = 0,
            fromIncarnation: String? = null,
            unknownRequest: String? = null,
            unknownRecoverable: String? = null,
            parkingId: String = GlobalIdGenerator.UUID_V7.next(),
            parked: Boolean = true,
            skipped: SkippedRange? = null,
            awaited: AwaitedReceipts? = null,
            heldThrough: Long? = null,
        ): ParkedAggregate =
            ParkedAggregate(
                subscription,
                ref,
                partition,
                fromVersion,
                reason,
                failedAt,
                fromPosition,
                skipOnly,
                retries,
                lastRetryAt,
                retrySpec,
                recoverable,
                request,
                nextAttemptAt,
                revision,
                fromIncarnation,
                unknownRequest,
                unknownRecoverable,
                parkingId,
                parked,
                skipped,
                awaited,
                heldThrough,
            )
    }
}

/**
 * Whether this entry is due at [now] in one of [partitions] ([FailureLedger.due]): the reference semantics, for a
 * backend that filters in memory.
 */
@InternalWowApi
fun ParkedAggregate.dueIn(partitions: Collection<Int>, now: Long): Boolean =
    partition in partitions && (nextAttemptAt == null || nextAttemptAt <= now)
