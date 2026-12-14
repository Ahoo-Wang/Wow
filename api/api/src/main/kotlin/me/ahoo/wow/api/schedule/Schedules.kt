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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.decide.requireUse
import me.ahoo.wow.api.query.annotation.QueryDuration
import me.ahoo.wow.api.query.annotation.QueryTemporal
import tools.jackson.databind.node.ObjectNode
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kotlin.time.Duration

/**
 * When a schedule is due: [At] an instant, [After] a delay counted from the commit that sets it, or
 * by a [Cron] expression. A schedule is an aggregate's, under a key: set again, it is replaced; cancelled, it is gone.
 *
 * Kinds may be added, each read by every node before one writes it, in two steps as [Misfire]'s cases are, so a `when`
 * over them keeps an `else` branch; [firstDue] answers for any kind.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
sealed interface ScheduleRule {
    /**
     * The first time the schedule is due, in epoch milliseconds, when it is set by a commit at [commitTime]; null when
     * the rule is evaluated by the runtime, as a [Cron] rule is.
     */
    fun firstDue(commitTime: Long): Long?

    /**
     * Why this rule cannot run, or null when it can. For a [Cron] rule: an expression that does not parse, a time zone
     * that is not known on this JVM, or a rule that names no time that ever comes. A domain that builds a rule from
     * input checks it before scheduling so an invalid rule becomes a domain rejection rather than a handler failure.
     */
    fun problem(): String? = null

    /**
     * Due once, at [epochMillis].
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    class At @InternalWowApi constructor(
        @get:QueryTemporal(unit = TimeUnit.MILLISECONDS)
        val epochMillis: Long,
    ) : ScheduleRule {
        override fun firstDue(commitTime: Long): Long = epochMillis

        override fun equals(other: Any?): Boolean =
            this === other || other is At && valueFields() == other.valueFields()

        override fun hashCode(): Int = valueFields().hashCode()

        override fun toString(): String = "At(epochMillis=$epochMillis)"

        private fun valueFields(): List<Any?> = listOf(epochMillis)

        companion object {
            /** An At of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            fun of(epochMillis: Long): At = At(epochMillis)
        }
    }

    /**
     * Due once, [millis] after the commit that sets it.
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    class After @InternalWowApi constructor(
        @get:QueryDuration(TimeUnit.MILLISECONDS)
        val millis: Long,
    ) : ScheduleRule {
        init {
            requireUse(millis >= 0) { "A schedule is not due before the commit that sets it." }
        }

        override fun firstDue(commitTime: Long): Long =
            if (commitTime > Long.MAX_VALUE - millis) Long.MAX_VALUE else commitTime + millis

        override fun equals(other: Any?): Boolean =
            this === other || other is After && valueFields() == other.valueFields()

        override fun hashCode(): Int = valueFields().hashCode()

        override fun toString(): String = "After(millis=$millis)"

        private fun valueFields(): List<Any?> = listOf(millis)

        companion object {
            /** An After of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            fun of(millis: Long): After = After(millis)
        }
    }

    /**
     * Due at each time [expression] names, read in [timeZone], six fields as Spring's
     * `CronExpression` reads them; a time missed while no node fired it is handled as [misfire] says.
     * The runtime evaluates it: the first slot is the first time after the commit that sets it, and each next one the
     * first time after the slot before it.
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    class Cron @InternalWowApi constructor(
        val expression: String,
        /**
         * The time zone, an IANA region such as `Asia/Shanghai` or an offset such as `+08:00`; UTC by default, never
         * the server's own zone.
         */
        val timeZone: String = UTC,
        val misfire: Misfire = Misfire.COALESCE,
    ) : ScheduleRule {
        init {
            requireUse(expression.isNotBlank()) { "A cron rule needs an expression." }
            requireUse(timeZone.isNotBlank()) { "A cron rule needs a time zone." }
        }

        override fun firstDue(commitTime: Long): Long? = null

        override fun problem(): String? = problem(expression, timeZone)

        /** This Cron with the given fields replaced: Wow's own copy, left out of the ABI. */
        @InternalWowApi
        fun copyWith(
            expression: String = this.expression,
            timeZone: String = this.timeZone,
            misfire: Misfire = this.misfire,
        ): Cron = Cron(expression, timeZone, misfire)

        override fun equals(other: Any?): Boolean =
            this === other || other is Cron && valueFields() == other.valueFields()

        override fun hashCode(): Int = valueFields().hashCode()

        override fun toString(): String = "Cron(expression=$expression, timeZone=$timeZone, misfire=$misfire)"

        private fun valueFields(): List<Any?> = listOf(expression, timeZone, misfire)

        companion object {
            /** A Cron of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            @JvmOverloads
            fun of(expression: String, timeZone: String = UTC, misfire: Misfire = Misfire.COALESCE): Cron =
                Cron(expression, timeZone, misfire)

            /**
             * Why a cron [expression] in [timeZone] cannot run: blank, unparseable, an unknown [timeZone], or naming no
             * time that ever comes; null when it can run. A domain checks a rule from input with this (or [problem])
             * before calling `schedule(...)` so an invalid rule becomes a domain rejection rather than a 500 (#8922).
             */
            @JvmStatic
            @JvmOverloads
            fun problem(expression: String, timeZone: String = UTC): String? {
                if (expression.isBlank()) {
                    return "A cron rule needs an expression."
                }
                if (timeZone.isBlank()) {
                    return "A cron rule needs a time zone."
                }
                val parsed = try {
                    CronExpression.parse(expression)
                } catch (invalid: IllegalArgumentException) {
                    return invalid.message
                }
                val zone = try {
                    ZoneId.of(timeZone)
                } catch (invalid: DateTimeException) {
                    return "\"$timeZone\" is not a time zone: ${invalid.message}"
                }
                return if (parsed.next(Instant.EPOCH, zone) == null) {
                    "\"$expression\" in $timeZone names no time that ever comes."
                } else {
                    null
                }
            }
        }
    }

    companion object {
        const val UTC: String = "UTC"

        /** Due once at [at]; an instant beyond epoch milliseconds is the first or the last of them. */
        @JvmStatic
        fun at(at: Instant): ScheduleRule = At(
            try {
                at.toEpochMilli()
            } catch (_: ArithmeticException) {
                if (at.isBefore(Instant.EPOCH)) Long.MIN_VALUE else Long.MAX_VALUE
            },
        )

        /** Due once, [after] the commit that sets it. */
        @JvmStatic
        fun after(after: Duration): ScheduleRule = After(after.inWholeMilliseconds)

        /** Due by the cron [expression] in [timeZone]; see [Cron]. */
        @JvmStatic
        fun cron(expression: String, timeZone: String = UTC, misfire: Misfire = Misfire.COALESCE): ScheduleRule =
            Cron(expression, timeZone, misfire)
    }
}

