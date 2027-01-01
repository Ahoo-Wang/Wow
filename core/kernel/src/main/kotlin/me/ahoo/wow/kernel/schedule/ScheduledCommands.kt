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

import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.SetSchedule
import me.ahoo.wow.kernel.CustomInclusions
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.cfg.MapperConfig
import tools.jackson.databind.introspect.Annotated
import tools.jackson.databind.introspect.NopAnnotationIntrospector
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.module.SimpleModule
import tools.jackson.databind.node.ObjectNode

/**
 * The command a schedule stores: what the command's class reads, each value as Wow's JSON writes it, and never a
 * write-only value. Every schedule Wow sets goes through it: a decide function's (`DecideScope.schedule`), a
 * processor's (`SagaContext.schedule`), a `wow.schedule.SetSchedule` its target sets, and the command of a schedule
 * that is itself a schedule. A `ScheduleSet` a decide function, an after hook or a rejection builds by hand never gets
 * here: the kernel refuses it (`Decisions`, #7670).
 *
 * It is Wow's JSON writing of the command's object, read back as a tree so its numbers are exactly as written, pruned
 * to the paths [CommandBodyJson] writes of it ([CommandBodyJson.stored]): a computed or read-only property is left out,
 * as a node's body leaves it out, so an intake of the release before reads a timer's command; a write-only value is
 * the constant `null` there, since no value is taken from the body writer's writing, so a write-only value that held
 * `null` fires as `null`, not as its default, unless the class's `@JsonInclude` leaves a null out. A decide function's
 * or a processor's command is its object ([store]); a `SetSchedule`'s, which its target sets ([set]), is the
 * request's tree read into the class the target decides for its type, as its timer will read it, then stored so: no
 * property the class lacks and nothing it keeps no property of. The stored tree is read back into the class, as its
 * timer will read it, when the schedule is set.
 *
 * The sender is told what the stored command would not hold, by its path and never by its value, and the schedule is
 * refused: a write-only value that is not null; a value the two writings do not pair (an identity a generator gives
 * at each writing, a class written as an array, whose computed item does not pair either); and a stored tree its
 * class does not read back. A value the class keeps no property of, a constructor parameter with no property among
 * them, is held by neither writing (#7684): it is left out where the class reads without it, and the schedule refused
 * where it does not. A command that cannot be written is refused as well. A command that is itself a schedule has its
 * command, a tree, go through [set] in turn. The rule is of the values a class marks: a value a command's class holds
 * as raw JSON (a `JsonNode` property) is stored as given.
 *
 * A refusal is the sender's: a decide function's or a processor's mistake ([me.ahoo.wow.kernel.EventCodec.commandBody]),
 * a `SetSchedule`'s rejection ([me.ahoo.wow.kernel.KernelLifecycle]), `wow.command.invalid` but where its command does
 * not read or cannot be written (`wow.command.malformed`) or names a type the target does not decide
 * (`wow.command.unhandled`).
 */
internal object ScheduledCommands {
    /** A command as a schedule stores it, or why it does not. */
    sealed interface Outcome

    /** The JSON object a schedule stores and its timer sends when it is due. */
    class Stored(val body: ObjectNode) : Outcome

    /** Why a schedule does not store its command, and the [code] its target rejects a `SetSchedule` with. */
    class Refused(val code: String, val message: String, val stateLoss: Boolean = false) : Outcome

    /**
     * How a schedule's command is read into its class, as its timer reads it when it fires (the runtime's stored
     * command): Wow's JSON, a property the command type does not have dropped.
     */
    private val READER: JsonMapper = WowJson.readerBuilder()
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .build()

    /** Writes a command including its write-only properties so `@JsonInclude(CUSTOM)` filters on them are checked. */
    private val BODY_WRITER: JsonMapper = WowJson.builder()
        .addModule(
            object : SimpleModule("wow-scheduled-custom-inclusions") {
                override fun setupModule(context: SetupContext) {
                    super.setupModule(context)
                    context.insertAnnotationIntrospector(
                        object : NopAnnotationIntrospector() {
                            override fun findPropertyAccess(
                                config: MapperConfig<*>,
                                ann: Annotated,
                            ): JsonProperty.Access? = JsonProperty.Access.READ_WRITE.takeIf {
                                ann.getAnnotation(JsonProperty::class.java)?.access == JsonProperty.Access.WRITE_ONLY
                            }
                        },
                    )
                }
            },
        )
        .build()

    /** Checks `@JsonInclude(CUSTOM)` filters across command properties (including write-only) against [READER]. */
    private val BODY_INCLUSIONS: CustomInclusions = CustomInclusions(BODY_WRITER, READER)

