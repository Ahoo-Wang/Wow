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
 * is written as `null`. The generator describes such a value as its referent, taking null ([targetsOf], [takesNull]),
 * a container's element and a map's value included ([TypeArguments.Containers]), and a property's reading of its
 * values unwraps it as it does a list ([QueryFieldKeywords], [SchemaOverrides]). Jackson decides which types those are
 * and what they refer to, by the class's own type: no list of names.
 */
internal object ReferenceTypes {
    /** Whether Wow's JSON writes a value declared as [type] as what it refers to. */
    fun isReference(type: Class<*>): Boolean = StateJson.mapper.typeFactory.constructType(type).isReferenceType

    /**
     * What a value declared as [type] refers to, when Wow's JSON writes it as its referent: the argument of [type]
     * Jackson takes as the referenced type, or that type itself where no argument is (a class extending
     * `AtomicReference<Card>`, an `OptionalInt`), resolved by [resolve]; null for any other type.
     */
    fun referentOf(type: ResolvedType, resolve: (Class<*>) -> ResolvedType): ResolvedType? {
        val java = javaTypeOf(type)
        if (!java.isReferenceType) return null
        val referenced = java.referencedType
        return type.typeParameters.firstOrNull { javaTypeOf(it) == referenced } ?: resolve(referenced.rawClass)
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
        referentOf(type) { context.typeContext.resolve(it) }?.let { referent ->
            CustomDefinition(
                context.createDefinitionReference(referent),
                CustomDefinition.DefinitionType.INLINE,
                CustomDefinition.AttributeInclusion.NO,
            )
        }
    }

    /** The referent of [member]'s type as its target type, as the generator flattens a reference ([referentOf]). */
    fun targetsOf(member: MemberScope<*, *>): List<ResolvedType>? =
        referentOf(member.type) { member.context.resolve(it) }?.let(::listOf)

    /** That [member] takes null where its declared type, or its container's element, is a reference: empty. */
    fun takesNull(member: MemberScope<*, *>): Boolean? {
        var declared = member.declaredType
        if (member.isFakeContainerItemScope && member.context.isContainerType(declared)) {
            declared = member.context.getContainerItemType(declared)
        }
        return true.takeIf { javaTypeOf(declared).isReferenceType }
    }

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
}
