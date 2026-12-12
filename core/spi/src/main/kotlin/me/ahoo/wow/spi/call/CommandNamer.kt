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
package me.ahoo.wow.spi.call

import me.ahoo.wow.api.annotation.InternalWowApi
import java.util.ServiceLoader

/**
 * Names a command that is sent by name rather than as a class of its own: `wow-client`'s `NamedCommand`, whose class
 * every such command shares, named by its `context.aggregate.Command` type. Found with `ServiceLoader`, from a
 * module's `META-INF/services/me.ahoo.wow.spi.call.CommandNamer`; asked for each command a service route's call sends
 * with no request id of its own, so that two commands of different names are told apart as two classes are (#8973).
 */
@InternalWowApi
fun interface CommandNamer {
    /** The name of [command] when it is sent by name, else null. */
    fun nameOf(command: Any): String?

    @InternalWowApi
    companion object {
        /** The namers of the modules on the classpath (`ServiceLoader`), once. */
        private val namers: List<CommandNamer> by lazy {
            ServiceLoader.load(CommandNamer::class.java, CommandNamer::class.java.classLoader)
                .sortedBy { it.javaClass.name }
        }

        /**
         * What tells [command] from a command of another kind: its name, when a namer finds one, else its class, each
         * marked as what it is, so a name never reads as a class.
         */
        fun kindOf(command: Any): String {
            val named = namers.firstNotNullOfOrNull { it.nameOf(command) }
            return if (named != null) "named:$named" else "class:${command.javaClass.name}"
        }
    }
}
