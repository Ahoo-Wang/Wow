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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.runtime.binding.DerivedCommands
import me.ahoo.wow.runtime.binding.SagaReceipts
import me.ahoo.wow.runtime.timer.ManualTimerClaim
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.redacted
import java.time.Instant

/**
 * What one job instance's manual run came to ([ScheduleOps.runJob]): a status, its commands, filtered count, and
 * optional reason.
 */
internal class InstanceOutcome(
    val status: TriggerStatus,
    val commands: List<TriggeredCommand> = emptyList(),
    val filteredOut: Int = 0,
    val reason: String? = null,
) {
    /**
     * This outcome once the run's claim was given back: as it is when the claim was still [held], or when nothing [ran]
     * (a claim lost then lost nothing); otherwise [lost] for [reason].
     */
    fun released(held: Boolean, ran: Boolean, reason: String): InstanceOutcome =
        if (held || !ran) this else lost(reason)

    /**
     * This outcome of a run that found its claim lost at its end: failed for [reason], its commands executed, and the
     * run's own failure, if it had one other than the loss, named after it.
     */
    fun lost(reason: String): InstanceOutcome = InstanceOutcome(
        TriggerStatus.FAILED,
        commands,
        filteredOut,
        this.reason?.takeIf { status == TriggerStatus.FAILED && it != reason }?.let { "$reason The run had failed: $it" }
            ?: reason,
    )
}

/** Rethrows any fatal error reachable from [failure] across its cause and suppressed chains. */
internal fun rethrowFatal(failure: Throwable) {
    Fatals.fatalIn(failure)?.let { throw it }
}

/**
 * What [run], the manual run of [job]'s instance [ref], came to: a failure of the instance's own — including a
 * history the log does not hold whole, a non-fatal [Error], or a local cancellation while the caller stays active —
 * is its outcome, with the reason [classification] gives, and does not stop the job's other instances, which may have
 * run already (#10514). A fatal JVM error ([Fatals.fatalIn]), the caller's own cancellation, and a store that is
 * unavailable are thrown.
 */
@Suppress("TooGenericExceptionCaught") // Whatever fails an instance is that instance's outcome.
internal suspend inline fun ownOutcome(
    job: ScheduleJob,
    ref: AggregateRef,
    classification: FailureClassification,
    run: () -> InstanceOutcome,
): InstanceOutcome = try {
    run()
} catch (unavailable: StorageUnavailableException) {
    rethrowFatal(unavailable)
    throw unavailable
} catch (failure: Throwable) {
    Fatals.fatalIn(failure)?.let { throw it }
    currentCoroutineContext().ensureActive()
    val reason = classification.reasonOf(failure)
    logger.warn(classification.forLog(failure)) { "The manual run of job '${job.name}' on $ref failed: $reason." }
    InstanceOutcome(TriggerStatus.FAILED, reason = "$ref failed: $reason")
}

/**
 * What the [instances] of one manual run came to: the outcome of each, in their order, as far as the run got. When
 * [unavailable] says what a store failed with, [outcomes] ends before the instance that met it: the rest were not run.
 */
internal class InstanceRuns(
    val instances: List<AggregateRef>,
    val outcomes: List<InstanceOutcome>,
    val unavailable: String? = null,
)

/**
 * Runs [job]'s instances [targets] in turn, each by [run] with its partition ([ownOutcome]). A store that is out ends
 * the run, and is thrown only when no instance has run, so that what earlier ones sent is told (#10353). One that is
 * disabled or held ([TriggerStatus.IN_PROGRESS]) has not run; one that failed may have sent commands, so it has.
 */
internal suspend inline fun runInstances(
    job: ScheduleJob,
    targets: List<Pair<AggregateRef, Int?>>,
    classification: FailureClassification,
    run: (AggregateRef, Int?) -> InstanceOutcome,
): InstanceRuns {
    val instances = targets.map { it.first }
    val outcomes = ArrayList<InstanceOutcome>(targets.size)
    targets.forEach { (ref, partition) ->
        try {
            outcomes += ownOutcome(job, ref, classification) { run(ref, partition) }
        } catch (unavailable: StorageUnavailableException) {
            if (outcomes.all { it.status == TriggerStatus.DISABLED || it.status == TriggerStatus.IN_PROGRESS }) {
                throw unavailable
            }
            val reason = classification.reasonOf(unavailable)
            logger.warn(classification.forLog(unavailable)) {
                "The manual run of job '${job.name}' ended at $ref: a store is unavailable ($reason)."
            }
            return InstanceRuns(instances, outcomes, reason)
        }
    }
    return InstanceRuns(instances, outcomes)
}

