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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.TransformedFrom
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CallerAdmission
import me.ahoo.wow.kernel.CallerAnswer
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.kernel.RetryCheckUnknownException
import me.ahoo.wow.kernel.Sameness
import me.ahoo.wow.kernel.UndecidedRetryException
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.sameCommand
import me.ahoo.wow.runtime.admission.CommandGateway.Companion.UNADDRESSED
import me.ahoo.wow.runtime.wait.KnownAnswer
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.tenant.TenantPolicy

/**
 * The commit of a request that is sent again, found before what its [CommandTransformer] makes of it now is followed
 * (#10876): a transformer runs anew for every attempt, on data the first one may have changed, so the retry goes to
 * another aggregate, becomes another command, finds none or is rejected, though its request committed. Followed, it
 * commits twice, or is refused though it stands, and its sender acts on that, as on a validator's ([RefusedRetries]).
 * [Transformations] asks here once the transformer answered: by then the request has passed admission's own checks and
 * the authorizer, so one they refuse is looked up nowhere.
 *
 * - **What is looked up**: only a request that may have been sent before ([Facts.sentBefore]). When the transformer
 *   returned a target ([ofTarget]), its aggregate type, whole: the first attempt's aggregate may be in any partition,
 *   and may be another than the one the request names though the transformer leaves the retry there. When it rejected
 *   the request ([ofRejected]), no type is known, so each type served here in turn, the input's own first, up to the
 *   commit. A type the caller is not admitted to ([CallerAdmission.admit]) is not read.
 * - **What is the request's commit**: a stream under its request id made of the same input ([madeOf]): a command of
 *   that type, by its name now or a former one, that named the same aggregate, or none. Any other is another request
 *   that uses the id, which the kernel answers.
 * - **Who is told of it**: a caller whom the authorizer allows the command that committed, on the aggregate it
 *   committed on, and whom the kernel would answer there ([me.ahoo.wow.kernel.answerOf]: the scope and the access
 *   policy). It is answered by the stream alone ([Admission.Admitted.known]): nothing is validated, given an id,
 *   decided or routed. Any other is told nothing: what the transformer rejected stays rejected, word for word as under
 *   an unused request id; what it found a target for goes on there, to be refused at the latest as an aggregate that
 *   does not exist ([Facts.refuseWithheld]), since it may neither commit a second time nor name the first. Where the
 *   target is the aggregate that committed, the kernel refuses it there as it does any used request id: as not found,
 *   which is what an unused one is answered by a command that needs the aggregate, while one that may create it is
 *   answered as forbidden under an unused one.
 *
 * A request that was voided under a matching or unnamed source is refused for good ([CreationIds.voided]), as every
 * attempt of it is. A void or commit of another source is thrown only when the caller is authorized to learn of it
 * ([RefusalResolver]); when withheld, [Facts.withheld] is set so the request never commits on another partition. A
 * lookup or a check that fails is thrown, never answered as a refusal: whether the request committed is not known
 * ([findOrUnknown]).
 */
