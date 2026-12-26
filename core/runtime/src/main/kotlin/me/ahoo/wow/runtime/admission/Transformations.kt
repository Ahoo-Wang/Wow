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

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.RejectedException
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.AggregateIds
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CallerAdmission
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.kernel.DecideFunction
import me.ahoo.wow.kernel.RejectionCodes
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.runtime.admission.CommandGateway.Companion.UNADDRESSED
import me.ahoo.wow.spi.tenant.TenantPolicy
import java.util.concurrent.ConcurrentHashMap

/**
 * Step 5 of admission ([CommandGateway]): the command a [CommandTransformer] makes of the one a request names, admitted
 * ([CallerAdmission.admit]), authorized and addressed again for the aggregate it goes to; or, for a request that
 * committed before, its commit, whatever the transformer makes of it now ([TransformedRetries]).
 *
 * At most one of [transformers] takes a command type, each takes one this node decides or mounts (or one of a context
 * it does not serve), and every mounted command needs one: the gateway is not built otherwise ([transformersOf]).
 */
internal class Transformations(
    registry: ModelRegistry,
    transformers: List<CommandTransformer>,
    private val tenants: TenantPolicy,
    private val authorizer: CommandAuthorizer,
    /** The node's write policies, the gateway's: the one of a result's type, if any ([CallerAdmission.admit]). */
    private val policies: WritePolicies,
    private val retries: TransformedRetries,
) {
    /** The transformers, by the full type name of the command they take. */
    val transformers: Map<String, CommandTransformer> = transformersOf(registry, transformers)

    /** The input types a transformer rejected with events, warned about once each ([transformerRejected]). */
    private val rejectedWithEvents: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The models that decide each command class, with the command's type. */
    private val deciders: Map<Class<*>, List<Pair<AggregateModel<*>, CommandType>>> = registry.models.flatMap { model ->
        model.commandTypes.map { it.type to (model to it) }
    }.groupBy({ it.first }, { it.second })

    /**
     * The command [transformer] makes of [asked], for the aggregate it names; the commit of [asked]'s request, when an
     * earlier attempt of it made one ([TransformedRetries]); or the refusal of the request. The result is admitted as a
     * request of its aggregate's type is ([TransformerRequest.admittedTo]), which gives its tenant and refuses what
     * admission refuses there: a tenant the type does not take, and the platform tenant from a caller of another tenant
     * (#7745). The result's type is known only once the transformer has run, so it has run, with whatever it read,
     * before such a refusal, whose ref and function are the request's.
     */
    suspend fun transform(transformer: CommandTransformer, asked: TransformerRequest): Transformed {
        val request = asked.request
        val facts = asked.facts
        val commandType = asked.input
        val scope = asked.origin.scope
        val input = CommandInput(
            commandType,
            asked.body,
            request.aggregateId,
            asked.headers,
            facts.requestId,
            asked.sender,
            asked.origin.tenantId,
        )
        val result = try {
            transformer.transform(input)
        } catch (rejected: RejectedException) {
            return ofRejected(asked, rejected)
        }
        facts.transformedFrom = asked.transformedFrom
        val (targetModel, targetDecider) = decidedBy(result.type)
            ?: return facts.refuse(
                FrameworkCodes.COMMAND_UNHANDLED,
                "${commandType.name} became ${result.type.name}, which no aggregate served here decides.",
            )
        val targetType = targetModel.type
        val answer = asked.admittedTo(targetModel, policies, tenants)
        if (answer is CallerAdmission.Refused) return facts.refuse(answer.code, answer.message)
        val targetTenant = (answer as CallerAdmission).tenantId
        val owner = if (targetModel.idSource == AggregateIdSource.OWNER) scope.ownerId else null
        // A creation that names no aggregate is authorized and validated as one: the gateway chooses its id last.
        val namedId = result.aggregateId ?: owner
        val ref = targetType.ref(targetTenant, namedId ?: UNADDRESSED)
        retries.ofTarget(asked, targetModel, ref)?.let { return it }
        // Changed only here, with the ref below: what the lookup refuses, or its failure, names the request's own.
        facts.function = functionOf(targetType, result.type)
        if (namedId == null && !targetDecider.takesItsId(targetModel)) {
            facts.ref = ref
            return facts.refuse(
                FrameworkCodes.AGGREGATE_NOT_FOUND,
                "No $targetType is found for ${commandType.name} to send ${result.type.name} to.",
            )
        }
        AggregateIds.oversized(facts.requestId, namedId, targetTenant, scope, result.body)?.let {
            facts.ref = ref
            return facts.refuse(FrameworkCodes.COMMAND_MALFORMED, it)
        }
        if (result.type != commandType || ref != facts.ref) {
            facts.ref = ref
            val action = CommandAction(result.type, ref, scope, targetDecider.creation, request.vouched)
            authorizer.refusalOf(asked.sender, action)?.let { return facts.refuse(it) }
        }
        val headers = asked.transformedHeaders(result.headers, assigned = namedId == null)
        return Resolved(targetModel, result.type, result.body, headers)
    }

    /** How [asked] ends, which its transformer [rejected]: by its commit, if it made one before, else rejected. */
    private suspend fun ofRejected(asked: TransformerRequest, rejected: RejectedException): Transformed =
        retries.ofRejected(asked) ?: TransformerRejected(transformerRejected(asked.facts, asked.input, rejected))

    /** The model that decides commands of [type], with its decide function; null when none does. */
    private fun decidedBy(type: CommandType): Pair<AggregateModel<*>, DecideFunction<*>>? {
        val (model, _) = deciders[type.type].orEmpty().singleOrNull { (_, commandType) -> commandType.name == type.name }
            ?: return null
        // Every command type a model lists ([AggregateModel.commandTypes]) is one it decides: its decide functions'
        // and the system commands the kernel decides for it. AggregateModelTest's "a model lists the command types it
        // decides, the kernel's lifecycle commands after its own" fails the day a model lists one it does not.
        return model to model.decider(type.type)!!
    }

    /**
     * The refusal of a command whose transformer rejected it, answered as the kernel answers a decide function's
     * rejection: the code qualified with the input's aggregate type ([RejectionCodes.qualified]), with its message and
     * extensions. Admission appends nothing, so the events a rejection carries are dropped, warned about once per
     * [input] type.
     */
    private fun transformerRejected(facts: Facts, input: CommandType, rejected: RejectedException): Admission.Refused {
        if (rejected.events.isNotEmpty() && rejectedWithEvents.add(input.name)) {
            logger.warn {
                "The transformer of ${input.name} rejected it with events: admission appends nothing, so they are " +
                    "dropped. Reject it without events."
            }
        }
        val rejection = RejectionCodes.qualified(rejected.rejection, facts.type, input.name)
        return facts.refuse(rejection.code, rejection.message, extensions = rejection.extensions)
    }

    private companion object {
        /**
         * [transformers] by the full type name of the command each takes; fails when two take one type, when one takes
         * a command no model of [registry] decides or mounts under that name and class (unless the name is of a context
         * [registry] does not serve), or when a mounted command has none.
         */
        private fun transformersOf(
            registry: ModelRegistry,
            transformers: List<CommandTransformer>,
        ): Map<String, CommandTransformer> {
            val ambiguous = transformers.groupBy { it.input.name }.filterValues { it.size > 1 }
            require(ambiguous.isEmpty()) {
                "More than one transformer takes ${ambiguous.keys.sorted().joinToString()}: at most one takes a command " +
                    "type: " +
                    ambiguous.values.flatten().joinToString { it.javaClass.name }
            }
            val known = registry.models.flatMap { it.commandTypes + it.mountedCommandTypes }.associateBy { it.name }
            transformers.forEach { transformer ->
                val input = transformer.input
                val type = known[input.name]
                require(type != null || input.name.substringBefore('.') !in registry.contexts) {
                    "${transformer.javaClass.name} takes ${input.name}, which no aggregate served here decides or mounts."
                }
                require(type == null || type.type == input.type) {
                    "${transformer.javaClass.name} takes ${input.name} as ${input.type.name}, but it is a ${type!!.type.name}."
                }
                require(registry.models.none { it.idFromBody(input.type) }) {
                    "${transformer.javaClass.name} takes ${input.name}, whose body names its aggregate (@AggregateId): " +
                        "no transformer finds the aggregate of such a command."
                }
            }
            val byName = transformers.associateBy { it.input.name }
            val unclaimed = registry.models.flatMap { it.mountedCommandTypes }.filterNot { it.name in byName }
            require(unclaimed.isEmpty()) {
                "No transformer takes the mounted commands ${unclaimed.joinToString { it.name }}: a mounted command " +
                    "needs exactly one."
            }
            return byName
        }
    }
}

/** Whether a command of this function, [model]'s, that names no aggregate takes its id from admission: a creation does. */
internal fun DecideFunction<*>.takesItsId(model: AggregateModel<*>): Boolean =
    creation != Creation.NONE && model.idSource != AggregateIdSource.OWNER

/** What [Transformations.transform] ends in: the command a transformer made, the request's commit, or its refusal. */
internal sealed interface Transformed

/** A business [RejectedException] thrown by a [CommandTransformer], eligible for lane proof on locatable own calls. */
internal class TransformerRejected(val refused: Admission.Refused) : Transformed

private val logger = KotlinLogging.logger(CommandGateway::class.java.name)
