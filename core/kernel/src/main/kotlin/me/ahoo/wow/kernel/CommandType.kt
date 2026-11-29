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
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.MountedCommand

/**
 * How a command type is named: `context.aggregate.CommandName`, the class's simple name unless the
 * model gives another. The log records it with each event stream, and a request id reused by a command of another
 * name is rejected rather than taken for a retry; renaming or moving the class does not change it.
 *
 * [aliases] are names the type had before (`@Alias`): a stream recorded under one of them is this command's, so a
 * request retried after the rename is still a retry, and a command forwarded under a former name is still found.
 */
class CommandType @InternalWowApi constructor(
    val name: String,
    val type: Class<*>,
    val aliases: Set<String> = emptySet()
) {
    init {
        require(name.isNotBlank()) { "A command type needs a name." }
        require(name !in aliases) { "$name is its own alias." }
    }

    /** Whether [name] is this type's name or one of its former names. */
    fun isNamed(name: String): Boolean = name == this.name || name in aliases

    override fun equals(other: Any?): Boolean =
        this === other || other is CommandType && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String = "CommandType(name=$name, type=$type, aliases=$aliases)"

    private fun valueFields(): List<Any?> = listOf(name, type, aliases)

    companion object {
        /** A CommandType of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(name: String, type: Class<*>, aliases: Set<String> = emptySet()): CommandType = CommandType(
            name,
            type,
            aliases
        )

        /**
         * The command type of [commandClass], a command [aggregate] decides or mounts, named as its model names it:
         * `context.aggregate.Name`, the class's `@Name` else its simple name. What a `CommandTransformer` takes or
         * gives, without writing the name by hand. A `@MountedCommand` class is mounted under the aggregate its
         * annotation names: another [aggregate] fails here, where the transformer is built.
         */
        @JvmStatic
        fun of(aggregate: AggregateType, commandClass: Class<*>): CommandType {
            commandClass.getAnnotation(MountedCommand::class.java)?.let { mounted ->
                require(mounted.aggregate == aggregate.name) {
                    "${commandClass.name} is mounted under ${mounted.aggregate}, not under $aggregate."
                }
            }
            return CommandType("$aggregate.${typeNameOf(commandClass)}", commandClass)
        }
    }
}
