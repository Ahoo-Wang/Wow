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

package me.ahoo.wow.kernel

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.Alias
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.SystemCommandGroups

/**
 * Names the commands a decide function schedules for an aggregate of another type than its own: the
 * full type name (`context.aggregate.Command`) of the [command] class sent to an aggregate of [target], or null when
 * none is known. The runtime names them from the context's models and the Manifests of the service and its peers.
 */
@InternalWowApi
fun interface CommandTypes {
    fun nameOf(target: AggregateType, command: Class<*>): String?

    /**
     * The canonical name of [command] on [target] for derived request identity: its first `@Alias` (qualified with
     * [target] when it contains no dot) so renaming a command across releases keeps its derived request ids stable,
     * else its current wire name ([nameOf]). Null when [command] is unknown on [target].
     */
    fun derivedNameOf(target: AggregateType, command: Class<*>): String? = nameOf(target, command)

    /**
     * The aggregate types that decide commands of the class [command]: those of the context's
     * models and of every contract the service knows (its Manifest and the peer contracts on its class path), a
     * mounted command left out. A saga's handler that leaves a command's ref out sends it to the one
     * type this gives; none is a missing contract, several a class it must address in full. None by default.
     */
    fun aggregatesOf(command: Class<*>): List<AggregateType> = emptyList()

    /**
     * The id of the aggregate of [target] that [command] acts on, as its body holds it (`@AggregateId`): read by the
     * context's model, or from the property of its JSON body a contract names. Null when its command type holds none
     * there, or when it leaves it null (a creation). None by default.
     */
    fun aggregateIdOf(target: AggregateType, command: Any): String? = null

    /**
     * The class an aggregate of [target] decides for the command type [name], for a schedule whose command is itself a
     * schedule: its command is read into that class and checked as any scheduled command ([EventCodec.commandBody]).
     * Known of the context's models; null when none is known, which refuses such a schedule. None by default.
     */
    fun classOf(target: AggregateType, name: String): Class<*>? = null

    /**
     * The command type known by [name] (decided or mounted, including `@Alias`) across the models this node serves, or
     * null when none knows it. Used by retry checks to compare transformer input names across aggregate types (#11246).
     */
    fun knownCommandType(name: String): CommandType? = null

    @InternalWowApi
    companion object {
        /** Names none: a decide function schedules commands of its own aggregate type only. */
        @JvmField
        val NONE: CommandTypes = CommandTypes { _, _ -> null }

        /** Knows the decided and mounted command types of [models] (including `@Alias`). */
        @JvmStatic
        fun of(models: Collection<AggregateModel<*>>): CommandTypes = object : CommandTypes {
            override fun nameOf(target: AggregateType, command: Class<*>): String? =
                models.firstOrNull { it.type == target }?.findCommandType(command)?.name

            override fun knownCommandType(name: String): CommandType? =
                models.firstNotNullOfOrNull { it.knownCommandType(name) }
        }

        /**
         * Names a command by its class's `@Name`, else its simple name, in its target's type (`context.aggregate.Command`),
         * the name a model gives a command unless it says otherwise: for a saga outside a node, in a domain module's test.
         * Its [derivedNameOf] takes the class's first `@Alias` when declared, else that same name.
         */
        @JvmField
        val SIMPLE_NAMES: CommandTypes = object : CommandTypes {
            override fun nameOf(target: AggregateType, command: Class<*>): String =
                "$target.${typeNameOf(command)}"

            override fun derivedNameOf(target: AggregateType, command: Class<*>): String {
                val firstAlias = command.getDeclaredAnnotation(Alias::class.java)?.value?.firstOrNull()
                return if (firstAlias != null) {
                    if ('.' in firstAlias) firstAlias else "$target.$firstAlias"
                } else {
                    "$target.${typeNameOf(command)}"
                }
            }
        }
    }
}

/**
 * The stable command name used in derived request ids for [command] sent to [target]: a system command's fixed name
 * ([SystemCommandGroups.SENT_BY_A_SAGA]), else [commandTypes]'s [CommandTypes.derivedNameOf], else
 * [CommandTypes.SIMPLE_NAMES]'s (first `@Alias`, or `@Name` / simple name in [target]).
 */
internal fun resolveDerivedName(
    target: AggregateType,
    command: Class<*>,
    commandTypes: CommandTypes,
): String = SystemCommandGroups.SENT_BY_A_SAGA.nameOf(command)
    ?: commandTypes.derivedNameOf(target, command)
    ?: CommandTypes.SIMPLE_NAMES.derivedNameOf(target, command)!!
