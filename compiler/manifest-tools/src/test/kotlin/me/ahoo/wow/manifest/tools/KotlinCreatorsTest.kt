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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.schema.KotlinCreators
import org.junit.jupiter.api.Test
import tools.jackson.databind.introspect.AnnotatedConstructor
import tools.jackson.databind.introspect.AnnotatedMethod
import tools.jackson.databind.introspect.AnnotatedParameter
import tools.jackson.databind.introspect.AnnotationMap
import tools.jackson.databind.introspect.TypeResolutionContext
import tools.jackson.databind.type.TypeFactory
import java.lang.reflect.Constructor
import java.lang.reflect.Method

/** A creator's parameter is read through the Kotlin function the Kotlin module maps the creator to, or none. */
class KotlinCreatorsTest {
    class Defaulted(val code: String, val count: Int = 1)

    @JvmInline
    value class Code(val value: String)

    class TakesValue(val code: Code, val count: Int)

    class Made private constructor(val code: String) {
        companion object {
            @JvmStatic
            fun of(code: String = "c"): Made = Made(code)
        }
    }

    private val context = TypeResolutionContext.Empty(TypeFactory.createDefaultInstance())

    private fun parameterOf(constructor: Constructor<*>, index: Int): AnnotatedParameter =
        AnnotatedConstructor(context, constructor, AnnotationMap(), arrayOfNulls(constructor.parameterCount))
            .getParameter(index)

    private fun parameterOf(method: Method, index: Int): AnnotatedParameter =
        AnnotatedMethod(context, method, AnnotationMap(), arrayOfNulls(method.parameterCount)).getParameter(index)

    @Test
    fun `a primary constructor's parameter is the Kotlin parameter, its default told`() {
        val constructor = Defaulted::class.java.getConstructor(String::class.java, Int::class.javaPrimitiveType)
        KotlinCreators.parameterOf(parameterOf(constructor, 0))?.isOptional.assert().isEqualTo(false)
        KotlinCreators.parameterOf(parameterOf(constructor, 1))?.name.assert().isEqualTo("count")
        KotlinCreators.parameterOf(parameterOf(constructor, 1))?.isOptional.assert().isEqualTo(true)
    }

    @Test
    fun `a constructor taking a value class is read through the synthetic one beside it`() {
        val constructor = TakesValue::class.java.declaredConstructors
            .single { it.parameterCount == 2 && !it.isSynthetic }
        KotlinCreators.parameterOf(parameterOf(constructor, 1))?.name.assert().isEqualTo("count")
    }

    @Test
    fun `a factory's parameter is the Kotlin parameter`() {
        val factory = Made::class.java.getMethod("of", String::class.java)
        KotlinCreators.parameterOf(parameterOf(factory, 0))?.isOptional.assert().isEqualTo(true)
    }

    @Test
    fun `a constructor Kotlin maps to no function has no Kotlin parameter`() {
        // The synthetic constructor Kotlin compiles for default arguments: its mask and its marker follow the values.
        val synthetic = Defaulted::class.java.declaredConstructors.single { it.isSynthetic }
        KotlinCreators.parameterOf(parameterOf(synthetic, 0)).assert().isNull()
    }
}
