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

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.SetSchedule
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/**
 * The command a schedule stores, on every path: what the command's class reads, each value as Wow's JSON writes it, and
 * never a write-only value. It is Wow's JSON writing of the command's object, read back as a tree so its numbers are
 * exactly as written, pruned to the paths [CommandBodyJson] writes of it ([CommandBodyJson.stored]): a computed or
 * read-only property is left out, as a node's body leaves it out, so an intake of the release before reads a timer's
 * command; a write-only value is the constant `null` there, since no value is taken from the body writer's writing. A
 * decide function's or a processor's command is its object ([store]); a `wow.schedule.SetSchedule`'s, which its target
 * sets ([set]), is the request's tree read into the class the target decides for its type, as its timer will read it,
 * then stored so: no property the class lacks and nothing it keeps no property of.
 *
 * Where the two writings disagree, the sender is told what the stored command would lose: a command that holds a
 * write-only value that is not null, or a value the two writings do not pair, is refused, named by its path and never
 * by its value. A command that is itself a schedule has its command, a tree, go through [set] in turn. The rule is of
 * the values a class marks: a value a command's class holds as raw JSON (a `JsonNode` property) is stored as given.
 *
 * A refusal is the sender's: a decide function's or a processor's mistake ([me.ahoo.wow.kernel.EventCodec.commandBody]),
 * a `SetSchedule`'s rejection ([me.ahoo.wow.kernel.KernelLifecycle]).
 */
internal object ScheduledCommands {
    /** A command as a schedule stores it, or why it does not. */
    sealed interface Outcome

    /** The JSON object a schedule stores and its timer sends when it is due. */
    class Stored(val body: ObjectNode) : Outcome

    /** Why a schedule does not store its command, and the [code] its target rejects a `SetSchedule` with. */
    class Refused(val code: String, val message: String) : Outcome

    /**
     * How a schedule's command is read into its class, as its timer reads it when it fires (the runtime's stored
     * command): Wow's JSON, a property the command type does not have dropped.
     */
    private val READER: JsonMapper = WowJson.readerBuilder()
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .build()

    /**
     * [command], of the command type [type] a schedule sends to an aggregate of [target], as the schedule stores it,
     * written by [mapper] (Wow's JSON): refused when it is written as anything but an object, or holds what it would
     * lose. [classOf] gives the class an aggregate type decides for a command type, for a command that is itself a
     * schedule.
     */
    fun store(
        mapper: JsonMapper,
        target: AggregateType,
        type: String,
        command: Any,
        classOf: (AggregateType, String) -> Class<*>?,
    ): Outcome {
        val held = if (command is SetSchedule) {
            when (val inner = set(mapper, target, command, classOf)) {
                is Refused -> return inner
                is Stored -> SetSchedule(command.key, command.rule, command.commandType, inner.body)
            }
        } else {
            command
        }
        val shown = mapper.readTree(mapper.writeValueAsString(held))
        if (shown !is ObjectNode) {
            return Refused(
                FrameworkCodes.COMMAND_MALFORMED,
                "A scheduled command is written as a JSON object; ${command.javaClass.name} is written as " +
                    "${shown.nodeType}.",
            )
        }
        val stored = CommandBodyJson.stored(held, shown)
        problemOf(type, stored)?.let { return Refused(FrameworkCodes.COMMAND_INVALID, it) }
        // An object: the two writings of the command pair at its root, or it is refused above.
        return Stored(stored.tree as ObjectNode)
    }

    /**
     * The command [schedule] sets on an aggregate of [target], as the schedule stores it: refused when the target
     * decides no command type of its name ([classOf]), its rule cannot run, its tree does not read as the class, or the
     * object it reads cannot be written; otherwise as [store] stores the object, or refuses it. An exception from
     * reading or writing the object is a refusal, never a failure that escapes, and its text names the path Jackson
     * reports, never its message, which can quote the value.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever reading or writing the object throws is the sender's command's.
    fun set(
        mapper: JsonMapper,
        target: AggregateType,
        schedule: SetSchedule,
        classOf: (AggregateType, String) -> Class<*>?,
    ): Outcome {
        val type = schedule.commandType
        val commandClass = classOf(target, type) ?: return Refused(
            FrameworkCodes.COMMAND_UNHANDLED,
            "$target has no command type $type, which the schedule ${schedule.key} would send.",
        )
        ScheduleSlots.problemOf(schedule.key, schedule.rule)?.let { return Refused(FrameworkCodes.COMMAND_INVALID, it) }
        val command = try {
            READER.treeToValue(schedule.command, commandClass)
        } catch (failure: RuntimeException) {
            return Refused(
                FrameworkCodes.COMMAND_MALFORMED,
                "The command of the schedule ${schedule.key} is not a $type${where(failure)}.",
            )
        }
        return try {
            store(mapper, target, type, command, classOf)
        } catch (failure: RuntimeException) {
            Refused(
                FrameworkCodes.COMMAND_MALFORMED,
                "The command of the schedule ${schedule.key}, a $type, cannot be written${where(failure)}.",
            )
        }
    }

    /** Where Jackson failed on a command, as a path from its body (`: at lines[0].pin`), or nothing it can tell. */
    private fun where(failure: Throwable): String {
        val path = (failure as? JacksonException)?.path.orEmpty().joinToString("") { reference ->
            reference.propertyName?.let { ".$it" } ?: "[${reference.index}]"
        }.removePrefix(".")
        return if (path.isEmpty()) "" else ": at $path"
    }

    /**
     * Why a command of the command type [type] cannot be scheduled, [stored] its writing as the schedule would store it:
     * the paths of what it holds that the stored command does not; null when there are none.
     */
    private fun problemOf(type: String, stored: CommandBodyJson.Pruned): String? {
        if (stored.agrees) return null
        val held = buildList {
            if (stored.writeOnly.isNotEmpty()) add("a write-only value at ${stored.writeOnly.joinToString()}")
            // Never the command itself: both writings of it are objects, its stored one checked to be.
            if (stored.unpaired.isNotEmpty()) {
                add("a value Wow's JSON writes otherwise than its class reads it at ${stored.unpaired.joinToString()}")
            }
        }
        return "$type is scheduled holding ${held.joinToString(" and ")}: a schedule stores its command, in the event " +
            "log for good, as Wow's JSON writes each value, which leaves a write-only value out, so its timer would send " +
            "the command without it. Schedule a command that names the secret by a reference, or, if the value must " +
            "travel, drop its write-only mark: it is then stored, and @Sensitive masks it where it is read."
    }
}
