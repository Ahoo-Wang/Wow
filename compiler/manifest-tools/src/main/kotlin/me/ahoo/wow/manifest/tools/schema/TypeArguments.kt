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
import com.github.victools.jsonschema.generator.CustomDefinitionProviderV2
import com.github.victools.jsonschema.generator.CustomPropertyDefinition
import com.github.victools.jsonschema.generator.CustomPropertyDefinitionProvider
import com.github.victools.jsonschema.generator.MemberScope
import com.github.victools.jsonschema.generator.SchemaGenerationContext
import com.github.victools.jsonschema.generator.TypeContext
import me.ahoo.wow.manifest.tools.model.KotlinMembers
import me.ahoo.wow.manifest.tools.model.WrittenShapes
import me.ahoo.wow.manifest.tools.model.isValueClass
import tools.jackson.databind.node.ObjectNode
import java.lang.reflect.AnnotatedElement
import kotlin.reflect.KType
import kotlin.reflect.full.primaryConstructor

/**
 * The nullability of a type's arguments where the type is used, which the JVM erases and Kotlin's type keeps: a
 * `Box<String?>` and a `Box<String>` are two schemas, and a `List<Item?>` holds nulls where a `List<Item>` does not.
 *
 * - Where a member is declared, each type argument its Kotlin type marks nullable, at any depth, is resolved as a
 *   [Nullable] of itself ([declared]): `Box<String?>` is resolved as `Box<Nullable<String>>`. A parameterized class is
 *   so a definition of its own, keyed `a.Box(java.lang.String?)`, whose members typed by the parameter accept null,
 *   while `Box<String>` keeps `a.Box(java.lang.String)` and its non-null members; a [Nullable] value is written as a
 *   nullable value is ([nullable]).
 * - A property's list, set, object array, declared iterable or map is written where it is used ([Containers]), never
 *   as a definition of its erased type, each element or value nullable as its type argument is.
 */
internal object TypeArguments {
    private const val TYPE = "type"
    private const val ITEMS = "items"
    private const val ADDITIONAL_PROPERTIES = "additionalProperties"
    private const val ANY_OF = "anyOf"
    private const val ARRAY = "array"
    private const val OBJECT = "object"
    private const val NULL = "null"
    private const val REF = "\$ref"
    private const val NULLABLE_MARK = '?'
    private const val GENERATOR_MARK = '*'
    private val PLATFORM_PACKAGES = WrittenShapes.PLATFORM_PACKAGES

    /** A type argument that accepts null where its type is used: a marker of the resolved types, never built. */
    @Suppress("unused")
    class Nullable<T> private constructor()

    /** The type a [Nullable] of it holds, null for any other type. */
    fun nullableValue(type: ResolvedType): ResolvedType? =
        type.typeParameters.singleOrNull()?.takeIf { type.erasedType == Nullable::class.java }

    /**
     * The key the generator is given for the definition [key]: the generator keeps no `?` in a key, so a nullable
     * argument is spelled with [GENERATOR_MARK], which no binary name holds, until [restored] spells it `?` again.
     */
    fun generatorKey(key: String): String = key.replace(NULLABLE_MARK, GENERATOR_MARK)

    /** The [generated] definitions with their keys, and the references to them, spelled as [generatorKey] was given. */
    fun restored(generated: Map<String, Map<String, Any?>>): Map<String, Map<String, Any?>> =
        generated.entries.associate { (key, schema) ->
            @Suppress("UNCHECKED_CAST")
            key.replace(GENERATOR_MARK, NULLABLE_MARK) to restoredRefs(schema) as Map<String, Any?>
        }

    private fun restoredRefs(node: Any?): Any? = when (node) {
        is Map<*, *> -> node.entries.associate { (key, value) ->
            key.toString() to if (key == REF && value is String) value.replace(GENERATOR_MARK, NULLABLE_MARK) else restoredRefs(value)
        }
        is List<*> -> node.map(::restoredRefs)
        else -> node
    }

    /** [member]'s type with each argument its Kotlin type marks nullable a [Nullable] of it; null when it has none. */
    fun declared(member: MemberScope<*, *>): List<ResolvedType>? {
        val kotlinType = KotlinMembers.typeOf(member) ?: return null
        return marked(member.type, kotlinType, member.context)?.let(::listOf)
    }

    /** [type] with the arguments [kotlinType] marks nullable as [Nullable]s, at any depth; null when none is. */
    private fun marked(type: ResolvedType, kotlinType: KType, context: TypeContext): ResolvedType? {
        val parameters = type.typeParameters
        if (parameters.isEmpty() || parameters.size != kotlinType.arguments.size) return null
        val arguments = parameters.mapIndexed { index, parameter ->
            val argument = kotlinType.arguments[index].type ?: return@mapIndexed parameter
            val inner = marked(parameter, argument, context) ?: parameter
            // `Any?` is any value already, null included: nothing to mark.
            val nullable = argument.isMarkedNullable && inner.erasedType != Any::class.java
            if (nullable) context.resolve(Nullable::class.java, inner) else inner
        }
        return if (arguments == parameters) null else context.resolve(type.erasedType, *arguments.toTypedArray())
    }

