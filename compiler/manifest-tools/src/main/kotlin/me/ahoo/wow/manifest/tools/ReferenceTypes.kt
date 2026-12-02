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

package me.ahoo.wow.manifest.tools

import com.fasterxml.classmate.ResolvedType
import com.github.victools.jsonschema.generator.CustomDefinition
import com.github.victools.jsonschema.generator.CustomDefinitionProviderV2
import com.github.victools.jsonschema.generator.MemberScope
import com.github.victools.jsonschema.generator.Option
import com.github.victools.jsonschema.generator.SchemaGeneratorConfigBuilder
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType

/**
 * The reference types Wow's JSON writes as what they refer to: an `Optional`, an `AtomicReference`, whatever Jackson
 * takes as one (`JavaType.isReferenceType`) as Wow's mapper ([StateJson.mapper]) sees the class. An empty reference
 * is written as `null`. One place decides which the build describes, and as what ([referentOf]): a reference whose one
 * type argument is its referent, itself no reference (`Optional<X>`, `AtomicReference<X>`, a `Ref<T>` extending
 * `AtomicReference<T>`), as that argument; one of no type parameter that refers to a scalar (an `OptionalInt`), as
 * the scalar. Every other reference stops the generation, naming it and where it is held, and saying what to declare
 * instead ([REMEDY]): a subclass that fixes or wraps its referent, one with a type parameter of its own that is not its
 * referent, a reference of a reference. Jackson decides, by the class's own type: no list of names.
 *
 * Each place the generator meets a reference asks it: a property ([targetsOf], [takesNull]), a container's element and
 * a map's value ([TypeArguments.Containers]), the type met on its own ([definitions]), and a property's reading of its
 * values ([QueryFieldKeywords], [SchemaOverrides]), which unwraps it as it does a list.
 */
internal object ReferenceTypes {
    /** What a stop says to do: X is what the reference refers to. */
    const val REMEDY: String = "declare it as Optional<X> or AtomicReference<X>, or hold X?"

    /**
     * Whether [type], a class, is a reference that refers to its one type argument (`Optional`, `AtomicReference`, a
     * `Ref<T>` extending `AtomicReference<T>`): asked of Jackson with that argument bound to a type of its own.
     */
    fun refersToArgument(type: Class<*>): Boolean {
        if (type.typeParameters.size != 1) return false
        val java = StateJson.mapper.typeFactory.constructParametricType(type, Argument::class.java)
        return java.isReferenceType && java.referencedType.rawClass == Argument::class.java
    }

    /**
     * What a value declared as [type], held at [where], is described as: null when it is no reference; its one type
     * argument where Jackson takes that as the referenced type and it is no reference itself; the scalar a reference
     * of no type parameter refers to, resolved by [resolve]. Any other reference stops the generation.
     */
    fun referentOf(type: ResolvedType, where: String, resolve: (Class<*>) -> ResolvedType): ResolvedType? {
        val java = javaTypeOf(type)
        if (!java.isReferenceType) return null
        val referenced = java.referencedType
        val argument = type.typeParameters.singleOrNull()?.takeIf { javaTypeOf(it) == referenced }
        val referent = when {
            argument != null -> argument.takeUnless(::isReferenceValue)
            type.typeParameters.isEmpty() && isScalar(referenced.rawClass) -> resolve(referenced.rawClass)
            else -> null
        }
        return referent ?: error(
            "Wow's JSON writes $where, a ${nameOf(type)}, as what it refers to, ${referenced.toCanonical()}, and the " +
                "build describes a reference only where its one type argument is what it refers to, itself no " +
                "reference, or where it refers to a scalar: $REMEDY",
        )
    }

