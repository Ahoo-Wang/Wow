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
import me.ahoo.wow.spi.subscription.SubscriptionId
import kotlin.time.Duration

/**
 * The failure ledger of one service (documentation/designs/04-subscriptions.md §2).
 *
 * When a subscription has retried an aggregate's entry past its limit, it parks **the aggregate**: the ledger records
 * (subscription, aggregate, from version, reason) and the subscription moves on with every other aggregate, its
 * checkpoint passing over the parked aggregate's later entries. Nothing of those entries is copied: to retry, the
 * subscription reads the aggregate's streams from the log from [ParkedAggregate.fromVersion] on, so the ledger grows
 * with the number of parked aggregates, not with what was written while they were parked.
 *
 * The ledger keys an entry by its subscription's identity, its context and name ([SubscriptionId]), and its aggregate:
 * names are unique within a context only, and the contexts of a service whose stores are one store share one ledger,
 * so two subscriptions of one name in two contexts never see, count, amend or resolve each other's entries.
 *
 * The ledger lives in the failing service's own storage; wow-ops only aggregates it. A store decides no transition
 * rule: it reads an entry ([parked]), replaces it conditionally ([replace]), records that a worker holds back an entry
 * behind whichever parking stands ([hold]), and serves ordered scans and counts ([list], [due], [count],
 * [parkedSubscriptions]). Every parking, adoption, repark, resolution and amendment rule is Wow's own over these
 * operations, so every backend shares the same semantics.
 *
 * Every stored change of an entry gives it the next [ParkedAggregate.revision], the ledger's concurrency token.
 * [replace] guards updates and deletes by the four identity and concurrency fields of `before`
 * (`partition`, `failedAt`, `fromVersion`, `revision`) and diffs `before` against `after` so unchanged columns —
 * including unrecognized sub-fields inside `retry_spec` written by a newer minor — are never rewritten. [hold] is an
 * unconditional commutative write that bumps `revision` alone in one round trip without touching other columns.
 *
 * The owner of a partition reads only what is due there ([due]), and the gauges count the entries without reading
 * them ([count]): a ledger answers both from an index, on (subscription, partition, next attempt), so neither grows
 * with the entries that are not due, nor with the nodes of the service. A listing of one tenant's entries
 * ([list] with a tenant) is answered from an index too.
 *
 * **Adjacent-minor format rules**:
 * - [LedgerRequest] is open to unrecognized wire values written by a later minor: an older minor keeps an
 *   unrecognized stored wire name in [ParkedAggregate.unknownRequest] rather than folding it to absent, writes it
 *   back unchanged unless explicitly replaced, and skips automatic scheduling and retries for entries carrying an
 *   unrecognized request so any new request waits for an upgraded owner. [Recoverable] is closed within 10.x; an
 *   unrecognized stored wire name is kept defensively in [ParkedAggregate.unknownRecoverable] and written back
 *   unchanged unless explicitly replaced.
 * - Within the same `wow_format`, [replace] skips rewriting unchanged columns so unrecognized sub-fields of
 *   `retry_spec` survive whenever `before.retrySpec == after.retrySpec`; [hold] touches only `revision`.
 *
 * It keeps the rules every port of a [Store][me.ahoo.wow.spi.store.Store] keeps.
 */
@WowSpi
interface FailureLedger {
    /** The entry parking [ref] for [subscription], if any. */
    suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate?

    /**
     * Replaces the entry [before] with [after] in one atomic step:
     *
     * - `null -> after`: inserts [after] only when no entry exists for `(after.subscription, after.ref)`.
     * - `before -> null`: deletes the entry only while it still matches [before]'s `(partition, failedAt, fromVersion,
     *   revision)`.
     * - `before -> after`: replaces the entry (including placement columns) only while it still matches [before]'s
     *   `(partition, failedAt, fromVersion, revision)`. Rejects key mutations (`before.subscription !=
     *   after.subscription || before.ref != after.ref`) with [IllegalArgumentException]. Backends must skip rewriting
     *   columns unchanged between [before] and [after] so unrecognized stored sub-fields (such as newer `retry_spec`
     *   fields) are preserved untouched.
     * - `null -> null`: rejected with [IllegalArgumentException].
     *
     * Throwing means the write's outcome is unknown; a backend never returns `false` when its write may have landed.
     *
     * @return true when the row was inserted, replaced, or deleted; false when its precondition did not hold.
     */
    suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean

