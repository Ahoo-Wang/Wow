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

package me.ahoo.wow.benchmark.transfer

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

class JsonTextTest {
    @Test
    fun `maps, iterables, numbers, booleans and null are written as JSON, in their order`() {
        jsonOf(
            linkedMapOf(
                "none" to null,
                "whole" to 3L,
                "share" to 0.25,
                "read" to true,
                "steps" to listOf(1, "two", null),
                "names" to linkedSetOf("a", "b"),
                "empty" to emptyMap<String, Any>(),
                7 to emptyList<Any>(),
            ),
        ).assert().isEqualTo(
            """{"none":null,"whole":3,"share":0.25,"read":true,"steps":[1,"two",null],"names":["a","b"],""" +
                """"empty":{},"7":[]}""",
        )
    }

    @Test
    fun `a number that is not finite is null`() {
        jsonOf(listOf(Double.NaN, Double.POSITIVE_INFINITY, Float.NaN, Float.NEGATIVE_INFINITY, 1.5f)).assert()
            .isEqualTo("[null,null,null,null,1.5]")
    }

    @Test
    fun `a string's quotes, backslashes and control characters are escaped, in a key as in a value`() {
        jsonOf(mapOf("a\"b" to "c\\d\n\r\t\u0001 é")).assert()
            .isEqualTo("{\"a\\\"b\":\"c\\\\d\\n\\r\\t\\u0001 é\"}")
        jsonOf(Thread.State.NEW).assert().isEqualTo("\"NEW\"")
    }
}
