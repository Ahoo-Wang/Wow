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
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.spi.subscription.SubscriptionId
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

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
 * The ledger lives in the failing service's own storage; wow-ops only aggregates it. Its writes are idempotent:
 * parking an aggregate that is already parked keeps the earliest from version, so a replayed or
 * duplicated park never moves the retry point past an entry that was not handled.
 *
 * An entry also carries its long-horizon retry state: the automatic retries made so far
 * and when the last one started, the retry spec an operator applied to it, whether it is recoverable, the request
 * an operator left for the owner of its partition, and when that owner next looks at it ([ParkedAggregate.nextAttemptAt]).
 * [park] and [repark] write only where the aggregate is parked and why (a new entry's retry state comes with it); the
 * retry state changes only through [amend], where the import of 9.x compensations also restates why
 * ([ParkedAmendment.Restate]).
 *
 * Every stored change of an entry gives it the next [ParkedAggregate.revision], the ledger's concurrency token: a new
 * entry is at 0, and a [repark], a [park] that replaces an entry, an [adopt] that changes an entry, and every
 * amendment add one. An amendment that acts
 * on what its caller read ([ParkedAmendment.ClaimRetry], [ParkedAmendment.Schedule], [ParkedAmendment.ClaimRequest],
 * [ParkedAmendment.TakeRequest], [ParkedAmendment.Restate]) names the revision read and applies only at it, so nothing
 * written since, an operator's change or a repark among them, is ever covered by a decision made before it. Every
 * change but a schedule, a request's claim and a take also clears [ParkedAggregate.nextAttemptAt], so an owner's write
 * that loses to one finds the entry due on its next scan.
 *
 * The owner of a partition reads only what is due there ([due]), and the gauges count the entries without reading
 * them ([count]): a ledger answers both from an index, on (subscription, partition, next attempt), so neither grows
 * with the entries that are not due, nor with the nodes of the service. A listing of one tenant's entries
 * ([list] with a tenant) is answered from an index too.
 *
 * **Adjacent-minor format rules**:
 * - [Recoverable] is a closed enumeration within 10.x: never persist a new wire value.
 * - [LedgerRequest] is an open enumeration: an older minor keeps an unrecognized stored wire name in
 *   [ParkedAggregate.unknownRequest] and skips automatic scheduling and retries rather than folding it to absent, so
 *   any new request waits for an upgraded owner to handle it.
 * - Within the same `wow_format`, read-modify-write paths ([amend], [amendByRevision], [repark]) must preserve
 *   unrecognized sub-fields of `retry_spec` when `retry_spec` is unchanged; any new field added to `retry_spec` must
 *   also tolerate being overwritten by an older node's explicit retry-spec update until the rollout completes (or wait
 *   for a `wow_format` increment).
 */
@WowSpi
interface FailureLedger {
    /**
     * Parks [entry]'s aggregate for its subscription. When the aggregate is already parked, the entry with the
     * earlier from version is kept (on a tie, the one already there), its partition, from position and
     * [ParkedAggregate.skipOnly] with it; an entry replaced this way keeps its retry state, clears any operator
     * request left for the parking it replaces ([ParkedAggregate.request]), takes a failure time distinct from the
     * replaced entry's (incrementing by one millisecond when [entry]'s equals it so fences keyed by failure time tell
     * them apart, #8988), takes the next revision and is no longer scheduled; a new one takes [entry]'s retry state,
     * at revision 0.
     *
     * @return true when the ledger changed: the aggregate was not parked, or is now parked from an earlier version.
     */
    suspend fun park(entry: ParkedAggregate): Boolean

