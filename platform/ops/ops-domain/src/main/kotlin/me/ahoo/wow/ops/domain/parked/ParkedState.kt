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

package me.ahoo.wow.ops.domain.parked

import me.ahoo.wow.api.query.annotation.QueryTemporal
import me.ahoo.wow.api.read.EventStream
import me.ahoo.wow.ops.api.parked.ActionRefused
import me.ahoo.wow.ops.api.parked.ApplyRetrySpecRequested
import me.ahoo.wow.ops.api.parked.EntryAggregate
import me.ahoo.wow.ops.api.parked.EntryRetrySpec
import me.ahoo.wow.ops.api.parked.MarkRecoverableRequested
import me.ahoo.wow.ops.api.parked.ParkedEntry
import me.ahoo.wow.ops.api.parked.ParkedRecorded
import me.ahoo.wow.ops.api.parked.ParkedResolved
import me.ahoo.wow.ops.api.parked.ParkedStatus
import me.ahoo.wow.ops.api.parked.RetryRequested
import me.ahoo.wow.ops.api.parked.SkipRequested

/**
 * One service's entry of one parked aggregate, as its ledger last published it: the ops view, whose
 * snapshot is the read model an operator queries. While parked, it is the entry's [ParkedEntry]; once resolved,
 * [status] is [ParkedStatus.RESOLVED] with the [outcome]. [requested] is the last action an operator asked of the
 * owning service (`retry`, `skip`, `mark-recoverable` or `apply-retry-spec`), until the service publishes a record
 * with changed visible content, an explicit `answering` reply matching the current request, a refusal, or a
 * resolution. [refusedAction], [refusalCode] and [refusalReason] say why the service refused the last request,
 * until the next request or the entry's resolution. [errorType] is what [reason] says failed, which an operator
 * groups the entries by.
 *
 * Its times are epoch milliseconds, declared so (`@QueryTemporal`): a query counts the entries by day or hour of them.
 */
class ParkedState {
    var service: String = ""
        private set
    var context: String = ""
        private set
    var subscription: String = ""
        private set
    var aggregate: EntryAggregate = EntryAggregate("", "", "", "")
        private set

    /** Which parking of the aggregate the entry holds, or held last once resolved; empty before the first record. */
    var parkingId: String = ""
        private set

    /**
     * The parkings resolved last, at most [MAX_RESOLVED_IDS], the latest at the end: a record of one of them was sent
     * before its resolution and arrives late.
     */
    var resolvedParkingIds: List<String> = emptyList()
        private set
    var fromVersion: Int = 0
        private set
    var fromPosition: Long? = null
        private set

    /**
     * Whether the entry is never retried, only skipped: its source no longer holds what it is parked from, or it
     * records failed detached `accepted` commands under `wow.commands.accepted`.
     */
    var skipOnly: Boolean = false
        private set
    var reason: String = ""
        private set

    /**
     * The type of the failure [reason] records: what it names before its first `": "`, the exception's class as the
     * runtime parks an aggregate with it (`<class>: <message>`), the whole reason when it names none; [SKIP_ONLY] for
     * an entry that is [skipOnly].
     */
    var errorType: String = ""
        private set

    @field:QueryTemporal
    var failedAt: Long = 0
        private set

    var retries: Int = 0
        private set

    @field:QueryTemporal
    var lastRetryAt: Long? = null
        private set

    var retrySpec: EntryRetrySpec = EntryRetrySpec(0, "PT0S", "PT0S")
        private set
    var recoverable: String = ParkedEntry.UNKNOWN
        private set
    var request: String? = null
        private set
    var status: String = ParkedStatus.SCHEDULED
        private set

    @field:QueryTemporal
    var nextRetryAt: Long? = null
        private set

    @field:QueryTemporal
    var recordedAt: Long = 0
        private set

    /** The owning service's monotonic ledger revision for [parkingId] as last recorded (`ParkedEntry.revision`). */
    var revision: Long = 0
        private set

    var outcome: String? = null
        private set

    @field:QueryTemporal
    var resolvedAt: Long? = null
        private set

    var requested: String? = null
        private set

    /**
     * The version of the commit that recorded the last request, answered or not; null before the first. A refusal names
     * the request it refuses by it: one of an earlier request arrived late, and says nothing of this one.
     */
    var requestVersion: Int? = null
        private set

    /** The ledger's system command the owning service refused (`wow.ledger.RetryParked`, ...), or null. */
    var refusedAction: String? = null
        private set

    /** The error code of that refusal, such as `wow.auth.forbidden`. */
    var refusalCode: String? = null
        private set

    /** Why the owning service refused it. */
    var refusalReason: String? = null
        private set

    /** Whether the owning service no longer parks the entry. */
    val resolved: Boolean get() = status == ParkedStatus.RESOLVED