/**
 * What a recurring schedule does with the times it missed.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch. Each new case is read by every
 * node before one writes it, as a [ScheduleRule]'s kinds are, since a node that cannot read a rule cannot load the
 * aggregate that set it: a case is added in two steps. In the minor whose nodes first read it, an application cannot
 * name it, Kotlin sources by an opt-in error on the entry and `wow.schedules.<name>.misfire` by a refusal at start; the
 * next minor lifts both. So in a rollout between adjacent minors, and in a rollback one minor down, every node reads
 * what any node writes. Java sources are outside the guard, as they are outside the 10.0 source promise. The minor that
 * adds a case brings that marker and that refusal, with their tests.
 */
enum class Misfire {
    /** Fires the latest missed time only, and counts the others as skipped: the default. */
    COALESCE,

    /** Fires each missed time in turn. */
    CATCH_UP,
}

/**
 * The system command `wow.schedule.SetSchedule`: sets the schedule [key] of the aggregate it is sent to, to
 * send it the command of type [commandType] (`context.aggregate.Command`), [command] its body as a JSON object, as
 * [rule] says. Every aggregate decides it without user code, on an aggregate that exists; a saga derives it
 * ([me.ahoo.wow.api.subscribe.SagaContext.schedule]). A cron rule whose expression or time zone cannot be read, or that
 * names no time that ever comes, is rejected (`wow.command.invalid`), and nothing is committed.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
class SetSchedule @InternalWowApi constructor(
    val key: String,
    val rule: ScheduleRule,
    val commandType: String,
    val command: ObjectNode,
) {
    init {
        requireUse(key.isNotBlank()) { "A schedule needs a key." }
        requireUse(commandType.isNotBlank()) { "A schedule names the type of its command." }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is SetSchedule && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    // Its command's type alone: the body is the domain's data, which a text in a log or a message does not show.
    override fun toString(): String = "SetSchedule(key=$key, rule=$rule, commandType=$commandType)"

    private fun valueFields(): List<Any?> = listOf(key, rule, commandType, command)

    companion object {
        /** A SetSchedule of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        fun of(key: String, rule: ScheduleRule, commandType: String, command: ObjectNode): SetSchedule =
            SetSchedule(key, rule, commandType, command)
    }
}

/**
 * The system command `wow.schedule.CancelSchedule`: cancels the schedule [key] of the aggregate it is sent to.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
class CancelSchedule @InternalWowApi constructor(val key: String) {
    init {
        requireUse(key.isNotBlank()) { "A schedule needs a key." }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is CancelSchedule && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String = "CancelSchedule(key=$key)"

    private fun valueFields(): List<Any?> = listOf(key)

    companion object {
        /** A CancelSchedule of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        fun of(key: String): CancelSchedule = CancelSchedule(key)
    }
}

/**
 * The system event `wow.schedule.ScheduleSet`: the aggregate set its schedule [key], to send [target] the command
 * of type [commandType], [command] its body as a JSON object, as [rule] says. Committed with the aggregate's other
 * events; the built-in `timers` subscription derives the timer store from it.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
class ScheduleSet @InternalWowApi constructor(
    val key: String,
    val rule: ScheduleRule,
    val target: AggregateRef,
    val commandType: String,
    val command: ObjectNode,
) {
    init {
        requireUse(key.isNotBlank()) { "A schedule needs a key." }
        requireUse(commandType.isNotBlank()) { "A schedule names the type of its command." }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is ScheduleSet && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    // Its command's type alone: the body is the domain's data, which a text in a log or a message does not show.
    override fun toString(): String = "ScheduleSet(key=$key, rule=$rule, target=$target, commandType=$commandType)"

    private fun valueFields(): List<Any?> = listOf(key, rule, target, commandType, command)

    companion object {
        /** A ScheduleSet of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        fun of(
            key: String,
            rule: ScheduleRule,
            target: AggregateRef,
            commandType: String,
            command: ObjectNode,
        ): ScheduleSet = ScheduleSet(key, rule, target, commandType, command)
    }
}

/**
 * The system event `wow.schedule.ScheduleCancelled`: the aggregate cancelled its schedule [key].
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
class ScheduleCancelled @InternalWowApi constructor(val key: String) {
    init {
        requireUse(key.isNotBlank()) { "A schedule needs a key." }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is ScheduleCancelled && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String = "ScheduleCancelled(key=$key)"

    private fun valueFields(): List<Any?> = listOf(key)

    companion object {
        /** A ScheduleCancelled of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        fun of(key: String): ScheduleCancelled = ScheduleCancelled(key)
    }
}

/**
 * Which time of a schedule a command was sent for, as its target reads it from
 * [me.ahoo.wow.api.decide.Command.schedule]: the [timer] (`ref#key@version`) of the schedule [key], its [slot] (from 1,
 * one per time it is due), the time that slot was [due] (epoch milliseconds), and how many slots before it a
 * recurring schedule [skipped] because they were missed ([Misfire.COALESCE]). A command sent for a schedule carries it
 * in its headers ([HEADERS]); its request id is `timer#slot`.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
class ScheduleContext @InternalWowApi constructor(
    val timer: String,
    val key: String,
    val slot: Long,
    val due: Long,
    val skipped: Long = 0,
) {
    init {
        require(timer.isNotBlank()) { "A scheduled command names its timer." }
        require(key.isNotBlank()) { "A scheduled command names its schedule." }
        require(slot >= 1) { "A schedule's slots count from 1." }
        require(skipped in 0 until slot) { "A slot skips only the slots before it." }
    }

    /** The headers that carry this context; [SKIPPED] only when a slot was skipped. */
    fun headers(): Map<String, String> = buildMap {
        put(TIMER, timer)
        put(KEY, key)
        put(SLOT, slot.toString())
        put(DUE, due.toString())
        if (skipped > 0) {
            put(SKIPPED, skipped.toString())
        }
    }

    /** This ScheduleContext with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        timer: String = this.timer,
        key: String = this.key,
        slot: Long = this.slot,
        due: Long = this.due,
        skipped: Long = this.skipped,
    ): ScheduleContext = ScheduleContext(timer, key, slot, due, skipped)

    override fun equals(other: Any?): Boolean =
        this === other || other is ScheduleContext && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String = "ScheduleContext(timer=$timer, key=$key, slot=$slot, due=$due, skipped=$skipped)"

    private fun valueFields(): List<Any?> = listOf(timer, key, slot, due, skipped)

    companion object {
        const val TIMER: String = "wow.schedule.timer"
        const val KEY: String = "wow.schedule.key"
        const val SLOT: String = "wow.schedule.slot"
        const val DUE: String = "wow.schedule.due"
        const val SKIPPED: String = "wow.schedule.skipped"

        /** The header names a scheduled command carries its context in. */
        @JvmField
        val HEADERS: Set<String> = setOf(TIMER, KEY, SLOT, DUE, SKIPPED)

        /**
         * The context [headers] carry, or null when they are not a scheduled command's: the timer, key, slot or due
         * time missing, a blank timer or key, a slot or due time that is no number, or a slot below 1. A skipped count
         * that is missing, no number, or not one of the slots before the slot reads as 0. It never throws, since a
         * command is built from its headers wherever it is read, a record a producer wrote on a command topic
         * included (#7909).
         */
        @JvmStatic
        fun of(headers: Map<String, String>): ScheduleContext? {
            val timer = headers[TIMER]?.takeIf { it.isNotBlank() } ?: return null
            val key = headers[KEY]?.takeIf { it.isNotBlank() } ?: return null
            val slot = headers[SLOT]?.toLongOrNull()?.takeIf { it >= 1 } ?: return null
            val due = headers[DUE]?.toLongOrNull() ?: return null
            val skipped = headers[SKIPPED]?.toLongOrNull()?.takeIf { it in 0 until slot } ?: 0
            return ScheduleContext(timer, key, slot, due, skipped)
        }

        /** A ScheduleContext of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(timer: String, key: String, slot: Long, due: Long, skipped: Long = 0): ScheduleContext =
            ScheduleContext(timer, key, slot, due, skipped)
    }
}

/** The names of the schedule system commands and events. */
object Schedules {
    const val SET_SCHEDULE: String = "wow.schedule.SetSchedule"
    const val CANCEL_SCHEDULE: String = "wow.schedule.CancelSchedule"
    const val SCHEDULE_SET: String = "wow.schedule.ScheduleSet"
    const val SCHEDULE_CANCELLED: String = "wow.schedule.ScheduleCancelled"

    /**
     * The operational action an immediate manual firing of an aggregate's pending timer is authorized as: no schedule
     * command is committed by the caller; the node claims and fires the pending timer synchronously.
     */
    @ExperimentalWowApi
    const val FIRE_TIMER: String = "wow.schedule.FireTimer"

    /** The schedule system commands, by their names. */
    @InternalWowApi
    @JvmField
    val COMMANDS: Map<String, Class<*>> = mapOf(
        SET_SCHEDULE to SetSchedule::class.java,
        CANCEL_SCHEDULE to CancelSchedule::class.java,
    )

    /** The schedule system events, by their names. */
    @InternalWowApi
    @JvmField
    val EVENTS: Map<String, Class<*>> =
        mapOf(SCHEDULE_SET to ScheduleSet::class.java, SCHEDULE_CANCELLED to ScheduleCancelled::class.java)

    private val NAMES: Map<Class<*>, String> = (COMMANDS + EVENTS).entries.associate { (name, type) -> type to name }

    /** The system name of [type], a schedule command or event, or null when it is neither. */
    @InternalWowApi
    @JvmStatic
    fun nameOf(type: Class<*>): String? = NAMES[type]
}
