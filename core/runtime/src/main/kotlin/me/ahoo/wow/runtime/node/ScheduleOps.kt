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

package me.ahoo.wow.runtime.node

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.JobTicked
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.contextOf
import me.ahoo.wow.kernel.schedule.JobState
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.kernel.schedule.jobStateOf
import me.ahoo.wow.runtime.binding.DerivedCommands
import me.ahoo.wow.runtime.binding.SagaReceipts
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.call.SagaCalls
import me.ahoo.wow.runtime.schedule.JobOptions
import me.ahoo.wow.runtime.subscription.RuntimeFailures
import me.ahoo.wow.runtime.timer.TimerRunner
import me.ahoo.wow.spi.timer.TimerStatus
import java.time.Clock
import java.time.Instant

/**
 * Operational entry point for running an `@OnSchedule` job once on demand ([runJob]) or firing an aggregate's pending
 * timer immediately ([fireTimer]), with optional single-call clock override (`now`), tenant/aggregate scoping, and
 * synchronous execution reporting.
 *
 * Manual runs coordinate with regular schedule ticks and [me.ahoo.wow.runtime.timer.TimerLoop] through both the node's
 * per-job-instance execution gate and atomic [me.ahoo.wow.spi.timer.TimerStore.settle] claims, so a manual trigger and
 * a regular run never process the same work concurrently or twice.
 */
