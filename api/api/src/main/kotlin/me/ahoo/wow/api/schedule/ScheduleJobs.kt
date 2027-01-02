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

package me.ahoo.wow.api.schedule

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import java.time.Instant
import java.time.ZoneId
import java.util.Collections
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.toKotlinDuration
import java.time.Duration as JavaDuration

/**
 * Who a job of [me.ahoo.wow.api.annotation.OnSchedule] runs for.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
enum class JobScope {
    /** One instance for the service, in the default tenant, enabled by the node that owns its partition. */
    SYSTEM,

    /**
     * One instance per tenant, created by the system command `wow.schedule.EnableJob` in that tenant, each tenant free to
     * override the rule and its time zone.
     */
    TENANT,

    /**
     * One instance per log partition, in the default tenant, enabled by the partition's owner, which runs its own
     * partition's instance, for that partition's aggregates, so each slot ticks exactly once per partition
     * ([ScheduleTick.partition]).
     */
    SHARDED,
}

/**
 * An instance's own rule of a job: each part that is null follows the job's default (the host's
 * `wow.schedules.<job>.*`, else the annotation), so a tenant may keep the default [cron] in its own [timeZone].
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@Poko
class JobRule @InternalWowApi constructor(
    val cron: String? = null,
    /**
     * The time zone, an IANA region such as `Asia/Shanghai` or an offset such as `+08:00`; `null` keeps the default
     * rule's ([over]). This null is not UTC: it is whichever zone the default reads its cron in.
     */
    val timeZone: String? = null,
    val misfire: Misfire? = null,
) {
    init {
        require(cron == null || cron.isNotBlank()) { "A job rule's cron is not blank." }
        require(timeZone == null || timeZone.isNotBlank()) { "A job rule's time zone is not blank." }
    }

    /** The rule this one makes of [default]: each part it does not set is the default's. */
    fun over(default: ScheduleRule.Cron): ScheduleRule.Cron =
        ScheduleRule.Cron(cron ?: default.expression, timeZone ?: default.timeZone, misfire ?: default.misfire)

    companion object {
        /** A JobRule of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(cron: String? = null, timeZone: String? = null, misfire: Misfire? = null): JobRule =
            JobRule(cron, timeZone, misfire)
    }
}

/**
 * The system command `wow.schedule.EnableJob`: creates, or enables again, the job [job] it is sent to, addressed on
 * the aggregate `<context>.schedule` by the job's name in its tenant (for a [JobScope.SHARDED] job, the host applies
 * it to every partition's instance). [rule] overrides the job's default rule (null keeps the instance's own override,
 * if any).
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@Poko
class EnableJob @InternalWowApi constructor(val job: String, val rule: JobRule? = null) {
    init {
        require(job.isNotBlank()) { "A job has a name." }
    }

    companion object {
        /** An EnableJob of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(job: String, rule: JobRule? = null): EnableJob = EnableJob(job, rule)
    }
}

/**
 * The system command `wow.schedule.RescheduleJob`: overrides the rule of the job instance it is sent to
 * with [rule]; null follows the job's default again.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@Poko
class RescheduleJob @InternalWowApi constructor(val rule: JobRule? = null) {
    companion object {
        /** A RescheduleJob of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(rule: JobRule? = null): RescheduleJob = RescheduleJob(rule)
    }
}

/**
 * The system command `wow.schedule.DisableJob`: stops the job instance it is sent to.
 *
 * Fields may be added, each a constructor parameter with a default. It has no companion object on purpose:
 * with one, a bare `DisableJob` would compile as that object, a value equal to no DisableJob, and as a `when`
 * branch too; without one the compiler refuses it and names each place to write `DisableJob()`.
 */
class DisableJob {
    override fun equals(other: Any?): Boolean = this === other || other is DisableJob

    override fun hashCode(): Int = javaClass.hashCode()

    override fun toString(): String = "DisableJob"
}

/**
 * The system command `wow.schedule.TickJob`: the schedule of a job instance is due; the slot is the
 * command's [ScheduleContext]. Only a slot newer than the last one ticks.
 *
 * Fields may be added, each a constructor parameter with a default. It has no companion object on purpose:
 * with one, a bare `TickJob` would compile as that object, a value equal to no TickJob, and as a `when`
 * branch too; without one the compiler refuses it and names each place to write `TickJob()`.
 */
class TickJob {
    override fun equals(other: Any?): Boolean = this === other || other is TickJob

    override fun hashCode(): Int = javaClass.hashCode()

    override fun toString(): String = "TickJob"
}

/**
 * The system event `wow.schedule.JobEnabled`: the instance of [job] runs by [rule], [override] its own part of it.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@Poko
class JobEnabled @InternalWowApi constructor(
    val job: String,
    val rule: ScheduleRule.Cron,
    val override: JobRule? = null,
    val partition: Int? = null,
) {
    companion object {
        /** A JobEnabled of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(job: String, rule: ScheduleRule.Cron, override: JobRule? = null, partition: Int? = null): JobEnabled =
            JobEnabled(job, rule, override, partition)
    }
}

/**
 * The system event `wow.schedule.JobRescheduled`: the instance runs by [rule] from now on, [override] its own part of it.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@Poko
class JobRescheduled @InternalWowApi constructor(val rule: ScheduleRule.Cron, val override: JobRule? = null) {
    companion object {
        /** A JobRescheduled of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(rule: ScheduleRule.Cron, override: JobRule? = null): JobRescheduled = JobRescheduled(rule, override)
    }
}

/**
 * The system event `wow.schedule.JobDisabled`: the instance does not run until it is enabled again.
 *
 * A [held] disable is an operator's, any `wow.schedule.DisableJob` but the host's own: it lasts until an enable that is
 * not the host's bringing-in-line of its jobs, so no start of a node, and no `wow.schedules.<job>.enabled: true`,
 * enables the instance again. One not held is the host's: the configuration's (`enabled: false`), or that of a
 * [JobScope.SHARDED] job the node no longer runs; the host enables the instance again once it brings it in line with
 * the job enabled. A JobDisabled stored before [held] existed reads as not held.
 *
 * Fields may be added, each a constructor parameter with a default. It has no companion object on purpose:
 * with one, a bare `JobDisabled` would compile as that object, a value equal to no JobDisabled, and as a `when`
 * branch too; without one the compiler refuses it and names each place to write `JobDisabled()`.
 */
@Poko
class JobDisabled(val held: Boolean = false)

/**
 * The system event `wow.schedule.JobTicked`: the instance ran the [slot] of its [timer], due at [due], after [skipped]
 * slots the schedule coalesced (exact below [MAX_SKIPPED]; a value equal to [MAX_SKIPPED] means at least that many
 * slots were skipped). Its fields are in [ScheduleContext]'s order: slot, due, skipped.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@Poko
class JobTicked @InternalWowApi constructor(val timer: String, val slot: Long, val due: Long, val skipped: Long) {
    companion object {
        /**
         * The bound at which missed-slot counting stops for one tick: counts below it are exact, and a [skipped] value
         * equal to [MAX_SKIPPED] means at least that many slots were skipped.
         */
        const val MAX_SKIPPED: Long = ScheduleContext.MAX_SKIPPED

        /** A JobTicked of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        fun of(timer: String, slot: Long, due: Long, skipped: Long): JobTicked = JobTicked(timer, slot, due, skipped)
    }
}

/**
 * How a [ScheduleTick] reached an [me.ahoo.wow.api.annotation.OnSchedule] handler.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
enum class TickOrigin {
    /** A live scheduled tick committed by the job's schedule and handled on its normal delivery. */
    LIVE,

    /**
     * A previously committed tick replayed to the handler — for example, when a parked job instance is retried
     * (unparked) or when a subscription catches up over historical ticks committed before it opened.
     */
    REPLAYED,

    /** A tick triggered on demand by an operator through `wow.schedule.RunJob` (`/wow/ops/schedules/.../run-job`). */
    MANUAL,
}

/**
 * What an [me.ahoo.wow.api.annotation.OnSchedule] handler receives: the [tenantId] of the instance
 * (the default tenant for a [JobScope.SYSTEM] or a [JobScope.SHARDED] job), the [job], the [slot] that was due at [due]
 * (epoch milliseconds), how many slots before it were [skipped] (coalesced, none by default; exact below [MAX_SKIPPED],
 * while a value equal to [MAX_SKIPPED] means at least that many slots were skipped), for a
 * [JobScope.SHARDED] job the log [partition] whose aggregates this tick is for, and the tick's [origin] (live,
 * replayed, or manually triggered). A slot counts from 1. The slot's fields are in [ScheduleContext]'s order: slot,
 * due, skipped.
 *
 * [aggregateIds] are the ids a manual `run-job` is scoped to, never empty: non-null only for such a run, null for a
 * live or a replayed tick and for a manual run without that filter. A handler that applies them to its source queries
 * says so with [me.ahoo.wow.api.subscribe.SagaContext.aggregateIdsHandled]; otherwise the run keeps only the commands
 * that target one of them.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@Poko
class ScheduleTick @InternalWowApi constructor(
    val tenantId: String,
    val job: String,
    val slot: Long,
    val due: Long,
    val skipped: Long = 0,
    val partition: Int? = null,
    val origin: TickOrigin = TickOrigin.LIVE,
    @ExperimentalWowApi
    val aggregateIds: Set<String>? = null,
) {
    init {
        require(slot >= 1) { "A tick's slot counts from 1, not $slot." }
        require(due >= 0) { "A tick is due at an epoch millisecond, not $due." }
        require(skipped >= 0) { "A tick skips no slot or some, not $skipped." }
        if (aggregateIds != null) {
            require(aggregateIds.isNotEmpty()) { "A tick scoped to aggregate ids names at least one." }
            require(aggregateIds.all { it.isNotBlank() }) { "A tick's aggregate ids are not blank." }
        }
    }

    /** Whether this tick was triggered on demand by an operator ([TickOrigin.MANUAL]). */
    val isManual: Boolean get() = origin == TickOrigin.MANUAL

    /** Whether this tick was replayed from a previously committed tick ([TickOrigin.REPLAYED]). */
    val isReplayed: Boolean get() = origin == TickOrigin.REPLAYED

    /**
     * How late this tick is at [now] (epoch milliseconds, defaulting to [System.currentTimeMillis]): `(now - due)`
     * clamped to [Duration.ZERO] when [now] is at or before [due].
     */
    fun age(now: Long = System.currentTimeMillis()): Duration = (now - due).coerceAtLeast(0L).milliseconds

    /**
     * Whether this tick is older than [maxLateness] at [now] (epoch milliseconds, defaulting to
     * [System.currentTimeMillis]).
     *
     * A [TickOrigin.MANUAL] tick is never considered stale unless [includeManual] is true, so operators can trigger
     * historical slots on demand without tripping a freshness guard.
     */
    fun isStale(
        maxLateness: Duration,
        now: Long = System.currentTimeMillis(),
        includeManual: Boolean = false,
    ): Boolean {
        require(!maxLateness.isNegative()) { "A freshness guard's maxLateness is not negative, not $maxLateness." }
        if (isManual && !includeManual) {
            return false
        }
        return age(now) > maxLateness
    }

    /** [isStale] taking a [java.time.Duration]. */
    @JvmOverloads
    fun isStale(
        maxLateness: JavaDuration,
        now: Long = System.currentTimeMillis(),
        includeManual: Boolean = false,
    ): Boolean = isStale(maxLateness.toKotlinDuration(), now, includeManual)

    /**
     * Whether this tick's [due] time falls on the same calendar date as [now] (epoch milliseconds, defaulting to
     * [System.currentTimeMillis]) in [zone].
     */
    @JvmOverloads
    fun isSameDay(zone: ZoneId, now: Long = System.currentTimeMillis()): Boolean =
        Instant.ofEpochMilli(due).atZone(zone).toLocalDate() == Instant.ofEpochMilli(now).atZone(zone).toLocalDate()

    /**
     * A copy of this tick scoped to [aggregateIds] (non-empty, non-blank), defensively copied: for tests exercising
     * `@OnSchedule` handlers that read [aggregateIds].
     */
    @ExperimentalWowApi
    fun withAggregateIds(aggregateIds: Set<String>): ScheduleTick = ScheduleTick(
        tenantId = tenantId,
        job = job,
        slot = slot,
        due = due,
        skipped = skipped,
        partition = partition,
        origin = origin,
        aggregateIds = Collections.unmodifiableSet(LinkedHashSet(aggregateIds)),
    )

    companion object {
        /**
         * The bound at which missed-slot counting stops for one tick: counts below it are exact, and a [skipped] value
         * equal to [MAX_SKIPPED] means at least that many slots were skipped.
         */
        const val MAX_SKIPPED: Long = ScheduleContext.MAX_SKIPPED

        /** A ScheduleTick of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(
            tenantId: String,
            job: String,
            slot: Long,
            due: Long,
            skipped: Long = 0,
            partition: Int? = null,
            origin: TickOrigin = TickOrigin.LIVE,
        ): ScheduleTick = ScheduleTick(
            tenantId,
            job,
            slot,
            due,
            skipped,
            partition,
            origin,
        )
    }
}

/** The names of the job aggregate, its system commands and events. */
object ScheduleJobs {
    /** The name of the built-in aggregate that keeps a context's jobs: `<context>.schedule`. */
    const val AGGREGATE: String = "schedule"

    /** The key of an instance's own schedule, which sends it [TICK_JOB]. */
    const val TICK_KEY: String = "tick"

    /** The component the commands of a job run as: `system:schedule`. */
    const val COMPONENT: String = "schedule"

    const val ENABLE_JOB: String = "wow.schedule.EnableJob"
    const val RESCHEDULE_JOB: String = "wow.schedule.RescheduleJob"
    const val DISABLE_JOB: String = "wow.schedule.DisableJob"
    const val TICK_JOB: String = "wow.schedule.TickJob"

    /**
     * The operational action an immediate manual run of an `@OnSchedule` job is authorized as: no command of the
     * job aggregate is committed; the node runs each handler bound to the job once and returns the derived commands'
     * outcomes.
     */
    @ExperimentalWowApi
    const val RUN_JOB: String = "wow.schedule.RunJob"
    const val JOB_ENABLED: String = "wow.schedule.JobEnabled"
    const val JOB_RESCHEDULED: String = "wow.schedule.JobRescheduled"
    const val JOB_DISABLED: String = "wow.schedule.JobDisabled"
    const val JOB_TICKED: String = "wow.schedule.JobTicked"

    /** Internal header carrying the derived [TickOrigin] during schedule tick dispatch. */
    @InternalWowApi
    const val TICK_ORIGIN: String = "wow.schedule.tick-origin"

    /**
     * Internal header carrying the [ScheduleTick.aggregateIds] of a scoped manual run during schedule tick dispatch,
     * written by [encodeAggregateIds].
     */
    @InternalWowApi
    const val AGGREGATE_IDS: String = "wow.schedule.aggregate-ids"

    /** The job system commands, by their names. */
    @InternalWowApi
    @JvmField
    val COMMANDS: Map<String, Class<*>> = mapOf(
        ENABLE_JOB to EnableJob::class.java,
        RESCHEDULE_JOB to RescheduleJob::class.java,
        DISABLE_JOB to DisableJob::class.java,
        TICK_JOB to TickJob::class.java,
    )

    /** The job system events, by their names. */
    @InternalWowApi
    @JvmField
    val EVENTS: Map<String, Class<*>> = mapOf(
        JOB_ENABLED to JobEnabled::class.java,
        JOB_RESCHEDULED to JobRescheduled::class.java,
        JOB_DISABLED to JobDisabled::class.java,
        JOB_TICKED to JobTicked::class.java,
    )

    private val NAMES: Map<Class<*>, String> = (COMMANDS + EVENTS).entries.associate { (name, type) -> type to name }

    /** The system name of [type], a job command or event, or null when it is neither. */
    @InternalWowApi
    @JvmStatic
    fun nameOf(type: Class<*>): String? = NAMES[type]

    /** The job aggregate of [context]. */
    @JvmStatic
    fun typeOf(context: String): AggregateType = AggregateType(context, AGGREGATE)

    /** Whether [name] is a job's: letters, digits, `_` and `-`. */
    @InternalWowApi
    @JvmStatic
    fun isJobName(name: String): Boolean = JOB_NAME.matches(name)

    /**
     * The [AGGREGATE_IDS] header of [ids], in their order: each id behind its length, `<length>:<id>`, such as
     * `3:a,b3:c:d`, so an id of any characters reads back as it was ([decodeAggregateIds]).
     */
    @InternalWowApi
    @JvmStatic
    fun encodeAggregateIds(ids: Set<String>): String {
        require(ids.isNotEmpty()) { "A run scoped to aggregate ids names at least one." }
        require(ids.all { it.isNotBlank() }) { "A run's aggregate ids are not blank." }
        return ids.joinToString("") { "${it.length}:$it" }
    }

    /** The ids [encodeAggregateIds] wrote as [raw], in their order, or null when [raw] is empty or malformed. */
    @InternalWowApi
    @JvmStatic
    fun decodeAggregateIds(raw: String): Set<String>? {
        val ids = LinkedHashSet<String>()
        var pos = 0
        while (pos < raw.length) {
            val colon = raw.indexOf(':', pos)
            if (colon <= pos) return null
            val length = raw.substring(pos, colon).toIntOrNull()
            val start = colon + 1
            // Compared with what is left, not added to start: a length near Int.MAX_VALUE does not overflow.
            if (length == null || length <= 0 || length > raw.length - start) return null
            val id = raw.substring(start, start + length)
            if (id.isBlank()) return null
            ids += id
            pos = start + length
        }
        return if (ids.isEmpty()) null else Collections.unmodifiableSet(ids)
    }

    private val JOB_NAME = Regex("[A-Za-z0-9_-]+")
}