    /**
     * The first reference among the values a value declared as [type] holds through its containers (an array's items,
     * a collection's or an `Iterable`'s elements, a map's values), [type] itself included; null when there is none.
     * [type] is resolved from a member's declared Java type, which marks no argument as nullable.
     */
    fun firstAmongValues(type: ResolvedType): ResolvedType? {
        var current = type
        val seen = HashSet<ResolvedType>()
        while (seen.add(current)) {
            if (javaTypeOf(current).isReferenceType) return current
            val contained = when {
                current.isArray -> current.arrayElementType
                current.isInstanceOf(Map::class.java) -> current.typeParametersFor(Map::class.java).lastOrNull()
                current.isInstanceOf(Collection::class.java) ->
                    current.typeParametersFor(Collection::class.java).singleOrNull()
                TypeArguments.Containers.isIterated(current.erasedType) -> current.typeParameters.singleOrNull()
                else -> null
            } ?: return null
            current = contained
        }
        return null
    }

    /**
     * Describes each property of a reference type as its referent, taking null ([targetsOf], [takesNull]), and the type
     * itself as its referent ([definitions]): ahead of the target types and definitions [builder] is given after, and in
     * place of the generator's own flattening of an `Optional` alone.
     */
    fun applyTo(builder: SchemaGeneratorConfigBuilder) {
        builder.without(Option.FLATTENED_OPTIONALS)
        builder.forTypesInGeneral().withCustomDefinitionProvider(definitions)
        builder.forFields().withTargetTypeOverridesResolver(::targetsOf).withNullableCheck(::takesNull)
        builder.forMethods().withTargetTypeOverridesResolver(::targetsOf).withNullableCheck(::takesNull)
    }

    /**
     * A reference's definition wherever the generator meets the type itself, not a property of it (a map's values, which
     * the generator asks of the map's type): its referent's, in place, so no definition of the reference is written.
     */
    private val definitions = CustomDefinitionProviderV2 { type, context ->
        referentOf(type, "a value") { context.typeContext.resolve(it) }?.let { referent ->
            CustomDefinition(
                context.createDefinitionReference(referent),
                CustomDefinition.DefinitionType.INLINE,
                CustomDefinition.AttributeInclusion.NO,
            )
        }
    }

    /**
     * The referent of [member]'s type as its target type ([referentOf]), its Kotlin type's nullable arguments marked
     * as a property's are ([TypeArguments.declared]), so that a `null` the referent holds is described.
     */
    fun targetsOf(member: MemberScope<*, *>): List<ResolvedType>? {
        val declared = TypeArguments.declared(member)?.singleOrNull() ?: member.type
        return referentOf(declared, where(member)) { member.context.resolve(it) }?.let(::listOf)
    }

    /** That [member] takes null where its declared type, or its container's element, is a reference: empty. */
    fun takesNull(member: MemberScope<*, *>): Boolean? {
        var declared = member.declaredType
        if (member.isFakeContainerItemScope && member.context.isContainerType(declared)) {
            declared = member.context.getContainerItemType(declared)
        }
        return true.takeIf { javaTypeOf(declared).isReferenceType }
    }

    /** Where [member] is, as a stop names it: its class and its name. */
    fun where(member: MemberScope<*, *>): String = "${member.declaringType.erasedType.name}#${member.declaredName}"

    /** Whether a value of [type], or of the type a nullable argument of it holds, is a reference itself. */
    private fun isReferenceValue(type: ResolvedType): Boolean =
        javaTypeOf(TypeArguments.nullableValue(type) ?: type).isReferenceType

    private fun isScalar(type: Class<*>): Boolean = type.isPrimitive || type in WireTypes.SCALARS

    /** [type] as an author writes it: its class, and its type arguments, each so. */
    private fun nameOf(type: ResolvedType): String = type.erasedType.name +
        type.typeParameters.takeIf { it.isNotEmpty() }?.joinToString(", ", "<", ">") { nameOf(it) }.orEmpty()

    /** [type] as Jackson constructs it, with its arguments. */
    private fun javaTypeOf(type: ResolvedType): JavaType {
        val factory = StateJson.mapper.typeFactory
        val arguments = type.typeParameters
        return when {
            type.isArray -> factory.constructArrayType(javaTypeOf(type.arrayElementType))
            arguments.isEmpty() -> factory.constructType(type.erasedType)
            else -> factory.constructParametricType(type.erasedType, *arguments.map(::javaTypeOf).toTypedArray())
        }
    }

    /** A type of its own, bound to a reference's type parameter to see whether Jackson takes it as the referent. */
    private class Argument
}