    /**
     * Records that a worker holds back an entry behind whichever parking of [ref] stands for [subscription]:
     * unconditionally increments `revision` by 1 in one round trip without touching any other column, invalidating
     * concurrent revision-fenced resolves.
     *
     * Throwing means the write's outcome is unknown; a backend never returns `false` when its write may have landed.
     *
     * @return true when a parked entry existed and its revision was incremented; false when [ref] is not parked.
     */
    suspend fun hold(subscription: SubscriptionId, ref: AggregateRef): Boolean

    /**
     * Up to [limit] aggregates [subscription] has parked, ordered by aggregate (context, aggregate name, tenant, id,
     * each compared by code point), starting after [after] (exclusive; null from the start), only [tenantId]'s when
     * given. Pass the last entry's ref as [after] to read the next page.
     */
    suspend fun list(
        subscription: SubscriptionId,
        after: AggregateRef? = null,
        limit: Int = DEFAULT_PAGE,
        tenantId: String? = null,
    ): List<ParkedAggregate>

    /**
     * Up to [limit] of [subscription]'s entries in [partitions] that the owner of their partition looks at by [now]
     * (epoch milliseconds): those whose [ParkedAggregate.nextAttemptAt] is null (new, retried, or changed by an
     * operator since the owner last looked) or not after [now]; at [ParkedAggregate.NEVER], every entry of
     * [partitions], as a node that acquires a partition reads them.
     *
     * Ordered by [ParkedAggregate.partition] ascending, then [ParkedAggregate.nextAttemptAt] ascending with `null`
     * (unscheduled) first, then aggregate ([list]'s code-point order), starting after [after] (exclusive; null from
     * the start): pass the last entry's cursor ([DueCursor.of]) as [after] to read the next page.
     */
    suspend fun due(
        subscription: SubscriptionId,
        partitions: Collection<Int>,
        now: Long,
        after: DueCursor? = null,
        limit: Int = DEFAULT_PAGE,
    ): List<ParkedAggregate>

    /** How many aggregates [subscription] has parked, counted up to [max]: [max] when there are more. */
    suspend fun count(subscription: SubscriptionId, max: Int): Int

    /**
     * The subset of [subscriptions] that hold at least one parked entry in this ledger, regardless of partition or
     * schedule. Defaults to probing each distinct subscription with [count]; backends may override this to answer in
     * a single round trip.
     */
    suspend fun parkedSubscriptions(subscriptions: Collection<SubscriptionId>): Set<SubscriptionId> {
        if (subscriptions.isEmpty()) {
            return emptySet()
        }
        return subscriptions.distinct().filterTo(LinkedHashSet()) { count(it, 1) > 0 }
    }

    companion object {
        /** The page size of [list] and [due] when none is given. */
        const val DEFAULT_PAGE = 100
    }
}

/**
 * A position in [FailureLedger.due]'s order: [partition] ascending, then [nextAttemptAt] ascending with `null`
 * (unscheduled) first, then [ref] in aggregate order (context, aggregate name, tenant, id, each by code point).
 *
 * Pass the last entry's cursor ([of]) as `after` to read the next page of due entries.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
@Poko
class DueCursor @InternalWowApi constructor(
    val partition: Int,
    val nextAttemptAt: Long?,
    val ref: AggregateRef,
) {
    init {
        require(partition >= 0) { "A partition is never negative." }
    }

    companion object {
        /** A cursor at [entry]'s position in [FailureLedger.due]'s order. */
        @JvmStatic
        fun of(entry: ParkedAggregate): DueCursor = DueCursor(entry.partition, entry.nextAttemptAt, entry.ref)

        /** A cursor at ([partition], [nextAttemptAt], [ref]). */
        @JvmStatic
        fun of(partition: Int, nextAttemptAt: Long?, ref: AggregateRef): DueCursor =
            DueCursor(partition, nextAttemptAt, ref)
    }
}