@InternalWowApi
class ScheduleOps internal constructor(
    private val contexts: () -> Map<String, ContextNode>,
    private val handlers: (String) -> List<ProcessorBinding<*>>,
    private val jobOptions: Map<String, JobOptions>,
    private val clock: Clock,
    private val classification: FailureClassification = RuntimeFailures.DEFAULT,
) {
    /**
     * Runs the `@OnSchedule` job named by [request] once through its own handler, optionally scoped to
     * [RunJobRequest.tenantId], [RunJobRequest.aggregateIds], and [RunJobRequest.partition], with an optional
     * single-call decision time [RunJobRequest.now].
     *
     * @throws UnknownScheduleTargetException when the context or job is not hosted by this node.
     * @throws IllegalArgumentException when [RunJobRequest.partition] is invalid for the job's scope.
     */
    suspend fun runJob(request: RunJobRequest): JobTriggerResult {
        val context = contexts()[request.context]
            ?: throw UnknownScheduleTargetException("Context '${request.context}' is not hosted by this node.")
        val binding = handlers(context.context).firstOrNull { it.job?.name == request.job }
            ?: throw UnknownScheduleTargetException("Context '${context.context}' has no @OnSchedule job '${request.job}'.")
        val job = checkNotNull(binding.job)
        val partitions = context.backends.log.partitions
        validatePartition(job, request.partition, partitions)
        val effectiveTenant = request.tenantId ?: Caller.DEFAULT_TENANT
        val tenantFilter = if (job.scope == JobScope.TENANT) effectiveTenant else request.tenantId
        val realNow = clock.millis()
        val effectiveNow = request.now?.toEpochMilli() ?: realNow
        val effectiveInstant = Instant.ofEpochMilli(effectiveNow)
        val targets = jobInstancesOf(context.context, job, effectiveTenant, request.partition, partitions)
        val outcomes = targets.map { (instanceRef, shardPartition) ->
            runInstance(
                context = context,
                binding = binding,
                job = job,
                instanceRef = instanceRef,
                partition = shardPartition,
                effectiveTenant = effectiveTenant,
                tenantFilter = tenantFilter,
                aggregateIds = request.aggregateIds,
                requestedNow = request.now,
                realNow = realNow,
                effectiveNow = effectiveNow,
            )
        }
        return summarizeJobResult(context.context, job.name, effectiveTenant, effectiveInstant, outcomes)
    }

    private fun summarizeJobResult(
        context: String,
        job: String,
        effectiveTenant: String,
        effectiveInstant: Instant,
        outcomes: List<InstanceOutcome>,
    ): JobTriggerResult {
        val commands = outcomes.flatMap { it.commands }
        val filteredOut = outcomes.sumOf { it.filteredOut }
        fun result(
            status: TriggerStatus,
            resultCommands: List<TriggeredCommand> = emptyList(),
            resultFiltered: Int = 0,
            reason: String? = null,
        ) = JobTriggerResult(
            status = status,
            context = context,
            job = job,
            tenantId = effectiveTenant,
            now = effectiveInstant,
            commands = resultCommands,
            filteredOut = resultFiltered,
            reason = reason,
        )

        if (outcomes.all { it.status == TriggerStatus.DISABLED }) {
            return result(TriggerStatus.DISABLED, reason = "Job '$job' is disabled for tenant '$effectiveTenant'.")
        }
        val failedCommand = commands.firstOrNull { it.status == CommandOutcomeStatus.FAILED }
        val failureReason = outcomes.firstOrNull { it.status == TriggerStatus.FAILED }?.reason
        if (failureReason != null || failedCommand != null) {
            return result(
                TriggerStatus.FAILED,
                commands,
                filteredOut,
                failureReason ?: failedCommand?.error?.message ?: "One or more derived commands failed.",
            )
        }
        val inProgressReason = outcomes.firstOrNull { it.status == TriggerStatus.IN_PROGRESS }?.reason
        val executedAny = outcomes.any { it.status == TriggerStatus.EXECUTED || it.status == TriggerStatus.NO_WORK }
        if (inProgressReason != null && !executedAny) {
            return result(TriggerStatus.IN_PROGRESS, commands, filteredOut, inProgressReason)
        }
        if (commands.isEmpty()) {
            val reason = if (filteredOut > 0) {
                "Job '$job' derived $filteredOut command(s), none matching the requested filter."
            } else {
                "Job '$job' derived no commands."
            }
            return result(TriggerStatus.NO_WORK, resultFiltered = filteredOut, reason = reason)
        }
        return result(TriggerStatus.EXECUTED, commands, filteredOut)
    }

    /**
     * Immediately claims, fires, and settles the pending timer named by [request], returning its synchronous outcome
     * or why no pending timer was fired.
     *
     * @throws UnknownScheduleTargetException when the context, aggregate type, or timer store is not hosted here.
     */
    suspend fun fireTimer(request: FireTimerRequest): TimerTriggerResult {
        val owner = request.owner
        val context = contexts()[owner.type.context]
            ?: throw UnknownScheduleTargetException("Context '${owner.type.context}' is not hosted by this node.")
        val runner = resolveTimerRunner(context, owner)
        return runner.fireNow(owner, request.key, request.now)
    }

    private fun resolveTimerRunner(context: ContextNode, owner: AggregateRef): TimerRunner {
        if (context.models.none { it.type == owner.type }) {
            throw UnknownScheduleTargetException("Context '${context.context}' has no aggregate type '${owner.type}'.")
        }
        val group = context.logGroups.firstOrNull { owner.type in it.types }
        return group?.timers?.runner
            ?: throw UnknownScheduleTargetException("Context '${context.context}' has no timer store for '${owner.type}'.")
    }

    /** Whether [context] hosts the job [job], used by the HTTP layer for authorization scoping. */
    fun jobScopeOf(context: String, job: String): JobScope? =
        handlers(context).firstOrNull { it.job?.name == job }?.job?.scope

    @Suppress("LongParameterList", "TooGenericExceptionCaught")
    private suspend fun runInstance(
        context: ContextNode,
        binding: ProcessorBinding<*>,
        job: ScheduleJob,
        instanceRef: AggregateRef,
        partition: Int?,
        effectiveTenant: String,
        tenantFilter: String?,
        aggregateIds: Set<String>?,
        requestedNow: Instant?,
        realNow: Long,
        effectiveNow: Long,
    ): InstanceOutcome {
        val state = latestJobState(context, instanceRef)
        if (!isEnabled(job, state)) {
            return InstanceOutcome(TriggerStatus.DISABLED, reason = "Job '${job.name}' is disabled.")
        }
        return context.jobGate.tryWithLock(instanceRef) {
            val runner = timerRunnerFor(context, instanceRef)
            val claim = when (val claimed = runner?.claimForManualJob(instanceRef, ScheduleJobs.TICK_KEY, realNow)) {
                TimerRunner.ManualTimerClaim.InProgress -> return@tryWithLock InstanceOutcome(
                    TriggerStatus.IN_PROGRESS,
                    reason = "Job '${job.name}' instance '${instanceRef.id}' is already running.",
                )

                is TimerRunner.ManualTimerClaim.Held -> claimed
                TimerRunner.ManualTimerClaim.None, null -> null
            }
            var advanceTimer = false
            try {
                val slot = claim?.loaded?.slot ?: state?.slot?.plus(1)?.coerceAtLeast(1L) ?: 1L
                val result = executeSyntheticTick(
                    context = context,
                    binding = binding,
                    job = job,
                    state = state,
                    instanceRef = instanceRef,
                    partition = partition,
                    slot = slot,
                    effectiveTenant = effectiveTenant,
                    tenantFilter = tenantFilter,
                    aggregateIds = aggregateIds,
                    requestedNow = requestedNow,
                    effectiveNow = effectiveNow,
                )
                advanceTimer = result.status != TriggerStatus.FAILED &&
                    shouldAdvanceTimer(claim, requestedNow, aggregateIds, tenantFilter, job, realNow)
                result
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                logger.warn(failure) { "Manual run of job '${job.name}' on $instanceRef failed." }
                InstanceOutcome(TriggerStatus.FAILED, reason = classification.reasonOf(failure))
            } finally {
                if (claim != null && runner != null) {
                    runner.releaseManualJob(claim, advanceTimer, clock.millis())
                }
            }
        } ?: InstanceOutcome(
            TriggerStatus.IN_PROGRESS,
            reason = "Job '${job.name}' instance '${instanceRef.id}' is already running.",
        )
    }

    @Suppress("LongParameterList")
    private suspend fun executeSyntheticTick(
        context: ContextNode,
        binding: ProcessorBinding<*>,
        job: ScheduleJob,
        state: JobState?,
        instanceRef: AggregateRef,
        partition: Int?,
        slot: Long,
        effectiveTenant: String,
        tenantFilter: String?,
        aggregateIds: Set<String>?,
        requestedNow: Instant?,
        effectiveNow: Long,
    ): InstanceOutcome {
        val stateEvent = syntheticTickEvent(
            context,
            job,
            state,
            instanceRef,
            partition,
            slot,
            effectiveTenant,
            effectiveNow,
        )
        val calls = SagaCalls(context.caller, context.served, context.commandTypes, null, effectiveTenant)
        val execution = contextOf(
            kind = binding.kind,
            context = context.context,
            subscription = binding.name,
            event = stateEvent,
            ids = context.ids,
            commandTypes = context.commandTypes,
            calls = calls,
            queries = context.queries,
            sends = binding.sends,
            codec = context.codec,
        )
        val derived = DerivedCommands(
            context.models,
            context.coordinator,
            context.sender,
            context.admission,
            decidedAt = requestedNow?.toEpochMilli(),
        )
        val receipts = receiptsOf(context, binding, derived)
        val rawCommands = try {
            SubscriptionBindings.call(binding, stateEvent, execution)
        } catch (rejected: CommandRejectedException) {
            calls.receiptOf(rejected, execution.executionId)?.let { receipts.rejected(it.first, it.second) }
            return InstanceOutcome(
                status = TriggerStatus.FAILED,
                reason = rejected.result.error?.message ?: rejected.message ?: "Synchronous call was rejected.",
            )
        }
        val (kept, filtered) = filterCommands(rawCommands, context, effectiveTenant, tenantFilter, aggregateIds)
        if (kept.isEmpty()) {
            return InstanceOutcome(TriggerStatus.NO_WORK, filteredOut = filtered)
        }
        return dispatchDerivedCommands(
            context,
            binding,
            execution.executionId,
            effectiveTenant,
            derived,
            receipts,
            kept,
            filtered,
        )
    }

    private fun receiptsOf(
        context: ContextNode,
        binding: ProcessorBinding<*>,
        derived: DerivedCommands,
    ): SagaReceipts = SagaReceipts(
        listOf(binding),
        derived,
        context.ids,
        context.context,
        context.coordinator::signal,
        commandTypes = context.commandTypes,
        queries = context.queries,
        clock = context.coordinator.clock,
        caller = context.caller,
        served = context.served,
        codec = context.codec,
        reads = false,
    )

    @Suppress("LongParameterList")
    private fun syntheticTickEvent(
        context: ContextNode,
        job: ScheduleJob,
        state: JobState?,
        instanceRef: AggregateRef,
        partition: Int?,
        slot: Long,
        effectiveTenant: String,
        effectiveNow: Long,
    ): StateEvent<JobState> {
        val executionRef = ScheduleJobs.typeOf(context.context)
            .ref(effectiveTenant, "${instanceRef.id}@manual-${context.ids.global.next()}")
        val operator = Operator.system(ScheduleJobs.COMPONENT, effectiveTenant)
        val syntheticState = jobStateOf(
            job = job.name,
            rule = state?.rule ?: job.rule,
            enabled = true,
            partition = partition,
            slot = slot,
            due = effectiveNow,
        )
        return StateEvent(
            ref = executionRef,
            version = 1,
            commandId = "manual-${context.ids.global.next()}",
            requestId = "manual-${context.ids.global.next()}",
            commandType = ScheduleJobs.TICK_JOB,
            commitTime = effectiveNow,
            events = listOf(JobTicked("$instanceRef#${ScheduleJobs.TICK_KEY}@manual", slot, effectiveNow, 0)),
            state = syntheticState,
            scope = Scope.NONE,
            operator = operator,
        )
    }

    @Suppress("LongParameterList")
    private suspend fun dispatchDerivedCommands(
        context: ContextNode,
        binding: ProcessorBinding<*>,
        executionId: me.ahoo.wow.api.subscribe.ExecutionId,
        effectiveTenant: String,
        derived: DerivedCommands,
        receipts: SagaReceipts,
        kept: List<Command<*>>,
        filtered: Int,
    ): InstanceOutcome {
        val executed = derived.executeDetailed(
            kept,
            effectiveTenant,
            SubscriptionBindings.replyTo(binding, context.context, executionId),
        )
        executed.committed.forEach { committed ->
            receipts.committed(
                committed.toReceipt(executionId),
                committed.command.body.javaClass,
                wait = null,
            )
        }
        executed.rejected.forEach { rejected ->
            receipts.rejected(
                rejected.toReceipt(executionId),
                rejected.command.body.javaClass,
            )
        }
        val firstFailure = executed.commands.firstOrNull { it.status == CommandOutcomeStatus.FAILED }
        return InstanceOutcome(
            status = if (firstFailure != null) TriggerStatus.FAILED else TriggerStatus.EXECUTED,
            commands = executed.commands,
            filteredOut = filtered,
            reason = firstFailure?.error?.message,
        )
    }

    private fun shouldAdvanceTimer(
        claim: TimerRunner.ManualTimerClaim.Held?,
        requestedNow: Instant?,
        aggregateIds: Set<String>?,
        tenantFilter: String?,
        job: ScheduleJob,
        realNow: Long,
    ): Boolean {
        if (claim == null || requestedNow != null || aggregateIds != null) {
            return false
        }
        if (job.scope != JobScope.TENANT && tenantFilter != null) {
            return false
        }
        return claim.loaded.slotDueAt <= realNow
    }

    private fun filterCommands(
        commands: List<Command<*>>,
        context: ContextNode,
        effectiveTenant: String,
        tenantFilter: String?,
        aggregateIds: Set<String>?,
    ): Pair<List<Command<*>>, Int> {
        if (tenantFilter == null && aggregateIds == null) {
            return commands to 0
        }
        val kept = ArrayList<Command<*>>(commands.size)
        var filtered = 0
        commands.forEach { command ->
            val target = context.admission.targetOf(command, effectiveTenant) ?: command.ref
            val tenantOk = tenantFilter == null || target.tenantId == tenantFilter
            val idOk = aggregateIds == null || (target.isAssigned && target.id in aggregateIds)
            if (tenantOk && idOk) {
                kept += command
            } else {
                filtered++
            }
        }
        return kept to filtered
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun latestJobState(context: ContextNode, ref: AggregateRef): JobState? {
        val model = context.models.firstOrNull { it.type == ref.type } as? AggregateModel<JobState> ?: return null
        val snapshot = context.backends.snapshotLoads?.let { store ->
            runCatching { context.kernel.tolerant(store).load(ref) }.getOrNull()
        }
        return context.kernel.stateAt(model, ref, MAX_INSTANT, snapshot)?.state as? JobState
    }

    private fun isEnabled(job: ScheduleJob, state: JobState?): Boolean = when {
        job.scope == JobScope.TENANT -> state?.enabled == true
        state != null -> state.enabled
        else -> jobOptions[job.name]?.enabled != false
    }

    private fun timerRunnerFor(context: ContextNode, ref: AggregateRef): TimerRunner? =
        context.logGroups.firstOrNull { ref.type in it.types }?.timers?.runner

    private fun validatePartition(job: ScheduleJob, partition: Int?, partitions: Int) {
        if (partition == null) {
            return
        }
        require(job.scope == JobScope.SHARDED) {
            "Job '${job.name}' is ${job.scope}, not SHARDED: it takes no partition."
        }
        require(partition in 0 until partitions) {
            "Partition $partition is out of range for job '${job.name}' (0 until $partitions)."
        }
    }

    private fun jobInstancesOf(
        context: String,
        job: ScheduleJob,
        tenantId: String,
        partition: Int?,
        partitions: Int,
    ): List<Pair<AggregateRef, Int?>> = when (job.scope) {
        JobScope.SYSTEM -> listOf(ScheduleJobModel.refOf(context, job.name, Caller.DEFAULT_TENANT) to null)
        JobScope.TENANT -> listOf(ScheduleJobModel.refOf(context, job.name, tenantId) to null)
        JobScope.SHARDED -> if (partition != null) {
            listOf(ScheduleJobModel.shardRef(context, job.name, partition, partitions) to partition)
        } else {
            (0 until partitions).map { ScheduleJobModel.shardRef(context, job.name, it, partitions) to it }
        }
    }

    private class InstanceOutcome(
        val status: TriggerStatus,
        val commands: List<TriggeredCommand> = emptyList(),
        val filteredOut: Int = 0,
        val reason: String? = null,
    )

    private companion object {
        val logger = KotlinLogging.logger {}
        val MAX_INSTANT: Instant = Instant.ofEpochMilli(Long.MAX_VALUE)
    }
}

/** Input for [ScheduleOps.runJob]. */
@InternalWowApi
data class RunJobRequest(
    val context: String,
    val job: String,
    val tenantId: String? = null,
    val aggregateIds: Set<String>? = null,
    val partition: Int? = null,
    val now: Instant? = null,
)

/** Input for [ScheduleOps.fireTimer]. */
@InternalWowApi
data class FireTimerRequest(
    val owner: AggregateRef,
    val key: String,
    val now: Instant? = null,
)

/** High-level outcome of a manual job run or timer fire. */
@InternalWowApi
enum class TriggerStatus {
    EXECUTED,
    NO_WORK,
    NOT_FOUND,
    DISABLED,
    IN_PROGRESS,
    PARKED,
    FAILED,
}

/** Per-command execution outcome reported by [ScheduleOps]. */
@InternalWowApi
enum class CommandOutcomeStatus {
    COMMITTED,
    UNCHANGED,
    DUPLICATE,
    REJECTED,
    FAILED,
    SENT,
}

/** Outcome of one command executed as part of a manual job run or timer fire. */
@InternalWowApi
data class TriggeredCommand(
    val commandId: String,
    val commandType: String,
    val ref: AggregateRef,
    val status: CommandOutcomeStatus,
    val version: Int? = null,
    val error: ErrorInfo? = null,
)

/** Synchronous result of [ScheduleOps.runJob]. */
@InternalWowApi
data class JobTriggerResult(
    val status: TriggerStatus,
    val context: String,
    val job: String,
    val tenantId: String,
    val now: Instant,
    val commands: List<TriggeredCommand> = emptyList(),
    val filteredOut: Int = 0,
    val reason: String? = null,
)

/** Synchronous result of [ScheduleOps.fireTimer]. */
@InternalWowApi
data class TimerTriggerResult(
    val status: TriggerStatus,
    val owner: AggregateRef,
    val key: String,
    val now: Instant,
    val timerId: String? = null,
    val timerStatus: TimerStatus? = null,
    val commands: List<TriggeredCommand> = emptyList(),
    val reason: String? = null,
)

/** Thrown by [ScheduleOps] when the named context, aggregate type, timer store, or job does not exist on this node. */
@InternalWowApi
class UnknownScheduleTargetException(message: String) : NoSuchElementException(message)
