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
import me.ahoo.wow.api.annotation.Alias
import me.ahoo.wow.api.annotation.InternalCommand
import me.ahoo.wow.api.annotation.MountedCommand
import me.ahoo.wow.compiler.model.symbol.AnnotationArguments
import me.ahoo.wow.compiler.model.symbol.AnnotationSet
import me.ahoo.wow.compiler.model.symbol.Descriptions
import me.ahoo.wow.compiler.model.symbol.GenericPayloads
import me.ahoo.wow.compiler.model.symbol.ModelNameCheck
import me.ahoo.wow.compiler.model.symbol.argumentsOf
import me.ahoo.wow.compiler.model.symbol.binaryName
import me.ahoo.wow.compiler.model.symbol.commandClassesOf
import me.ahoo.wow.compiler.model.symbol.declaredName
import me.ahoo.wow.compiler.model.symbol.innerReason
import me.ahoo.wow.compiler.model.symbol.isOf
import me.ahoo.wow.compiler.model.symbol.render
import me.ahoo.wow.compiler.model.symbol.sourceName
import me.ahoo.wow.compiler.model.symbol.unreachableReason

/**
 * Reads `@MountedCommand` classes and checks them against the aggregate they are mounted under: one a
 * command function of that aggregate takes, or whose name a command of it has, is a problem, and so are a blank
 * aggregate, a `transformsTo` entry that names no command class and a class with type parameters ([GenericPayloads]).
 * Its `@Alias` former names are a command's ([AliasCheck]), which the model mounts it under too (#7315).
 * It may be sealed or open, as a command function's parameter may not (#8432): admission finds it by its name.
 */
internal object MountedCommandResolver {
    val MOUNTED_COMMAND: String = MountedCommand::class.java.name
    private val INTERNAL_COMMAND: String = InternalCommand::class.java.name
    private const val AGGREGATE = "aggregate"
    private const val TRANSFORMS_TO = "transformsTo"

    /**
     * The binding of [declaration], a class annotated `@MountedCommand`, with the problems it has on its own. One whose
     * `@MountedCommand` has an argument without a value names no aggregate, with that problem.
     */
    fun read(declaration: KSClassDeclaration): MountedBinding {
        val name = declaration.simpleName.asString()
        val problems = AnnotationSet.problemsOfType(
            declaration,
            "mounted command",
            null,
            { AnnotationSet.NameSites.COMMAND_MEMBER },
        ).toMutableList()
        declaration.unreachableReason()?.let { reason ->
            problems += "mounted command $name $reason: the generated model names it, so it is public or internal"
        }
        declaration.innerReason()?.let { reason ->
            problems += "mounted command $name $reason: Jackson builds it from its JSON with no instance of the class " +
                "around it, so it is a top-level or nested (static) class"
        }
        val mounted = declaration.argumentsOf(MountedCommand::class, problems)
        val aggregate = mounted?.string(AGGREGATE).orEmpty()
        val transformsTo = mounted?.types(TRANSFORMS_TO).orEmpty().flatMap { type ->
            commandClassesOf(type).ifEmpty {
                problems += "mounted command $name transforms to ${type.render()}, which is no command class: " +
                    "@MountedCommand(transformsTo) names command classes"
                emptyList()
            }
        }.map { it.binaryName() }.distinct()
        if (GenericPayloads.isGeneric(declaration)) {
            problems += GenericPayloads.mountedProblem(name)
        }
        if (mounted != null && aggregate.isBlank()) {
            problems += "mounted command $name names no aggregate: @MountedCommand(aggregate) is its aggregate's name"
        }
        val commandName = declaration.declaredName(problems)
        ModelNameCheck.problem("mounted command $name", commandName, name)?.let { problems += it }
        return MountedBinding(
            command = declaration.sourceName()!!,
            commandName = commandName,
            aggregate = aggregate,
            type = declaration.binaryName(),
            transformsTo = transformsTo,
            problems = problems,
            description = Descriptions.of(declaration, problems),
            internal = declaration.annotations.any { it.isOf(INTERNAL_COMMAND) },
            aliases = declaration.argumentsOf(Alias::class, problems)?.strings(AnnotationArguments.VALUE).orEmpty(),
        )
    }

    /**
     * The problems of [mounted], mounted under the aggregate [aggregate] of [context] whose command functions are
     * [commands], its `@Alias` values' among them.
     */
    fun problems(
        mounted: MountedBinding,
        commands: List<CommandBinding>,
        aggregate: String,
        context: String?,
    ): List<String> {
        val simpleName = AliasCheck.simpleName(mounted.type)
        val name = mounted.commandName ?: simpleName
        val commandNames = commands.map { it.commandName ?: AliasCheck.simpleName(it.type) }.toSet()
        val aliases = AliasCheck.problems("mounted command", simpleName, name, mounted.aliases, aggregate, context)
        return mounted.problems + aliases + listOfNotNull(
            "mounted command $name is taken by a command function: a mounted command has no @OnCommand"
                .takeIf { commands.any { it.command == mounted.command } },
            "mounted command $name has the name of a command of the aggregate".takeIf { name in commandNames },
        )
    }
}