    /**
     * Adopts a parked [entry] (for example from a former member of a shared subscription) under [entry]'s subscription
     * in one atomic write, preserving operator state and any claimed request's claim TTL (#8961).
     *
     * - When the aggregate is not parked under [entry]'s subscription, inserts [entry] at revision 0, keeping its
     *   [ParkedAggregate.nextAttemptAt] only while it carries an operator request ([ParkedAggregate.request] or an
     *   unrecognized wire request) so a [ParkedAmendment.ClaimRequest] TTL is preserved while an automatic-retry
     *   schedule is cleared for the adopting subscription to compute under its own retry spec.
     * - When the aggregate is already parked at a later from version (`entry.fromVersion < existing.fromVersion`),
     *   replaces the standing entry's place, reason, failure time (incrementing by one millisecond when [entry]'s
     *   equals the standing one's so fences keyed by failure time tell them apart, #8988), retry history
     *   ([ParkedAggregate.retries], [ParkedAggregate.lastRetryAt]), and request (known or unrecognized, with
     *   [entry]'s [ParkedAggregate.nextAttemptAt] claim TTL when present, else unscheduled); [ParkedAggregate.retrySpec]
     *   and [ParkedAggregate.recoverable] come from [entry] when set (`!= null` / `!= Recoverable.UNKNOWN`), falling
     *   back to the standing entry's otherwise, at the next revision.
     * - When the aggregate is already parked at an equal or earlier from version, keeps the standing entry's place,
     *   reason, failure time, and retry history, and adopts from [entry] any operator state the standing entry lacks:
     *   its request (known or unrecognized, with [entry]'s [ParkedAggregate.nextAttemptAt] claim TTL), its
     *   [ParkedAggregate.recoverable] mark when the standing entry is [Recoverable.UNKNOWN], and its
     *   [ParkedAggregate.retrySpec] when the standing entry has none, at the next revision. When the standing entry
     *   already holds a request, its [ParkedAggregate.nextAttemptAt] (and any claim TTL) stays; otherwise, adopting
     *   [entry]'s request takes [entry]'s [ParkedAggregate.nextAttemptAt], and adopting only recoverability or a retry
     *   spec clears [ParkedAggregate.nextAttemptAt] so the owner reschedules. When none of those change the standing
     *   entry, writes nothing and keeps its revision.
     *
     * @return true when the ledger changed: the aggregate was inserted, replaced by an earlier version, or merged with
     * operator state from [entry].
     */
    suspend fun adopt(entry: ParkedAggregate): Boolean

    /**
     * Replaces where the entry parking [entry]'s aggregate stands (its partition, from version and position, and
     * [ParkedAggregate.skipOnly]), why (its reason) and when (its failure time) with [entry]'s, while the aggregate is
     * parked in partition [from]; it never parks one that is not. It keeps the entry's retry state, but for a request
     * an operator left: a request belongs to the parking it was made for, so a repark that fails at another time (a
     * retry that failed again) clears it, and one that keeps the failure time (a re-home) keeps it. It gives the next
     * revision and clears its schedule. Its callers:
     *
     * - **The worker that retried the aggregate**, in the partition it read the entry in ([from], the entry's own
     *   partition by default): a retry that handled the aggregate's streams up to a version and failed again there
     *   records where it now stands and why, so the next retry starts at that stream rather than handling the
     *   earlier ones again; unlike [park] it may move the from version later. It is called while no live entry of
     *   that aggregate is handled.
     * - **The owner of the partition the aggregate's key maps to now**, after its source gained partitions: it
     *   re-homes the entry there ([entry]'s partition), [from] the partition it parked in, so the due scan, an
     *   operator's request and a skip reach the owner that holds the aggregate's later entries back.
     * - **A cross-context rejection that finds its source aggregate parked** (#8834), on whichever node reads it: it
     *   parks the aggregate anew in the entry's place, the same partition, version and position at a later failure
     *   time, naming the parking it replaces ([parking]), so a retry that ran from that parking leaves it standing.
     *
     * Fenced by the partition, not by the revision: a worker whose retry ends after the entry was re-homed writes
     * nothing (the entry is no longer in [from]), while an operator's change during the retry, which does not move the
     * entry, never voids the retry's own result.
     *
     * The write is told apart by [parking], when the parking it was made for failed (the entry's
     * [ParkedAggregate.failedAt], as the caller holds it): the ledger replaces the entry only while the entry it holds
     * is that parking, in the same write, so a parking another writer made since (a rejection read on another node
     * while the retry ran, #8834) is never written over. Null replaces whichever parking is there. A worker's retry
     * always names the parking it ran from, and so does a rejection that parks the aggregate anew; a re-home names
     * none.
     *
     * @return true when an entry was replaced; false when the aggregate is not parked in [from] (it was resolved, or
     * re-homed, meanwhile), or is parked at another time than [parking].
     */
    suspend fun repark(entry: ParkedAggregate, from: Int = entry.partition, parking: Long? = null): Boolean