internal class TransformedRetries(
    private val registry: ModelRegistry,
    private val tenants: TenantPolicy,
    private val authorizer: CommandAuthorizer,
    private val policies: WritePolicies,
    private val resolver: RefusalResolver,
    private val coordinators: Map<String, WaitCoordinator>,
) {
    /**
     * How [asked], which its transformer now sends to [target], of [model], ends, when its request committed or was
     * voided: null to follow the transformer. [target] is unassigned when it names none.
     */
    suspend fun ofTarget(asked: TransformerRequest, model: AggregateModel<*>, target: AggregateRef): Transformed? {
        if (!asked.facts.sentBefore) {
            return null
        }
        val answer = resolver.lookupType(model.type, target.tenantId, asked.facts.requestId, asked.facts.sourceAppendId)
        val (resolved, sameness) = resolveAnswer(asked, model, answer)
        return when (resolved) {
            RefusalResolver.Resolution.Free -> null
            RefusalResolver.Resolution.Withheld -> {
                if (sameness != Sameness.OTHER || isVoid(answer)) asked.facts.withheld = true
                null
            }

            RefusalResolver.Resolution.Voided -> voided(asked.facts)
            is RefusalResolver.Resolution.Committed -> answer(asked, model, resolved.stream, target, sameness)
        }
    }

    /** How [asked], which its transformer now rejects, ends, when its request committed or was voided; null else. */
    suspend fun ofRejected(asked: TransformerRequest): Transformed? {
        if (!asked.facts.sentBefore) {
            return null
        }
        var voided = false
        val undecided = ArrayList<Pair<AggregateModel<*>, RequestAnswer>>()
        for (model in registry.models.sortedByDescending { it.type == asked.facts.type }) {
            val admitted = asked.admittedTo(model, policies, tenants) as? CallerAdmission ?: continue
            val answer = resolver.lookupType(
                model.type,
                admitted.tenantId,
                asked.facts.requestId,
                asked.facts.sourceAppendId,
            )
            when (val match = classifyRejected(asked, model, answer, undecided)) {
                is RejectedMatch.Final -> return match.admitted
                RejectedMatch.Voided -> voided = true
                RejectedMatch.Continue -> Unit
            }
        }
        return resolveUndecided(asked, undecided) ?: if (voided) voided(asked.facts) else null
    }

    private sealed interface RejectedMatch {
        class Final(val admitted: Admission.Admitted?) : RejectedMatch
        data object Voided : RejectedMatch
        data object Continue : RejectedMatch
    }

    private suspend fun classifyRejected(
        asked: TransformerRequest,
        model: AggregateModel<*>,
        answer: RequestAnswer,
        undecided: MutableList<Pair<AggregateModel<*>, RequestAnswer>>,
    ): RejectedMatch {
        val stream = streamOf(answer)
        if (stream != null) {
            return when (asked.madeOf(stream, ::knownCommandType)) {
                Sameness.OTHER -> RejectedMatch.Continue
                Sameness.UNDECIDED -> {
                    // Defer undecided streams (including foreign-source ones) until every model is checked for SAME.
                    undecided += model to answer
                    RejectedMatch.Continue
                }

                Sameness.SAME -> {
                    val resolved = resolveExact(asked, model, answer)
                    val admitted = if (resolved is RefusalResolver.Resolution.Committed) {
                        answer(asked, model, resolved.stream, target = null, Sameness.SAME)
                    } else {
                        null
                    }
                    RejectedMatch.Final(admitted)
                }
            }
        }
        return if (resolveNonStream(asked, answer) == RefusalResolver.Resolution.Voided) {
            RejectedMatch.Voided
        } else {
            RejectedMatch.Continue
        }
    }

    private suspend fun resolveUndecided(
        asked: TransformerRequest,
        undecided: List<Pair<AggregateModel<*>, RequestAnswer>>,
    ): Admission.Admitted? {
        for ((model, answer) in undecided) {
            val resolved = resolveExact(asked, model, answer)
            if (resolved is RefusalResolver.Resolution.Committed) {
                answer(asked, model, resolved.stream, target = null, Sameness.UNDECIDED)?.let { return it }
            }
        }
        return null
    }

    private suspend fun resolveAnswer(
        asked: TransformerRequest,
        model: AggregateModel<*>,
        answer: RequestAnswer,
    ): Pair<RefusalResolver.Resolution, Sameness> {
        var sameness = Sameness.OTHER
        val resolved = resolver.resolve(
            ref = asked.facts.ref,
            requestId = asked.facts.requestId,
            answer = answer,
            allowVoid = true,
            allowVoidConflict = authorizer === CommandAuthorizer.ALLOW_ALL,
        ) { stream ->
            sameness = asked.madeOf(stream, ::knownCommandType)
            sameness != Sameness.OTHER &&
                canDisclose(asked, model, stream, isConflict = answer is RequestAnswer.OtherSource)
        }
        return resolved to sameness
    }

    private suspend fun resolveExact(
        asked: TransformerRequest,
        model: AggregateModel<*>,
        answer: RequestAnswer,
    ): RefusalResolver.Resolution = resolver.resolve(
        ref = asked.facts.ref,
        requestId = asked.facts.requestId,
        answer = answer,
        allowVoid = true,
        allowVoidConflict = authorizer === CommandAuthorizer.ALLOW_ALL,
    ) { stream ->
        canDisclose(asked, model, stream, isConflict = answer is RequestAnswer.OtherSource)
    }

    private suspend fun resolveNonStream(
        asked: TransformerRequest,
        answer: RequestAnswer,
    ): RefusalResolver.Resolution = resolver.resolve(
        ref = asked.facts.ref,
        requestId = asked.facts.requestId,
        answer = answer,
        allowVoid = true,
        allowVoidConflict = authorizer === CommandAuthorizer.ALLOW_ALL,
    )

    private fun streamOf(answer: RequestAnswer): EventStreamRecord? = when (answer) {
        is RequestAnswer.Committed -> answer.stream
        is RequestAnswer.OtherSource -> answer.held as? EventStreamRecord
        else -> null
    }

    private fun isVoid(answer: RequestAnswer): Boolean =
        answer is RequestAnswer.Voided || (answer is RequestAnswer.OtherSource && answer.held !is EventStreamRecord)

    private fun knownCommandType(name: String): CommandType? =
        registry.models.firstNotNullOfOrNull { it.knownCommandType(name) }

    private fun voided(facts: Facts): Admission.Refused =
        CreationIds.voided(facts.requestId).let { facts.refuse(it.code, it.message) }

    /**
     * Whether [authorizer] allows [sender] to learn of [stream] on [model], checking `stream.commandType` and
     * [EventStreamRecord.TRANSFORMED_ASSIGNED] and reusing a prior grant when [alreadyAllowed] matches `(type, ref)`.
     */
    internal suspend fun allowsCommitted(
        model: AggregateModel<*>,
        stream: EventStreamRecord,
        sender: Caller,
        scope: Scope,
        vouched: Boolean,
        alreadyAllowed: (CommandType, AggregateRef) -> Boolean,
        denyUnknown: Boolean,
    ): Boolean {
        val type = model.findCommandType(stream.commandType)
        if (type == null) {
            return !(denyUnknown && authorizer !== CommandAuthorizer.ALLOW_ALL)
        }
        val decider = model.decider(type.type)!!
        val assigned = EventStreamRecord.TRANSFORMED_ASSIGNED in stream.headers && decider.takesItsId(model)
        val ref = if (assigned) model.type.ref(stream.ref.tenantId, UNADDRESSED) else stream.ref
        if (alreadyAllowed(type, ref)) return true
        val action = CommandAction(type, ref, scope, decider.creation, vouched)
        return authorizer.refusalOf(sender, action) == null
    }

    private suspend fun canDisclose(
        asked: TransformerRequest,
        model: AggregateModel<*>,
        stream: EventStreamRecord,
        isConflict: Boolean,
    ): Boolean {
        val allowed = allowsCommitted(
            model = model,
            stream = stream,
            sender = asked.sender,
            scope = asked.origin.scope,
            vouched = asked.request.vouched,
            alreadyAllowed = { type, ref -> type == asked.input && ref == asked.facts.ref },
            denyUnknown = isConflict,
        )
        if (!allowed) asked.facts.withheld = true
        return allowed
    }

    /**
     * [asked] answered by [stream], the commit of its request on an aggregate of [model]; null when its caller may not
     * be told of it. The request is then withheld ([Facts.withheld]) from [target], where it goes on (null after a
     * rejection), unless [stream] is on [target] and it is the kernel that would not tell: it refuses the request there
     * itself.
     *
     * The authorizer is asked what it was asked of the attempt that committed ([canDisclose]): about the aggregate that
     * committed, or about [UNADDRESSED] when [stream] records that admission gave a creation its id
     * ([EventStreamRecord.TRANSFORMED_ASSIGNED]), whatever its transformer makes of it now: a rule on who names the ids
     * of new aggregates refuses no retry. An id the transformer named is asked about as named, though it names none by
     * now. The authorizer is not asked again what it allowed when the request came, whose ref [Facts.ref] still is here.
     *
     * A command [model] decides no more cannot be authorized: whom the kernel would tell of it is told that the outcome
     * is unknown, and nobody else learns of it.
     */
    private suspend fun answer(
        asked: TransformerRequest,
        model: AggregateModel<*>,
        stream: EventStreamRecord,
        target: AggregateRef?,
        sameness: Sameness,
    ): Admission.Admitted? {
        val request = asked.request
        val scope = asked.origin.scope
        val type = model.findCommandType(stream.commandType)
        val coordinator = coordinators.getValue(stream.ref.type.context)
        val command = commandOf(
            request,
            asked.facts,
            // The input's body: nothing reads it, and what the transformer makes of it now may be nothing.
            Resolved(model, asked.input, asked.body, asked.transformedHeaders(asked.headers)),
            scope,
            AdmissionIdentity.operatorOf(request, asked.origin),
            AdmissionIdentity.callerOf(request, asked.sender, stream.ref, scope),
            coordinator.options,
        ).copyWith(ref = stream.ref)
        val outcome = coordinator.executor.answerOf(model, command, stream) ?: run {
            asked.facts.withheld = stream.ref != target
            return null
        }
        if (sameness == Sameness.UNDECIDED) {
            val recorded = stream.headers[CommandTransformer.TRANSFORMED_FROM]
            val reason = "${asked.facts.type} cannot decide whether ${asked.input.name} is a retry of $recorded."
            throw RetryCheckUnknownException(UndecidedRetryException(reason))
        }
        if (type == null) {
            val gone = "${stream.commandType}, which committed the request, is no command of ${model.type} any more."
            throw RetryCheckUnknownException(IllegalStateException(gone))
        }
        val answer = KnownAnswer(outcome, functionOf(model.type, type))
        return Admission.Admitted(model, command, asked.transformedFrom, request.call, known = answer)
    }
}

