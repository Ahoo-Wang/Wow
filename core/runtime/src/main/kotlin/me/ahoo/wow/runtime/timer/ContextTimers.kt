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

package me.ahoo.wow.runtime.timer

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.kernel.CommandTypes
import me.ahoo.wow.manifest.FrameworkErrors
import me.ahoo.wow.runtime.admission.AdmittedCommand
import me.ahoo.wow.runtime.admission.ServiceCommandAdmission
import me.ahoo.wow.runtime.admission.UnprovenRefusalException
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.command.CommandSender
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.CommandOutcomeStatus
import me.ahoo.wow.runtime.node.TriggeredCommand
import me.ahoo.wow.runtime.wait.Settlement
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.busyOf
import me.ahoo.wow.spi.json.BodyAggregateIds
import me.ahoo.wow.spi.observation.ObservedOutcome
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.observe
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerOutcomes

/**
 * Names the commands a context schedules: a command of one of the context's [models] by the model,
 * one of another context by the [contracts] (the class's schema in the Manifests of the service and its peers),
 * checked to be a command of the target's aggregate type.
 */
internal class ContextCommandTypes(
    models: Collection<AggregateModel<*>>,
    private val contracts: ContractDirectory,
    private val nodeModels: Collection<AggregateModel<*>> = models,
) : CommandTypes {
    private val models: Map<AggregateType, AggregateModel<*>> = models.associateBy { it.type }

    override fun nameOf(target: AggregateType, command: Class<*>): String? {
        models[target]?.let { model -> return model.commandTypes.firstOrNull { it.type == command }?.name }
        return contracts.commands.commandTypeOf(target.toString(), command)
    }

    override fun derivedNameOf(target: AggregateType, command: Class<*>): String? {
        models[target]?.let { model ->
            return model.commandTypes.firstOrNull { it.type == command }?.let { it.aliases.firstOrNull() ?: it.name }
        }
        return contracts.commands.derivedNameOf(target.toString(), command)
    }

    /**
     * The aggregate types that decide [command]: the context's models that decide it, and every
     * aggregate of the service's Manifest and the peer contracts that lists its schema.
     */
    override fun aggregatesOf(command: Class<*>): List<AggregateType> {
        val local = models.values.filter { model -> model.commandTypes.any { it.type == command } }.map { it.type }
        return (local + contracts.aggregatesOfClass(command.name)).distinct()
    }

    /**
     * The id of [target]'s aggregate [command] names in its body: as the context's model reads it, or, for another
     * context's, from the property a contract names, stored or computed ([BodyAggregateIds.ofCommand]).
     */
    override fun aggregateIdOf(target: AggregateType, command: Any): String? {
        models[target]?.let { model -> return model.aggregateIdOf(command) }
        val type = nameOf(target, command.javaClass) ?: return null
        val property = contracts.idPropertyOf(type) ?: return null
        return BodyAggregateIds.ofCommand(command, property)
    }

    /** The class one of the context's models decides for [name]; another context's commands are not known by class. */
    override fun classOf(target: AggregateType, name: String): Class<*>? = models[target]?.findCommandType(name)?.type

    /** Any decided or mounted command type (including `@Alias`) known by [name] across the models this node serves. */
    override fun knownCommandType(name: String): CommandType? =
        nodeModels.firstNotNullOfOrNull { it.knownCommandType(name) }
}

/**
 * Sends a due timer's command for one bounded context, as the context's saga sends its derived
 * commands: to an aggregate of the context's [models] through its [coordinator], which routes it to the owner of the
 * target's partition (this node when the target owns the timer, as most do, unless the partition is changing hands; a command
 * another node executed and that changed nothing is reported committed); to one of another context through the sender, to that context's command topic.
 *
 * The command's id and request id are the firing's ([Timer.requestId]), so a slot sent twice is decided once, and it names
 * the commit that set the schedule ([me.ahoo.wow.api.decide.Command.sourceAppendId]), so a target that holds the request
 * of another history fails it ([me.ahoo.wow.kernel.SourceCommitConflictException]) instead of answering it as a repeat;
 * its headers carry the slot ([me.ahoo.wow.api.schedule.ScheduleContext]), which its target reads and
 * whose due time the target's kernel waits for. Its scope is the scheduling commit's, its causation
 * that commit, its operator the scheduling command's, and of the scheduling command's other headers
 * only the request facts that propagate ([RequestFacts.PROPAGATED]), such as the calling application:
 * not where its request came from. It is not waited for: a scheduled command is in no caller's wait chain.
 *
 * A command to an aggregate of its own context is admitted as the context's other commands that no caller sent
 * ([ServiceCommandAdmission], [admission]) before it is forwarded, for the tenant of the aggregate that scheduled it:
 * it goes to its target's type's fixed tenant unless it names another, which refuses it
 * ([me.ahoo.wow.api.result.FrameworkCodes.COMMAND_MALFORMED]); the node's command validators check it, as the gateway
 * checks an admitted one ([me.ahoo.wow.api.result.FrameworkCodes.COMMAND_INVALID]), and a slot fired again whose
 * command committed, or may commit still, is proven in the aggregate's lane (#10852, #11185); one to an aggregate
 * whose id is its owner's that names none takes its owner's, and is refused without one; one that names no aggregate
 * and does not create one is refused as the gateway refuses its request; and a creation that names no aggregate
 * takes the id its request created, or a new one: its request id is the firing's, so every send of one slot creates
 * one aggregate. A proven refusal at `COMMITTED` is the timer's rejected command, logged with its error, and is never
 * decided; an unproven refusal fails the firing as unknown so the runner retries and parks. One to another context is
 * checked there, at its intake.
 *
 * Each firing is observed by [observer], its outcome the [TimerOutcomes] it answers: the command goes
 * on in the firing's trace.
 */