/**
 * One parked aggregate: [subscription] stopped handling [ref], in its source's [partition], at its stream
 * [fromVersion], at [failedAt] (epoch milliseconds), because of [reason]. The owner of [partition] retries it.
 *
 * [fromPosition] is where that stream lies in the subscription's source when the source cannot be read by aggregate:
 * the offset of its record in another context's topic, whose partition the ref's key always maps to.
 * A retry re-scans that partition from it, keeping the records keyed by [ref]. Null for a subscription of the log,
 * which reads an aggregate's streams by version. A topic of commands or receipts commits
 * nothing, so its subscription parks at [fromVersion] 1 and goes by [fromPosition] alone.
 *
 * [skipOnly] is set when the source no longer holds what the entry is parked from: its [fromPosition] is not retained
 * any more, or the aggregate's records are now in another partition. Such an entry is never retried, automatically or
 * by an operator, whatever it is marked ([recoverable]): it can only be skipped. [reason] is then the text that says
 * why, nothing more.
 *
 * Its long-horizon retry state: the owner of the aggregate's partition retries the entry automatically
 * by a [ParkedRetrySpec] ([retrySpec] when an operator applied one, else the subscription's), [retries] times so far,
 * the last one started at [lastRetryAt] (epoch milliseconds). [recoverable] is what an operator marked it: an entry
 * marked [Recoverable.UNRECOVERABLE] is not retried automatically, though it can still be retried by hand;
 * [unknownRecoverable] holds a wire name stored by a later version that this one does not know. [request] is
 * an operator's retry or skip that the partition's owner has not taken yet; [unknownRequest] is one that a later version
 * stored and this one does not know, left for an owner that does.
 *
 * [nextAttemptAt] (epoch milliseconds) is when the owner next looks at the entry: the next automatic retry it
 * computed by the spec, [NEVER] for one that is not retried automatically, null until it has looked. Only the owner
 * sets it; a retry claimed, and an operator's change of the entry, clear it, so the owner looks at the entry again on
 * its next scan ([FailureLedger.due]). A retry spec changed in the host's configuration applies to an entry from the
 * retry after the one it is scheduled for.
 *
 * [revision] is the ledger's concurrency token, not an operator's fact: the number of stored changes of the entry
 * since it parked ([FailureLedger]). A new entry parked by Wow starts at 0.
 *
 * [fromIncarnation] is the incarnation of the topic whose offset [fromPosition] is
 * ([me.ahoo.wow.spi.transport.PartitionedSource.incarnation]): null for a log, and for a source that tells none. The
 * ledger stores and returns it; what an entry of another incarnation means is its subscription's to decide.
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
     * none or [request] holds the known value): kept apart from [request] so an unrecognized request is never
     * treated as absent.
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
) {
    init {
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
    fun copyWith(
        subscription: SubscriptionId = this.subscription,
        ref: AggregateRef = this.ref,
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
        )

    override fun toString(): String =
        "ParkedAggregate(subscription=$subscription, ref=$ref, partition=$partition, fromVersion=$fromVersion, " +
            "reason=$reason, failedAt=$failedAt, fromPosition=$fromPosition, skipOnly=$skipOnly, retries=$retries, " +
            "lastRetryAt=$lastRetryAt, retrySpec=$retrySpec, recoverable=$recoverable, request=$request, " +
            "nextAttemptAt=$nextAttemptAt, revision=$revision, fromIncarnation=$fromIncarnation" +
            (unknownRequest?.let { ", unknownRequest=$it" }.orEmpty()) +
            (unknownRecoverable?.let { ", unknownRecoverable=$it" }.orEmpty()) + ")"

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