/**
 * A request as step 5 takes it: what admission decided of it before its transformer runs. [body] is the [input]
 * command's, [headers] the request facts its command records, [sender] and [origin] the caller admission admitted: the
 * request's, or the one a service's call is made for ([CallContext.callerOf]).
 */
internal class TransformerRequest(
    val request: ServerCommandRequest,
    val facts: Facts,
    val input: CommandType,
    val body: Any,
    val headers: Map<String, String>,
    val sender: Caller,
    val origin: CallerAdmission,
) {
    /** What the results of the command it becomes say of it. */
    val transformedFrom get() = TransformedFrom(input.name, request.aggregateId)

    /**
     * [headers], a transformer's, as the command it made records them: with the input's, [CommandTransformer]'s
     * [CommandTransformer.TRANSFORMED_FROM], and the request facts again, which no transformer sets (#7762). [assigned]:
     * the command creates an aggregate it does not name, whose id admission gives it.
     */
    fun transformedHeaders(headers: Map<String, String>, assigned: Boolean = false): Map<String, String> {
        val provenance = buildMap {
            put(CommandTransformer.TRANSFORMED_FROM, input.name)
            request.aggregateId?.let { put(CommandTransformer.TRANSFORMED_FROM_ID, it) }
            if (assigned) put(EventStreamRecord.TRANSFORMED_ASSIGNED, "true")
        }
        return AdmissionIdentity.headersOf(request, origin, headers + provenance)
    }

    /**
     * Whether [stream] was made of this input: [Sameness.SAME] by name or alias and matching aggregate id,
     * [Sameness.UNDECIDED] when input ids match and the recorded input name is unknown to [known] (#11246), else
     * [Sameness.OTHER].
     */
    fun madeOf(stream: EventStreamRecord, known: (String) -> CommandType?): Sameness {
        val recorded = stream.headers[CommandTransformer.TRANSFORMED_FROM] ?: return Sameness.OTHER
        if (stream.headers[CommandTransformer.TRANSFORMED_FROM_ID] != request.aggregateId) {
            return Sameness.OTHER
        }
        return sameCommand(input.name, recorded, known)
    }

    /**
     * This request admitted as one of [model]'s type is ([CallerAdmission.admit]): the backstop of the platform tenant
     * with it (#7745). The caller and the target are those admission admitted for the request, so it refuses nothing
     * else again, for a tenant policy whose `targetOf` answers the same when asked twice, as the framework's does.
     */
    fun admittedTo(model: AggregateModel<*>, policies: WritePolicies, tenants: TenantPolicy): CallerAnswer =
        CallerAdmission.admit(
            model.type,
            model.ownership,
            policies.of(model.type),
            sender,
            origin.target,
            null,
            tenants,
            called = request.derived,
            acting = request.call?.actingTenant,
        )
}
