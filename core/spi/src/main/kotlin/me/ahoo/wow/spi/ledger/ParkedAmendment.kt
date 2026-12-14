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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable

/**
 * A change of a parked entry's retry state ([FailureLedger.amend]), or, for [Restate] alone, of why it is parked and its
 * retry state at once.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
@WowSpi
sealed interface ParkedAmendment {
    /**
     * Claims an automatic retry: when the entry is still at [revision], the one read, and is still the parking that
     * failed at [failedAt] (when given), it has made one more retry, started [at] (epoch milliseconds). Null [failedAt]
     * matches any parking at [revision]; the owner always sends the entry's failure time so a resolve and new park at
     * revision 0 is never claimed (#9385).
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    class ClaimRetry @InternalWowApi constructor(
        val revision: Long,
        val at: Long,
        val failedAt: Long? = null,
    ) : ParkedAmendment {
        init {
            require(revision >= 0) { "A ledger revision is never negative." }
        }

        override fun equals(other: Any?): Boolean =
            this === other || other is ClaimRetry && valueFields() == other.valueFields()

        override fun hashCode(): Int = valueFields().hashCode()

        override fun toString(): String = "ClaimRetry(revision=$revision, at=$at, failedAt=$failedAt)"

        private fun valueFields(): List<Any?> = listOf(revision, at, failedAt)

        companion object {
            /** A ClaimRetry of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            @JvmOverloads
            fun of(revision: Long, at: Long, failedAt: Long? = null): ClaimRetry = ClaimRetry(revision, at, failedAt)
        }
    }

    /**
     * Marks the entry [recoverable] (9.x `MarkRecoverable`). The operator's
     * action is told apart by [failedAt], when the parking it was made for failed (the entry's
     * [ParkedAggregate.failedAt], as the operator saw it): the ledger applies it only while the entry it holds is that
     * parking, in the same write. Null applies it to whichever parking is there: a caller that leaves it out accepts
     * acting on a parking it may not have seen; the ops console always sends it.
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    class MarkRecoverable @InternalWowApi constructor(
        val recoverable: Recoverable,
        val failedAt: Long? = null,
    ) : ParkedAmendment {
        override fun equals(other: Any?): Boolean =
            this === other || other is MarkRecoverable && valueFields() == other.valueFields()

        override fun hashCode(): Int = valueFields().hashCode()

        override fun toString(): String = "MarkRecoverable(recoverable=$recoverable, failedAt=$failedAt)"

        private fun valueFields(): List<Any?> = listOf(recoverable, failedAt)

        companion object {
            /** A MarkRecoverable of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            @JvmOverloads
            fun of(recoverable: Recoverable, failedAt: Long? = null): MarkRecoverable =
                MarkRecoverable(recoverable, failedAt)
        }
    }

    /**
     * Applies [spec] to the entry, or the subscription's spec again when null (9.x `ApplyRetrySpec`). The operator's
     * action is told apart by [failedAt], when the parking it was made for failed (the entry's
     * [ParkedAggregate.failedAt], as the operator saw it): the ledger applies it only while the entry it holds is that
     * parking, in the same write. Null applies it to whichever parking is there: a caller that leaves it out accepts
     * acting on a parking it may not have seen; the ops console always sends it.
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    class ApplyRetrySpec @InternalWowApi constructor(
        val spec: ParkedRetrySpec?,
        val failedAt: Long? = null,
    ) : ParkedAmendment {
        override fun equals(other: Any?): Boolean =
            this === other || other is ApplyRetrySpec && valueFields() == other.valueFields()

        override fun hashCode(): Int = valueFields().hashCode()

        override fun toString(): String = "ApplyRetrySpec(spec=$spec, failedAt=$failedAt)"

        private fun valueFields(): List<Any?> = listOf(spec, failedAt)

        companion object {
            /** An ApplyRetrySpec of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            @JvmOverloads
            fun of(spec: ParkedRetrySpec?, failedAt: Long? = null): ApplyRetrySpec = ApplyRetrySpec(spec, failedAt)
        }
    }

    /**
     * Leaves [request] for the partition's owner, replacing the one there, claimed or not (and ending its claim:
     * [ClaimRequest]). A request belongs to the parking it was made for: a park that replaces the entry, or a repark,
     * that fails at another time clears it ([FailureLedger.park], [FailureLedger.repark]), so it is never taken on a
     * parking nobody looked at. The operator's action is told apart by [failedAt], when the parking it was made for
     * failed (the entry's [ParkedAggregate.failedAt], as the operator saw it): the ledger applies it only while the
     * entry it holds is that parking, in the same write. Null applies it to whichever parking is there: a caller that
     * leaves it out accepts acting on a parking it may not have seen; the ops console always sends it.
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    class Request @InternalWowApi constructor(
        val request: LedgerRequest,
        val failedAt: Long? = null,
    ) : ParkedAmendment {
        override fun equals(other: Any?): Boolean =
            this === other || other is Request && valueFields() == other.valueFields()

        override fun hashCode(): Int = valueFields().hashCode()

        override fun toString(): String = "Request(request=$request, failedAt=$failedAt)"

        private fun valueFields(): List<Any?> = listOf(request, failedAt)

        companion object {
            /** A Request of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            @JvmOverloads
            fun of(request: LedgerRequest, failedAt: Long? = null): Request = Request(request, failedAt)
        }
    }

    /**
     * Records when the owner of the entry's partition next looks at it: when the entry is still at [revision], the one
     * the owner read, and is still the parking that failed at [failedAt] (when given), it is scheduled [at] (epoch
     * milliseconds, [ParkedAggregate.NEVER] for an entry that is not retried automatically). So a claim, a repark, a
     * resolve followed by a new park at revision 0 (#9385) or an operator's change made since the owner read the entry
     * is never covered by a schedule computed before it.
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    class Schedule @InternalWowApi constructor(
        val revision: Long,
        val at: Long,
        val failedAt: Long? = null,
    ) : ParkedAmendment {
        init {
            require(revision >= 0) { "A ledger revision is never negative." }
        }

        override fun equals(other: Any?): Boolean =
            this === other || other is Schedule && valueFields() == other.valueFields()

        override fun hashCode(): Int = valueFields().hashCode()

        override fun toString(): String = "Schedule(revision=$revision, at=$at, failedAt=$failedAt)"

        private fun valueFields(): List<Any?> = listOf(revision, at, failedAt)

        companion object {
            /** A Schedule of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            @JvmOverloads
            fun of(revision: Long, at: Long, failedAt: Long? = null): Schedule = Schedule(revision, at, failedAt)
        }
    }

    /**
     * Takes the operator's request the owner read off the entry: when the entry is still at [revision], the one read,
     * and is still the parking that failed at [failedAt] (when given), it no longer holds a request. An owner takes off
     * a request that what it asks cannot settle, a retry of an entry that can only be skipped
     * ([ParkedAggregate.skipOnly]); one it runs it claims ([ClaimRequest]).
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    class TakeRequest @InternalWowApi constructor(
        val revision: Long,
        val failedAt: Long? = null,
    ) : ParkedAmendment {
        init {
            require(revision >= 0) { "A ledger revision is never negative." }
        }

        override fun equals(other: Any?): Boolean =
            this === other || other is TakeRequest && valueFields() == other.valueFields()

        override fun hashCode(): Int = valueFields().hashCode()

        override fun toString(): String = "TakeRequest(revision=$revision, failedAt=$failedAt)"

        private fun valueFields(): List<Any?> = listOf(revision, failedAt)

        companion object {
            /** A TakeRequest of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            @JvmOverloads
            fun of(revision: Long, failedAt: Long? = null): TakeRequest = TakeRequest(revision, failedAt)
        }
    }

    /**
     * Claims the operator's request the owner read, which it runs, [until] a time (epoch milliseconds): when the entry
     * is still at [revision], the one read, and is still the parking that failed at [failedAt] (when given), the
     * request stays on it and the entry is scheduled for [until] ([ParkedAggregate.nextAttemptAt]), so no owner's scan
     * ([FailureLedger.due]) runs the request again before then. What the request asks settles it: a skip resolves the
     * entry, a retry resolves it or parks it anew, which clears the request. A run that ends before (a stop, a node
     * that dies) leaves the request to whichever owner reads the entry once the claim has lapsed. An operator's change
     * of the entry ends the claim, as it ends a schedule.
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    class ClaimRequest @InternalWowApi constructor(
        val revision: Long,
        val until: Long,
        val failedAt: Long? = null,
    ) : ParkedAmendment {
        init {
            require(revision >= 0) { "A ledger revision is never negative." }
        }

        override fun equals(other: Any?): Boolean =
            this === other || other is ClaimRequest && valueFields() == other.valueFields()

        override fun hashCode(): Int = valueFields().hashCode()

        override fun toString(): String = "ClaimRequest(revision=$revision, until=$until, failedAt=$failedAt)"

        private fun valueFields(): List<Any?> = listOf(revision, until, failedAt)

        companion object {
            /** A ClaimRequest of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            @JvmOverloads
            fun of(revision: Long, until: Long, failedAt: Long? = null): ClaimRequest =
                ClaimRequest(revision, until, failedAt)
        }
    }

    /**
     * Restates the entry as another record of the same failure holds it now: when the entry is still at [revision], the
     * one read, and is still the parking that failed at [parking] (when given), it is parked for [reason] since
     * [failedAt], with [retries] retries made, the last one started at [lastRetryAt], under [retrySpec], marked
     * [recoverable]. An operator's request stays, for the partition's owner.
     *
     * It is the import of 9.x compensations' amendment, not an operator's: the import parked the entry for a 9.x
     * execution that 9.x went on retrying until the cut-over, and brings the entry up to what 9.x holds of it now.
     * Applying only at the revision and parking read (#9385), it never covers a write since: a retry V10 made of the
     * entry, an operator's change, a repark, a resolve and new park at revision 0, or a re-home.
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    class Restate @InternalWowApi constructor(
        val revision: Long,
        val reason: String,
        val failedAt: Long,
        val retries: Int,
        val lastRetryAt: Long?,
        val retrySpec: ParkedRetrySpec?,
        val recoverable: Recoverable,
        val parking: Long? = null,
    ) : ParkedAmendment {
        init {
            require(revision >= 0) { "A ledger revision is never negative." }
            require(retries >= 0) { "The retries of a parked aggregate are never negative." }
        }

        override fun equals(other: Any?): Boolean =
            this === other || other is Restate && valueFields() == other.valueFields()

        override fun hashCode(): Int = valueFields().hashCode()

        override fun toString(): String =
            "Restate(revision=$revision, reason=$reason, failedAt=$failedAt, retries=$retries, " +
                "lastRetryAt=$lastRetryAt, retrySpec=$retrySpec, recoverable=$recoverable, parking=$parking)"

        private fun valueFields(): List<Any?> =
            listOf(revision, reason, failedAt, retries, lastRetryAt, retrySpec, recoverable, parking)

        companion object {
            /** A Restate of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            @JvmOverloads
            fun of(
                revision: Long,
                reason: String,
                failedAt: Long,
                retries: Int,
                lastRetryAt: Long?,
                retrySpec: ParkedRetrySpec?,
                recoverable: Recoverable,
                parking: Long? = null,
            ): Restate = Restate(revision, reason, failedAt, retries, lastRetryAt, retrySpec, recoverable, parking)
        }
    }
}