/** The runs' own category: [ScheduleOps]'s. */
private val logger = KotlinLogging.logger(ScheduleOps::class.java.name)

/**
 * Runs `@OnCommitted` and `@OnRejected` receipt hooks for [executed] in order, isolating each hook so a non-fatal
 * failure or local timeout is logged, recorded by hook name and command, and never skips remaining hooks or drops
 * [executed]'s commands (#10514). Fatal JVM errors and caller cancellation still propagate.
 */
internal suspend fun runReceiptHooks(
    binding: ProcessorBinding<*>,
    executionId: ExecutionId,
    executed: DerivedCommands.DetailedExecuted,
    receipts: SagaReceipts,
    classification: FailureClassification,
): List<String> {
    val failures = ArrayList<String>()
    executed.committed.forEach { committed ->
        runReceiptHook(
            "@OnCommitted",
            binding.name,
            committed.command.id,
            committed.result.ref,
            classification,
            failures,
        ) {
            receipts.committed(committed.toReceipt(executionId), committed.command.body.javaClass, wait = null)
        }
    }
    executed.rejected.forEach { rejected ->
        runReceiptHook(
            "@OnRejected",
            binding.name,
            rejected.command.id,
            rejected.command.ref,
            classification,
            failures,
        ) {
            receipts.rejected(rejected.toReceipt(executionId), rejected.command.body.javaClass)
        }
    }
    return failures
}

@Suppress("LongParameterList", "TooGenericExceptionCaught")
private suspend inline fun runReceiptHook(
    hook: String,
    handler: String,
    commandId: String,
    ref: AggregateRef,
    classification: FailureClassification,
    failures: MutableList<String>,
    run: () -> Unit,
) {
    try {
        run()
    } catch (failure: Throwable) {
        Fatals.fatalIn(failure)?.let { throw it }
        currentCoroutineContext().ensureActive()
        logger.warn(failure.redacted()) {
            "Manual run $hook hook of handler '$handler' for command $commandId on $ref failed."
        }
        failures += "$hook hook for command $commandId on $ref failed: ${classification.reasonOf(failure)}"
    }
}

/**
 * The outcomes of the handlers of one job instance's manual run, in the order they ran ([add]), out of [handlers]
 * bound to the job.
 */
internal class HandlerRuns(private val handlers: Int) {
    private val runs = ArrayList<Pair<ProcessorBinding<*>, InstanceOutcome>>(handlers)

    fun add(binding: ProcessorBinding<*>, outcome: InstanceOutcome) {
        runs += binding to outcome
    }

    /** The commands of the handlers that ran, in the order they ran. */
    fun commands(): List<TriggeredCommand> = runs.flatMap { it.second.commands }

    fun filteredOut(): Int = runs.sumOf { it.second.filteredOut }

    /**
     * The instance's outcome: failed when a handler failed, naming each that did when the job has several, executed
     * when a handler executed a command, no work otherwise.
     */
    fun outcome(): InstanceOutcome {
        val failed = runs.filter { it.second.status == TriggerStatus.FAILED }
        val status = when {
            failed.isNotEmpty() -> TriggerStatus.FAILED
            runs.any { it.second.status == TriggerStatus.EXECUTED } -> TriggerStatus.EXECUTED
            else -> TriggerStatus.NO_WORK
        }
        val reason = when {
            failed.isEmpty() -> null
            handlers == 1 -> failed.single().second.reason
            else -> failed.joinToString(" ") { (binding, outcome) ->
                "Handler '${binding.name}' failed: ${outcome.reason ?: "no reason given."}"
            }
        }
        return InstanceOutcome(status, commands(), filteredOut(), reason)
    }
}

