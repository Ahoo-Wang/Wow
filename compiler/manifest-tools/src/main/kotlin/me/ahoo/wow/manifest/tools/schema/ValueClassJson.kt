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

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonValue
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.util.Converter
import java.lang.reflect.GenericArrayType
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.TypeVariable
import java.lang.reflect.WildcardType
import kotlin.reflect.KTypeParameter
import kotlin.reflect.jvm.kotlinFunction

/**
 * What a value class says of its own JSON (#11049): its `@JsonValue` function, its `@JsonCreator`s, and the serializer
 * and the deserializer it names.
 */
internal object ValueClassJson {
    /** Kotlin's own name of each constructor of a value class: a static function, which carries its annotations. */
    private const val CONSTRUCTOR = "constructor-impl"
    private const val UNBOX = "unbox-impl"

    /** The function of a value class that a `@JsonValue` writes it as: static, as the held property's getter is not. */
    fun functionOf(type: Class<*>): Method? = type.declaredMethods.firstOrNull {
        Modifier.isStatic(it.modifiers) && it.getAnnotation(JsonValue::class.java)?.value == true
    }

    /**
     * The functions and constructors of a value class that a `@JsonCreator` marks, in the order of their names. A
     * primary constructor's is on the private one of the JVM as well, which nothing asks.
     */
    fun creatorsOf(type: Class<*>): List<Method> = type.declaredMethods.filter { creator ->
        Modifier.isStatic(creator.modifiers) &&
            creator.getAnnotation(JsonCreator::class.java)?.let { it.mode != JsonCreator.Mode.DISABLED } == true
    }.sortedWith(compareBy(::nameOf, Method::toString))

    /**
     * The `@JsonCreator` of one value by which a value class is read. None of two: of a scalar's, the Kotlin module asks
     * the one that the JVM lists first, which differs from one run to the next.
     */
    fun creatorOf(type: Class<*>): Method? = creatorsOf(type).singleOrNull()?.takeIf { it.parameterCount == 1 }

    /**
     * Whether a value class is read otherwise than as what it holds. A `@JsonCreator` on its primary constructor is not:
     * that makes it as Kotlin does. One on another constructor takes another type than it holds.
     */
    fun saysHowItIsRead(type: Class<*>): Boolean = functionOf(type) != null ||
        creatorsOf(type).any { !isPrimaryConstructor(it) } || isReader(type.getAnnotation(JsonDeserialize::class.java))

    /** Whether [creator] is what Kotlin compiles the primary constructor to: it takes what the value class holds. */
    private fun isPrimaryConstructor(creator: Method): Boolean = creator.name == CONSTRUCTOR &&
        creator.parameterTypes.singleOrNull() == creator.declaringClass.getDeclaredMethod(UNBOX).returnType

    /** [creator] as its source names it: a function's own name, or a constructor. */
    fun nameOf(creator: Method): String =
        if (creator.name == CONSTRUCTOR) "constructor" else "${creator.name.substringBefore('-')}()"

    /**
     * The type parameter that [creator], of one value, takes and that is not the class's own, of the same name: a
     * function has its own, `<T> of(values: List<T>): Values<T>`, and Jackson knows of it no more than its name. Null
     * for none.
     */
    fun unknownParameterOf(creator: Method): String? {
        val own = creator.declaringClass.typeParameters.map { it.name }
        // Of a constructor, Kotlin reflects no function, and its type parameters are the class's.
        val made = runCatching { creator.kotlinFunction }.getOrNull()?.returnType
        return typeVariablesOf(creator.genericParameterTypes.single()).firstOrNull { name ->
            name !in own ||
                made != null && (made.arguments[own.indexOf(name)].type?.classifier as? KTypeParameter)?.name != name
        }
    }

    /** The names of the type variables in [type], at any depth. */
    fun typeVariablesOf(type: Type): List<String> = when (type) {
        is TypeVariable<*> -> listOf(type.name)
        is ParameterizedType -> type.actualTypeArguments.flatMap(::typeVariablesOf)
        is WildcardType -> type.upperBounds.flatMap(::typeVariablesOf)
        is GenericArrayType -> typeVariablesOf(type.genericComponentType)
        else -> emptyList()
    }

    /** Whether [annotation] names a serializer or a converter of its author's. */
    fun isWriter(annotation: JsonSerialize?): Boolean = annotation != null &&
        (annotation.using != ValueSerializer.None::class || annotation.converter != Converter.None::class)

    /** Whether [annotation] names a deserializer or a converter of its author's. */
    fun isReader(annotation: JsonDeserialize?): Boolean = annotation != null &&
        (annotation.using != ValueDeserializer.None::class || annotation.converter != Converter.None::class)

    /** Whether [annotation] names one for the value it is on, or for what that contains. */
    fun isReaderOfContent(annotation: JsonDeserialize?): Boolean = isReader(annotation) || annotation != null &&
        (annotation.contentUsing != ValueDeserializer.None::class || annotation.contentConverter != Converter.None::class)
}