    /** The entry parking [ref] for [subscription], if any. */
    suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate?

    /** Whether [subscription] has parked [ref]: its entries are not handled until the entry is resolved. */
    suspend fun isParked(subscription: SubscriptionId, ref: AggregateRef): Boolean = parked(subscription, ref) != null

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
     * Resolves the entry parking [ref] for [subscription] by removing it, after the aggregate was retried
     * successfully or the operator chose to skip it: either way the subscription handles the aggregate's entries
     * again. Which of the two happened is the caller's to publish; the ledger only holds what is still parked.
     *
     * It removes the entry wherever it is parked, for the callers that act on the ledger without a worker of the
     * aggregate's partition: the timers' parked entries, the skips of a context's maintenance, and the import of 9.x
     * compensations. A subscription's parked aggregate is resolved by the worker of its partition ([resolve]), an
     * operator's skip included, which another node leaves to that worker as a request.
     *
     * The resolve is told apart by [parking], when the parking it was made for failed (the entry's
     * [ParkedAggregate.failedAt], as the caller holds it): the ledger removes the entry only while the entry it holds
     * is that parking, in the same write, so a parking made since stays (#8949). Null removes whichever parking is
     * there.
     *
     * @return the removed entry, or null when the aggregate was not parked, or is parked at another time than
     * [parking].
     */
    suspend fun resolveAnywhere(
        subscription: SubscriptionId,
        ref: AggregateRef,
        parking: Long? = null,
    ): ParkedAggregate?

    /**
     * Resolves the entry parking [ref] for [subscription], as [resolveAnywhere] does, while the aggregate is parked in
     * [partition]: the worker of that partition resolves it after its retry handled every parked stream it read
     * there, or as an operator's skip. An entry re-homed to another partition meanwhile ([repark]) stays: its streams
     * there are that partition's worker's.
     *
     * The resolve is told apart by [parking], when the parking it was made for failed (the entry's
     * [ParkedAggregate.failedAt], as the caller holds it): the ledger removes the entry only while the entry it holds
     * is that parking, in the same write, so a parking another writer made since (a rejection read on another node
     * while the retry ran, #8834) stays. Null removes whichever parking is there. A worker's retry always names the
     * parking it ran from; a skip that names none resolves whatever stands.
     *
     * @return the removed entry, or null when the aggregate is not parked in [partition], or is parked at another time
     * than [parking].
     */
    suspend fun resolve(
        subscription: SubscriptionId,
        ref: AggregateRef,
        partition: Int,
        parking: Long? = null,
    ): ParkedAggregate?

    /**
     * Changes the retry state of the entry parking [ref] for [subscription] as [amendment] says, in one write, giving
     * it the next revision; a restate ([ParkedAmendment.Restate]) also changes why it is parked. A claim of an
     * automatic retry ([ParkedAmendment.ClaimRetry]), a schedule ([ParkedAmendment.Schedule]), the claim or the take of
     * a request ([ParkedAmendment.ClaimRequest], [ParkedAmendment.TakeRequest]) or a restate applies only at the
     * revision its caller read, so of two nodes that both read it (an owner handing its partition off and the next one)
     * only one claims or takes it, and nothing written since the read is covered.
     *
     * An operator's amendment ([ParkedAmendment.MarkRecoverable], [ParkedAmendment.ApplyRetrySpec],
     * [ParkedAmendment.Request]) that names its parking (its `failedAt`) applies only while the entry is that parking,
     * checked in the same write: a command delivered again, or sent from what the console showed a while ago, never
     * acts on a later parking of the aggregate.
     *
     * A ledger names the amendments it has a statement of its own for and applies every other one by its generic path,
     * [amendByRevision]: it reads the entry, applies the amendment ([amended]) and writes the result conditioned on
     * the revision it read. Its `when` over [ParkedAmendment] ends in `else`, so an amendment a later version adds
     * reaches a ledger built before it, and is applied as the reference semantics say.
     *
     * @return the amended entry; null when the aggregate is not parked or the amendment's condition does not hold.
     */
    suspend fun amend(subscription: SubscriptionId, ref: AggregateRef, amendment: ParkedAmendment): ParkedAggregate?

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
class DueCursor @InternalWowApi constructor(
    val partition: Int,
    val nextAttemptAt: Long?,
    val ref: AggregateRef,
) {
    init {
        require(partition >= 0) { "A partition is never negative." }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is DueCursor && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String = "DueCursor(partition=$partition, nextAttemptAt=$nextAttemptAt, ref=$ref)"

    private fun valueFields(): List<Any?> = listOf(partition, nextAttemptAt, ref)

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
 * marked [Recoverable.UNRECOVERABLE] is not retried automatically, though it can still be retried by hand. [request] is
 * an operator's retry or skip that the partition's owner has not taken yet.
 *
 * [nextAttemptAt] (epoch milliseconds) is when the owner next looks at the entry: the next automatic retry it
 * computed by the spec, [NEVER] for one that is not retried automatically, null until it has looked. Only the owner
 * sets it ([ParkedAmendment.Schedule]); a retry claimed, and an operator's change of the entry, clear it, so the
 * owner looks at the entry again on its next scan ([FailureLedger.due]). A retry spec changed in the host's
 * configuration applies to an entry from the retry after the one it is scheduled for.
 *
 * [revision] is the ledger's concurrency token, not an operator's fact: the number of stored changes of the entry
 * since it parked ([FailureLedger]). A new entry is at 0, whatever it is constructed with.
 *
 * [fromIncarnation] is the incarnation of the topic whose offset [fromPosition] is
 * ([me.ahoo.wow.spi.transport.PartitionedSource.incarnation]): null for a log, and for a source that tells none. The
 * ledger stores and returns it; what an entry of another incarnation means is its subscription's to decide.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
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
     */
    @property:InternalWowApi
    val unknownRequest: String? = null,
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
        )

    override fun equals(other: Any?): Boolean =
        this === other || other is ParkedAggregate && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "ParkedAggregate(subscription=$subscription, ref=$ref, partition=$partition, fromVersion=$fromVersion, " +
            "reason=$reason, failedAt=$failedAt, fromPosition=$fromPosition, skipOnly=$skipOnly, retries=$retries, " +
            "lastRetryAt=$lastRetryAt, retrySpec=$retrySpec, recoverable=$recoverable, request=$request, " +
            "nextAttemptAt=$nextAttemptAt, revision=$revision, fromIncarnation=$fromIncarnation" +
            (unknownRequest?.let { ", unknownRequest=$it" }.orEmpty()) + ")"

    private fun valueFields(): List<Any?> = listOf(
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
    )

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
            )
    }
}