    /**
     * A [Nullable] value, wherever the generator meets one: a member typed by a nullable argument; a class whose schema
     * the module declares ([declared]) stands where a reference would stop ([ReferenceTypes]).
     */
    fun definitionsOf(declared: (Class<*>) -> Boolean): CustomDefinitionProviderV2 =
        CustomDefinitionProviderV2 { type, context ->
            nullableValue(type)?.let { value ->
                CustomDefinition(
                    nullable(value, null, context, ReferenceTypes.Held("a value", declared)),
                    CustomDefinition.DefinitionType.INLINE,
                    CustomDefinition.AttributeInclusion.NO,
                )
            }
        }

    /**
     * The schema of a value of [type], of the Kotlin type [kotlinType] when known, or `null`, as a nullable property is
     * written: a container or a scalar by a type union, any other value by a `null` alternative beside its reference.
     * [held] says where it is held, as a stop on a reference among its values names it.
     */
    private fun nullable(
        type: ResolvedType,
        kotlinType: KType?,
        context: SchemaGenerationContext,
        held: ReferenceTypes.Held,
    ): ObjectNode {
        // A reference is described as its referent, taking null, or stops ([ReferenceTypes]), never as a type alone.
        ReferenceTypes.referentOf(type, held) { context.typeContext.resolve(it) }?.let { referent ->
            return nullable(referent, kotlinType?.arguments?.singleOrNull()?.type, context, held)
        }
        Containers.container(type, kotlinType, context, held)?.let { return context.makeNullable(it) }
        if (isScalar(type.erasedType)) return context.makeNullable(context.createDefinition(type))
        // The reference is filled in, or replaced by a definition's reference, once the generation ends.
        return context.generatorConfig.createObjectNode().apply {
            putArray(ANY_OF)
                .add(context.generatorConfig.createObjectNode().put(TYPE, NULL))
                .add(context.createDefinitionReference(type))
        }
    }

    /**
     * A value of the platform written as a JSON scalar: a number, a string, a boolean, an enumeration, a time. A
     * nullable value is never a primitive: a type argument, or an object array's element, is a boxed class.
     */
    private fun isScalar(type: Class<*>): Boolean = type.isEnum || PLATFORM_PACKAGES.any { type.name.startsWith(it) }

    /**
     * A property's list, set, object array, declared iterable or map, written where it is used, never as a definition
     * of its erased type
     * (two `Map<String, Long>` and one `Map<String, Long?>` are three schemas, not one shared definition): each element
     * or value accepts null when its type argument is nullable, at any depth (`List<Map<String, Item?>>`), the way a
     * nullable property does. A collection's or a map's arguments are [Nullable]s where they accept null ([declared]);
     * an object array's element is nullable as its Kotlin type argument is, which an array type cannot carry. A Java
     * or platform type argument is not nullable; a primitive array is left to the generator. A value declared as an
     * `Iterable` or a `Sequence` ([isIterated]) is an array too. A value class that is itself a collection or a map is
     * the one it holds, which Wow's JSON writes: the interface it implements may name its elements by a wider type
     * (`value class Contacts(val all: List<Contact>) : Collection<Any> by all`), whose schema would say less of them.
     */
    object Containers {
        /**
         * Whether a value declared as [type] is a list or a sequence Jackson writes as an array, as it does a
         * collection: an `Iterable` (Kotlin's `Iterable` and `MutableIterable` alike) or a `Sequence`, not a class
         * implementing one, which Jackson writes as a bean.
         */
        fun isIterated(type: Class<*>): Boolean = type == Iterable::class.java || type == Sequence::class.java

        /**
         * The values of a map, held as [held] says, when they hold a reference, through their containers: described as
         * a container's element is ([element]), the referent taking null, or the stop. The generator resolves a map
         * property's values again where it collects its attributes, asking the reference's definition on its own,
         * which stops the generation ([ReferenceTypes]). Null for any other type.
         */
        fun referenceValuesOf(
            type: ResolvedType,
            context: SchemaGenerationContext,
            held: ReferenceTypes.Held
        ): ObjectNode? {
            if (!type.isInstanceOf(Map::class.java)) return null
            val values = type.typeParametersFor(Map::class.java)[1]
            ReferenceTypes.firstAmongValues(values) ?: return null
            return element(values, null, context, held)
        }

