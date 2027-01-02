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

import me.ahoo.wow.api.access.ScopeAccess
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.AggregateIds
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.reachesWholeTenant
import me.ahoo.wow.kernel.voidedMessage
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.log.CreationClaim
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The ids admission gives the creation commands that name none: a command, a client's or one a saga derived, whose
 * request already committed takes the id of the aggregate it created, without drawing a new one, so a retry or a
 * replay keeps it. Any other takes a new one from its aggregate type's generator in [ids], so that every attempt of
 * the request meets the others in one partition, where every log's request key is unique:
 *
 * - aimed at the request's full slot ([Partitioner.slotOfRequest] of [Partitioner.SLOTS], falling back to
 *   [Partitioner.partitionOfRequest] for a custom generator that only aims at smaller partition counts) when the
 *   generator can aim ([me.ahoo.wow.spi.id.AggregateIdGenerator.nextIn], as Wow's UUIDv7 ids do) and the type has no
 *   creation claims in its log ([CommittedRequests.hasCreationClaims]): admission checks idempotency in that single
 *   partition ([CommittedRequests.find] taking [AggregateRef]), nothing is claimed, an attempt that runs while an
 *   earlier one of its request is still deciding commits or is answered as its duplicate at the key;
 * - else looked up across the aggregate type ([CommittedRequests.find] taking [AggregateType]), drawn (still aimed at
 *   the request's slot when the generator can aim, so nodes that temporarily disagree on claim presence still meet at
 *   the same partition's request key), and claimed for its request ([CommittedRequests.claim]): the request's first
 *   claim holds, so every attempt targets the earlier one's aggregate, one partition, on a log whose key is narrower
 *   than the aggregate type (MongoDB's, within a partition); a log whose key spans the type keeps no claims, and its
 *   key meets them.
 *
 * A generator aims on every call or on none, so the attempts of one request take one path. An id it gives that
 * admission refuses as an aggregate id ([AggregateIds.refused]) fails the command, the generator's defect, not the
 * sender's: no aggregate is created that no route by its id reaches. Committed ids never change. A retry still draws
 * a number that is then not used: ids are stable, not gap-free.
 *
 * The committed or claimed request is reused only within the scope that sent it. A caller outside it gets a new id of
 * its own, in the partition of the request's aggregate, so that every log's request key meets it: the kernel refuses
 * it as for any duplicate, and it learns nothing of the aggregate the request created.
 */
@InternalWowApi
class CreationIds(
    private val ids: IdGenerators = IdGenerators.DEFAULT,
    internal val committed: CommittedRequests,
    private val noClaimsTtl: Duration = DEFAULT_NO_CLAIMS_TTL,
    private val clock: () -> Long = System::nanoTime,
) {
    /**
     * Per-instance cache of whether each aggregate type has creation claims in its log: claims are never deleted, so a
     * `true` observation holds permanently and forces cross-partition lookup + claims even after switching to an aiming
     * generator; a `false` observation expires after [noClaimsTtl] so running nodes discover claims written during a
     * rolling change or canary without a restart, while avoiding repeated checks on steady-state aimed creations.
     */
    private val claimChecks = ConcurrentHashMap<AggregateType, ClaimCheck>()

    /**
     * The id of the aggregate of [type] that a creation command of request [requestId] in [tenantId], in [scope],
     * targets: that of the stream its request committed, else a new one aimed at the request's partition, else that of
     * the request's claim, else a new one, claimed.
     * Whether the command reaches that stream or claim is the default rule's to say ([ScopeAccess]), on [scope], the
     * type's [ownership] and [wholeTenant], whether it reaches every owner's aggregates where [scope] names none.
     *
     * Null when the request was voided ([RequestAnswer.Voided]): it never commits, so nothing is drawn or claimed for
     * it, and its caller refuses it with [voided], as the kernel answers every other attempt of it. A void says nothing
     * of the aggregate its request was for, so no id could be given that meets it.
     */
    suspend fun idOf(
        type: AggregateType,
        tenantId: String,
        requestId: String,
        scope: Scope = Scope.NONE,
        ownership: Ownership = Ownership.OWNER,
        wholeTenant: Boolean = false,
    ): String? = idOf(locate(type, tenantId, requestId, scope, ownership, wholeTenant) as Located.Assignable)

    /**
     * The id of the aggregate a creation [located] goes to, null when its request was voided. Where a stream of another
     * scope holds the request, the id is drawn only here ([besides]), and that fails when the generator gives none in
     * the stream's partition: [Located.OtherSource] is not [Located.Assignable], so callers must handle a conflict
     * before drawing an id.
     */
    internal fun idOf(located: Located.Assignable): String? = when (located) {
        is Located.New -> located.id
        is Located.Committed -> if (located.admitted) located.held.ref.id else besides(located.held.ref)
        Located.Voided -> null
    }

    /**
     * Where the creation of [requestId] goes, by the one lookup of what holds its key, checked against [sourceAppendId]
     * when given.
     */
    internal suspend fun locate(
        type: AggregateType,
        tenantId: String,
        requestId: String,
        scope: Scope,
        ownership: Ownership,
        wholeTenant: Boolean,
        sourceAppendId: String? = null,
    ): Located {
        // A claim keeps the scope it was made in, a tenant type's owner included, which the rule then does not compare.
        val admits = { held: Scope -> ScopeAccess.allows(ScopeAccess.of(scope, ownership, wholeTenant), held) }
        val candidate = aimForRequest(type, tenantId, requestId)
        val aimed = if (candidate != null && !hasCreationClaims(type)) candidate else null
        return when (val answer = held(type, tenantId, requestId, aimed, sourceAppendId)) {
            is RequestAnswer.Committed -> Located.Committed(answer.stream, admits(answer.stream.scope))
            is RequestAnswer.Voided -> Located.Voided
            is RequestAnswer.OtherSource -> Located.OtherSource(answer)
            RequestAnswer.Free -> Located.New(aimed ?: claimed(type, tenantId, requestId, scope, admits, candidate))
        }
    }

    /** Where the creation of a request goes ([locate]), its id given by [idOf]. */
    internal sealed interface Located {
        /** A located creation with no source conflict, ready for [idOf]. */
        sealed interface Assignable : Located

        /** To the aggregate [id] of its type: nothing holds its request. */
        class New(val id: String) : Assignable

        /**
         * To the aggregate of the stream [held] its request committed, when its scope is [admitted] to it, else to one
         * of its own in that aggregate's partition.
         */
        class Committed(val held: EventStreamRecord, val admitted: Boolean) : Assignable

        /** Nowhere: its request was voided. */
        data object Voided : Assignable

        /** Nowhere: another source holds its request, as [answer] says. */
        class OtherSource(val answer: RequestAnswer.OtherSource) : Located
    }

    /**
     * What holds [requestId]'s key where a command to [ref] meets it, checked against [sourceAppendId] when given: in
     * [ref]'s partition, or, when it names no aggregate, where [idOf] looks before it gives a creation its id. Nothing
     * is claimed ([RefusedRetries]).
     */
    internal suspend fun find(
        ref: AggregateRef,
        requestId: String,
        sourceAppendId: String? = null,
    ): RequestAnswer = if (ref.isAssigned) {
        committed.find(ref, requestId, sourceAppendId)
    } else {
        val candidate = aimForRequest(ref.type, ref.tenantId, requestId)
        val aimed = if (candidate != null && !hasCreationClaims(ref.type)) candidate else null
        held(ref.type, ref.tenantId, requestId, aimed, sourceAppendId)
    }

    /** What holds [requestId]'s key: in the partition of [aimed], the id aimed at it, or across [type] without one. */
    private suspend fun held(
        type: AggregateType,
        tenantId: String,
        requestId: String,
        aimed: String?,
        sourceAppendId: String?,
    ): RequestAnswer = if (aimed != null) {
        committed.find(type.ref(tenantId, aimed), requestId, sourceAppendId)
    } else {
        committed.find(type, tenantId, requestId, sourceAppendId)
    }

    /**
     * A new id for [requestId]'s aggregate of [type] in [scope], drawn and claimed: uses [candidate] when the
     * generator can aim so fresh requests land in their request's partition even if another node has not yet observed
     * [hasCreationClaims], and falls back to [ids] otherwise. The request's first claim holds, for a command its scope
     * [admits].
     */
    private suspend fun claimed(
        type: AggregateType,
        tenantId: String,
        requestId: String,
        scope: Scope,
        admits: (Scope) -> Boolean,
        candidate: String?,
    ): String {
        val drawn = candidate ?: generated(type, ids.aggregates.next(type))
        val claim = committed.claim(type, tenantId, requestId, CreationClaim(drawn, scope))
        return when {
            claim.aggregateId == drawn -> drawn
            admits(claim.scope) -> claim.aggregateId
            else -> besides(type.ref(tenantId, claim.aggregateId))
        }
    }

    /** An id aimed at [requestId]'s slot, or null when the generator cannot aim. */
    private fun aimForRequest(type: AggregateType, tenantId: String, requestId: String): String? =
        aim(type, tenantId, Partitioner.slotOfRequest(type, tenantId, requestId), committed.partitions(type))

    private suspend fun hasCreationClaims(type: AggregateType): Boolean {
        val now = clock()
        claimChecks[type]?.let { cached ->
            if (cached.hasClaims) return true
            if (now - cached.checkedAtNanos < noClaimsTtl.inWholeNanoseconds) return false
        }
        val found = committed.hasCreationClaims(type)
        val updated = if (found) ClaimCheck.PRESENT else ClaimCheck(hasClaims = false, checkedAtNanos = clock())
        return claimChecks.merge(type, updated) { existing, current ->
            if (existing.hasClaims || current.hasClaims) ClaimCheck.PRESENT else current
        }!!.hasClaims
    }

    private class ClaimCheck(val hasClaims: Boolean, val checkedAtNanos: Long) {
        companion object {
            val PRESENT = ClaimCheck(hasClaims = true, checkedAtNanos = 0L)
        }
    }

    /**
     * An id of [type] in [tenantId] aimed at [slot] across [Partitioner.SLOTS], falling back to `slot % partitions` of
     * [partitions] when a custom generator cannot aim at [Partitioner.SLOTS], or null when the generator cannot aim.
     */
    private fun aim(type: AggregateType, tenantId: String, slot: Int, partitions: Int): String? {
        val candidate = ids.aggregates.nextIn(type, tenantId, slot, Partitioner.SLOTS)
            ?: if (partitions < Partitioner.SLOTS) {
                ids.aggregates.nextIn(type, tenantId, slot % partitions, partitions)
            } else {
                null
            }
            ?: return null
        return generated(type, candidate)
    }

    /**
     * A new id of [request]'s type in the partition of [request], the aggregate a request of another scope created or
     * claimed: aimed at its slot (or partition), else drawn until one falls there, at most [MAX_DRAWS] times.
     */
    private fun besides(request: AggregateRef): String {
        val partitions = committed.partitions(request.type)
        aim(request.type, request.tenantId, Partitioner.slotOf(request), partitions)?.let { return it }
        val partition = Partitioner.partitionOf(request, partitions)
        repeat(MAX_DRAWS) {
            val id = generated(request.type, ids.aggregates.next(request.type))
            if (Partitioner.partitionOf(request.type.ref(request.tenantId, id), partitions) == partition) {
                return id
            }
        }
        error(
            "The generator of ${request.type} gave no id in partition $partition of $MAX_DRAWS drawn, where the request " +
                "a caller of another scope reuses created ${request.type} already."
        )
    }

    /**
     * [command], a command of [model], with its aggregate id assigned when it names none
     * ([me.ahoo.wow.api.aggregate.AggregateRef.isAssigned]); fails for a command that does not create its aggregate.
     * An aggregate whose id is its owner's takes the command's owner ([AdmissionIdentity.toItsOwners]), and fails for a
     * command with none. Its caller rejects either first ([AdmissionIdentity.unaddressed]). Null when it names none and
     * its request was voided ([idOf]): its caller refuses it with [voided]. An id chosen here marks the command
     * [Command.assigned]: another attempt of its request may have been given another id. An owner's id does not: every
     * attempt of the request takes the same one. A commit or a void of another source than [command]'s is no answer to
     * it, and is thrown as soon as it is found ([RequestAnswer.OtherSource]), so that no failure of a later step hides
     * it.
     */
    suspend fun <C : Any> assign(model: AggregateModel<*>, command: Command<C>): Command<C>? {
        val ref = command.ref
        if (ref.isAssigned) {
            return command
        }
        if (model.idSource == AggregateIdSource.OWNER) {
            return checkNotNull(AdmissionIdentity.toItsOwners(command)) {
                "The command ${command.id} names no ${ref.type}, whose id is its owner's, and has no owner to " +
                    "take it from."
            }
        }
        check(AdmissionIdentity.creates(model, command.body.javaClass)) {
            "The command ${command.id} names no ${ref.type} to act on: only a command that creates its aggregate may " +
                "leave its id to admission."
        }
        return when (
            val located = locate(
                ref.type,
                ref.tenantId,
                command.requestId,
                command.scope,
                model.ownership,
                wholeTenant = command.reachesWholeTenant,
                sourceAppendId = command.sourceAppendId,
            )
        ) {
            is Located.OtherSource -> throw located.answer.conflictFor(ref, command.requestId)
            is Located.Assignable -> idOf(located)?.let {
                command.copyWith(ref = ref.type.ref(ref.tenantId, it), assigned = true)
            }
        }
    }

    /** [id], which the generator of [type] gave, unless admission refuses it as an aggregate id: then it fails. */
    private fun generated(type: AggregateType, id: String): String {
        AggregateIds.refused(id)?.let { error("The id generator of $type gave an id admission refuses: $it") }
        return id
    }

    @InternalWowApi
    companion object {
        /**
         * Why a creation of request [requestId] is refused when its request was voided ([idOf] null): no attempt of it
         * ever commits, so it is sent again under a new request id ([FrameworkCodes.COMMAND_REQUEST_VOIDED]).
         */
        @JvmStatic
        fun voided(requestId: String): ErrorInfo = ErrorInfo(
            FrameworkCodes.COMMAND_REQUEST_VOIDED,
            voidedMessage(requestId)
        )

        /**
         * The ids [besides] draws at most: a generator that spreads its ids over the partitions misses one of
         * [Partitioner.SLOTS] partitions this often with a chance below e^-16.
         */
        private const val MAX_DRAWS = 16 * Partitioner.SLOTS

        /** How long a `false` [CommittedRequests.hasCreationClaims] observation is cached before re-checking. */
        private val DEFAULT_NO_CLAIMS_TTL: Duration = 30.seconds
    }
}