internal class ContextTimerFirer(
    models: Collection<AggregateModel<*>>,
    private val coordinator: WaitCoordinator,
    /** The context's admission of the commands no caller sent: its tenants, validators and creation ids. */
    private val admission: ServiceCommandAdmission,
    private val sender: CommandSender? = null,
    private val observer: Observer = Observer.NONE,
    private val extraHeaders: Map<String, String> = emptyMap(),
) : DetailedTimerFirer {
    private val models: Map<AggregateType, AggregateModel<*>> = models.associateBy { it.type }
    private val contexts: Set<String> = models.mapTo(HashSet()) { it.type.context }

    override suspend fun fire(timer: Timer): String {
        val firing = observer.firing(timer)
        return firing.observe { fired(timer).also { firing.outcome(it) } }.value
    }

    override suspend fun fireDetailed(timer: Timer, effectiveNow: Long?, realNow: Long): TimerFireResult {
        val firing = observer.firing(timer)
        return firing.observe {
            val result = firedDetailed(timer, effectiveNow, realNow)
            result.outcome?.let(firing::outcome)
            result
        }
    }

    private suspend fun fired(timer: Timer): ObservedOutcome {
        val result = firedDetailed(timer, effectiveNow = null, realNow = null)
        result.failed?.let { throw it }
        return checkNotNull(result.outcome)
    }

    private suspend fun firedDetailed(timer: Timer, effectiveNow: Long?, realNow: Long?): TimerFireResult {
        val wire = wireOf(timer, effectiveNow, realNow)
        val model = models[timer.target.type] ?: return sendDetailed(wire)
        // The context's own stored data, read as its stored events are; another context's command meets its intake.
        val received = checkNotNull(ClusterCodec.storedCommand(model, wire)) {
            "${model.type} has no command type ${timer.commandType}, which the timer ${timer.id} sends."
        }
        // The tenant its target names counts unless it is the scheduling aggregate's.
        val acting = timer.owner.tenantId
        val (command, settlement) = when (
            val admitted = admission.admit(model, received, acting, coordinator, isServerOwn = true)
        ) {
            is AdmittedCommand.Run -> admitted.command to coordinator.forward(model, admitted.command, null)
            is AdmittedCommand.Answered ->
                admitted.command to coordinator.answered(model, admitted.command, null, admitted.known)

            is AdmittedCommand.Refused -> throw UnprovenRefusalException(admitted.error.code)
        }
        return settledResult(timer, command, settlement)
    }

    private fun wireOf(timer: Timer, effectiveNow: Long?, realNow: Long?): CommandWire {
        val scheduleContext = when {
            effectiveNow != null -> timer.context.copyWith(due = effectiveNow)
            realNow != null && realNow < timer.slotDueAt -> timer.context.copyWith(due = realNow)
            else -> timer.context
        }
        return CommandWire(
            type = timer.commandType,
            id = timer.requestId,
            requestId = timer.requestId,
            ref = timer.target,
            body = ClusterCodec.mapper.readTree(timer.body),
            headers = RequestFacts.propagatedOf(timer.headers) + scheduleContext.headers() + extraHeaders,
            scope = timer.scope,
            causation = timer.causation,
            operator = timer.operator,
            // Sent for the aggregate that scheduled it: another context's intake decides its tenant from it.
            actingTenant = timer.owner.tenantId,
            decidedAt = effectiveNow,
            sourceAppendId = timer.sourceAppendId,
        )
    }

    private fun settledResult(timer: Timer, command: me.ahoo.wow.api.decide.Command<*>, settlement: Settlement): TimerFireResult {
        settlement.rejection?.let { rejection ->
            logger.info {
                "The timer ${timer.id} sent ${timer.commandType} to ${timer.target}, which rejected it: " +
                    "${rejection.code}."
            }
            return TimerFireResult(
                outcome = ObservedOutcome.REJECTED,
                command = TriggeredCommand(
                    command.id,
                    timer.commandType,
                    settlement.committed.ref,
                    CommandOutcomeStatus.REJECTED,
                    version = settlement.committed.version,
                    error = settlement.committed.error
                        ?: ErrorInfo(rejection.code, rejection.message, extensions = rejection.extensions),
                ),
            )
        }
        // A busy node or an undeclared non-sharded job (#10420): retried without counting an attempt.
        retryableFailure(command, timer, settlement)?.let { return it }
        if (settlement.failed) {
            val problem = failureOf(timer, settlement)
            return failedResult(
                command,
                timer,
                settlement,
                // What a newer owner's status says is not known, whatever error came with it (#10379).
                settlement.committed.error.takeIf { settlement.committed.status == CommandResult.Status.FAILED }
                    ?: ErrorInfo(problem.code, problem.message ?: "Command failed"),
                problem,
            )
        }
        val (observed, status) = when {
            settlement.committed.duplicate -> ObservedOutcome.DUPLICATE to CommandOutcomeStatus.DUPLICATE
            settlement.outcome is CommandOutcome.Unchanged -> ObservedOutcome.UNCHANGED to CommandOutcomeStatus.UNCHANGED
            else -> ObservedOutcome.COMMITTED to CommandOutcomeStatus.COMMITTED
        }
        return TimerFireResult(
            outcome = observed,
            command = TriggeredCommand(
                command.id,
                timer.commandType,
                settlement.committed.ref,
                status,
                version = settlement.committed.version,
            ),
        )
    }

    private fun retryableFailure(
        command: me.ahoo.wow.api.decide.Command<*>,
        timer: Timer,
        settlement: Settlement,
    ): TimerFireResult? {
        val retryable = settlement.busyOf(command) ?: settlement.unknownJobOf(command) ?: return null
        return failedResult(command, timer, settlement, checkNotNull(settlement.committed.error), retryable)
    }

    private fun failedResult(
        command: me.ahoo.wow.api.decide.Command<*>,
        timer: Timer,
        settlement: Settlement,
        error: ErrorInfo,
        failure: Exception,
    ): TimerFireResult = TimerFireResult(
        command = TriggeredCommand(
            command.id,
            timer.commandType,
            settlement.committed.ref,
            CommandOutcomeStatus.FAILED,
            error = error,
        ),
        failed = failure,
    )

    private fun failureOf(timer: Timer, settlement: Settlement): WowProblemException {
        if (settlement.unprovenRejection) {
            return FrameworkErrors.problemOf(
                FrameworkCodes.COMMAND_UNKNOWN,
                "The command of the timer ${timer.id} on ${timer.target} was refused before its aggregate's lane " +
                    "(${settlement.committed.error?.code}): whether it committed is unknown.",
                settlement.committed,
            )
        }
        if (settlement.committed.status == CommandResult.Status.UNKNOWN) {
            return FrameworkErrors.problemOf(
                FrameworkCodes.COMMAND_UNKNOWN,
                "The command of the timer ${timer.id} on ${timer.target} ended with a status this node does not " +
                    "know: whether it committed is unknown.",
                settlement.committed,
            )
        }
        // The result's error is written for a caller: the reason the timer parks with keeps its code (#6588).
        val error = settlement.committed.error
        return WowProblemException(
            error?.code ?: FrameworkCodes.COMMAND_FAILED,
            FAILED_STATUS,
            RetryAdvice.SAME_REQUEST,
            null,
            "The command of the timer ${timer.id} on ${timer.target} failed: ${error?.code} ${error?.message}",
        )
    }

    private suspend fun sendDetailed(wire: CommandWire): TimerFireResult {
        val outcome = send(wire)
        return TimerFireResult(
            outcome = outcome,
            command = TriggeredCommand(wire.id, wire.type, wire.ref, CommandOutcomeStatus.SENT),
        )
    }

    private suspend fun send(wire: CommandWire): ObservedOutcome {
        val context = wire.ref.type.context
        check(context !in contexts) {
            "Context $context has no aggregate ${wire.ref.type}, which the timer ${wire.id} sends to."
        }
        val sender = checkNotNull(sender) {
            "The timer ${wire.id} sends to ${wire.ref}, of the context $context: a command across contexts goes through " +
                "the command topic, and this node has no command transport."
        }
        sender.send(wire)
        return ObservedOutcome.SENT
    }

    private companion object {
        val logger = KotlinLogging.logger {}

        /** The status of the problem a failed command of a timer is: a failure of the service, not the sender's. */
        const val FAILED_STATUS = 500
    }
}
