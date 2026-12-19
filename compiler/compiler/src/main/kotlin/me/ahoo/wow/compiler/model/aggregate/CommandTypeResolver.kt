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

package me.ahoo.wow.compiler.model.aggregate

import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.Modifier
import me.ahoo.wow.compiler.model.symbol.GenericPayloads
import me.ahoo.wow.compiler.model.symbol.ModelNames.ANY
import me.ahoo.wow.compiler.model.symbol.ModelNames.COMMAND
import me.ahoo.wow.compiler.model.symbol.ModelNames.FRAMEWORK_PACKAGES
import me.ahoo.wow.compiler.model.symbol.ModelNames.SYSTEM_COMMANDS
import me.ahoo.wow.compiler.model.symbol.concreteClasses
import me.ahoo.wow.compiler.model.symbol.innerReason
import me.ahoo.wow.compiler.model.symbol.isOpenConcrete
import me.ahoo.wow.compiler.model.symbol.render

/** The command a command function takes, as its first parameter: a class the kernel finds the function by. */
internal object CommandTypeResolver {
    /**
     * The command type a command function taking [declared] first decides: [declared], or its argument when it is
     * the [admitted] `Command<X>`. Null, with a problem, when it names no command class: `Command<*>`, `Any`, a type
     * parameter, or a framework type; or a class with type parameters, whose body is read by its class alone
     * ([GenericPayloads]).
     */
    fun commandTypeOf(
        name: String,
        declared: KSType,
        admitted: Boolean,
        problems: MutableList<String>,
    ): KSType? {
        val commandType = if (admitted) declared.arguments.first().type?.resolve() else declared
        val command = commandType?.declaration as? KSClassDeclaration
        if (commandType == null || command == null || command.qualifiedName?.asString() == ANY) {
            val taken = if (commandType == null) "$COMMAND<*>" else commandType.render()
            problems += "$name takes $taken: a command function names the class of its command, as its first " +
                "parameter X or $COMMAND<X>"
            return null
        }
        val system = command.qualifiedName?.asString()
        if (system in SYSTEM_COMMANDS) {
            val simple = command.simpleName.asString()
            problems += "$name takes $system, a command the kernel decides: add events to it with " +
                "@AfterCommand(include = [$simple::class]), or decide a command of the aggregate, with fields of its " +
                "own, that produces the lifecycle event beside its own (CloseCart produces CartClosed and " +
                "AggregateDeleted)"
            return null
        }
        if (FRAMEWORK_PACKAGES.any { commandType.render().startsWith(it) }) {
            problems += "$name takes ${commandType.render()}: a decide function takes the command body, " +
                "or $COMMAND of it"
            return null
        }
        nonConcreteProblem(name, commandType, command)?.let {
            problems += it
            return null
        }
        if (GenericPayloads.isGeneric(command)) {
            problems += GenericPayloads.commandProblem(name, commandType.render())
            return null
        }
        command.innerReason()?.let { reason ->
            // Jackson reads every command of the aggregate from its JSON (#9847).
            problems += "$name takes ${commandType.render()}, whose class ${command.simpleName.asString()} $reason: " +
                "Jackson builds it from its JSON with no instance of the class around it, so it is a top-level or " +
                "nested (static) class"
            return null
        }
        return commandType
    }

    /**
     * Why the command function [name] cannot take [command], of [commandType]: an interface, an abstract or a sealed
     * class, or an open (non-final) concrete class. The kernel finds a decide function by the class of the command
     * body it reads, so one bound under a non-concrete type would handle none of its commands, and one bound under an
     * open class would leave its subclasses unhandled. Null for a final concrete class or an object.
     */
    private fun nonConcreteProblem(name: String, commandType: KSType, command: KSClassDeclaration): String? {
        val sealed = Modifier.SEALED in command.modifiers
        val kind = when {
            command.classKind == ClassKind.INTERFACE -> if (sealed) "a sealed interface" else "an interface"
            sealed -> "a sealed class"
            Modifier.ABSTRACT in command.modifiers -> "an abstract class"
            command.isOpenConcrete() -> return "$name takes ${commandType.render()}, an open (non-final) class: the " +
                "kernel finds a command function by its command's class, so a subclass of " +
                "${command.simpleName.asString()} would not be handled under it. Make it final (or a Java record), " +
                "or make it sealed and take each command class in a function of its own"

            else -> return null
        }
        // A sealed type's commands are known: name them. Of any other, concreteClasses names none.
        val each = concreteClasses(command).takeIf { it.isNotEmpty() }
            ?.joinToString(prefix = " (", postfix = ")") { it.simpleName.asString() }.orEmpty()
        return "$name takes ${commandType.render()}, $kind: the kernel finds a command function by its command's " +
            "class, so no command of it would be handled. Take each command class$each in a function of its own; " +
            "functions that share their code call a private function of the root. A sourcing function may take a " +
            "sealed type, as an event is no route; each command is one, with its own name and creation"
    }
}
