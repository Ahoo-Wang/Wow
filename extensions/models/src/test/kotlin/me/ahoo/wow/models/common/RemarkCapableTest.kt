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

class RemarkCapableTest {

    @Test
    fun `test remark property`() {
        val remarkCapable = object : RemarkCapable {
            override val remark: String = "This is a test remark."
        }
        remarkCapable.remark.assert().isEqualTo("This is a test remark.")
    }

    @Test
    fun `test NullableRemarkCapable`() {
        val nullableCapable = object : NullableRemarkCapable {
            override val remark: String? = null
        }
        nullableCapable.remark.assert().isNull()
    }
}
