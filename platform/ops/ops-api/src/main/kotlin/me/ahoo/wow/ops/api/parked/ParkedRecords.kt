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

package me.ahoo.wow.ops.api.parked

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi

/*
 * The records an owning service publishes of its failure ledger, read from their JSON:
 * the ops service defines its own types of them, as any operations tool would, rather than build on the runtime's
 * internal ones. A field the service adds later is ignored until these add it.
 */

/** A parked aggregate as a ledger record names it: the aggregate [name] of [context], its [tenantId] and [id]. */
data class EntryAggregate(val context: String, val name: String, val tenantId: String, val id: String) {
    /** The aggregate this names. */
    fun toRef(): AggregateRef = AggregateType(context, name).ref(tenantId, id)
}

/**
 * The retry spec a parked entry is retried by: at most [maxRetries] automatic retries, the first [initialBackoff] after the
 * failure, each claiming the entry for [claimTtl] (durations); [applied] when an operator applied it.
 */
data class EntryRetrySpec(
    val maxRetries: Int,
    val initialBackoff: String,
    val claimTtl: String,
    val applied: Boolean = false,
)

/**
 * [subscription] of [service] parks [aggregate], as its ledger holds it now: its [parkingId], never blank, which alone
 * tells this parking from another of the aggregate, whatever their times; where ([fromVersion], [fromPosition]),
 * whether it can only be skipped, because its source no longer holds what it is parked from or because it records a
 * detached `accepted` command without a stored body (`wow.commands.accepted`) ([skipOnly]), why and when it last failed
 * ([reason], [failedAt]), its [retries] and the last one's start ([lastRetryAt]), the [retrySpec] it is retried by and
 * its [nextRetryAt], what an operator marked it ([recoverable]) or asked of it ([request]), its [status] (`scheduled`,
 * `exhausted` or `unrecoverable`), when the service published it ([recordedAt], informational only), its monotonic
 * ledger [revision] for [parkingId] (ordering records of the same parking regardless of node clocks), and [answering],
 * the version of the ops `Parked` commit that recorded the operator request (`replyTo.version`), or null; the entry's
 * command topic is [context]'s.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
class ParkedEntry @InternalWowApi constructor(
    val service: String,
    val context: String,
    val subscription: String,
    val aggregate: EntryAggregate,
    val parkingId: String,
    val fromVersion: Int,
    val fromPosition: Long? = null,
    val skipOnly: Boolean = false,
    val reason: String,
    val failedAt: Long,
    val retries: Int = 0,
    val lastRetryAt: Long? = null,
    val retrySpec: EntryRetrySpec,
    val recoverable: String = UNKNOWN,
    val request: String? = null,
    val status: String,
    val nextRetryAt: Long? = null,
    val recordedAt: Long,
    val revision: Long = 0,
    val answering: String? = null,
) {
    init {
        require(parkingId.isNotBlank()) { "A parking id is never blank." }
        require(revision >= 0) { "A ledger revision is never negative." }
        require(answering == null || answering.isNotBlank()) { "An answering command id is never blank." }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is ParkedEntry && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "ParkedEntry(service=$service, context=$context, subscription=$subscription, aggregate=$aggregate, " +
            "parkingId=$parkingId, fromVersion=$fromVersion, fromPosition=$fromPosition, skipOnly=$skipOnly, " +
            "reason=$reason, failedAt=$failedAt, retries=$retries, lastRetryAt=$lastRetryAt, retrySpec=$retrySpec, " +
            "recoverable=$recoverable, request=$request, status=$status, nextRetryAt=$nextRetryAt, " +
            "recordedAt=$recordedAt, revision=$revision, answering=$answering)"

    private fun valueFields(): List<Any?> = listOf(
        service,
        context,
        subscription,
        aggregate,
        parkingId,
        fromVersion,
        fromPosition,
        skipOnly,
        reason,
        failedAt,
        retries,
        lastRetryAt,
        retrySpec,
        recoverable,
        request,
        status,
        nextRetryAt,
        recordedAt,
        revision,
        answering,
    )

    companion object {
        /** What an entry nobody marked is. */
        const val UNKNOWN: String = "unknown"

        /** A [ParkedEntry] of the given fields; parameters added later come last, with a default. */
        @OptIn(InternalWowApi::class)
        @JvmStatic
        @JvmOverloads
        fun of(
            service: String,
            context: String,
            subscription: String,
            aggregate: EntryAggregate,
            parkingId: String,
            fromVersion: Int,
            fromPosition: Long? = null,
            skipOnly: Boolean = false,
            reason: String,
            failedAt: Long,
            retries: Int = 0,
            lastRetryAt: Long? = null,
            retrySpec: EntryRetrySpec,
            recoverable: String = UNKNOWN,
            request: String? = null,
            status: String,
            nextRetryAt: Long? = null,
            recordedAt: Long,
            revision: Long = 0,
            answering: String? = null,
        ): ParkedEntry = ParkedEntry(
            service = service,
            context = context,
            subscription = subscription,
            aggregate = aggregate,
            parkingId = parkingId,
            fromVersion = fromVersion,
            fromPosition = fromPosition,
            skipOnly = skipOnly,
            reason = reason,
            failedAt = failedAt,
            retries = retries,
            lastRetryAt = lastRetryAt,
            retrySpec = retrySpec,
            recoverable = recoverable,
            request = request,
            status = status,
            nextRetryAt = nextRetryAt,
            recordedAt = recordedAt,
            revision = revision,
            answering = answering,
        )
    }
}

/**
 * [subscription] of [service] no longer parks [aggregate], as of [resolvedAt]: its parking [parkingId], never blank, and
 * no other, came to [outcome] ([RETRIED], [SKIPPED], [RESOLVED] or [NOT_PARKED]).
 */
data class ParkedResolution(
    val service: String,
    val context: String,
    val subscription: String,
    val aggregate: EntryAggregate,
    val parkingId: String,
    val outcome: String,
    val resolvedAt: Long,
) {
    init {
        require(parkingId.isNotBlank()) { "A parking id is never blank." }
    }

    companion object {
        const val RETRIED: String = "retried"
        const val SKIPPED: String = "skipped"
        const val RESOLVED: String = "resolved"
        const val NOT_PARKED: String = "not-parked"
    }
}
