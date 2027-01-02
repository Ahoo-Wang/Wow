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

package me.ahoo.wow.runtime.admission

import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.kernel.KernelOptions
import me.ahoo.wow.kernel.SourceCommitConflictException
import me.ahoo.wow.kernel.SourceCommits
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.CreationClaim
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup
import kotlin.time.Duration

/**
 * Closed result of looking up a request key ([CommittedRequests.find]), checked against the caller's source commit
 * when one is given:
 * - [Free]: nothing holds the request key;
 * - [Committed]: [stream] committed the request under a matching source (or no source was checked);
 * - [Voided]: the request was voided ([voided]) under a matching source (or no source was checked);
 * - [OtherSource]: a stream or void ([held]) holds the request key under another source than the caller's. Returned as
 *   a value rather than thrown so callers with an authorizer never leak the foreign source before deciding whether the
 *   caller may learn of it.
 */
@InternalWowApi
sealed interface RequestAnswer {
    /** Nothing holds the request key. */
    @InternalWowApi
    data object Free : RequestAnswer

    /** [stream] committed the request under a matching source (or no source was checked). */
    @InternalWowApi
    class Committed(val stream: EventStreamRecord) : RequestAnswer

    /** The request was voided ([voided]) under a matching source (or no source was checked). */
    @InternalWowApi
    class Voided(val voided: RequestLookup.Voided) : RequestAnswer

    /**
     * [held] holds the request key under another source than [sent] ([stored] is what [held] records, null when none).
     * Call [conflictFor] only once the caller is authorized to learn of the holding record.
     */
    @InternalWowApi
    class OtherSource(
        val held: RequestLookup,
        val sent: String,
        val stored: String?,
    ) : RequestAnswer {
        fun conflictFor(ref: AggregateRef, requestId: String): SourceCommitConflictException =
            SourceCommitConflictException(ref, requestId, sent, stored)
    }

    @InternalWowApi
    companion object {
        /**
         * Turns a raw [EventLog.findByRequestId] result [lookup] into a [RequestAnswer], checking [sourceAppendId]
         * exclusively through [SourceCommits.check].
         */
        @JvmStatic
        fun of(
            ref: AggregateRef,
            requestId: String,
            lookup: RequestLookup?,
            sourceAppendId: String? = null,
        ): RequestAnswer {
            if (lookup == null) return Free
            if (sourceAppendId != null) {
                try {
                    val probe = Command(
                        id = requestId,
                        requestId = requestId,
                        ref = ref,
                        body = Unit,
                        sourceAppendId = sourceAppendId,
                    )
                    SourceCommits.check(probe, lookup)
                } catch (conflict: SourceCommitConflictException) {
                    return OtherSource(lookup, conflict.sent, conflict.stored)
                }
            }
            return when (lookup) {
                is EventStreamRecord -> Committed(lookup)
                is RequestLookup.Voided -> Voided(lookup)
            }
        }
    }
}

/**
 * The streams already committed for a request, and the claims of creations not committed yet: what admission reads
 * before it gives a creation command without an id one, before it refuses a command its validators find invalid
 * ([RefusedRetries]), and before it follows what a transformer makes of a request sent again ([TransformedRetries]).
 * None of its members has a default and it is no `fun interface`, so that a lambda cannot stand for it: one that looked
 * requests up and kept its claims to itself left the node's own gateway drawing a new id for every attempt (#6518).
 * Build one with [of].
 */
@InternalWowApi
interface CommittedRequests {
    /**
     * What holds [requestId]'s key for the aggregate [ref] (within [ref]'s partition on a log whose request key is
     * narrower than the aggregate type), checked against [sourceAppendId] when given ([EventLog.findByRequestId]).
     */
    suspend fun find(ref: AggregateRef, requestId: String, sourceAppendId: String? = null): RequestAnswer

    /**
     * What holds [requestId]'s key within [tenantId] in aggregate type [type], checked against [sourceAppendId] when
     * given ([EventLog.findByRequestId]).
     */
    suspend fun find(
        type: AggregateType,
        tenantId: String,
        requestId: String,
        sourceAppendId: String? = null,
    ): RequestAnswer

