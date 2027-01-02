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

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.RetryCheckUnknownException
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup

/**
 * Unified post-refusal request resolver across admission's retry and refusal-proof paths
 * ([RefusedRetries], [RefusalProofs], [CallRetries], [TransformedRetries]).
 *
 * Every post-refusal lookup goes through [findOrUnknown] and receives a [RequestAnswer] whose
 * [RequestAnswer.OtherSource] is gated by the caller's authorization check ([resolve]) before throwing
 * [me.ahoo.wow.kernel.SourceCommitConflictException], so unauthorized callers never learn that another source committed
 * or voided a request id.
 */
internal class RefusalResolver(private val creations: CreationIds) {
    /** How a post-refusal lookup resolves once authorization and source-commit checks are applied. */
    sealed interface Resolution {
        /** Nothing holds the request, or the caller is not authorized to learn of what holds it. */
        data object Unresolved : Resolution

        /** The request was voided under a matching source, and the caller is allowed to learn of it. */
        data object Voided : Resolution

        /** The request committed as [stream] under a matching source, and the caller is authorized on it. */
        class Committed(val stream: EventStreamRecord) : Resolution
    }

    /** Looks up what holds [requestId] at [ref] (or where an unassigned creation meets it), under [findOrUnknown]. */
    suspend fun lookup(ref: AggregateRef, requestId: String, sourceAppendId: String? = null): RequestAnswer =
        findOrUnknown { creations.find(ref, requestId, sourceAppendId) }

    /** Looks up [requestId] in [ref]'s partition when assigned, or across [ref]'s type when unassigned. */
    suspend fun lookupUnassignedAcrossType(
        ref: AggregateRef,
        requestId: String,
        sourceAppendId: String? = null,
    ): RequestAnswer = findOrUnknown {
        if (ref.isAssigned) {
            creations.committed.find(ref, requestId, sourceAppendId)
        } else {
            creations.committed.find(ref.type, ref.tenantId, requestId, sourceAppendId)
        }
    }

    /** Looks up what holds [requestId] across [type] in [tenantId], under [findOrUnknown]. */
    suspend fun lookupType(
        type: AggregateType,
        tenantId: String,
        requestId: String,
        sourceAppendId: String? = null,
    ): RequestAnswer = findOrUnknown { creations.committed.find(type, tenantId, requestId, sourceAppendId) }

    /**
     * Resolves [answer] for a refusal on [ref] / [requestId]:
     * - [RequestAnswer.Free] -> [Resolution.Unresolved].
     * - [RequestAnswer.Voided] -> [Resolution.Voided] when [allowVoid] is true, else [Resolution.Unresolved].
     * - [RequestAnswer.Committed] -> [Resolution.Committed] when [allowCommitted] accepts the stream, else
     *   [Resolution.Unresolved].
     * - [RequestAnswer.OtherSource] -> throws [RequestAnswer.OtherSource.conflictFor] only when the caller is allowed
     *   to learn of the holding record ([allowCommitted] for a stream, [allowVoid] for a void); otherwise returns
     *   [Resolution.Unresolved] so no foreign source commit leaks to an unauthorized caller.
     */
    suspend fun resolve(
        ref: AggregateRef,
        requestId: String,
        answer: RequestAnswer,
        allowVoid: Boolean = true,
        allowCommitted: suspend (EventStreamRecord) -> Boolean = { true },
    ): Resolution = when (answer) {
        RequestAnswer.Free -> Resolution.Unresolved
        is RequestAnswer.Voided -> if (allowVoid) Resolution.Voided else Resolution.Unresolved
        is RequestAnswer.Committed ->
            if (allowCommitted(answer.stream)) Resolution.Committed(answer.stream) else Resolution.Unresolved

        is RequestAnswer.OtherSource -> {
            val allowed = when (val held = answer.held) {
                is EventStreamRecord -> allowCommitted(held)
                is RequestLookup.Voided -> allowVoid
            }
            if (allowed) throw answer.conflictFor(ref, requestId) else Resolution.Unresolved
        }
    }
}

/**
 * What [find], admission's lookup of a request it would otherwise refuse, answers. One that fails leaves unknown whether
 * the request committed, never refused: a store that is unavailable is thrown as it is, any other failure as a
 * [RetryCheckUnknownException], but for a fatal error in either ([Fatals.fatalIn]), which is thrown itself.
 */
@Suppress("TooGenericExceptionCaught")
internal suspend fun <T> findOrUnknown(find: suspend () -> T): T = try {
    find()
} catch (unavailable: StorageUnavailableException) {
    Fatals.fatalIn(unavailable)?.let { throw it }
    throw unavailable
} catch (failure: Throwable) {
    Fatals.fatalIn(failure)?.let { throw it }
    currentCoroutineContext().ensureActive()
    throw RetryCheckUnknownException(failure)
}
