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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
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
import me.ahoo.wow.api.schedule.TickOrigin
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CachedState
import me.ahoo.wow.kernel.ExecutionSagaContext
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.contextOf
import me.ahoo.wow.kernel.schedule.JobState
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.kernel.schedule.ScheduleSlots
import me.ahoo.wow.kernel.schedule.jobStateOf
import me.ahoo.wow.runtime.binding.DerivedCommands
import me.ahoo.wow.runtime.binding.SagaReceipts
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.call.SagaCalls
import me.ahoo.wow.runtime.schedule.JobOptions
import me.ahoo.wow.runtime.subscription.RuntimeFailures
import me.ahoo.wow.runtime.timer.ContextTimerFirer
import me.ahoo.wow.runtime.timer.ManualClaimLostException
import me.ahoo.wow.runtime.timer.ManualTimerClaim
import me.ahoo.wow.runtime.timer.TimerRunner
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import java.time.Clock
import java.time.Instant
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * Operational entry point for running an `@OnSchedule` job once on demand ([runJob]) or firing an aggregate's pending
 * timer immediately ([fireTimer]), with optional single-call clock override (`now`), tenant/aggregate scoping, and
 * synchronous execution reporting.
 *
 * Manual runs coordinate with regular schedule ticks and [me.ahoo.wow.runtime.timer.TimerLoop] through both the node's
 * per-job-instance execution gate and atomic [me.ahoo.wow.spi.timer.TimerStore.settle] claims, renewed for as long as
 * the run lasts ([me.ahoo.wow.runtime.timer.ManualJobClaims.withClaim]), so the regular tick does not send the slot a
 * manual run is in. A claim that lapsed is never taken over, its slot perhaps still being sent; and under its claim a
 * run calls no handler while the claimed slot's tick may still be on its way (a send of it failed or ended unknown),
 * nor until every subscription bound to the job, on any node, has handled the instance's last tick ([PriorTicks]):
 * each answers [TriggerStatus.IN_PROGRESS], nothing run. So a manual run and a tick do not run the job's handlers on
 * one instance at once, unless a node loses its lease or its claim without stopping (a pause, or its lease store out
 * of reach). A run whose claim is found held by another (its node paused, or clocks apart, for longer than two
 * thirds of the claim) stops where it stands and answers [TriggerStatus.FAILED]: the regular tick may run the slot.
 *
 * A full run of a slot that is due (no `now`, no filter, and a PENDING tick timer whose `slotDueAt <= realNow`) runs
 * as the slot's own tick (#8995, #9026): it commits `wow.schedule.TickJob` under the slot's own request id
 * (`timer#slot`), advances the tick timer to its next slot, and answers [TriggerStatus.DISPATCHED] with the settled
 * `TickJob` command in `commands`. Every handler bound to the job (one or several) then executes the committed
 * `JobTicked` through its own subscription under its regular `ExecutionId`, with its own retry policy, parking, and
 * full deduplication against the regular tick.
 *
 * Any other run (`now`, a `tenantId` or `aggregateIds` filter, a slot not due yet, or no PENDING tick timer) runs
 * every handler bound to the job once in-process on a synthetic tick, in the order they were registered, and leaves
 * the tick timer unmoved: its commands carry `manual-*` ids of their own, and its answer lists those derived commands
 * with [TriggerStatus.EXECUTED] or [TriggerStatus.NO_WORK].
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
     * @throws IllegalArgumentException when [RunJobRequest.partition] is invalid for the job's scope, or
     * [RunJobRequest.aggregateIds] is empty or holds a blank id.
     * @throws me.ahoo.wow.spi.StorageUnavailableException when a store is out before any instance has run; after one has,
     * and for an instance's own failure, the answer says so ([TriggerStatus.FAILED]).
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
        val aggregateIds = request.aggregateIds?.let { Collections.unmodifiableSet(LinkedHashSet(it)) }
        require(aggregateIds == null || aggregateIds.isNotEmpty() && aggregateIds.all { it.isNotBlank() }) {
            "A run scoped to aggregateIds names at least one, none of them blank."
        }
        val effectiveTenant = request.tenantId ?: Caller.DEFAULT_TENANT
        val tenantFilter = if (job.scope == JobScope.TENANT) effectiveTenant else request.tenantId
        val realNow = clock.millis()
        val effectiveNow = request.now?.toEpochMilli() ?: realNow
        val effectiveInstant = Instant.ofEpochMilli(effectiveNow)
        val scope = RunScope(effectiveTenant, tenantFilter, aggregateIds, request.now, effectiveNow)
        val targets = jobInstancesOf(context.context, job, effectiveTenant, request.partition, partitions)
        val runs = runInstances(job, targets, classification) { instanceRef, shardPartition ->
            runInstance(context, bindings, job, instanceRef, shardPartition, scope, realNow)
        }
        return jobTriggerResultOf(context.context, job.name, effectiveTenant, effectiveInstant, runs)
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
        val latest = latestJob(context, instanceRef)
        val state = latest?.state as? JobState
        if (!isEnabled(job, state)) {
            return InstanceOutcome(TriggerStatus.DISABLED, reason = "Job '${job.name}' is disabled.")
        }
        return context.jobGate.tryWithLock(instanceRef) {
            val runner = timerRunnerFor(context, instanceRef)
            val claimed = runner?.manualJobs?.claim(instanceRef, ScheduleJobs.TICK_KEY)
            ManualRunReasons.notClaimed(claimed, job, instanceRef)?.let { return@tryWithLock it }
            val claim = claimed as? ManualTimerClaim.Held
            if (runner != null && claim != null && isDueSlotRun(claim, scope, job, realNow)) {
                runDueSlotTick(context, runner, claim, job, instanceRef, realNow)
            } else {
                runInProcess(context, runner, claim, bindings, job, instanceRef, partition, latest, state, scope)
            }
        } ?: ManualRunReasons.alreadyRunning(job, instanceRef)
    }

    /**
     * Commits the due slot's own `wow.schedule.TickJob` under [claim] using the slot's request id (`timer#slot`),
     * advances the tick timer to its next slot, and returns [TriggerStatus.DISPATCHED] so every handler bound to [job]
     * executes the committed `JobTicked` through its own subscription with full deduplication against regular ticks
     * (#8995, #9026).
     */
    @Suppress("LongParameterList", "TooGenericExceptionCaught")
    private suspend fun runDueSlotTick(
        context: ContextNode,
        runner: TimerRunner,
        claim: ManualTimerClaim.Held,
        job: ScheduleJob,
        instanceRef: AggregateRef,
        realNow: Long,
    ): InstanceOutcome {
        if (PriorTicks.onItsWay(claim)) {
            runner.release(claim, advance = false)
            return InstanceOutcome(TriggerStatus.IN_PROGRESS, reason = PriorTicks.resendingReason(job, instanceRef))
        }
        val unreadable = probeNextSlotFailure(claim.loaded, realNow)
        if (unreadable != null) {
            runner.release(claim, advance = false)
            val detail = classification.reasonOf(unreadable)
            val reason = "The rule of job '${job.name}' on $instanceRef cannot be read: $detail"
            return InstanceOutcome(TriggerStatus.FAILED, reason = reason)
        }
        var advanceTimer = false
        var putBackReason: String? = null
        return try {
            runner.underClaim(claim) {
                val firer = ContextTimerFirer(
                    context.models,
                    context.coordinator,
                    context.admission,
                    context.sender,
                    extraHeaders = mapOf(ScheduleJobs.TICK_ORIGIN to TickOrigin.MANUAL.name),
                )
                val fired = firer.fireDetailed(claim.loaded, effectiveNow = null, realNow = realNow)
                if (fired.failed != null) {
                    val reason = fired.command.error?.message ?: classification.reasonOf(fired.failed)
                    putBackReason = reason
                    InstanceOutcome(TriggerStatus.FAILED, commands = listOf(fired.command), reason = reason)
                } else {
                    advanceTimer = true
                    tickOutcomeOf(job, claim.loaded.slot, fired.command)
                }
            }
        } catch (lost: ManualClaimLostException) {
            rethrowFatal(lost)
            logger.warn { "Manual due-slot tick of job '${job.name}' on $instanceRef lost the claim of ${lost.timerId}." }
            InstanceOutcome(TriggerStatus.FAILED, reason = ManualRunReasons.lostTick(job, instanceRef))
        } catch (failure: Throwable) {
            Fatals.fatalIn(failure)?.let { throw it }
            val reason = classification.reasonOf(failure)
            putBackReason = reason
            currentCoroutineContext().ensureActive()
            logger.warn(failure) { "Manual due-slot tick of job '${job.name}' on $instanceRef failed." }
            InstanceOutcome(TriggerStatus.FAILED, reason = reason)
        } finally {
            val failed = putBackReason
            if (failed != null) {
                putBackFailedTick(runner, claim, failed)
            } else {
                runner.release(claim, advanceTimer)
            }
        }
    }

    /** Translates the settled `TickJob` command outcome of a due-slot tick into an [InstanceOutcome]. */
    private fun tickOutcomeOf(job: ScheduleJob, slot: Long, command: TriggeredCommand): InstanceOutcome =
        when (command.status) {
            CommandOutcomeStatus.UNCHANGED -> InstanceOutcome(
                TriggerStatus.NO_WORK,
                commands = listOf(command),
                reason = "Job '${job.name}' tick for slot $slot made no change.",
            )

            CommandOutcomeStatus.REJECTED -> InstanceOutcome(
                TriggerStatus.FAILED,
                commands = listOf(command),
                reason = command.error?.message ?: "Tick command for job '${job.name}' was rejected.",
            )

            else -> InstanceOutcome(TriggerStatus.DISPATCHED, commands = listOf(command))
        }

    /** Probes whether [ScheduleSlots.afterFired] can step [timer]'s rule before sending its due-slot tick. */
    @Suppress("TooGenericExceptionCaught")
    private fun probeNextSlotFailure(timer: me.ahoo.wow.spi.timer.Timer, realNow: Long): Throwable? = try {
        ScheduleSlots.afterFired(timer, realNow)
        null
    } catch (failure: Throwable) {
        Fatals.fatalIn(failure)?.let { throw it }
        failure
    }

    /**
     * Puts a claimed due-slot timer back to PENDING with [reason] recorded in `outcome` when its `TickJob` send failed
     * or was cancelled: a subsequent manual run sees [PriorTicks.onItsWay] until the partition owner resends and
     * deduplicates the slot under its own request id.
     */
    private suspend fun putBackFailedTick(
        runner: TimerRunner,
        claim: ManualTimerClaim.Held,
        reason: String,
    ) {
        val restored = runner.restoredPending(claim.loaded).copyWith(outcome = reason)
        withContext(NonCancellable) {
            var offered: me.ahoo.wow.spi.timer.Timer? = null
            try {
                val written = runner.writes.attempt("put back the failed tick timer ${claim.loaded.id}") {
                    runner.store.settle(listOf(TimerChange(claim.claimed, restored))).single()
                }
                if (written != false) offered = restored
            } finally {
                runner.releaseLocal(claim.part, claim.loaded.id, offered)
            }
        }
    }

    /**
     * Runs every handler bound to [job] once in-process on a synthetic tick, leaving the tick timer unmoved: used for
     * runs with `now`, filters, slots not due yet, or instances without a PENDING tick timer.
     */
    @Suppress("LongParameterList", "TooGenericExceptionCaught")
    private suspend fun runInProcess(
        context: ContextNode,
        runner: TimerRunner?,
        claim: ManualTimerClaim.Held?,
        bindings: List<ProcessorBinding<*>>,
        job: ScheduleJob,
        instanceRef: AggregateRef,
        partition: Int?,
        latest: CachedState?,
        state: JobState?,
        scope: RunScope,
    ): InstanceOutcome {
        val runs = HandlerRuns(bindings.size)
        var held = true
        var ran = false
        fun failedBy(failure: Throwable): InstanceOutcome {
            logger.warn(failure) { "Manual run of job '${job.name}' on $instanceRef failed." }
            val reason = classification.reasonOf(failure)
            return InstanceOutcome(TriggerStatus.FAILED, runs.commands(), runs.filteredOut(), reason)
        }
        val outcome = try {
            // Under the claim, renewed: no tick is sent after the check, however long its reads take.
            runner.underClaim(claim) {
                PriorTicks.waiting(context, bindings, job, instanceRef, latest, claim) ?: run {
                    ran = true
                    val slot = slotOf(claim, state)
                    val tick = syntheticTickEvent(context, job, state, instanceRef, partition, slot, scope)
                    runHandlers(context, bindings, tick, runs, scope)
                    runs.outcome()
                }
            }
        } catch (lost: ManualClaimLostException) {
            rethrowFatal(lost)
            logger.warn { "Manual run of job '${job.name}' on $instanceRef lost the claim of ${lost.timerId}." }
            val reason = ManualRunReasons.lost(job, instanceRef)
            InstanceOutcome(TriggerStatus.FAILED, runs.commands(), runs.filteredOut(), reason)
        } catch (unavailable: StorageUnavailableException) {
            rethrowFatal(unavailable)
            if (ran) failedBy(unavailable) else throw unavailable // Before the handlers: the instance has not run.
        } catch (failure: Throwable) {
            Fatals.fatalIn(failure)?.let { throw it }
            currentCoroutineContext().ensureActive()
            failedBy(failure)
        } finally {
            held = runner.release(claim, advance = false)
        }
        return outcome.released(held, ran, ManualRunReasons.lost(job, instanceRef))
    }

    /** Runs each of [bindings] on [tick] in turn, into [runs]. */
    private suspend fun runHandlers(
        context: ContextNode,
        bindings: List<ProcessorBinding<*>>,
        tick: StateEvent<JobState>,
        runs: HandlerRuns,
        scope: RunScope,
    ) = bindings.forEach { binding -> runs.add(binding, runHandler(context, binding, tick, scope)) }

    /**
     * One handler's run of [tick]: a failure of its own — including a non-fatal [Error] or its own timeout — is its
     * outcome, and does not stop the job's other handlers (#10514). A fatal JVM error ([Fatals.fatalIn]), the caller's
     * own cancellation, and a claim found lost ([me.ahoo.wow.runtime.timer.ManualJobClaims.withClaim]) still pass.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun runHandler(
        context: ContextNode,
        binding: ProcessorBinding<*>,
        tick: StateEvent<JobState>,
        scope: RunScope,
    ): InstanceOutcome = try {
        executeSyntheticTick(context, binding, tick, scope)
    } catch (failure: Throwable) {
        Fatals.fatalIn(failure)?.let { throw it }
        currentCoroutineContext().ensureActive()
        logger.warn(failure) { "Manual run of handler '${binding.name}' on ${tick.ref} failed." }
        InstanceOutcome(TriggerStatus.FAILED, reason = classification.reasonOf(failure))
    }

    /**
     * The slot a run runs: the claimed one, or with no claim the one after the job instance's last, the first when it
     * has none.
     */
    private fun slotOf(claim: ManualTimerClaim.Held?, state: JobState?): Long =
        claim?.loaded?.slot ?: state?.slot?.plus(1)?.coerceAtLeast(1L) ?: 1L

    /** Gives [claim] back, the slot advanced when [advance]: whether it was still held; true when the run took none. */
    private suspend fun TimerRunner?.release(claim: ManualTimerClaim.Held?, advance: Boolean): Boolean =
        if (this != null && claim != null) manualJobs.release(claim, advance, this@ScheduleOps.clock.millis()) else true

    /** Runs [block] under [claim], renewed while it runs, or as it is when the run took no claim. */
    private suspend fun <T> TimerRunner?.underClaim(claim: ManualTimerClaim.Held?, block: suspend () -> T): T =
        if (this != null && claim != null) manualJobs.withClaim(claim, block) else block()

    private suspend fun executeSyntheticTick(
        context: ContextNode,
        binding: ProcessorBinding<*>,
        stateEvent: StateEvent<JobState>,
        scope: RunScope,
    ): InstanceOutcome {
        val tenant = scope.effectiveTenant
        val calls = SagaCalls(context.caller, context.served, context.commandTypes, null, tenant)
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
        val filtered = AtomicInteger()
        val filter: (List<Command<*>>) -> List<Command<*>> = { commands ->
            val skip = (execution as? ExecutionSagaContext)?.isAggregateIdsHandled() == true
            val addressed = commands.map(derived::addressed)
            val (kept, dropped) = filterCommands(addressed, context, tenant, scope, skip)
            filtered.addAndGet(dropped)
            kept
        }
        val receipts = receiptsOf(context, binding, derived, filter)
        val rawCommands = try {
            SubscriptionBindings.call(binding, stateEvent, execution)
        } catch (rejected: CommandRejectedException) {
            rethrowFatal(rejected)
            val receipt = calls.receiptOf(rejected, execution.executionId)
            val hookFailure = receipt?.let { receipts.rejectedFailure(it.first, it.second, classification) }
            val reason = rejected.result.error?.message ?: rejected.message ?: "Synchronous call was rejected."
            val reasons = listOfNotNull(reason, hookFailure).joinToString(" ")
            return InstanceOutcome(TriggerStatus.FAILED, filteredOut = filtered.get(), reason = reasons)
        }
        val kept = filter(rawCommands)
        if (kept.isEmpty()) return InstanceOutcome(TriggerStatus.NO_WORK, filteredOut = filtered.get())
        return dispatchDerivedCommands(binding, execution.executionId, tenant, derived, receipts, kept, filtered)
    }

    private fun receiptsOf(
        context: ContextNode,
        binding: ProcessorBinding<*>,
        derived: DerivedCommands,
        filter: (List<Command<*>>) -> List<Command<*>>,
    ): SagaReceipts = SagaReceipts(
        listOf(binding),
        derived,
        context.backends.log.partitions,
        context.ids,
        context.context,
        context.coordinator::signal,
        commandTypes = context.commandTypes,
        queries = context.queries,
        clock = context.coordinator.clock,
        caller = context.caller,
        served = context.served,
        codec = context.codec,
        filter = filter,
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
            .ref(effectiveTenant, ScheduleJobModel.manualRunId(instanceRef.id, context.ids.global.next()))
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
            headers = buildMap {
                put(ScheduleJobs.TICK_ORIGIN, TickOrigin.MANUAL.name)
                scope.aggregateIds?.let { put(ScheduleJobs.AGGREGATE_IDS, ScheduleJobs.encodeAggregateIds(it)) }
            },
            operator = operator,
        )
    }

    @Suppress("LongParameterList")
    private suspend fun dispatchDerivedCommands(
        binding: ProcessorBinding<*>,
        executionId: me.ahoo.wow.api.subscribe.ExecutionId,
        effectiveTenant: String,
        derived: DerivedCommands,
        receipts: SagaReceipts,
        kept: List<Command<*>>,
        filtered: AtomicInteger,
    ): InstanceOutcome {
        val executed = derived.executeDetailed(
            kept,
            effectiveTenant,
            receipts.replyTo(binding) { executionId },
        )
        val hookFailures = runReceiptHooks(binding, executionId, executed, receipts, classification)
        val firstFailure = executed.commands.firstOrNull { it.status == CommandOutcomeStatus.FAILED }
        val reason = (listOfNotNull(firstFailure?.error?.message) + hookFailures).joinToString(" ").ifEmpty { null }
        val failed = firstFailure != null || hookFailures.isNotEmpty()
        return InstanceOutcome(
            status = if (failed) TriggerStatus.FAILED else TriggerStatus.EXECUTED,
            commands = executed.commands,
            filteredOut = filtered.get(),
            reason = reason,
        )
    }

    private fun isDueSlotRun(
        claim: ManualTimerClaim.Held,
        scope: RunScope,
        job: ScheduleJob,
        realNow: Long,
    ): Boolean {
        if (scope.requestedNow != null || scope.aggregateIds != null) {
            return false
        }
        if (job.scope != JobScope.TENANT && scope.tenantFilter != null) {
            return false
        }
        return claim.loaded.slotDueAt <= realNow
    }

    /** What [scope] keeps of [commands]: [skipAggregateIdFilter] lifts the filter by target id, never the tenant's. */
    private fun filterCommands(
        commands: List<Command<*>>,
        context: ContextNode,
        effectiveTenant: String,
        scope: RunScope,
        skipAggregateIdFilter: Boolean,
    ): Pair<List<Command<*>>, Int> {
        val tenantFilter = scope.tenantFilter
        val aggregateIds = if (skipAggregateIdFilter) null else scope.aggregateIds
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

    /** The job instance [ref]'s latest state, at its version, or null when it has none. */
    @Suppress("UNCHECKED_CAST")
    private suspend fun latestJob(context: ContextNode, ref: AggregateRef): CachedState? {
        val model = context.models.firstOrNull { it.type == ref.type } as? AggregateModel<JobState> ?: return null
        val snapshot = context.backends.snapshotLoads?.let { store ->
            runCatching { context.kernel.tolerant(store) { model }.load(ref) }.getOrNull()
        }
        return context.kernel.stateAt(model, ref, MAX_INSTANT, snapshot)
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
    DISPATCHED,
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
