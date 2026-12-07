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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.spi.Fatals

/**
 * The rule of the schedule [key], stored, that this node cannot step through: its [part] fails to read here, as
 * [cause] says (#7537). A rule is checked where it is set ([ScheduleSlots.problemOf]), so one stored can still fail on
 * a node that reads less than the node that set it: an older version of a rolling upgrade that does not know a cron
 * syntax, or a JDK whose time-zone data lacks a region. The runtime counts it as a failed attempt of the timer, retried
 * after the timer's backoff and parked once its attempts are spent.
 *
 * Its reason (`FailureReasons`) names the key and the part, never the expression's or the zone's text, which may come
 * from a command's input (#6588); the message, which the node's log alone shows, quotes the cause's.
 */
@InternalWowApi
class UnreadableScheduleRuleException(
    val key: String,
    val part: Part,
    override val cause: Throwable,
) : IllegalStateException(
    "The schedule $key cannot be stepped through on this node, its $part: ${cause.message}",
    cause,
) {
    /** What of a rule fails to read. */
    @InternalWowApi
    enum class Part {
        /** The cron expression does not parse on this node. */
        EXPRESSION,

        /** The time zone is not one this node knows. */
        TIME_ZONE,

        /** Both read, and stepping from the timer's slot to a time of the rule fails. */
        NEXT_TIME,
        ;

        override fun toString(): String = name.lowercase().replace('_', ' ')
    }

    @InternalWowApi
    companion object {
        /**
         * [failure], met stepping through [rule], the rule of the schedule [key], as the part of the rule that fails:
         * its expression when it does not parse, else its time zone when it is not one, else the step itself.
         */
        @JvmStatic
        fun of(key: String, rule: ScheduleRule, failure: Throwable): UnreadableScheduleRuleException {
            val part = when {
                rule !is ScheduleRule.Cron -> Part.NEXT_TIME
                fails { ScheduleSlots.expressionOf(rule) } -> Part.EXPRESSION
                fails { ScheduleSlots.zoneOf(rule) } -> Part.TIME_ZONE
                else -> Part.NEXT_TIME
            }
            return UnreadableScheduleRuleException(key, part, failure)
        }

        /** Whether [read] fails; a fatal error ([Fatals.isFatal]) is not an answer, and passes. */
        @Suppress("TooGenericExceptionCaught") // Any failure but a fatal one is the part failing to read.
        private inline fun fails(read: () -> Unit): Boolean = try {
            read()
            false
        } catch (failure: Throwable) {
            if (Fatals.isFatal(failure)) {
                throw failure
            }
            true
        }
    }
}
