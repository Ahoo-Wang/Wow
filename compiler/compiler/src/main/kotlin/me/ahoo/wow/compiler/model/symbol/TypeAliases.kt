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

import com.google.devtools.ksp.getAllSuperTypes
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFile
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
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

/** Source files of every type alias encountered while expanding this type. */
internal fun KSType.aliasFiles(): List<KSFile> = buildList {
    var current = this@aliasFiles
    while (true) {
        val alias = current.declaration as? KSTypeAlias ?: break
        alias.containingFile?.let(::add)
        current = current.aliased(alias)
    }
}

/**
 * The type this reference declares, as Kotlin and the generated code read it: every type alias expanded, its own and
 * its type arguments' at any depth ([expandAliases]), nullability and variance kept. `typealias OrderId = String`
 * makes `OrderId` a `kotlin.String` and `Repository<OrderAlias>` a `Repository<Order>`. A reader that compares a
 * declared type, names it in generated code or derives its Java type reads it through this, never by the alias's own
 * declaration, which no compiled class keeps.
 */
internal fun KSTypeReference.resolveExpanded(): KSType = resolve().expandedInFull()

/**
 * The type this function declares it returns, read as [resolveExpanded] reads a type. KSP gives every declared
 * function of a build a return type; null is kept for one without, which is read as returning nothing rather than
 * failing the processor.
 */
internal fun KSFunctionDeclaration.declaredReturn(): KSType? = returnType?.resolveExpanded()

/**
 * Every supertype of this class, transitively, as KSP's `getAllSuperTypes()` walks them, each read as
 * [resolveExpanded] reads a type: KSP walks on through a supertype written through a type alias (`class Totals :
 * Base()` for `typealias Base = Retrying`) but gives that supertype as the alias, whose declaration no compiled class
 * keeps. A read of a class's whole supertype hierarchy goes through this.
 */
internal fun KSClassDeclaration.allSuperTypesExpanded(): Sequence<KSType> =
    getAllSuperTypes().map { it.expandedInFull() }.distinct()

/**
 * The declarations of every supertype of this class, transitively: each class, and each type alias a supertype is
 * written through beside the class it names, so the files of both are among what a generated file is written from.
 */
internal fun KSClassDeclaration.allSuperTypeDeclarations(): Sequence<KSDeclaration> =
    (getAllSuperTypes().map { it.declaration } + allSuperTypesExpanded().map { it.declaration }).distinct()

/** This type with every type alias expanded at any depth: itself, then each type argument's. */
internal fun KSType.expandedInFull(): KSType {
    val expanded = expandAliases()
    if (expanded.arguments.isEmpty()) return expanded
    var changed = false
    val arguments = expanded.arguments.map { argument ->
        // A star projection has no type.
        val reference = argument.type ?: return@map argument
        val type = reference.resolve()
        val inFull = type.expandedInFull()
        if (inFull === type) {
            argument
        } else {
            changed = true
            SubstitutedTypeArgument(argument, inFull)
        }
    }
    return if (changed) expanded.replace(arguments) else expanded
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
