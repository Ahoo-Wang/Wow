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

package me.ahoo.wow.manifest.tools.schema

import com.fasterxml.classmate.ResolvedType
import com.github.victools.jsonschema.generator.CustomDefinition
import com.github.victools.jsonschema.generator.MemberScope
import com.github.victools.jsonschema.generator.Option
import com.github.victools.jsonschema.generator.SchemaGenerationContext
import com.github.victools.jsonschema.generator.SchemaGeneratorConfigBuilder
import me.ahoo.wow.manifest.tools.model.KotlinMembers
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.BooleanNode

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
 * A reference is described at two places only: as a property ([targetsOf], [takesNull]) and as a container's element or
 * a map's value ([TypeArguments.Containers]). Met as a type on its own, it stops the generation ([definitions]). A
 * property's reading of its values ([QueryFieldKeywords], [SchemaOverrides]) asks [referentOf] too, and unwraps it as
 * it does a list.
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
     * Where a value is held, [where], as a stop names it (the class and the property), and the classes whose schema the
     * module declares ([declared], `wow { schemaOverrides }`), whose declaration stands where a reference would stop.
     */
    class Held(val where: String, val declared: (Class<*>) -> Boolean)

    /**
     * What a value declared as [type], held as [held] says, is described as: null when it is no reference, or its class's
     * schema is declared; its one type argument where Jackson takes that as the referenced type and it is no reference
     * itself; the scalar a reference of no type parameter refers to, resolved by [resolve]. Any other reference stops
     * the generation.
     */
    fun referentOf(type: ResolvedType, held: Held, resolve: (Class<*>) -> ResolvedType): ResolvedType? {
        if (held.declared(type.erasedType)) return null
        return when (val reading = read(type, resolve)) {
            is Reading.Described -> reading.referent
            is Reading.Undescribed -> error(
                "Wow's JSON writes ${held.where}, a ${nameOf(type)}, as what it refers to, " +
                    "${reading.referenced.toCanonical()}, and the build describes a reference only where its one type " +
                    "argument is what it refers to, itself no reference, or where it refers to a scalar: $REMEDY",
            )
            null -> null
        }
    }

    /**
     * What a value declared as [type] refers to, where the build describes it ([referentOf]); null for a type that is no
     * reference, and for one it does not describe, which the generation stops on where it describes the value. For a
     * reading of a property's values that describes nothing itself ([QueryFieldKeywords], [SchemaOverrides]).
     */
    fun describedReferentOf(type: ResolvedType, resolve: (Class<*>) -> ResolvedType): ResolvedType? =
        (read(type, resolve) as? Reading.Described)?.referent

    /** Whether Wow's JSON writes a value declared as [type] as what it refers to. */
    fun isReference(type: ResolvedType): Boolean = javaTypeOf(type).isReferenceType

    /**
     * Fails where a map held as [held] says is keyed by a reference, [key]: no reference is described as a key, which is
     * a name, whatever schema its class is declared with.
     */
    fun requireNoReferenceKey(key: ResolvedType, held: Held) {
        val value = TypeArguments.nullableValue(key) ?: key
        check(!isReference(value)) {
            "Wow's JSON writes the keys of ${held.where}, a map keyed by a ${nameOf(value)}, as what it refers to, and " +
                "the build describes no reference as a map's key: key the map by what it refers to."
        }
    }

    /**
     * The stop on a reference, [type], unwrapped at [where] (`@JsonUnwrapped`): Wow's JSON writes the properties of what
     * it refers to in its place, which the build describes only of the referent held itself, never null.
     */
    fun unwrappedStopOf(type: ResolvedType, where: String, resolve: (Class<*>) -> ResolvedType): String {
        val referent = when (val reading = readReference(type, resolve)) {
            is Reading.Described -> nameOf(reading.referent)
            is Reading.Undescribed -> reading.referenced.toCanonical()
        }
        return "Wow's JSON unwraps $where, a ${nameOf(type)}, as the properties of what it refers to, and the build " +
            "describes a reference only as a property or a container's element, not unwrapped: hold $referent, " +
            "never null, instead, or hold the value as a property of its own (no @JsonUnwrapped)."
    }

    /** What [type] is as a reference ([referentOf]): null when it is none. */
    private fun read(type: ResolvedType, resolve: (Class<*>) -> ResolvedType): Reading? =
        if (isReference(type)) readReference(type, resolve) else null

    /** What [type], a reference, is: described as its referent, or not. */
    private fun readReference(type: ResolvedType, resolve: (Class<*>) -> ResolvedType): Reading {
        val referenced = javaTypeOf(type).referencedType
        val argument = type.typeParameters.singleOrNull()?.takeIf { javaTypeOf(it) == referenced }
        val referent = when {
            argument != null -> argument.takeUnless(::isReferenceValue)
            type.typeParameters.isEmpty() && isScalar(referenced.rawClass) -> resolve(referenced.rawClass)
            else -> null
        }
        return referent?.let { Reading.Described(it) } ?: Reading.Undescribed(referenced)
    }

    /** A reference the build describes as its [referent], or one it does not, which refers to [referenced]. */
    private sealed interface Reading {
        class Described(val referent: ResolvedType) : Reading

        class Undescribed(val referenced: JavaType) : Reading
    }

    /**
     * The first reference among the values a value declared as [type] holds through its containers (an array's items,
     * a collection's or an `Iterable`'s elements, a map's keys and values), [type] itself included, a nullable argument as its
     * own type ([TypeArguments.Nullable]); null when there is none.
     */
    fun firstAmongValues(type: ResolvedType): ResolvedType? {
        var current = TypeArguments.nullableValue(type) ?: type
        val seen = HashSet<ResolvedType>()
        while (seen.add(current)) {
            if (javaTypeOf(current).isReferenceType) return current
            val contained = when {
                current.isArray -> current.arrayElementType
                current.isInstanceOf(Map::class.java) -> {
                    val (key, value) = current.typeParametersFor(Map::class.java)
                    if (isReference(TypeArguments.nullableValue(key) ?: key)) return key
                    value
                }
                current.isInstanceOf(Collection::class.java) ->
                    current.typeParametersFor(Collection::class.java).singleOrNull()
                TypeArguments.Containers.isIterated(current.erasedType) -> current.typeParameters.singleOrNull()
                else -> null
            } ?: return null
            current = TypeArguments.nullableValue(contained) ?: contained
        }
        return null
    }

    /**
     * Describes each property of a reference type as its referent, taking null ([targetsOf], [takesNull]), and stops on
     * a reference met as a type on its own ([stopOn]): ahead of the target types and definitions [builder] is given
     * after, and in place of the generator's own flattening of an `Optional` alone. A class or a property whose schema
     * the module declares ([overrides]) is not asked: its declaration stands.
     */
    fun applyTo(builder: SchemaGeneratorConfigBuilder, overrides: SchemaOverrides) {
        val declared: (Class<*>) -> Boolean = overrides::declares
        builder.without(Option.FLATTENED_OPTIONALS)
        builder.forTypesInGeneral()
            .withCustomDefinitionProvider { type, _ -> stopOn(type, declared) }
            .withAdditionalPropertiesResolver { scope, _ -> typeValuesOf(scope.type) }
        builder.forFields().withTargetTypeOverridesResolver { targetsOf(it, overrides) }
            .withNullableCheck { takesNull(it, overrides) }
            .withAdditionalPropertiesResolver { field, context -> memberValuesOf(field, context, overrides) }
        builder.forMethods().withTargetTypeOverridesResolver { targetsOf(it, overrides) }
            .withNullableCheck { takesNull(it, overrides) }
            .withAdditionalPropertiesResolver { method, context -> memberValuesOf(method, context, overrides) }
    }

    /**
     * A reference met as a type on its own, not as a property ([targetsOf]) nor as a container's element
     * ([TypeArguments.Containers]), the two places a reference is described, its class's schema not [declared]: the
     * generation stops, naming the type, since no path here says what it is held as. No schema is written for it.
     */
    private fun stopOn(type: ResolvedType, declared: (Class<*>) -> Boolean): CustomDefinition? {
        check(declared(type.erasedType) || !isReference(type)) {
            "Wow's JSON writes a ${nameOf(type)} as what it refers to, and the build describes a reference only as a " +
                "property or a container's element, not as a type met on its own: $REMEDY"
        }
        return null
    }

    /**
     * The values of a map met as a type, which the generator resolves again where it collects a property's type
     * attributes, when they hold a reference: nothing resolved here (`true`), since the generator would ask the
     * reference's definition on its own. A map property's values are described by [TypeArguments.Containers]; a map
     * met as a type on its own is otherwise refused (a payload that is a map is no object) or refused before (an
     * any-getter's values). Null for any other type: the generator's own resolution.
     */
    private fun typeValuesOf(type: ResolvedType): JsonNode? {
        if (!type.isInstanceOf(Map::class.java)) return null
        return BooleanNode.TRUE.takeIf { firstAmongValues(type.typeParametersFor(Map::class.java)[1]) != null }
    }

    /**
     * The values of the map property [member] is, which the generator resolves again where it collects the property's
     * attributes, when they hold a reference: described as a container's element ([TypeArguments.Containers]), or
     * nothing (`true`) for a property whose schema the module declares. Null for any other property.
     */
    private fun memberValuesOf(
        member: MemberScope<*, *>,
        context: SchemaGenerationContext,
        overrides: SchemaOverrides,
    ): JsonNode? {
        if (overrides.declares(member)) return BooleanNode.TRUE
        return TypeArguments.Containers.referenceValuesOf(
            member.type,
            context,
            Held(where(member), overrides::declares)
        )
    }

    /**
     * The referent of [member]'s type as its target type ([referentOf]), its Kotlin type's nullable arguments marked
     * as a property's are ([TypeArguments.declared]), so that a `null` the referent holds is described; none for a
     * property whose schema the module declares.
     */
    fun targetsOf(member: MemberScope<*, *>, overrides: SchemaOverrides): List<ResolvedType>? {
        if (overrides.declares(member)) return null
        val declared = TypeArguments.declared(member)?.singleOrNull() ?: member.type
        return referentOf(declared, Held(where(member), overrides::declares)) { member.context.resolve(it) }
            ?.let(::listOf)
    }

    /**
     * That [member] takes null where its declared type is a reference: empty. A container's element is described by
     * [TypeArguments.Containers], a map's values included, so no item of a container is asked here; nor a property
     * whose schema the module declares, which stands whole.
     */
    fun takesNull(member: MemberScope<*, *>, overrides: SchemaOverrides): Boolean? =
        true.takeIf { !overrides.declares(member) && isReference(member.declaredType) }

    /** Where [member] is, as a stop names it: its class and its property's name, a getter's by its property's. */
    fun where(member: MemberScope<*, *>): String =
        "${member.declaringType.erasedType.name}#${KotlinMembers.nameOf(member)}"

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
