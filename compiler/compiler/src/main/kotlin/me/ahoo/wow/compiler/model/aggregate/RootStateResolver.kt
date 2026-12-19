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

import com.google.devtools.ksp.getConstructors
import com.google.devtools.ksp.isPrivate
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSValueParameter
import me.ahoo.wow.compiler.model.symbol.GenericPayloads
import me.ahoo.wow.compiler.model.symbol.ModelNames.AFTER_COMMAND
import me.ahoo.wow.compiler.model.symbol.ModelNames.AFTER_COMMAND_ANNOTATION
import me.ahoo.wow.compiler.model.symbol.ModelNames.ON_COMMAND
import me.ahoo.wow.compiler.model.symbol.ModelNames.ON_COMMAND_ANNOTATION
import me.ahoo.wow.compiler.model.symbol.ModelNames.ON_SOURCING
import me.ahoo.wow.compiler.model.symbol.ModelNames.ON_SOURCING_ANNOTATION
import me.ahoo.wow.compiler.model.symbol.annotatedIn
import me.ahoo.wow.compiler.model.symbol.innerReason
import me.ahoo.wow.compiler.model.symbol.isKotlinProtected
import me.ahoo.wow.compiler.model.symbol.resolveExpanded
import me.ahoo.wow.compiler.model.symbol.unreachableReason

/** Which class is an aggregate root's state, the handlers declared on the wrong one of the two, and their type parameters. */
internal object RootStateResolver {
    /**
     * The root's state, decided explicitly, not from the order or the defaults of its constructors: a
     * root is built from its state when one of its constructors takes exactly one parameter whose class has sourcing
     * functions (`@OnSourcing`, or named `onSourcing`), and that class is the state; the root may have other
     * constructors, such as a Java no-argument one, and the parameter may have a default value. Else the root is its
     * own state. Two such constructors of different states are a problem, and so is a constructor
     * whose first parameter is a state but that takes more, and so is a state or a root with type parameters.
     */
    fun stateOf(root: KSClassDeclaration, problems: MutableList<String> = mutableListOf()): KSClassDeclaration {
        val rootName = root.simpleName.asString()
        root.unreachableReason()?.let { reason ->
            problems += "aggregate root $rootName $reason: the generated model constructs it, " +
                "so it is public or internal"
        }
        root.innerReason()?.let { reason -> problems += innerProblem("aggregate root $rootName", reason) }
        val constructors = root.getConstructors().toList()
        fun KSValueParameter.stateClass(): KSClassDeclaration? =
            (type.resolveExpanded().declaration as? KSClassDeclaration)?.takeIf { it != root && it.hasSourcingFunctions() }
        val stateConstructors = constructors.filter { it.parameters.size == 1 }
            .mapNotNull { ctor -> ctor.parameters.single().stateClass()?.let { ctor to it } }
        val states = stateConstructors.map { it.second }.distinct()
        if (states.size > 1) {
            problems += "the root's constructors take the states ${states.joinToString { it.simpleName.asString() }}: " +
                "a root is built from one state, so keep one constructor taking it"
        }
        val state = states.firstOrNull()
        if (state == null) {
            constructors.firstOrNull { it.parameters.size > 1 && it.parameters.first().stateClass() != null }?.let {
                problems += "the root's constructor must take only its state"
            }
        } else {
            problems += stateClassProblems(root, state)
            val constructor = stateConstructors.first { it.second == state }.first
            if (constructor.isPrivate()) {
                problems += "aggregate root $rootName's constructor is private: the generated model constructs it, " +
                    "so it is public or internal"
            } else if (constructor.isKotlinProtected()) {
                problems += "aggregate root $rootName's constructor is protected: the generated model constructs it " +
                    "from outside the class, so it is public or internal"
            }
        }
        return (state ?: root).also { problems += typeParameterProblems(root, it) }
    }

