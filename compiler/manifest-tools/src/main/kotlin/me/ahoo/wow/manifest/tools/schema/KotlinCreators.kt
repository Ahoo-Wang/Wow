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

import tools.jackson.databind.introspect.AnnotatedParameter
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import kotlin.reflect.KParameter
import kotlin.reflect.full.valueParameters
import kotlin.reflect.jvm.kotlinFunction

/** A creator's parameter as the Kotlin module reads a Kotlin class's creator: through the Kotlin function it maps. */
internal object KotlinCreators {
    private val DEFAULT_CONSTRUCTOR_MARKER: Class<*> = Class.forName("kotlin.jvm.internal.DefaultConstructorMarker")

    /**
     * The Kotlin parameter [parameter] is, through the Kotlin function the module maps its creator to: a constructor
     * that takes a value class through the synthetic one beside it, as the module does. Null when Kotlin maps the
     * creator to no function, as for a synthetic constructor. Kotlin maps a Java class's creator too: the module reads a
     * Kotlin class's creators alone, so a caller asks of those.
     */
    fun parameterOf(parameter: AnnotatedParameter): KParameter? {
        // A creator is a constructor or a factory method, nothing else.
        val function = when (val creator = parameter.owner.member) {
            is Constructor<*> -> creator.kotlinFunction ?: syntheticOf(creator)?.kotlinFunction
            else -> (creator as Method).kotlinFunction
        }
        return function?.valueParameters?.getOrNull(parameter.index)
    }

    /**
     * The synthetic constructor beside [constructor], which Kotlin compiles for a constructor that takes a value class
     * and which kotlin-reflect maps to that constructor: its parameters and a `DefaultConstructorMarker`. The Kotlin
     * module finds a creator's function the same way. Null when there is none.
     */
    private fun syntheticOf(constructor: Constructor<*>): Constructor<*>? =
        constructor.declaringClass.declaredConstructors.firstOrNull { candidate ->
            candidate.parameterTypes.toList() == constructor.parameterTypes.toList() + DEFAULT_CONSTRUCTOR_MARKER
        }
}
