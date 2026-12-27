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
import me.ahoo.wow.spi.subscription.SubscriptionId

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
 * rule: it reads an entry ([row]), replaces it conditionally ([replace]), records that a worker holds back an entry
 * behind whichever parking stands ([hold]), and serves ordered scans and counts ([list], [due], [count],
 * [parkedSubscriptions]). Every parking, adoption, repark, resolution, amendment and collection rule is Wow's own over
 * these operations, so every backend shares the same semantics.
 *
 * An entry may outlive its parking ([ParkedAggregate.parked] is false): it then parks nothing, and keeps what an
 * operator skipped or what is awaited of a retry's commands until that is of no more use. There is still one entry per
 * subscription and aggregate, so the aggregate's next failure takes it over. Whoever asks what is parked does not see
 * it ([parked], [list], [count], [hold]); whoever looks after a partition does ([row], [due], [parkedSubscriptions]).
 *
 * Every stored change of an entry gives it the next [ParkedAggregate.revision], and every new parking gives it a
 * distinct [ParkedAggregate.parkingId]. [replace] guards updates and deletes by `(parkingId, revision)` of `before`
 * and diffs `before` against `after` so unchanged columns — including unrecognized sub-fields inside `retry_spec`
 * written by a newer minor — are never rewritten. [hold] is an unconditional commutative write that bumps `revision`
 * and raises [ParkedAggregate.heldThrough] in one round trip without touching other columns.
 *
 * The owner of a partition reads only what is due there ([due]), from an index on (subscription, partition, next
 * attempt), so it does not grow with the entries that are not due, nor with the nodes of the service. A listing of one
 * tenant's entries ([list] with a tenant) is answered from an index too. [count] counts up to its bound from the
 * subscription's key range without returning rows to the caller; entries that park nothing ([ParkedAggregate.parked]
 * is false) are filtered out along that scan.
 *
 * **Adjacent-minor format rules**:
 * - [LedgerRequest] is open to unrecognized wire values written by a later minor: an older minor keeps an
 *   unrecognized stored wire name in [ParkedAggregate.unknownRequest] rather than folding it to absent, writes it
 *   back unchanged unless explicitly replaced, and skips automatic scheduling and retries for entries carrying an
 *   unrecognized request so any new request waits for an upgraded owner. [Recoverable] is closed within 10.x; an
 *   unrecognized stored wire name is kept defensively in [ParkedAggregate.unknownRecoverable] and written back
 *   unchanged unless explicitly replaced.
 * - Within the same `wow_format`, [replace] skips rewriting unchanged columns so unrecognized sub-fields of
 *   `retry_spec` survive whenever `before.retrySpec == after.retrySpec`; [hold] touches only `revision` and how far
 *   entries are held back.
 *
 * It keeps the rules every port of a [Store][me.ahoo.wow.spi.store.Store] keeps.
 */
@WowSpi
interface FailureLedger {
    /** The entry of [ref] for [subscription], if any: one that parks the aggregate, or what remains of a parking. */
    suspend fun row(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate?

    /**
     * The entry parking [ref] for [subscription], if any: [row], unless what it reads parks nothing. A ledger that
     * delegates to another and changes what [row] reads overrides this too, since delegation bypasses it.
     */
    suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
        row(subscription, ref)?.takeIf { it.parked }

    /**
     * Replaces the entry [before] with [after] in one atomic step:
     *
     * - `null -> after`: inserts [after] only when no entry exists for `(after.subscription, after.ref)`, one that
     *   parks nothing ([ParkedAggregate.parked] is false) included.
     * - `before -> null`: deletes the entry only while it still matches [before]'s `(parkingId, revision)`.
     * - `before -> after`: replaces the entry (including placement columns) only while it still matches [before]'s
     *   `(parkingId, revision)`. Rejects key mutations (`before.subscription != after.subscription ||
     *   before.ref != after.ref`) with [IllegalArgumentException]. Backends must skip rewriting columns unchanged
     *   between [before] and [after] so unrecognized stored sub-fields (such as newer `retry_spec` fields) are
     *   preserved untouched.
     * - `null -> null`: rejected with [IllegalArgumentException].
     *
     * Throwing means the write's outcome is unknown; a backend never returns `false` when its write may have landed.
     *
     * @return true when the row was inserted, replaced, or deleted; false when its precondition did not hold.
     */
    suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean

    /**
     * Records that a worker holds back entries of [ref], the last of them at the sequence [through] of its partition,
     * behind whichever parking of [ref] stands for [subscription]. In one round trip and one atomic step, touching no
     * other column, it increments `revision` by 1, which invalidates concurrent revision-fenced resolves, and raises
     * [ParkedAggregate.heldThrough] to [through]: a lower [through] leaves that as it is, and still counts as a change.
     * An entry that parks nothing holds nothing back: it is left as it is, in the same step.
     *
     * A negative [through] is refused with [IllegalArgumentException]. Any other failure means the write's outcome is
     * unknown; a backend never returns `false` when its write may have landed.
     *
     * @return true when a parked entry existed and its revision was incremented; false when [ref] is not parked.
     */
    suspend fun hold(subscription: SubscriptionId, ref: AggregateRef, through: Long): Boolean

    /**
     * Up to [limit] aggregates [subscription] has parked, ordered by aggregate (context, aggregate name, tenant, id,
     * each compared by code point), starting after [after] (exclusive; null from the start), only [tenantId]'s when
     * given. Pass the last entry's ref as [after] to read the next page. An entry that parks nothing is left out, and
     * takes no place in a page.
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
     * The same rule serves the entries that park nothing, so a caller tells them apart by [ParkedAggregate.parked]. One
     * that keeps what was skipped until the stored checkpoint has passed it, and no longer, has no next attempt: every
     * scan returns it, to take it off then. One that awaits receipts, or keeps what was skipped for a time besides, is
     * returned once that time is over.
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

    /**
     * How many aggregates [subscription] has parked, counted up to [max]: [max] when there are more. An entry that
     * parks nothing is not counted.
     */
    suspend fun count(subscription: SubscriptionId, max: Int): Int

    /**
     * The subset of [subscriptions] that hold at least one entry in this ledger, regardless of partition or schedule,
     * and whether or not it parks its aggregate: what a node asks before it reads each subscription's entries ([due]),
     * so one that only keeps what was skipped is not passed over. Answered in as few round trips as the store needs.
     */
    suspend fun parkedSubscriptions(subscriptions: Collection<SubscriptionId>): Set<SubscriptionId>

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