    /** Whether [record] says what this state holds already, whenever it was published. */
    fun holds(record: ParkedEntry): Boolean = !resolved && heldFields(record) == listOf(
        service, context, subscription, aggregate, parkingId, fromVersion, fromPosition, skipOnly, reason, failedAt,
        retries, lastRetryAt, retrySpec, recoverable, request, status, nextRetryAt,
    )

    /**
     * Whether a record of [service]'s [subscription] of [context] on [aggregate] is of the entry this state records.
     */
    fun names(service: String, context: String, subscription: String, aggregate: EntryAggregate): Boolean =
        listOf(service, context, subscription, aggregate) ==
            listOf(this.service, this.context, this.subscription, this.aggregate)

    /**
     * Whether [record] carries an explicit `answering` token that answers the current pending request: a numeric token
     * names the `Parked` commit version that requested the action (`requestVersion`), so a late reply to an earlier
     * overlapping request leaves a newer pending request intact.
     */
    fun answersCurrent(record: ParkedEntry): Boolean {
        val answering = record.answering ?: return false
        val expected = requestVersion ?: return true
        val version = answering.toIntOrNull() ?: return true
        return version >= expected
    }

    /** The fields of [record] this state keeps, in the order [holds] compares them; it never builds an entry. */
    private fun heldFields(record: ParkedEntry): List<Any?> = with(record) {
        listOf(
            service, context, subscription, aggregate, parkingId, fromVersion, fromPosition, skipOnly, reason, failedAt,
            retries, lastRetryAt, retrySpec, recoverable, request, status, nextRetryAt,
        )
    }

    fun onSourcing(event: ParkedRecorded) {
        val entry = event.entry
        val sameParking = !resolved && entry.parkingId == parkingId
        val unchanged = holds(entry)
        val clearsRequest = when {
            !sameParking -> true
            entry.answering != null -> answersCurrent(entry)
            else -> !unchanged
        }
        service = entry.service
        context = entry.context
        subscription = entry.subscription
        aggregate = entry.aggregate
        parkingId = entry.parkingId
        fromVersion = entry.fromVersion
        fromPosition = entry.fromPosition
        skipOnly = entry.skipOnly
        reason = entry.reason
        errorType = if (entry.skipOnly) SKIP_ONLY else errorTypeOf(entry.reason)
        failedAt = entry.failedAt
        retries = entry.retries
        lastRetryAt = entry.lastRetryAt
        retrySpec = entry.retrySpec
        recoverable = entry.recoverable
        request = entry.request
        status = entry.status
        nextRetryAt = entry.nextRetryAt
        recordedAt = entry.recordedAt
        revision = entry.revision
        outcome = null
        resolvedAt = null
        if (clearsRequest) {
            requested = null
        }
    }

    /** Resolved; [resolvedParkingIds] keeps its parking, so a late record of it changes nothing. */
    fun onSourcing(event: ParkedResolved) {
        parkingId = event.parkingId
        resolvedParkingIds = (resolvedParkingIds - event.parkingId + event.parkingId).takeLast(MAX_RESOLVED_IDS)
        status = ParkedStatus.RESOLVED
        outcome = event.outcome
        resolvedAt = event.resolvedAt
        request = null
        nextRetryAt = null
        requested = null
        refused(null)
    }

    /** Shown when it refuses the last request; that of an earlier one, come late, leaves the later request as it is. */
    fun onSourcing(event: ActionRefused) {
        if (event.requestVersion != requestVersion) {
            return
        }
        requested = null
        refused(event)
    }

    fun onSourcing(@Suppress("UNUSED_PARAMETER") event: RetryRequested, commit: EventStream) {
        requested(RETRY, commit)
    }

    fun onSourcing(@Suppress("UNUSED_PARAMETER") event: SkipRequested, commit: EventStream) {
        requested(SKIP, commit)
    }

    fun onSourcing(@Suppress("UNUSED_PARAMETER") event: MarkRecoverableRequested, commit: EventStream) {
        requested(MARK_RECOVERABLE, commit)
    }

    fun onSourcing(@Suppress("UNUSED_PARAMETER") event: ApplyRetrySpecRequested, commit: EventStream) {
        requested(APPLY_RETRY_SPEC, commit)
    }

    private fun requested(action: String, commit: EventStream) {
        requested = action
        requestVersion = commit.version
        refused(null)
    }

    private fun refused(event: ActionRefused?) {
        refusedAction = event?.action
        refusalCode = event?.code
        refusalReason = event?.reason
    }

    companion object {
        /** The type of the failure [reason] records; see [errorType]. */
        fun errorTypeOf(reason: String): String = reason.substringBefore(": ").trim()

        /** The [errorType] of an entry that is [skipOnly]. */
        const val SKIP_ONLY: String = "skip-only"

        /** How many resolved parkings [resolvedParkingIds] keeps. */
        const val MAX_RESOLVED_IDS: Int = 16

        const val RETRY: String = "retry"
        const val SKIP: String = "skip"
        const val MARK_RECOVERABLE: String = "mark-recoverable"
        const val APPLY_RETRY_SPEC: String = "apply-retry-spec"
    }
}
