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

package me.ahoo.wow.kernel.schedule

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.DecideScope
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.DisableJob
import me.ahoo.wow.api.schedule.EnableJob
import me.ahoo.wow.api.schedule.JobDisabled
import me.ahoo.wow.api.schedule.JobEnabled
import me.ahoo.wow.api.schedule.JobRescheduled
import me.ahoo.wow.api.schedule.JobRule
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.JobTicked
import me.ahoo.wow.api.schedule.RescheduleJob
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.TickJob
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.builtInAggregate
import me.ahoo.wow.spi.log.Partitioner

/**
 * A job of an [me.ahoo.wow.api.annotation.OnSchedule] handler: its [name], its default [rule] (the
 * annotation's, overridden by the host's `wow.schedules.<name>.*`) and its [scope].
 */
@Poko
class ScheduleJob @InternalWowApi constructor(
    val name: String,
    val rule: ScheduleRule.Cron,
    val scope: JobScope = JobScope.SYSTEM,
) {
    init {
        require(ScheduleJobs.isJobName(name)) { "Job \"$name\" is named with letters, digits, '_' and '-' only." }
        ScheduleSlots.validate(rule)
    }

    /** This ScheduleJob with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        name: String = this.name,
        rule: ScheduleRule.Cron = this.rule,
        scope: JobScope = this.scope,
    ): ScheduleJob = ScheduleJob(name, rule, scope)

    companion object {
        /** A ScheduleJob of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(name: String, rule: ScheduleRule.Cron, scope: JobScope = JobScope.SYSTEM): ScheduleJob =
            ScheduleJob(name, rule, scope)
    }
}

/**
 * The state of one job instance, the aggregate `<context>.schedule`: the [job] it runs, by [rule], whose own part is
 * [override] (null: the job's default); whether it is [enabled], and, disabled, whether an operator's disable [held]
 * it ([JobDisabled.held]); the log [partition] of a [JobScope.SHARDED] job's
 * instance; and the last tick: the [timer] and [slot] it ran, due at [due], with how many [ticks] and how many slots
 * [skipped] in all (summing each tick's [JobTicked.skipped], which stops at [JobTicked.MAX_SKIPPED], so a total below
 * [JobTicked.MAX_SKIPPED] is exact while a total at or above it may be a lower bound — check [JobTicked] events to tell
 * which ticks reached the bound). Only the job aggregate's own evolve functions change it: a test reads it
 * (`ScheduleSpec.instanceOf`) but cannot set it.
 */
class JobState {
    var job: String? = null
        internal set
    var rule: ScheduleRule.Cron? = null
        internal set
    var override: JobRule? = null
        internal set
    var enabled: Boolean = false
        internal set
    var held: Boolean = false
        internal set
    var partition: Int? = null
        internal set
    var timer: String? = null
        internal set
    var slot: Long = 0
        internal set
    var due: Long? = null
        internal set
    var ticks: Long = 0
        internal set
    var skipped: Long = 0
        internal set
}

/**
 * A [JobState] of the given facts, for Wow's own modules that stand for the job aggregate without running it (the test
 * DSL's `whenTick`): only the aggregate's evolve functions set a state's facts otherwise.
 */
@InternalWowApi
fun jobStateOf(
    job: String,
    rule: ScheduleRule.Cron? = null,
    enabled: Boolean = false,
    partition: Int? = null,
    slot: Long = 0,
    due: Long? = null,
): JobState = JobState().also {
    it.job = job
    it.rule = rule
    it.enabled = enabled
    it.partition = partition
    it.slot = slot
    it.due = due
}

/**
 * The built-in aggregate that keeps a context's jobs: `<context>.schedule`, one instance per job in its tenant (the
 * default tenant for a [JobScope.SYSTEM] job), whose id is the job's name, or, for a [JobScope.SHARDED] job, one per
 * log partition in the default tenant ([shardRef]): [instanceIds] are a job's instances' ids. It belongs to its tenant
 * (no owner), has no lifecycle commands, and decides:
 *
 * - `wow.schedule.EnableJob(job, rule?)`: creates the instance or enables it again, with the job's default rule under its
 *   own override (the command's, else the one it kept); unchanged, nothing. It schedules its own `wow.schedule.TickJob`
 *   under the key `tick` by that rule, so the firing loop of the partition's owner sends it each slot. The host's own
 *   (sent as `system:schedule` as it brings its jobs in line) enables no instance an operator's disable holds.
 * - `wow.schedule.RescheduleJob(rule?)`: an enabled instance's own override, null to follow the default again.
 * - `wow.schedule.DisableJob`: cancels the schedule. An operator's is held ([JobDisabled.held]), also over the host's
 *   disable of an instance; the host's own disables an enabled instance alone, keeping an operator's.
 * - `wow.schedule.TickJob`, sent by the schedule: commits `wow.schedule.JobTicked(slot)` when the slot is newer than the last one it
 *   ran, of the same timer or a later one; an older or repeated slot, or a disabled instance, changes nothing. The tick
 *   also reschedules an instance whose rule is no longer its job's default under its override: one that did not
 *   override a part follows a change of the default from its next tick. A tick of a [JobScope.SHARDED] job the node
 *   no longer has disables the instance (the next node that declares it enables it again on partition acquisition); a
 *   tick of an unknown non-sharded job commits nothing and fails with [UnknownScheduleJobException] so the instance
 *   stays enabled across rollbacks and rolling upgrades (#10420).
 *
 * An Enable that names an unknown job, a job of another scope (a SYSTEM or a SHARDED job outside the default tenant),
 * another instance's id, or an invalid rule, and a Reschedule of an instance that is not enabled, are rejected with
 * [FrameworkCodes.SCHEDULE_JOB_INVALID].
 */
@InternalWowApi
object ScheduleJobModel {

    /** The model of [context]'s job aggregate, deciding for [jobs]. */
    @JvmStatic
    fun model(context: String, jobs: Collection<ScheduleJob>): AggregateModel<JobState> {
        val byName = jobs.associateBy { it.name }
        require(byName.size == jobs.size) { "Context $context has two jobs of one name." }
        return builtInAggregate<JobState>(context, ScheduleJobs.AGGREGATE) {
            initial { JobState() }
            lifecycle()
            ownership(Ownership.TENANT)
            decide<EnableJob>(Creation.ALLOWED, ScheduleJobs.ENABLE_JOB) { state, body -> enable(byName, state, body) }
            decide<RescheduleJob>(name = ScheduleJobs.RESCHEDULE_JOB) { state, body -> reschedule(byName, state, body) }
            decide<DisableJob>(name = ScheduleJobs.DISABLE_JOB) { state, _ -> disable(state) }
            decide<TickJob>(name = ScheduleJobs.TICK_JOB) { state, _ -> tick(byName, state) }
            evolve<JobEnabled>(ScheduleJobs.JOB_ENABLED) { event ->
                job = event.job
                rule = event.rule
                override = event.override
                partition = event.partition
                enabled = true
                held = false
            }
            evolve<JobRescheduled>(ScheduleJobs.JOB_RESCHEDULED) { event ->
                rule = event.rule
                override = event.override
            }
            evolve<JobDisabled>(ScheduleJobs.JOB_DISABLED) { event ->
                enabled = false
                held = event.held
            }
            evolve<JobTicked>(ScheduleJobs.JOB_TICKED) { event ->
                timer = event.timer
                slot = event.slot
                due = event.due
                ticks++
                skipped += event.skipped
            }
        }
    }

    /** The instance of [job] in [tenantId] of [context]: its id is the job's name. */
    @JvmStatic
    fun refOf(context: String, job: String, tenantId: String = Caller.DEFAULT_TENANT): AggregateRef =
        ScheduleJobs.typeOf(context).ref(tenantId, job)

    /**
     * The instance of the [JobScope.SHARDED] [job] of [context] for the log partition [partition] of [partitions]: the
     * first id `<job>~<partition>~<n>` that lies in that partition, so its ticks run on the partition's owner.
     */
    @JvmStatic
    fun shardRef(context: String, job: String, partition: Int, partitions: Int): AggregateRef {
        require(partition in 0 until partitions) { "Partition $partition is not one of $partitions." }
        return generateSequence(0) { it + 1 }
            .map { refOf(context, "$job~$partition~$it") }
            .first { Partitioner.partitionOf(it, partitions) == partition }
    }

    /**
     * The ids of [job]'s instances in [context], whose log has [partitions] partitions: its name, in each tenant, or,
     * for a [JobScope.SHARDED] job, its instance's id in each partition ([shardRef]). Its subscription reads these
     * aggregates alone.
     */
    @JvmStatic
    fun instanceIds(context: String, job: ScheduleJob, partitions: Int): Set<String> =
        if (job.scope == JobScope.SHARDED) {
            (0 until partitions).mapTo(LinkedHashSet()) { shardRef(context, job.name, it, partitions).id }
        } else {
            setOf(job.name)
        }

    /**
     * The id of the manual run [run] of the job instance [instance]: what a run on demand is recorded under, the entry
     * it parks included. `@` is in no job's name.
     */
    @JvmStatic
    fun manualRunId(instance: String, run: String): String = "$instance$MANUAL_RUN$run"

    /** The job instance's id [id] is of: what a [manualRunId] is a run of, [id] itself for any other. */
    @JvmStatic
    fun jobOf(id: String): String = id.substringBefore(MANUAL_RUN)

    /** The partition named by a [JobScope.SHARDED] instance's id `<job>~<partition>~<n>`, or null when [id] is not one. */
    @JvmStatic
    fun shardPartitionOf(job: String, id: String): Int? {
        val prefix = "$job~"
        if (!id.startsWith(prefix)) return null
        val rest = id.substring(prefix.length)
        val tilde = rest.indexOf('~')
        if (tilde <= 0 || tilde == rest.lastIndex || rest.indexOf('~', tilde + 1) >= 0) return null
        val partition = rest.substring(0, tilde).toIntOrNull()?.takeIf { it >= 0 } ?: return null
        rest.substring(tilde + 1).toIntOrNull()?.takeIf { it >= 0 } ?: return null
        return partition
    }

    /** Why [job] cannot run by [override]; null when it can. */
    @JvmStatic
    fun ruleError(job: ScheduleJob, override: JobRule): String? =
        ruleOf(job, override, fires = true).exceptionOrNull()?.message

    private fun DecideScope.enable(jobs: Map<String, ScheduleJob>, state: JobState, body: EnableJob): Decision {
        val job = jobs[body.job] ?: return invalid("No job ${body.job} in ${command.ref.type.context}.")
        problemOf(job, command.ref, state)?.let { return invalid(it) }
        if (bringsInLine && !state.enabled && state.held) {
            // An operator disabled it: the host's bringing-in-line leaves it so (#7361).
            return Decision.NoOp
        }
        val override = body.rule ?: state.override
        // A rule the command carries comes in new; the instance's stored override is read as it was stored.
        val rule = ruleOf(job, override, fires = body.rule != null).getOrElse {
            return invalid("Job ${job.name} cannot run by $override: ${it.message}")
        }
        if (state.enabled && state.rule == rule && state.override == override) {
            return Decision.NoOp
        }
        val partition = if (job.scope == JobScope.SHARDED) shardPartitionOf(job.name, command.ref.id) else null
        schedule(ScheduleJobs.TICK_KEY, rule, TickJob())
        return Decision.events(JobEnabled(job.name, rule, override, partition))
    }

    /** Why [body] cannot enable [job] on the instance [ref] in [state]; null when it can. */
    private fun problemOf(job: ScheduleJob, ref: AggregateRef, state: JobState): String? = when {
        job.scope != JobScope.TENANT && ref.tenantId != Caller.DEFAULT_TENANT ->
            "Job ${job.name} is a ${job.scope} job: its instance is in the default tenant, not ${ref.tenantId}."

        state.job != null && state.job != job.name -> "Instance ${ref.id} runs the job ${state.job}, not ${job.name}."
        job.scope == JobScope.SHARDED -> if (shardPartitionOf(job.name, ref.id) == null) {
            "Instance ${ref.id} is not a shard instance of ${job.name}."
        } else {
            null
        }

        ref.id != job.name -> "The instance of job ${job.name} has the id ${job.name}, not ${ref.id}."
        else -> null
    }

    private fun DecideScope.reschedule(jobs: Map<String, ScheduleJob>, state: JobState, body: RescheduleJob): Decision {
        if (!state.enabled) {
            return invalid("The instance ${command.ref.id} is not enabled: enable it first.")
        }
        val job = jobs[state.job] ?: return invalid("No job ${state.job} in ${command.ref.type.context}.")
        val rule = ruleOf(job, body.rule, fires = body.rule != null).getOrElse {
            return invalid("Job ${job.name} cannot run by ${body.rule}: ${it.message}")
        }
        if (state.rule == rule && state.override == body.rule) {
            return Decision.NoOp
        }
        schedule(ScheduleJobs.TICK_KEY, rule, TickJob())
        return Decision.events(JobRescheduled(rule, body.rule))
    }

    private fun DecideScope.disable(state: JobState): Decision {
        val held = !bringsInLine
        if (!state.enabled) {
            // Disabled already: an operator's disable over the host's is recorded, so the host's enable keeps it so.
            return if (held && !state.held) Decision.events(JobDisabled(held = true)) else Decision.NoOp
        }
        cancelSchedule(ScheduleJobs.TICK_KEY)
        return Decision.events(JobDisabled(held))
    }

    /**
     * Whether the command is the host's own bringing-in-line of its jobs, which a node sends as the schedule component
     * (`system:schedule`) as it acquires the instance's partition: its enable leaves an instance an operator disabled
     * so, and its disable is not held. A command a job's own handler derives keeps the tick's operator, the same, so it
     * disables as the host does.
     */
    private val DecideScope.bringsInLine: Boolean
        get() = command.operator?.id == SYNC_OPERATOR

    private fun DecideScope.tick(jobs: Map<String, ScheduleJob>, state: JobState): Decision {
        val slot = command.schedule ?: return invalid("A tick is sent by the instance's schedule.")
        if (!state.enabled || !isNewer(state, slot.timer, slot.slot)) {
            return Decision.NoOp
        }
        val job = jobs[state.job]
        if (job == null) {
            if (state.partition != null) {
                cancelSchedule(ScheduleJobs.TICK_KEY)
                return Decision.events(JobDisabled())
            }
            throw UnknownScheduleJobException(command.ref, checkNotNull(state.job))
        }
        val ticked = JobTicked(slot.timer, slot.slot, slot.due, slot.skipped)
        val rule = ruleOf(job, state.override, fires = false).getOrNull()
        if (rule == null || rule == state.rule) {
            return Decision.events(ticked)
        }
        schedule(ScheduleJobs.TICK_KEY, rule, TickJob())
        return Decision.events(ticked, JobRescheduled(rule, state.override))
    }

    /**
     * Whether the [slot] of [timer] is newer than the instance's last tick: a later slot of the same timer, or a slot
     * of a timer set at a later version (a reschedule), whose id ends with `@version`.
     */
    private fun isNewer(state: JobState, timer: String, slot: Long): Boolean {
        val last = state.timer ?: return true
        if (last == timer) {
            return slot > state.slot
        }
        return versionOf(timer) > versionOf(last)
    }

    private fun versionOf(timer: String): Long = timer.substringAfterLast('@').toLongOrNull() ?: 0

    /**
     * [job]'s default rule under [override], or a failure saying why that rule cannot run: unreadable, or, when it
     * [fires] (a rule a command carries), naming no time that ever comes ([ScheduleSlots.requireFires]).
     */
    private fun ruleOf(job: ScheduleJob, override: JobRule?, fires: Boolean): Result<ScheduleRule.Cron> = runCatching {
        val rule = override?.over(job.rule) ?: job.rule
        rule.also { if (fires) ScheduleSlots.requireFires(it) else ScheduleSlots.validate(it) }
    }

    /** What sets a manual run's id apart from its instance's. */
    private const val MANUAL_RUN = "@manual-"

    /** The operator id of the host's own job commands. */
    private val SYNC_OPERATOR = Operator.system(ScheduleJobs.COMPONENT).id

    private fun invalid(message: String): Decision = Decision.Rejected(
        Rejection(FrameworkCodes.SCHEDULE_JOB_INVALID, message)
    )
}
