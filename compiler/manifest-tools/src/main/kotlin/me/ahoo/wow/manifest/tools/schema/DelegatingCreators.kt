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
import me.ahoo.wow.manifest.tools.model.KotlinCreators
import me.ahoo.wow.manifest.tools.model.ValueClassJson
import me.ahoo.wow.manifest.tools.model.ValueClassTypes
import me.ahoo.wow.manifest.tools.model.attempt
import tools.jackson.databind.JavaType
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.deser.ValueInstantiator
import tools.jackson.databind.json.JsonMapper
import kotlin.reflect.full.valueParameters
import kotlin.reflect.jvm.kotlinFunction

/**
 * The creators by which [reader] reads a class from the one value that is written in its place, `@JsonCreator(DELEGATING)`
 * ones, where they take a value class (#11049).
 *
 * The JVM has such a creator take what the value class holds, unless that one is boxed there, while Jackson's Kotlin
 * module reads its parameter as it is declared and gives it the value class: the call fails, or, where the JVM has it
 * take an `Object`, makes a value class of a value class ([unboxedBy]).
 *
 * Kotlin compiles a constructor that takes a value class to a private one, and puts its annotations on the synthetic one
 * beside it, which Jackson passes over. It takes the primary one all the same, which the Kotlin module names to it, but
 * not where each parameter has a default value: Kotlin then marks a constructor of no parameter as well, and that one
 * comes first ([unseenBy]).
 */
internal class DelegatingCreators(private val reader: JsonMapper, private val types: ValueClassTypes) {
    /** The reader's factory, its modules' instantiators applied. It builds no reader of what a creator takes. */
    private val factory = reader.rebuild().apply { saveStateApplyModules() }.deserializerFactory()

    /**
     * The value class that the creator of [type] is declared to take and the JVM has it take what that holds; null for
     * any other. A text's and a number's are none of these: Jackson calls such a creator itself.
     */
    fun unboxedBy(type: JavaType): JavaType? {
        val creators = creatorsOf(type)
        val creator = creators?.delegateCreator ?: creators?.arrayDelegateCreator
        val parameter = creator?.takeIf { it.parameterCount == 1 }?.getParameter(0) ?: return null
        return KotlinCreators.parameterOf(parameter)?.type?.let { types.declaredAs(it, type) }
            ?.takeIf { ValueClassTypes.isValueClass(it) && it.rawClass != parameter.rawType }
    }

    /**
     * The value class, one of Kotlin's own among them, that the one constructor marked to read [type] by takes, where
     * Jackson does not see the mark and has no other creator of one value; null for any other.
     */
    fun unseenBy(type: JavaType): JavaType? {
        if (creatorsOf(type)?.takesOneValue() != false) return null
        return type.rawClass.declaredConstructors
            .filter { it.isSynthetic && it.getAnnotation(JsonCreator::class.java)?.mode in OF_ONE_VALUE }
            .firstNotNullOfOrNull { it.kotlinFunction?.valueParameters?.singleOrNull() }
            ?.let { types.declaredAs(it.type, type) }
    }

    /** What makes a [type] of JSON; null where a deserializer of its author's does, or nothing. */
    private fun creatorsOf(type: JavaType): ValueInstantiator? {
        if (ValueClassJson.isReader(type.rawClass.getAnnotation(JsonDeserialize::class.java))) return null
        val reading = reader._deserializationContext()
        return attempt { factory.findValueInstantiator(reading, reading.lazyIntrospectBeanDescription(type)) }
    }

    private fun ValueInstantiator.takesOneValue(): Boolean = sequenceOf(
        canCreateUsingDelegate(),
        canCreateUsingArrayDelegate(),
        canCreateFromString(),
        canCreateFromInt(),
        canCreateFromLong(),
        canCreateFromBigInteger(),
        canCreateFromDouble(),
        canCreateFromBigDecimal(),
        canCreateFromBoolean(),
    ).any { it }

    private companion object {
        /** The modes by which a creator of one parameter takes what a `@JsonValue` member gives, not a property of it. */
        val OF_ONE_VALUE = setOf(JsonCreator.Mode.DEFAULT, JsonCreator.Mode.DELEGATING)
    }
}