    /**
     * The problems of a [state], and of a [root] built from it, that have type parameters: the kernel reads a state back
     * by its class alone, and the generated model constructs the root by its class ([GenericPayloads]).
     */
    private fun typeParameterProblems(root: KSClassDeclaration, state: KSClassDeclaration): List<String> =
        listOfNotNull(
            GenericPayloads.stateProblem(state.simpleName.asString()).takeIf { GenericPayloads.isGeneric(state) },
            GenericPayloads.rootProblem(root.simpleName.asString())
                .takeIf { root != state && GenericPayloads.isGeneric(root) },
        )

    /** Whether this class, or a superclass, has a sourcing function: what makes it an aggregate's state. */
    fun KSClassDeclaration.hasSourcingFunctions(): Boolean = getAllFunctions().any {
        it.simpleName.asString() == ON_SOURCING || it.annotatedIn(ON_SOURCING_ANNOTATION) != null
    }

    /**
     * The handlers declared on the wrong class of an aggregate whose root is built from its state: command functions
     * and after hooks are the root's, sourcing functions the state's, and the generated model would not see them. A
     * handler is one annotated, or a non-private function named by the convention, as the compiler finds them on the
     * right class; a private one so named is a helper. A function the right class has too, as a root that extends its
     * state inherits the state's sourcing functions, is that class's, and is bound there. A root that is its own state
     * has none.
     */
    fun misplacedProblems(root: KSClassDeclaration, state: KSClassDeclaration): List<String> {
        if (root == state) {
            return emptyList()
        }
        /** The handlers of [annotation] or [name] of [type] that [owner] does not have, each with whether annotated. */
        fun misplaced(type: KSClassDeclaration, owner: KSClassDeclaration, name: String, annotation: String) =
            owner.getAllFunctions().toSet().let { owned ->
                type.getAllFunctions().filterNot { it in owned }.mapNotNull { function ->
                    val annotated = function.annotatedIn(annotation) != null
                    val named = function.simpleName.asString() == name && !function.isPrivate()
                    (function to annotated).takeIf { annotated || named }
                }.toList()
            }
        val rootName = root.simpleName.asString()
        val stateName = state.simpleName.asString()
        fun marked(annotated: Boolean, annotation: String, name: String) =
            if (annotated) "is annotated @${annotation.substringAfterLast('.')}" else "is named $name"
        return misplaced(state, root, ON_COMMAND, ON_COMMAND_ANNOTATION).map { (function, annotated) ->
            "the state $stateName's function ${function.simpleName.asString()} " +
                "${marked(annotated, ON_COMMAND_ANNOTATION, ON_COMMAND)}: command functions are the aggregate " +
                "root's, so move it to $rootName"
        } + misplaced(state, root, AFTER_COMMAND, AFTER_COMMAND_ANNOTATION).map { (function, annotated) ->
            "the state $stateName's function ${function.simpleName.asString()} " +
                "${marked(annotated, AFTER_COMMAND_ANNOTATION, AFTER_COMMAND)}: after hooks are the aggregate " +
                "root's, so move it to $rootName"
        } + misplaced(root, state, ON_SOURCING, ON_SOURCING_ANNOTATION).map { (function, annotated) ->
            "the aggregate root $rootName's function ${function.simpleName.asString()} " +
                "${marked(annotated, ON_SOURCING_ANNOTATION, ON_SOURCING)}: sourcing functions are the state's, " +
                "so move it to $stateName"
        }
    }

    /**
     * What keeps the generated model, in [root]'s package, from constructing [state]: its visibility, from that
     * package, or its being an inner class.
     */
    private fun stateClassProblems(root: KSClassDeclaration, state: KSClassDeclaration): List<String> = listOfNotNull(
        state.unreachableReason(root.packageName.asString())?.let { reason ->
            "state ${state.simpleName.asString()} $reason: the generated model constructs it, so it is public or internal"
        },
        state.innerReason()?.let { reason -> innerProblem("state ${state.simpleName.asString()}", reason) },
    )

    /** That [what], an inner class or one declared in one ([reason]), is constructed by the generated model. */
    private fun innerProblem(what: String, reason: String): String =
        "$what $reason: the generated model constructs it with no instance of the class around it, so it is a " +
            "top-level or nested (static) class"
}