/**
 * How many of a run's several instances dispatched their due slot tick to subscriptions and how many ran in-process,
 * when both happened in one sharded run.
 */
private fun mixedDispatchCount(job: String, outcomes: List<InstanceOutcome>): String {
    val dispatched = outcomes.count { it.status == TriggerStatus.DISPATCHED }
    val inProcess = outcomes.count { it.status == TriggerStatus.EXECUTED || it.status == TriggerStatus.NO_WORK }
    if (dispatched == 0 || inProcess == 0) {
        return ""
    }
    return "$dispatched of ${outcomes.size} instances of job '$job' dispatched their due slot tick to subscriptions " +
        "and $inProcess ran in-process. "
}

/**
 * The answer of a manual run of the job [job] from what its instances came to ([runs]): disabled when every instance
 * is, failed when one failed, one command did or a store ended the run ([failureReason]), in progress when none ran
 * and one was running, dispatched when any instance committed its due slot's own tick for subscriptions to run, no work
 * when no command was derived (or the tick made no change), executed otherwise; an answer of instances that ran, some
 * others not run, says how many were not, and why.
 */
internal fun jobTriggerResultOf(
    context: String,
    job: String,
    effectiveTenant: String,
    effectiveInstant: Instant,
    runs: InstanceRuns,
): JobTriggerResult {
    val outcomes = runs.outcomes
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
    if (outcomes.any { it.failed } || runs.unavailable != null) {
        return result(TriggerStatus.FAILED, commands, filteredOut, failureReason(job, runs))
    }
    val inProgressReason = outcomes.firstOrNull { it.status == TriggerStatus.IN_PROGRESS }?.reason
    val executedAny = outcomes.any {
        it.status == TriggerStatus.EXECUTED ||
            it.status == TriggerStatus.DISPATCHED ||
            it.status == TriggerStatus.NO_WORK
    }
    if (inProgressReason != null && !executedAny) {
        return result(TriggerStatus.IN_PROGRESS, commands, filteredOut, inProgressReason)
    }
    val notRun = notRunReason(job, runs)
    if (outcomes.any { it.status == TriggerStatus.DISPATCHED }) {
        val summary = (mixedDispatchCount(job, outcomes) + notRun).trimEnd().ifEmpty { null }
        return result(TriggerStatus.DISPATCHED, commands, filteredOut, summary)
    }
    if (outcomes.none { it.status == TriggerStatus.EXECUTED }) {
        return result(TriggerStatus.NO_WORK, commands, filteredOut, notRun + noWorkReason(job, outcomes, filteredOut))
    }
    return result(TriggerStatus.EXECUTED, commands, filteredOut, notRun.trimEnd().ifEmpty { null })
}

/** Whether the instance failed, or a command of it did. */
private val InstanceOutcome.failed: Boolean
    get() = status == TriggerStatus.FAILED || commands.any { it.status == CommandOutcomeStatus.FAILED }

/**
 * Why a run failed: the reason of the job's only instance; of several, how many failed and which, with the first one's
 * reason, and which were not run ([notRunReason]).
 */
private fun failureReason(job: String, runs: InstanceRuns): String {
    val failed = runs.instances.zip(runs.outcomes).filter { (_, outcome) -> outcome.failed }
    val first = failed.firstOrNull()?.second?.run {
        reason ?: commands.firstOrNull { it.status == CommandOutcomeStatus.FAILED }?.error?.message
            ?: "One or more derived commands failed."
    }
    if (first != null && runs.instances.size == 1) {
        return first
    }
    val failures = first?.let {
        "${countOf(failed.map { (ref, _) -> ref }, job, runs)} failed, the first with: ${it.removeSuffix(".")}. "
    }
    return (failures.orEmpty() + notRunReason(job, runs)).trimEnd()
}

/** The ids of [instances], the first [MAX_NAMED] of them and how many more there are. */
private fun named(instances: List<AggregateRef>): String {
    val more = instances.size - MAX_NAMED
    return instances.take(MAX_NAMED).joinToString { it.id } + if (more > 0) " and $more more" else ""
}

/** The most instances an answer names of those that failed, and of those not run. */
private const val MAX_NAMED = 10