/**
 * How a parked entry is retried over the long horizon (9.x `RetrySpec`): at most [maxRetries] automatic
 * retries, the first [initialBackoff] after the failure and each next one twice as long after the previous one started;
 * [claimTtl] is how long a claim on the entry holds before another owner may act on it, such as the partition's next
 * owner: a retry's claim, before another retry may start, and the claim of an operator's request the owner took
 * ([ParkedAmendment.ClaimRequest]), before it is run again. It cancels nothing: the run goes on. A [maxRetries] of 0
 * turns automatic retries off.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow. Within the same `wow_format`,
 * any new persisted field on `retry_spec` must be optional/defaulted and tolerate being overwritten when an older node
 * replaces `retry_spec` during a mixed-minor rollout (or wait for a `wow_format` increment).
 */
@WowSpi
class ParkedRetrySpec @InternalWowApi constructor(
    val maxRetries: Int = DEFAULT_MAX_RETRIES,
    val initialBackoff: Duration = DEFAULT_INITIAL_BACKOFF,
    val claimTtl: Duration = DEFAULT_CLAIM_TTL,
) {
    init {
        require(maxRetries >= 0) { "The retries of a parked entry are never negative." }
        require(!initialBackoff.isNegative() && initialBackoff.isFinite()) { "A backoff is finite and never negative." }
        require(!claimTtl.isNegative() && claimTtl.isFinite()) {
            "A retry's claim TTL is finite and never negative."
        }
    }

    /** The backoff after [retries] retries: [initialBackoff] doubled [retries] times, at most [Long.MAX_VALUE] ms. */
    fun backoff(retries: Int): Duration {
        val millis = initialBackoff.inWholeMilliseconds
        val doublings = retries.coerceIn(0, MAX_DOUBLINGS)
        val backoff = if (millis > Long.MAX_VALUE shr doublings) Long.MAX_VALUE else millis shl doublings
        return backoff.milliseconds
    }

    /** This ParkedRetrySpec with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        maxRetries: Int = this.maxRetries,
        initialBackoff: Duration = this.initialBackoff,
        claimTtl: Duration = this.claimTtl,
    ): ParkedRetrySpec = ParkedRetrySpec(maxRetries, initialBackoff, claimTtl)

    override fun equals(other: Any?): Boolean =
        this === other || other is ParkedRetrySpec && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "ParkedRetrySpec(maxRetries=$maxRetries, initialBackoff=$initialBackoff, claimTtl=$claimTtl)"

    private fun valueFields(): List<Any?> = listOf(maxRetries, initialBackoff, claimTtl)

    companion object {
        /**
         * 9.x `@Retry`'s defaults: ten retries, the first three minutes after the failure, each claiming the entry for
         * two minutes (9.x's execution timeout).
         */
        const val DEFAULT_MAX_RETRIES: Int = 10
        val DEFAULT_INITIAL_BACKOFF: Duration = 3.minutes
        val DEFAULT_CLAIM_TTL: Duration = 2.minutes
        private const val MAX_DOUBLINGS = Long.SIZE_BITS - 2

        /** A ParkedRetrySpec of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(
            maxRetries: Int = DEFAULT_MAX_RETRIES,
            initialBackoff: Duration = DEFAULT_INITIAL_BACKOFF,
            claimTtl: Duration = DEFAULT_CLAIM_TTL,
        ): ParkedRetrySpec = ParkedRetrySpec(maxRetries, initialBackoff, claimTtl)
    }
}

/**
 * This entry with [amendment] applied at the next revision, or null when the amendment names a revision read that the
 * entry is no longer at, or an operator's parking ([ParkedAmendment.MarkRecoverable.failedAt] and the like) that is not
 * this entry's: the reference semantics of [FailureLedger.amend], for a backend that changes the entry in memory. Every
 * amendment but a [ParkedAmendment.Schedule] and a [ParkedAmendment.ClaimRequest], which set it, and a
 * [ParkedAmendment.TakeRequest] clears [ParkedAggregate.nextAttemptAt], so the owner looks at the entry again on its
 * next scan.
 */
@WowSpi
fun ParkedAggregate.amended(amendment: ParkedAmendment): ParkedAggregate? {
    if (!isParking(amendment)) {
        return null
    }
    if (readOf(amendment) != revision) {
        return null
    }
    val next = revision + 1
    return when (amendment) {
        is ParkedAmendment.ClaimRetry ->
            copyWith(retries = retries + 1, lastRetryAt = amendment.at, nextAttemptAt = null, revision = next)
        is ParkedAmendment.MarkRecoverable ->
            copyWith(recoverable = amendment.recoverable, nextAttemptAt = null, revision = next)
        is ParkedAmendment.ApplyRetrySpec -> copyWith(retrySpec = amendment.spec, nextAttemptAt = null, revision = next)
        is ParkedAmendment.Request ->
            copyWith(request = amendment.request, unknownRequest = null, nextAttemptAt = null, revision = next)
        is ParkedAmendment.Schedule -> copyWith(nextAttemptAt = amendment.at, revision = next)
        is ParkedAmendment.TakeRequest -> copyWith(request = null, unknownRequest = null, revision = next)
        is ParkedAmendment.ClaimRequest -> copyWith(nextAttemptAt = amendment.until, revision = next)
        is ParkedAmendment.Restate -> copyWith(
            reason = amendment.reason,
            failedAt = amendment.failedAt,
            retries = amendment.retries,
            lastRetryAt = amendment.lastRetryAt,
            retrySpec = amendment.retrySpec,
            recoverable = amendment.recoverable,
            nextAttemptAt = null,
            revision = next,
        )
    }
}

/** The revision [amendment] was decided at: the one its caller read, or this entry's for an operator's. */
private fun ParkedAggregate.readOf(amendment: ParkedAmendment): Long = when (amendment) {
    is ParkedAmendment.ClaimRetry -> amendment.revision
    is ParkedAmendment.Schedule -> amendment.revision
    is ParkedAmendment.TakeRequest -> amendment.revision
    is ParkedAmendment.ClaimRequest -> amendment.revision
    is ParkedAmendment.Restate -> amendment.revision
    is ParkedAmendment.MarkRecoverable, is ParkedAmendment.ApplyRetrySpec, is ParkedAmendment.Request -> revision
}

/** Whether this entry is the parking [amendment] names by its failure time, or it names none. */
private fun ParkedAggregate.isParking(amendment: ParkedAmendment): Boolean {
    val parking = when (amendment) {
        is ParkedAmendment.ClaimRetry -> amendment.failedAt
        is ParkedAmendment.MarkRecoverable -> amendment.failedAt
        is ParkedAmendment.ApplyRetrySpec -> amendment.failedAt
        is ParkedAmendment.Request -> amendment.failedAt
        is ParkedAmendment.Schedule -> amendment.failedAt
        is ParkedAmendment.TakeRequest -> amendment.failedAt
        is ParkedAmendment.ClaimRequest -> amendment.failedAt
        is ParkedAmendment.Restate -> amendment.parking
    }
    return parking == null || parking == failedAt
}

/**
 * [FailureLedger.amend]'s generic path, for an amendment a ledger has no statement of its own for: reads the entry
 * ([read]), applies [amendment] to it ([amended]) and stores the result ([replace]) only while the stored entry is
 * still the entry read (both its revision and its parking, #8969: a resolve and a new park both start at revision 0,
 * so revision alone does not tell them apart). A write that finds another entry lost to a writer that changed or
 * replaced the entry since the read: the entry is read again and the amendment applied to what that writer left, so no
 * write is lost, and the loop ends, each turn it takes being another writer's progress.
 *
 * [replace] stores the amended entry while the stored one is still [current] (at least its revision and failure time),
 * and says whether it did.
 *
 * @return the amended entry; null when the aggregate is not parked, or the amendment's condition does not hold.
 */
@WowSpi
suspend fun amendByRevision(
    amendment: ParkedAmendment,
    read: suspend () -> ParkedAggregate?,
    replace: suspend (amended: ParkedAggregate, current: ParkedAggregate) -> Boolean,
): ParkedAggregate? {
    while (true) {
        val entry = read() ?: return null
        val amended = entry.amended(amendment) ?: return null
        if (replace(amended, entry)) {
            return amended
        }
    }
}

/**
 * This entry where [entry] parks the aggregate (its partition, from version, position and the incarnation of the
 * topic it is of, and whether it can only be skipped) and why (its reason and failure time), with this entry's retry
 * state, at the next revision and no longer scheduled; an operator's request is kept only while the failure time is:
 * one left for another parking is cleared.
 * The reference semantics of a [FailureLedger.repark], and of a [FailureLedger.park] that replaces an entry.
 */
@InternalWowApi
fun ParkedAggregate.placedAs(entry: ParkedAggregate): ParkedAggregate = copyWith(
    request = request.takeIf { entry.failedAt == failedAt },
    unknownRequest = unknownRequest.takeIf { entry.failedAt == failedAt },
    partition = entry.partition,
    fromVersion = entry.fromVersion,
    reason = entry.reason,
    failedAt = entry.failedAt,
    fromPosition = entry.fromPosition,
    skipOnly = entry.skipOnly,
    fromIncarnation = entry.fromIncarnation,
    nextAttemptAt = null,
    revision = revision + 1,
)

/**
 * This entry normalized for insertion by [FailureLedger.adopt]: revision 0, keeping [ParkedAggregate.nextAttemptAt]
 * only when it carries a known or unrecognized operator request so a [ParkedAmendment.ClaimRequest] TTL survives while
 * any automatic-retry schedule is cleared for the adopting subscription.
 */
@InternalWowApi
fun ParkedAggregate.asAdopted(): ParkedAggregate = copyWith(
    nextAttemptAt = nextAttemptAt.takeIf { request != null || unknownRequest != null },
    revision = 0,
)

/**
 * This standing entry merged with an adopted [entry] at the next revision, or null when [entry] changes nothing on
 * this entry: the reference semantics of [FailureLedger.adopt] on conflict (#8961).
 */
@InternalWowApi
fun ParkedAggregate.adoptedWith(entry: ParkedAggregate): ParkedAggregate? =
    if (entry.fromVersion < fromVersion) adoptEarlier(entry) else adoptOperatorState(entry)

private fun ParkedAggregate.hasRequest(): Boolean = request != null || unknownRequest != null

private fun ParkedAggregate.adoptEarlier(entry: ParkedAggregate): ParkedAggregate = copyWith(
    partition = entry.partition,
    fromVersion = entry.fromVersion,
    reason = entry.reason,
    failedAt = if (entry.failedAt == failedAt) failedAt + 1 else entry.failedAt,
    fromPosition = entry.fromPosition,
    skipOnly = entry.skipOnly,
    retries = entry.retries,
    lastRetryAt = entry.lastRetryAt,
    retrySpec = entry.retrySpec ?: retrySpec,
    recoverable = if (entry.recoverable != Recoverable.UNKNOWN) entry.recoverable else recoverable,
    request = entry.request,
    unknownRequest = entry.unknownRequest,
    nextAttemptAt = entry.nextAttemptAt.takeIf { entry.hasRequest() },
    revision = revision + 1,
    fromIncarnation = entry.fromIncarnation,
)

private fun ParkedAggregate.adoptOperatorState(entry: ParkedAggregate): ParkedAggregate? {
    val existingHasRequest = hasRequest()
    val adoptRequest = !existingHasRequest && entry.hasRequest()
    val adoptRecoverable = recoverable == Recoverable.UNKNOWN && entry.recoverable != Recoverable.UNKNOWN
    val adoptSpec = retrySpec == null && entry.retrySpec != null
    if (!adoptRequest && !adoptRecoverable && !adoptSpec) {
        return null
    }
    val nextAttempt = when {
        existingHasRequest -> nextAttemptAt
        adoptRequest -> entry.nextAttemptAt
        else -> null
    }
    return copyWith(
        retrySpec = if (adoptSpec) entry.retrySpec else retrySpec,
        recoverable = if (adoptRecoverable) entry.recoverable else recoverable,
        request = if (adoptRequest) entry.request else request,
        unknownRequest = if (adoptRequest) entry.unknownRequest else unknownRequest,
        nextAttemptAt = nextAttempt,
        revision = revision + 1,
    )
}

/**
 * Whether this entry is due at [now] in one of [partitions] ([FailureLedger.due]): the reference semantics, for a
 * backend that filters in memory.
 */
@InternalWowApi
fun ParkedAggregate.dueIn(partitions: Collection<Int>, now: Long): Boolean =
    partition in partitions && (nextAttemptAt == null || nextAttemptAt <= now)
