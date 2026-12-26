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

import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode

data class UspAddr(val city: String)

interface UspHasUnwrappedAddr {
    @get:JsonUnwrapped
    val addr: UspAddr
}

open class UspBasePlainAddr {
    open val addr: UspAddr get() = UspAddr("base")
}

class UspSubInheritsPlainBase(val id: String) : UspBasePlainAddr(), UspHasUnwrappedAddr

/**
 * Verifies superclass-vs-interface precedence for `@JsonUnwrapped` getters when a subclass inherits an unmarked
 * superclass getter alongside a `@JsonUnwrapped` interface getter (#8862).
 */
class UnwrappedSupertypePrecedenceTest {
    @Suppress("UNCHECKED_CAST")
    @Test
    fun `unmarked superclass getter alongside JsonUnwrapped interface getter matches what StateJson writes`() {
        val tree = StateJson.mapper.valueToTree<ObjectNode>(UspSubInheritsPlainBase("s-1"))
        val completed = SchemaIntrospector(javaClass.classLoader, models = WrittenModels())
            .complete(stateFragment(UspSubInheritsPlainBase::class.java))
        val def = defOf(completed, UspSubInheritsPlainBase::class.java)
        val props = (def["properties"] as Map<String, Any?>).keys +
            (def["allOf"] as? List<Map<String, Any?>>).orEmpty()
                .flatMap { (it["properties"] as? Map<String, Any?>).orEmpty().keys }
        props.assert().isEqualTo(tree.propertyNames().toSet())
    }
}