private fun noWorkReason(job: String, outcomes: List<InstanceOutcome>, filteredOut: Int): String =
    outcomes.firstOrNull { it.status == TriggerStatus.NO_WORK && it.reason != null }?.reason
        ?: if (filteredOut > 0) {
            "Job '$job' derived $filteredOut command(s), none matching the requested filter."
        } else {
            "Job '$job' derived no commands."
        }

/**
 * How many of a run's several instances were not run, and which: disabled, held ([TriggerStatus.IN_PROGRESS]), or kept
 * from running by a store that was unavailable; empty when all ran. A held one's own reason is left to the run of its
 * partition alone: it says to run the job again, which would send again what the other instances sent.
 */
private fun notRunReason(job: String, runs: InstanceRuns): String {
    fun of(status: TriggerStatus) =
        runs.instances.zip(runs.outcomes).filter { (_, outcome) -> outcome.status == status }.map { (ref, _) -> ref }
    val disabled = of(TriggerStatus.DISABLED)
    val held = of(TriggerStatus.IN_PROGRESS)
    return buildString {
        if (disabled.isNotEmpty()) {
            append("${countOf(disabled, job, runs)} are disabled. ")
        }
        if (held.isNotEmpty()) {
            append("${countOf(held, job, runs)} were not run, held by another run or an earlier tick, ")
            append("which may be doing their work and which each names when it is run alone. ")
        }
        runs.unavailable?.let {
            val rest = runs.instances.drop(runs.outcomes.size)
            append("${countOf(rest, job, runs)} were not run, a store being unavailable: ${it.removeSuffix(".")}. ")
        }
        if (held.isNotEmpty() || runs.unavailable != null) {
            append("Run what is still missing alone, by `partition`: a run of the whole job runs the others again. ")
        }
    }
}

/** [instances] in words: how many of the instances of [runs], the run of [job], they are, and their ids. */
private fun countOf(instances: List<AggregateRef>, job: String, runs: InstanceRuns): String =
    "${instances.size} of ${runs.instances.size} instances of job '$job' (${named(instances)})"

/** What a manual run of a job instance answers, in words ([ScheduleOps.runJob]). */
internal object ManualRunReasons {
    fun alreadyRunning(job: ScheduleJob, instanceRef: AggregateRef) = InstanceOutcome(
        TriggerStatus.IN_PROGRESS,
        reason = "Job '${job.name}' instance '${instanceRef.id}' is already running.",
    )

    fun lost(job: ScheduleJob, instanceRef: AggregateRef): String =
        "Job '${job.name}' instance '${instanceRef.id}' lost the claim of its tick timer while it ran, so the regular " +
            "tick may run the same slot. The commands listed were executed; a run stopped before its end may have " +
            "sent commands that are not listed."

    fun lostTick(job: ScheduleJob, instanceRef: AggregateRef): String =
        "Job '${job.name}' instance '${instanceRef.id}' lost the claim of its tick timer while sending the due slot's " +
            "tick. The tick shares the slot's request id, so any regular tick deduplicates against it."

    /**
     * The answer of a run of [job] on [instanceRef] that did not get the claim of the instance's tick timer, as
     * [claimed] says: held by another, or lapsed under another; null when it was claimed, or there is none to claim.
     */
    fun notClaimed(claimed: ManualTimerClaim?, job: ScheduleJob, instanceRef: AggregateRef): InstanceOutcome? =
        when (claimed) {
            ManualTimerClaim.InProgress -> alreadyRunning(job, instanceRef)
            ManualTimerClaim.Lapsed -> lapsedClaim(job, instanceRef)
            else -> null
        }

    /** A run of [job] on [instanceRef] that found the claim of the instance's tick timer lapsed under another. */
    private fun lapsedClaim(job: ScheduleJob, instanceRef: AggregateRef) = InstanceOutcome(
        TriggerStatus.IN_PROGRESS,
        reason = "Job '${job.name}' instance '${instanceRef.id}': the claim of its tick timer lapsed, and its slot " +
            "may still be being sent. Nothing was run. The owner of the instance's partition sends the slot again " +
            "under its own id, or puts it back when it is not due; run the job again then.",
    )
}
