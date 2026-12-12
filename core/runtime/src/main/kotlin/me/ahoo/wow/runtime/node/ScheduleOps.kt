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
import me.ahoo.wow.runtime.timer.ManualClaimLostException
import me.ahoo.wow.runtime.timer.ManualTimerClaim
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
 * per-job-instance execution gate and atomic [me.ahoo.wow.spi.timer.TimerStore.settle] claims, renewed for as long as
 * the run lasts ([me.ahoo.wow.runtime.timer.ManualJobClaims.withClaim]), so the regular tick does not send the slot a
 * manual run is in. The claim does not keep a manual run on one node from overlapping the handling of an earlier tick
 * that a subscription of the job is still running on another. A run whose claim is found held by another (its node
 * paused, or clocks apart, for longer than two thirds of the claim) stops where it stands and answers
 * [TriggerStatus.FAILED]: the regular tick may run the slot.
 *
 * A run runs every handler bound to the job once, in the order they were registered, on one tick; a handler that fails
 * does not stop the others. A full run of a slot that is due (no `now`, no filter) advances the slot when it succeeded,
 * so it is the slot's run for a job of one handler only: for a job of several it is refused
 * ([TriggerStatus.FAILED], nothing run), and the slot's own tick, sent by [fireTimer] on the job instance's tick
 * timer, runs each handler through its own subscription. Any other run leaves the slot where it is.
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
     * Runs the `@OnSchedule` job named by [request] once through every handler bound to it, optionally scoped to
     * [RunJobRequest.tenantId], [RunJobRequest.aggregateIds], and [RunJobRequest.partition], with an optional
     * single-call decision time [RunJobRequest.now].
     *
     * @throws UnknownScheduleTargetException when the context or job is not hosted by this node.
     * @throws IllegalArgumentException when [RunJobRequest.partition] is invalid for the job's scope.
     */
    suspend fun runJob(request: RunJobRequest): JobTriggerResult {
        val context = contexts()[request.context]
            ?: throw UnknownScheduleTargetException("Context '${request.context}' is not hosted by this node.")
        val bindings = handlers(context.context).filter { it.job?.name == request.job }
        if (bindings.isEmpty()) {
            throw UnknownScheduleTargetException(
                "Context '${context.context}' has no @OnSchedule job '${request.job}'.",
            )
        }
        val job = checkNotNull(bindings.first().job)
        val partitions = context.backends.log.partitions
        validatePartition(job, request.partition, partitions)
        val effectiveTenant = request.tenantId ?: Caller.DEFAULT_TENANT
        val tenantFilter = if (job.scope == JobScope.TENANT) effectiveTenant else request.tenantId
        val realNow = clock.millis()
        val effectiveNow = request.now?.toEpochMilli() ?: realNow
        val effectiveInstant = Instant.ofEpochMilli(effectiveNow)
        val scope = RunScope(effectiveTenant, tenantFilter, request.aggregateIds, request.now, effectiveNow)
        val targets = jobInstancesOf(context.context, job, effectiveTenant, request.partition, partitions)
        val outcomes = targets.map { (instanceRef, shardPartition) ->
            runInstance(
                context = context,
                bindings = bindings,
                job = job,
                instanceRef = instanceRef,
                partition = shardPartition,
                scope = scope,
                realNow = realNow,
            )
        }
        return jobTriggerResultOf(context.context, job.name, effectiveTenant, effectiveInstant, outcomes)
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
        bindings: List<ProcessorBinding<*>>,
        job: ScheduleJob,
        instanceRef: AggregateRef,
        partition: Int?,
        scope: RunScope,
        realNow: Long,
    ): InstanceOutcome {
        val state = latestJobState(context, instanceRef)
        if (!isEnabled(job, state)) {
            return InstanceOutcome(TriggerStatus.DISABLED, reason = "Job '${job.name}' is disabled.")
        }
        return context.jobGate.tryWithLock(instanceRef) {
            val runner = timerRunnerFor(context, instanceRef)
            val claimed = runner?.manualJobs?.claim(instanceRef, ScheduleJobs.TICK_KEY)
            if (claimed == ManualTimerClaim.InProgress) {
                return@tryWithLock alreadyRunning(job, instanceRef)
            }
            val claim = claimed as? ManualTimerClaim.Held
            val dueSlotRun = shouldAdvanceTimer(claim, scope, job, realNow)
            // Run in-process, the due slot of a job of several handlers would be lost to a handler that fails, or run
            // again by the regular tick for the others: it is left to the slot's own tick, nothing run.
            val refused = dueSlotRun && bindings.size > 1
            val runs = HandlerRuns(bindings.size)
            var advanceTimer = false
            var held = true
            val outcome = try {
                if (refused) {
                    InstanceOutcome(
                        TriggerStatus.FAILED,
                        reason = refusedReason(context, job, bindings, instanceRef),
                        refused = true,
                    )
                } else {
                    val slot = slotOf(claim, state)
                    val tick = syntheticTickEvent(context, job, state, instanceRef, partition, slot, scope)
                    runner.underClaim(claim) { runHandlers(context, bindings, tick, runs, scope) }
                    val result = runs.outcome()
                    advanceTimer = result.status != TriggerStatus.FAILED && dueSlotRun
                    result
                }
            } catch (lost: ManualClaimLostException) {
                logger.warn { "Manual run of job '${job.name}' on $instanceRef lost the claim of ${lost.timerId}." }
                InstanceOutcome(TriggerStatus.FAILED, runs.commands(), runs.filteredOut(), lostReason(job, instanceRef))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                logger.warn(failure) { "Manual run of job '${job.name}' on $instanceRef failed." }
                val reason = classification.reasonOf(failure)
                InstanceOutcome(TriggerStatus.FAILED, runs.commands(), runs.filteredOut(), reason)
            } finally {
                if (claim != null && runner != null) {
                    held = runner.manualJobs.release(claim, advanceTimer, clock.millis())
                }
            }
            if (held || refused) outcome else outcome.lost(lostReason(job, instanceRef))
        } ?: alreadyRunning(job, instanceRef)
    }

    /** Runs each of [bindings] on [tick] in turn, into [runs]. */
    private suspend fun runHandlers(
        context: ContextNode,
        bindings: List<ProcessorBinding<*>>,
        tick: StateEvent<JobState>,
        runs: HandlerRuns,
        scope: RunScope,
    ) {
        bindings.forEach { binding -> runs.add(binding, runHandler(context, binding, tick, scope)) }
    }

    /**
     * One handler's run of [tick]: a failure of its own is its outcome, and does not stop the job's other handlers. A
     * claim found lost cancels it ([me.ahoo.wow.runtime.timer.ManualJobClaims.withClaim]), and the whole run with it.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun runHandler(
        context: ContextNode,
        binding: ProcessorBinding<*>,
        tick: StateEvent<JobState>,
        scope: RunScope,
    ): InstanceOutcome = try {
        executeSyntheticTick(context, binding, tick, scope)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        logger.warn(failure) { "Manual run of handler '${binding.name}' on ${tick.ref} failed." }
        InstanceOutcome(TriggerStatus.FAILED, reason = classification.reasonOf(failure))
    }

    private fun refusedReason(
        context: ContextNode,
        job: ScheduleJob,
        bindings: List<ProcessorBinding<*>>,
        instanceRef: AggregateRef,
    ): String =
        "Job '${job.name}' has ${bindings.size} handlers (${bindings.joinToString { it.name }}): a run of the due " +
            "slot of instance '${instanceRef.id}' with ${fullRunOf(job)} is refused, as it would lose the slot for " +
            "a handler that fails or have the regular tick run it again for the others. Nothing was run for this " +
            "instance. Fire the slot's own tick instead: fire-timer on the instance's tick timer (context " +
            "'${context.context}', " +
            "aggregate '${ScheduleJobs.AGGREGATE}', tenantId '${instanceRef.tenantId}', id '${instanceRef.id}', " +
            "key '${ScheduleJobs.TICK_KEY}') runs every handler through its own subscription."

    /** What a full run of a slot of [job] leaves out: what makes a run of its due slot that slot's run. */
    private fun fullRunOf(job: ScheduleJob): String = if (job.scope == JobScope.TENANT) {
        "no 'now' and no 'aggregateIds' (the 'tenantId' of a TENANT job selects its instance, it filters nothing)"
    } else {
        "no 'now', no 'tenantId' and no 'aggregateIds'"
    }

    /**
     * The slot a run runs: the claimed one, or with no claim the one after the job instance's last, the first when it
     * has none.
     */
    private fun slotOf(claim: ManualTimerClaim.Held?, state: JobState?): Long =
        claim?.loaded?.slot ?: state?.slot?.plus(1)?.coerceAtLeast(1L) ?: 1L

    private fun alreadyRunning(job: ScheduleJob, instanceRef: AggregateRef) = InstanceOutcome(
        TriggerStatus.IN_PROGRESS,
        reason = "Job '${job.name}' instance '${instanceRef.id}' is already running.",
    )

    /** Runs [block] under [claim], renewed while it runs, or as it is when the run took no claim. */
    private suspend fun <T> TimerRunner?.underClaim(claim: ManualTimerClaim.Held?, block: suspend () -> T): T =
        if (this != null && claim != null) manualJobs.withClaim(claim, block) else block()

    private fun lostReason(job: ScheduleJob, instanceRef: AggregateRef): String =
        "Job '${job.name}' instance '${instanceRef.id}' lost the claim of its tick timer while it ran, so the regular " +
            "tick may run the same slot. The commands listed were executed; a run stopped before its end may have " +
            "sent commands that are not listed."

    private suspend fun executeSyntheticTick(
        context: ContextNode,
        binding: ProcessorBinding<*>,
        stateEvent: StateEvent<JobState>,
        scope: RunScope,
    ): InstanceOutcome {
        val effectiveTenant = scope.effectiveTenant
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
            decidedAt = scope.requestedNow?.toEpochMilli(),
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
        val (kept, filtered) = filterCommands(rawCommands, context, effectiveTenant, scope)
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
        scope: RunScope,
    ): StateEvent<JobState> {
        val effectiveTenant = scope.effectiveTenant
        val effectiveNow = scope.effectiveNow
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
        claim: ManualTimerClaim.Held?,
        scope: RunScope,
        job: ScheduleJob,
        realNow: Long,
    ): Boolean {
        if (claim == null || scope.requestedNow != null || scope.aggregateIds != null) {
            return false
        }
        if (job.scope != JobScope.TENANT && scope.tenantFilter != null) {
            return false
        }
        return claim.loaded.slotDueAt <= realNow
    }

    private fun filterCommands(
        commands: List<Command<*>>,
        context: ContextNode,
        effectiveTenant: String,
        scope: RunScope,
    ): Pair<List<Command<*>>, Int> {
        val tenantFilter = scope.tenantFilter
        val aggregateIds = scope.aggregateIds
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

    private companion object {
        val logger = KotlinLogging.logger {}
        val MAX_INSTANT: Instant = Instant.ofEpochMilli(Long.MAX_VALUE)
    }
}

/**
 * What a manual run of a job applies to each handler it runs ([ScheduleOps.runJob]): the tenant it runs in, the tenant
 * and aggregate filters of its derived commands, the decision time asked for, and the one in effect.
 */
private class RunScope(
    val effectiveTenant: String,
    val tenantFilter: String?,
    val aggregateIds: Set<String>?,
    val requestedNow: Instant?,
    val effectiveNow: Long,
)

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
