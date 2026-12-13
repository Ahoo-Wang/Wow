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

package me.ahoo.wow.models.common

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

class TypeCapableTest {

    @Test
    fun `test type property`() {
        val typeCapable = object : TypeCapable {
            override val type: String = TypeCapable.TYPE
        }
        typeCapable.type.assert().isEqualTo(TypeCapable.TYPE)
    }

    @Test
    fun `test NotBlankTypeCapable`() {
        val notBlankTypeCapable = object : NotBlankTypeCapable {
            override val type: String = "testType"
        }
        notBlankTypeCapable.type.assert().isEqualTo("testType")
    }

    @Test
    fun `test PolymorphicTypeCapable`() {
        val polymorphicTypeCapable = object : PolymorphicTypeCapable {
            override val type: String = "testType"
        }
        polymorphicTypeCapable.type.assert().isEqualTo("testType")
    }
}
