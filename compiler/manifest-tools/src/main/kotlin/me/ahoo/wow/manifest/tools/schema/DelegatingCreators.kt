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

import me.ahoo.wow.manifest.tools.probe.attempt
import tools.jackson.databind.JavaType
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.json.JsonMapper

/**
 * The creators by which [reader] reads a class from the one value that is written in its place, `@JsonCreator(DELEGATING)`
 * ones, where they take a value class (#11049).
 *
 * The JVM has such a creator take what the value class holds, unless that one is boxed there, while Jackson's Kotlin
 * module reads its parameter as it is declared and gives it the value class: the call fails, or, where the JVM has it
 * take an `Object`, makes a value class of a value class.
 */
internal class DelegatingCreators(private val reader: JsonMapper, private val types: ValueClassTypes) {
    /** The reader's factory, its modules' instantiators applied. It builds no reader of what a creator takes. */
    private val factory = reader.rebuild().apply { saveStateApplyModules() }.deserializerFactory()

    /**
     * The value class that the creator of [type] is declared to take and the JVM has it take what that holds; null for
     * any other. A text's and a number's are none of these: Jackson calls such a creator itself.
     */
    fun unboxedBy(type: JavaType): JavaType? {
        if (ValueClassJson.isReader(type.rawClass.getAnnotation(JsonDeserialize::class.java))) return null
        val reading = reader._deserializationContext()
        val creators = attempt { factory.findValueInstantiator(reading, reading.lazyIntrospectBeanDescription(type)) }
        val creator = creators?.delegateCreator ?: creators?.arrayDelegateCreator
        val parameter = creator?.takeIf { it.parameterCount == 1 }?.getParameter(0) ?: return null
        return KotlinCreators.parameterOf(parameter)?.type?.let { types.declaredAs(it, type) }
            ?.takeIf { ValueClassTypes.isValueClass(it) && it.rawClass != parameter.rawType }
    }
}