        /**
         * The provider of the properties [M] are: fields, or the getters of computed properties; a class whose schema
         * the module declares ([declared]) stands where a reference among the elements would stop. A property of a
         * reference is described as its referent ([ReferenceTypes.targetsOf]), so its Kotlin type's argument types it.
         */
        fun <M : MemberScope<*, *>> of(declared: (Class<*>) -> Boolean): CustomPropertyDefinitionProvider<M> =
            CustomPropertyDefinitionProvider { member, context ->
                if (member.isFakeContainerItemScope) return@CustomPropertyDefinitionProvider null
                val kotlinType = KotlinMembers.typeOf(member)?.let { declaredType ->
                    if (ReferenceTypes.isReference(
                            member.declaredType
                        )
                    ) {
                        declaredType.arguments.singleOrNull()?.type
                    } else {
                        declaredType
                    }
                }
                val held = ReferenceTypes.Held(ReferenceTypes.where(member), declared)
                val authored = MapKeys.hasKeySerializer(annotationsOf(member))
                container(member.type, kotlinType, context, held, authored)
                    ?.let { CustomPropertyDefinition(it, CustomDefinition.AttributeInclusion.YES) }
            }

        /**
         * The schema of [type] when it is a container, an array's element typed by [kotlinType]'s, else null; [held] says
         * where it is held, as a stop on a reference among its elements or as a map's key names it. A map says what
         * its key is ([MapKeys.schemaOf]), [authored] when its property gives it a key serializer.
         */
        fun container(
            type: ResolvedType,
            kotlinType: KType?,
            context: SchemaGenerationContext,
            held: ReferenceTypes.Held,
            authored: Boolean = false,
        ): ObjectNode? {
            heldBy(type, context)?.let { (value, valueKotlinType) ->
                return container(value, valueKotlinType, context, held, authored)
            }
            val erased = type.erasedType
            val (keyword, element) = when {
                erased.isArray && !erased.componentType.isPrimitive -> ITEMS to type.arrayElementType
                Collection::class.java.isAssignableFrom(erased) ->
                    ITEMS to context.typeContext.getContainerItemType(type)
                isIterated(erased) -> ITEMS to (type.typeParameters.singleOrNull() ?: return null)
                // A map has its two parameters, resolved (to `Object` when raw); its key is no reference.
                Map::class.java.isAssignableFrom(erased) -> {
                    val (key, value) = type.typeParametersFor(Map::class.java)
                    ReferenceTypes.requireNoReferenceKey(key, held)
                    ADDITIONAL_PROPERTIES to value
                }
                else -> return null
            }
            val elementKotlinType = kotlinType?.arguments?.getOrNull(if (keyword == ITEMS) 0 else 1)?.type
            return context.generatorConfig.createObjectNode().apply {
                put(TYPE, if (keyword == ITEMS) ARRAY else OBJECT)
                // Any value at all, null included, is left unsaid, as the generator leaves it out of a free map.
                element.takeIf { it.erasedType != Any::class.java }?.let {
                    set(keyword, element(it, elementKotlinType, context, held))
                }
                if (Set::class.java.isAssignableFrom(erased)) put(WireTypes.UNIQUE_ITEMS, true)
                putKey(this, type, context, authored)
            }
        }

        /** What [type] holds when it is a value class that is itself a collection or a map, with its Kotlin type. */
        private fun heldBy(type: ResolvedType, context: SchemaGenerationContext): Pair<ResolvedType, KType>? {
            val erased = type.erasedType
            val isContainer = Collection::class.java.isAssignableFrom(erased) || Map::class.java.isAssignableFrom(erased)
            if (!isContainer || !erased.isValueClass()) return null
            // A value class has one field, and one parameter of its primary constructor.
            val value = context.typeContext.resolveWithMembers(type).memberFields.single().type
            return value to checkNotNull(erased.kotlin.primaryConstructor).parameters.single().type
        }

        /** What the key of [type] is, in its [schema], when it is a map ([MapKeys.schemaOf]). */
        private fun putKey(
            schema: ObjectNode,
            type: ResolvedType,
            context: SchemaGenerationContext,
            authored: Boolean,
        ) {
            val parameters = type.typeParametersFor(Map::class.java) ?: return
            val key = nullableValue(parameters[0]) ?: parameters[0]
            MapKeys.schemaOf(key.erasedType, context, authored)?.let { schema.set(SchemaShapes.PROPERTY_NAMES, it) }
        }

        /** What annotates [member]: itself, its getter and the constructor's parameter it is declared by. */
        private fun annotationsOf(member: MemberScope<*, *>): List<Annotation> =
            (listOf(member.rawMember) + KotlinMembers.gettersOf(member)).distinct()
                .flatMap { (it as AnnotatedElement).annotations.asList() } + MapKeys.parameterAnnotationsOf(member)

        private fun element(
            type: ResolvedType,
            kotlinType: KType?,
            context: SchemaGenerationContext,
            held: ReferenceTypes.Held,
        ): ObjectNode {
            nullableValue(type)?.let { return nullable(it, kotlinType, context, held) }
            // A reference is written as its referent, an empty one as null ([ReferenceTypes]), or stops.
            ReferenceTypes.referentOf(type, held) { context.typeContext.resolve(it) }?.let { referent ->
                return nullable(referent, kotlinType?.arguments?.singleOrNull()?.type, context, held)
            }
            if (kotlinType?.isMarkedNullable == true) return nullable(type, kotlinType, context, held)
            return container(type, kotlinType, context, held) ?: context.createDefinitionReference(type)
        }
    }
}