    /**
     * [command], of the command type [type] a schedule sends to an aggregate of [target], as the schedule stores it,
     * written by [mapper] (Wow's JSON) and read back into its class as its timer will read it: refused when it is
     * written as anything but an object, holds what it would lose, or does not read back. A failure to write it is a
     * refusal too, naming the path Jackson reports, never its message, which can quote a value. [classOf] gives the
     * class an aggregate type decides for a command type, for a command that is itself a schedule.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever writing or reading the command throws is the sender's command's.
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
        val (shown, stored) = try {
            val shown = mapper.readTree(mapper.writeValueAsString(held))
            shown to CommandBodyJson.stored(held, shown)
        } catch (failure: RuntimeException) {
            return Refused(FrameworkCodes.COMMAND_MALFORMED, "$type cannot be written${where(failure)}.")
        }
        if (shown !is ObjectNode) {
            return Refused(
                FrameworkCodes.COMMAND_MALFORMED,
                "A scheduled command is written as a JSON object; ${command.javaClass.name} is written as " +
                    "${shown.nodeType}.",
            )
        }
        problemOf(type, stored)?.let { return Refused(FrameworkCodes.COMMAND_INVALID, it) }
        // An object: the two writings of the command pair at its root, or it is refused above.
        val tree = stored.tree as ObjectNode
        try {
            READER.treeToValue(tree, held.javaClass)
        } catch (failure: RuntimeException) {
            return Refused(FrameworkCodes.COMMAND_INVALID, unreadable(type, failure))
        }
        try {
            BODY_INCLUSIONS.requireHeld(held)
            if (mapper !== StateJson.mapper && mapper !== WowJson.mapper) {
                CustomInclusions(mapper, READER).requireHeld(held)
            }
        } catch (lost: Misuse.State) {
            return Refused(FrameworkCodes.COMMAND_INVALID, lost.message.orEmpty(), stateLoss = true)
        }
        return Stored(tree)
    }

    /**
     * The command [schedule] sets on an aggregate of [target], as the schedule stores it: refused when the target has
     * no command type of its name whose class this node can read ([classOf]: the target's model decides none, or this
     * node has not its class), its rule cannot run, or its tree does not read as the class; otherwise as [store]
     * stores the object, or refuses it. An exception from reading the tree is a refusal, never a failure that escapes,
     * and its text names the path Jackson reports, never its message, which can quote the value.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever reading the tree throws is the sender's command's.
    fun set(
        mapper: JsonMapper,
        target: AggregateType,
        schedule: SetSchedule,
        classOf: (AggregateType, String) -> Class<*>?,
    ): Outcome {
        val type = schedule.commandType
        val commandClass = classOf(target, type) ?: return Refused(
            FrameworkCodes.COMMAND_UNHANDLED,
            "$target has no command type $type that this node can read, which the schedule ${schedule.key} " +
                "would send.",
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
        return store(mapper, target, type, command, classOf)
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
     * a write-only value it holds that is not null, which the stored command would lose, and a value the two writings
     * do not pair, which it would not hold as the class reads it, each by its own cause; null when there are none.
     */
    private fun problemOf(type: String, stored: CommandBodyJson.Pruned): String? {
        if (stored.agrees) return null
        // Never the command itself: both writings of it are objects, its stored one checked to be.
        val causes = buildList {
            if (stored.writeOnly.isNotEmpty()) {
                add(
                    "$type is scheduled holding a write-only value at ${stored.writeOnly.joinToString()}: a schedule " +
                        "stores its command, in the event log for good, as Wow's JSON writes each value, which leaves " +
                        "a write-only value out, so its timer would send the command without it. Schedule a command " +
                        "that names the secret by a reference, or, if the value must travel, drop its write-only " +
                        "mark: it is then stored, and @Sensitive masks it where it is read.",
                )
            }
            if (stored.unpaired.isNotEmpty()) {
                add(
                    "$type is scheduled holding a value Wow's JSON writes otherwise than its class reads it at " +
                        "${stored.unpaired.joinToString()}: an identity a generator gives at each writing, or a class " +
                        "written as an array whose items are not the properties its class reads. A schedule stores " +
                        "what the class reads, each value as Wow's JSON writes it, and cannot pair these. Write such a " +
                        "value as an object of the properties its class reads, with an identity it holds.",
                )
            }
        }
        return causes.joinToString(" ")
    }

    /** Why a command of the command type [type] cannot be scheduled: its stored form does not read back ([failure]). */
    private fun unreadable(type: String, failure: Throwable): String =
        "$type is scheduled as a command whose stored form its class does not read${where(failure)}: a schedule " +
            "stores what its class reads, each value as Wow's JSON writes it, and a value no property of the class " +
            "holds, such as a constructor parameter with no property, is not in it, so its timer could not send the " +
            "command. Hold such a value in a property Wow's JSON writes."
}
