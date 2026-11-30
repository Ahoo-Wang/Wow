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

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/** A PIN marked write-only on its constructor's parameter. */
data class ParamPin(val sku: String, @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String)

/** A PIN marked write-only on its field. */
class FieldPin(val sku: String) {
    @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    var pin: String = ""
}

/** A PIN marked write-only on its setter. */
class SetterPin(val sku: String) {
    @set:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    var pin: String = ""
}

/** A field Jackson ignores beside a PIN marked write-only on its parameter. */
data class IgnoredPin(
    val sku: String,
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String,
) {
    @field:JsonIgnore
    val trace: String = ""
}

/**
 * A write-only property's schema says so (`writeOnly: true`) wherever its mark sits, a Kotlin parameter, field or
 * setter, a Java field or setter: no query names a property the schema marks so (`ManifestSchemaReader`). Jackson
 * honours a mark the generator does not see, an interface's or a superclass's getter's, a superclass's field's.
 */
class WriteOnlySitesTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("sites")
    fun `a write-only property's schema marks it so`(site: String, type: Class<*>) {
        val properties = defOf(
            SchemaIntrospector(javaClass.classLoader).complete(stateFragment(type)),
            type
        )["properties"]
        ((properties as Map<*, *>)["pin"] as Map<*, *>)["writeOnly"].assert().describedAs(site).isEqualTo(true)
    }

    companion object {
        @JvmStatic
        fun sites(): List<Array<Any>> = listOf(
            arrayOf("a Kotlin constructor's parameter", ParamPin::class.java),
            arrayOf("a Kotlin field", FieldPin::class.java),
            arrayOf("a Kotlin setter", SetterPin::class.java),
            arrayOf("a Java field", JavaWriteOnlySites.OnField::class.java),
            arrayOf("a Java setter", JavaWriteOnlySites.OnSetter::class.java),
            arrayOf("a Kotlin parameter beside a field Jackson ignores", IgnoredPin::class.java),
        )
    }
}
