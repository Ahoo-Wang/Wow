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
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSValueParameter
import me.ahoo.wow.compiler.model.symbol.ModelNames.STRING
import me.ahoo.wow.compiler.model.symbol.isKotlinProtected
import me.ahoo.wow.compiler.model.symbol.javaPackageReason
import me.ahoo.wow.compiler.model.symbol.renderInFull
import me.ahoo.wow.compiler.model.symbol.resolveExpanded

/** The constructor the generated model builds an aggregate's initial state with, and its arguments. */
internal object StateConstructors {
    /**
     * The arguments the initial state is built with. The recommended constructor is `()`, or one whose
     * parameters all have default values: the aggregate's identity lives in its ref and stream, so the state is built
     * without arguments, and a defaulted `String` keeps its default. Allowed alternatives, for a domain that cannot
     * work without the id: `(id: String)`, built with `ref.id`, and `(id: String, tenantId: String)`, built with
     * `ref.id, ref.tenantId`, with no default: the id and the tenant id are passed by position, so a constructor of
     * two `String`s that defaults one is refused, which would take the tenant id in a parameter of another meaning.
     */
    fun stateArguments(
        state: KSClassDeclaration,
        generatedPackage: String,
        problems: MutableList<String>,
    ): List<String> {
        // The primary constructor when it is one of these forms, as before; else any other the generated model can call
        // (#6838), by the forms' order: a secondary `()` beside a primary that takes the state's fields. The model is
        // generated in [generatedPackage], the root's, so a Java constructor visible in another package only is out of
        // its reach (#9847).
        val (reachable, otherPackage) = state.getConstructors().filterNot { it.isPrivate() || it.isKotlinProtected() }
            .partition { it.javaPackageReason(generatedPackage) == null }
        val primary = state.primaryConstructor?.takeIf { it in reachable }
        return primary?.let { argumentsOf(it.parameters) }
            ?: reachable.mapNotNull { argumentsOf(it.parameters) }.minByOrNull { it.size }
            ?: otherPackageProblem(state, otherPackage, generatedPackage, problems)
            ?: stateConstructorProblem(state, problems)
    }

    /**
     * That the state's constructor of one of the forms is a Java constructor of another package than
     * [generatedPackage], visible in its own package only; null when none of [otherPackage] has one of the forms.
     */
    private fun otherPackageProblem(
        state: KSClassDeclaration,
        otherPackage: List<KSFunctionDeclaration>,
        generatedPackage: String,
        problems: MutableList<String>,
    ): List<String>? {
        val constructor = otherPackage.firstOrNull { argumentsOf(it.parameters) != null } ?: return null
        val name = state.simpleName.asString()
        val parameters = constructor.parameters.joinToString { it.type.resolveExpanded().renderInFull() }
        problems += "state $name's constructor $name($parameters) ${constructor.javaPackageReason(generatedPackage)}: " +
            "the generated model, in package $generatedPackage, calls it, so it is public"
        return emptyList()
    }

    /** The arguments a state constructor of [parameters] is called with, or null when it is none of the forms. */
    private fun argumentsOf(parameters: List<KSValueParameter>): List<String>? {
        val strings = parameters.all { it.type.resolveExpanded().declaration.qualifiedName?.asString() == STRING }
        return when {
            parameters.all { it.hasDefault } -> emptyList()
            parameters.any { it.hasDefault } -> null
            parameters.size == 1 && strings -> listOf("ref.id")
            parameters.size == 2 && strings -> listOf("ref.id", "ref.tenantId")
            else -> null
        }
    }

    private fun stateConstructorProblem(state: KSClassDeclaration, problems: MutableList<String>): List<String> {
        // The primary constructor the generated model can call, as written, which is none of the forms.
        val primary = state.primaryConstructor?.takeUnless { it.isPrivate() || it.isKotlinProtected() }
        val written = primary?.parameters?.joinToString(prefix = "; its constructor is (", postfix = ")") {
            "${it.name?.asString()}: ${it.type}" + if (it.hasDefault) " = …" else ""
        }.orEmpty()
        problems += "the state ${state.simpleName.asString()} needs a constructor () (recommended: the aggregate's " +
            "id is in its ref), or one whose parameters all have default values; (id: String) and (id: String, " +
            "tenantId: String), with no default, are allowed when the domain needs the id, which they receive by " +
            "position$written"
        return emptyList()
    }
}