    /**
     * The claim of the aggregate the creation of [requestId] targets: [claim] when the request has none, else its
     * first ([EventLog.claimCreation]).
     */
    suspend fun claim(type: AggregateType, tenantId: String, requestId: String, claim: CreationClaim): CreationClaim

    /**
     * Whether the log of [type] holds any creation claims ([EventLog.hasCreationClaims]).
     */
    suspend fun hasCreationClaims(type: AggregateType): Boolean

    /** The partitions of the log of [type]: 1 for a type without one. */
    fun partitions(type: AggregateType): Int

    @InternalWowApi
    companion object {
        /** Nothing is ever committed or claimed: every creation without an id takes a new one, of one partition. */
        @JvmField
        val NONE: CommittedRequests = object : CommittedRequests {
            override suspend fun find(
                ref: AggregateRef,
                requestId: String,
                sourceAppendId: String?,
            ): RequestAnswer = RequestAnswer.Free

            override suspend fun find(
                type: AggregateType,
                tenantId: String,
                requestId: String,
                sourceAppendId: String?,
            ): RequestAnswer = RequestAnswer.Free

            override suspend fun claim(
                type: AggregateType,
                tenantId: String,
                requestId: String,
                claim: CreationClaim,
            ): CreationClaim = claim

            override suspend fun hasCreationClaims(type: AggregateType): Boolean = false

            override fun partitions(type: AggregateType): Int = 1
        }

        /** The streams [log] holds ([EventLog.findByRequestId]) and the claims it keeps ([EventLog.claimCreation]). */
        @JvmStatic
        fun of(log: EventLog, readTimeout: Duration = KernelOptions.DEFAULT_LOG_READ_TIMEOUT): CommittedRequests =
            of(readTimeout) { log }

        /**
         * The streams and claims of each aggregate type's log, [logOf] it; a type with none (of a context the node
         * does not serve) has nothing committed or claimed, as [NONE]. Lookups are bounded by [readTimeout] (#8923).
         */
        @JvmStatic
        fun of(
            readTimeout: Duration = KernelOptions.DEFAULT_LOG_READ_TIMEOUT,
            logOf: (AggregateType) -> EventLog?,
        ): CommittedRequests = object : CommittedRequests {
            override suspend fun find(
                ref: AggregateRef,
                requestId: String,
                sourceAppendId: String?,
            ): RequestAnswer {
                val log = logOf(ref.type) ?: return RequestAnswer.Free
                val found = withTimeoutOrNull(readTimeout) { Lookup(log.findByRequestId(ref, requestId)) }
                    ?: throw StorageUnavailableException(
                        "Timed out after $readTimeout while looking up request $requestId on ${ref.type}.",
                    )
                return RequestAnswer.of(ref, requestId, found.value, sourceAppendId)
            }

            override suspend fun find(
                type: AggregateType,
                tenantId: String,
                requestId: String,
                sourceAppendId: String?,
            ): RequestAnswer {
                val log = logOf(type) ?: return RequestAnswer.Free
                val found = withTimeoutOrNull(readTimeout) { Lookup(log.findByRequestId(type, tenantId, requestId)) }
                    ?: throw StorageUnavailableException(
                        "Timed out after $readTimeout while looking up request $requestId on $type.",
                    )
                return RequestAnswer.of(type.unassigned(tenantId), requestId, found.value, sourceAppendId)
            }

            override suspend fun claim(
                type: AggregateType,
                tenantId: String,
                requestId: String,
                claim: CreationClaim,
            ): CreationClaim {
                val log = logOf(type) ?: return claim
                return withTimeoutOrNull(readTimeout) { log.claimCreation(type, tenantId, requestId, claim) }
                    ?: throw StorageUnavailableException(
                        "Timed out after $readTimeout while claiming creation for request $requestId on $type.",
                    )
            }

            override suspend fun hasCreationClaims(type: AggregateType): Boolean {
                val log = logOf(type) ?: return false
                return withTimeoutOrNull(readTimeout) { log.hasCreationClaims(type) }
                    ?: throw StorageUnavailableException(
                        "Timed out after $readTimeout while checking creation claims on $type.",
                    )
            }

            override fun partitions(type: AggregateType): Int = logOf(type)?.partitions ?: 1
        }

        private class Lookup(val value: RequestLookup?)
    }
}
