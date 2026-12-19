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

import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSValueParameter
import com.google.devtools.ksp.symbol.Modifier
import me.ahoo.wow.api.annotation.AfterCommand
import me.ahoo.wow.compiler.model.symbol.ModelNames
import me.ahoo.wow.compiler.model.symbol.ModelNames.AFTER_COMMAND_ANNOTATION
import me.ahoo.wow.compiler.model.symbol.ModelNames.ANY_TYPES
import me.ahoo.wow.compiler.model.symbol.ModelNames.COMMAND
import me.ahoo.wow.compiler.model.symbol.ModelNames.DECIDE_SCOPE
import me.ahoo.wow.compiler.model.symbol.ModelNames.FRAMEWORK_PACKAGES
import me.ahoo.wow.compiler.model.symbol.ModelNames.SYSTEM_COMMANDS
import me.ahoo.wow.compiler.model.symbol.allSuperTypesExpanded
import me.ahoo.wow.compiler.model.symbol.annotatedIn
import me.ahoo.wow.compiler.model.symbol.argumentsOf
import me.ahoo.wow.compiler.model.symbol.blocking
import me.ahoo.wow.compiler.model.symbol.classOf
import me.ahoo.wow.compiler.model.symbol.reactorReturn
import me.ahoo.wow.compiler.model.symbol.render
import me.ahoo.wow.compiler.model.symbol.resolveExpanded
import me.ahoo.wow.compiler.model.symbol.sourceName

/**
 * The after hooks of an aggregate root. A hook takes its parameters as a command function does:
 * first the command, as its body (`Any`, or a command type `X`) or as the admitted `Command<X>`, then
 * dependencies and the [DECIDE_SCOPE]; it may take no command at all. A hook whose command parameter names a type `X`
 * runs only for the commands of the aggregate it accepts: without `@AfterCommand(include)` it includes the aggregate's
 * commands of type `X` (none is a problem), or the system command `X`, and with it each class included must be an
 * `X`. So the generated cast never fails. `include` and `exclude` name the aggregate's commands or system commands.
 */
internal object AfterHookResolver {
    private const val INCLUDE = "include"
    private const val EXCLUDE = "exclude"

    /** The command parameter of a hook: its type as declared, whether it is the admitted command, and its body. */
    private class CommandParameter(val declared: KSType, val admitted: Boolean, val body: KSType?)

    /**
     * The binding of the after hook [function] of an aggregate whose command functions take [commandClasses]; its
     * parameters after the command are bound by [argument]. Null, with [problems], when it cannot be bound.
     */
    fun afterBinding(
        function: KSFunctionDeclaration,
        commandClasses: List<KSClassDeclaration>,
        problems: MutableList<String>,
        warnings: MutableList<String>,
        argument: (String, KSValueParameter) -> String?,
    ): AfterBinding? {
        val name = function.simpleName.asString()
        val parameter = commandParameter(function)
        val body = parameter?.body
        if (parameter != null && body != null && body.declaration !is KSClassDeclaration) {
            problems += "after hook $name takes ${parameter.declared.render()}: an after hook names the class of its " +
                "command, Any, or $COMMAND of it"
            return null
        }
        // The hook's @AfterCommand, or the one of the function it overrides.
        val afterCommand = function.annotatedIn(AFTER_COMMAND_ANNOTATION)?.argumentsOf(AfterCommand::class, problems)
        val declaredInclude = afterCommand?.types(INCLUDE).orEmpty()
        val declaredExclude = afterCommand?.types(EXCLUDE).orEmpty()
        problems += namingProblems(name, declaredInclude + declaredExclude, commandClasses)
        // A hook of a command type runs only for the commands it accepts.
        val accepting = body?.takeUnless { it.declaration.qualifiedName?.asString() in ANY_TYPES }
        val include = if (accepting == null) {
            declaredInclude.map { it.render() }
        } else {
            includeOf(name, accepting, declaredInclude, commandClasses, problems)
        }
        val reactor = reactorReturn(function) != null
        val returnType = function.returnType!!.resolveExpanded()
        // The kernel's eventsOf fails every command a hook returning a Decision runs after (#6837): refused here.
        if (returnType.decides()) {
            problems += "after hook $name returns ${function.returnType!!.resolve().render()}: an after hook returns " +
                "events, not a decision, and cannot reject; return the events (one, a List or a Flux of them), or " +
                "nothing"
        }
        val open = EventYield.openEvent(returnType)
        open?.let { problems += EventYield.openProblem("after hook $name", it, hook = true) }
        val rest = if (parameter != null) function.parameters.drop(1) else function.parameters
        return AfterBinding(
            function = name,
            parameter = parameter?.declared?.render(),
            admitted = parameter?.admitted == true,
            arguments = rest.mapNotNull { argument(name, it) },
            reactor = reactor,
            include = include,
            exclude = declaredExclude.map { it.render() },
            suspending = Modifier.SUSPEND in function.modifiers,
            yields = if (open == null) EventYield.of(returnType) else null,
            blocking = blocking(function, reactor, warnings),
        )
    }

