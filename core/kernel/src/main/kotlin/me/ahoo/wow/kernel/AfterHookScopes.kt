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
import me.ahoo.wow.spi.SystemCommandGroups

/**
 * The commands each after hook of a model written as code runs after ([AggregateModelBuilder.after]), by their exact
 * classes, as the kernel looks a hook up by its command's class: the classes the hooks name in `include` and `exclude`
 * are commands of the model, or system commands, which [requireCommands] holds when the model is built.
 */
internal class AfterHookScopes {
    /** The command classes the hooks name in their `include` and `exclude`. */
    private val named = LinkedHashSet<Class<*>>()

    /**
     * Whether a hook of [include] and [exclude] runs after a command of a class: one of [include], every command of the
     * model's own decide functions when it is empty, and none of [exclude].
     */
    fun applies(include: Set<Class<*>>, exclude: Set<Class<*>>): (Class<*>) -> Boolean {
        named += include + exclude
        return { command ->
            val included = if (include.isEmpty()) command !in SYSTEM_COMMANDS else command in include
            included && command !in exclude
        }
    }

    /** Refuses a class a hook of [type] names that is none of the commands it [decides] nor a system command. */
    fun requireCommands(type: AggregateType, decides: Set<Class<*>>) {
        val notCommands = named.filterNot { it in decides || it in SYSTEM_COMMANDS }
        require(notCommands.isEmpty()) {
            "$type has an after hook that names ${notCommands.map { it.name }} in its include or exclude, which " +
                "are none of the commands it decides: a hook runs after a command by the command's class, so name " +
                "the command classes it decides, or a lifecycle or schedule command."
        }
    }

    private companion object {
        /**
         * The commands the kernel decides for every model ([SystemCommandGroups.DECIDED_BY_EVERY_AGGREGATE]), which an
         * after hook runs after only when it names them.
         */
        val SYSTEM_COMMANDS: Set<Class<*>> = SystemCommandGroups.DECIDED_BY_EVERY_AGGREGATE.classes
    }
}
