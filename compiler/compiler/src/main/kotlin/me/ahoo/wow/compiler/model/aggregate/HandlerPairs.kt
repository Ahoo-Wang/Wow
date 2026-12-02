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

import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import me.ahoo.wow.compiler.model.symbol.ModelNames.AFTER_COMMAND_ANNOTATION
import me.ahoo.wow.compiler.model.symbol.ModelNames.ON_COMMAND_ANNOTATION
import me.ahoo.wow.compiler.model.symbol.ModelNames.ON_SOURCING_ANNOTATION
import me.ahoo.wow.compiler.model.symbol.annotatedIn

/**
 * A function of an aggregate is one handler: a command function, an after hook or a sourcing function, never two. Each
 * kind is the functions found by its annotation, on the function or on the one it overrides, or by its conventional
 * name. Command functions and after hooks are the root's and sourcing functions the state's, so a function of two kinds
 * is one of the root's two, or, on a root that is its own state, a sourcing function too; on a root built from a state,
 * a sourcing function on the root is [RootStateResolver.misplacedProblems]'s.
 */
internal object HandlerPairs {
    /** What each kind of handler does, by its annotation. */
    private val DOES = mapOf(
        ON_COMMAND_ANNOTATION to "a command function decides a command",
        AFTER_COMMAND_ANNOTATION to "an after hook runs once a command function has decided",
        ON_SOURCING_ANNOTATION to "a sourcing function applies an event to the state",
    )

    /** The functions of one kind of handler, found by [annotation] or by [conventionalName]. */
    class Kind(val annotation: String, val conventionalName: String, val functions: List<KSFunctionDeclaration>) {
        /** How [function] is of this kind, as a problem names it: its annotation, or its name. */
        fun label(function: KSFunctionDeclaration): String = if (function.annotatedIn(annotation) != null) {
            "@${annotation.substringAfterLast('.')}"
        } else {
            "named $conventionalName"
        }
    }

    /**
     * The functions of [root] that are of two of the [kinds], each pair one of [problems]: a function is one handler, so
     * none of them is bound as either.
     */
    fun paired(root: String, kinds: List<Kind>, problems: MutableList<String>): Set<KSFunctionDeclaration> {
        val paired = LinkedHashSet<KSFunctionDeclaration>()
        kinds.forEachIndexed { index, first ->
            kinds.drop(index + 1).forEach { second ->
                first.functions.filter { it in second.functions }.forEach {
                    paired += it
                    problems += "the aggregate root $root's function ${it.simpleName.asString()} is both " +
                        "${first.label(it)} and ${second.label(it)}: ${DOES[first.annotation]} and " +
                        "${DOES[second.annotation]}, so declare them as two functions"
                }
            }
        }
        return paired
    }
}