    /**
     * The command [function] takes first; null when it takes none, its first parameter then a dependency or the
     * decide scope. The body of `Command<*>` is null.
     */
    private fun commandParameter(function: KSFunctionDeclaration): CommandParameter? {
        val first = function.parameters.firstOrNull()?.type?.resolveExpanded() ?: return null
        if (first.render() == DECIDE_SCOPE) {
            return null
        }
        if (first.isCommandWrapper()) {
            return CommandParameter(first, admitted = true, body = first.arguments.first().type?.resolve())
        }
        return if (first.declaration is KSClassDeclaration && !first.isDependencyLike()) {
            CommandParameter(first, admitted = false, body = first)
        } else {
            null
        }
    }

    /** The classes of [named] that are neither commands of the aggregate nor system commands. */
    private fun namingProblems(
        name: String,
        named: List<KSType>,
        commandClasses: List<KSClassDeclaration>
    ): List<String> {
        val commandNames = commandClasses.map { it.asStarProjectedType().render() }.toSet() + SYSTEM_COMMANDS
        return named.map { it.render() }.filterNot { it in commandNames }.distinct().map {
            "after hook $name names $it in @AfterCommand(include, exclude), which is not a command of the aggregate: " +
                "no command function takes it, and it is no lifecycle or schedule command"
        }
    }

    /** The commands a hook of the command type [accepting] runs after, as [declaredInclude] names them or not. */
    private fun includeOf(
        name: String,
        accepting: KSType,
        declaredInclude: List<KSType>,
        commandClasses: List<KSClassDeclaration>,
        problems: MutableList<String>,
    ): List<String> {
        if (declaredInclude.isNotEmpty()) {
            declaredInclude.filterNot { accepting.isAssignableFrom(it) }.forEach { included ->
                problems += "after hook $name includes ${included.render()}, but takes ${accepting.render()}: " +
                    "each command it includes is one it takes"
            }
            return declaredInclude.map { it.render() }
        }
        // A hook of a system command runs after it, which it must name otherwise.
        if (accepting.render() in SYSTEM_COMMANDS) {
            return listOf(accepting.render())
        }
        val included = commandClasses.distinct().map { it.asStarProjectedType() }
            .filter { accepting.isAssignableFrom(it) }.map { it.render() }
        if (included.isEmpty()) {
            problems += "after hook $name takes ${accepting.render()}, which no command function of the aggregate " +
                "takes: it would never run"
        }
        return included
    }

    /** Whether this type is the admitted command, `Command<X>`. */
    private fun KSType.isCommandWrapper(): Boolean = declaration.qualifiedName?.asString() == COMMAND

    /**
     * Whether this type, first among an after hook's parameters, is a framework type other than the command, so not
     * the command the hook takes: such a parameter is reported as a dependency's would be.
     */
    private fun KSType.isDependencyLike(): Boolean = render().let { rendered ->
        FRAMEWORK_PACKAGES.any { rendered.startsWith(it) } && rendered !in SYSTEM_COMMANDS
    }

    /**
     * Whether this type is a `Decision` or one of its cases, through a type alias ([classOf]) or a Reactor publisher of
     * one; a type parameter or a star projection says nothing, as for [EventYield].
     */
    private fun KSType.decides(): Boolean {
        val declaration = declaration.classOf() ?: return false
        val name = declaration.sourceName()
        if (name in ModelNames.REACTOR_TYPES) {
            val element = arguments.single().type ?: return false
            return element.resolve().decides()
        }
        return name == DECISION || declaration.allSuperTypesExpanded().any { it.declaration.sourceName() == DECISION }
    }

    private const val DECISION = "me.ahoo.wow.api.decide.Decision"
}
