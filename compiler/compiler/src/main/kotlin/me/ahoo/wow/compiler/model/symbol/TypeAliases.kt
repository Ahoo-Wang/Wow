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

package me.ahoo.wow.compiler.model.symbol

import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSTypeAlias
import com.google.devtools.ksp.symbol.KSTypeArgument
import com.google.devtools.ksp.symbol.KSTypeParameter
import com.google.devtools.ksp.symbol.KSTypeReference

/**
 * The type [alias] stands for, its type parameters replaced by this type's arguments at any depth: `LinkedHashSet<Line>`
 * is `java.util.LinkedHashSet<Line>`, and `AsyncEvents<CartCreated>` for `typealias AsyncEvents<T> = Mono<List<T>>` is
 * `reactor.core.publisher.Mono<kotlin.collections.List<CartCreated>>`. Nullability of this type is preserved on the
 * expanded type.
 */
internal fun KSType.aliased(alias: KSTypeAlias): KSType {
    val target = alias.type.resolve()
    val parameters = alias.typeParameters.mapIndexed { index, parameter ->
        parameter.name.asString() to arguments[index]
    }.toMap()
    val substituted = if (parameters.isEmpty()) target else target.substitute(parameters)
    return if (isMarkedNullable) substituted.makeNullable() else substituted
}

/** This type with every type alias expanded, its type parameters substituted and its nullability kept. */
internal fun KSType.expandAliases(): KSType {
    val alias = declaration as? KSTypeAlias ?: return this
    return aliased(alias).expandAliases()
}

/** Replaces any [KSTypeParameter] named in [parameters] at any nesting depth within this type. */
private fun KSType.substitute(parameters: Map<String, KSTypeArgument>): KSType {
    if (arguments.isEmpty()) return this
    return replace(
        arguments.map { argument ->
            // A star projection has no type; a parameter of the target is one of the alias's own.
            val ref = argument.type ?: return@map argument
            val argType = ref.resolve()
            val parameter = argType.declaration as? KSTypeParameter
            if (parameter != null && parameter.name.asString() in parameters) {
                val mapped = parameters.getValue(parameter.name.asString())
                if (!argType.isMarkedNullable) {
                    mapped
                } else {
                    val mappedType = mapped.type?.resolve()?.makeNullable() ?: return@map mapped
                    SubstitutedTypeArgument(mapped, mappedType)
                }
            } else {
                val substituted = argType.substitute(parameters)
                if (substituted === argType) argument else SubstitutedTypeArgument(argument, substituted)
            }
        },
    )
}

private class SubstitutedTypeArgument(
    private val delegate: KSTypeArgument,
    resolved: KSType,
) : KSTypeArgument by delegate {
    override val type: KSTypeReference = SubstitutedTypeReference(delegate.type!!, resolved)
}

private class SubstitutedTypeReference(
    private val delegate: KSTypeReference,
    private val resolved: KSType,
) : KSTypeReference by delegate {
    override fun resolve(): KSType = resolved
}
