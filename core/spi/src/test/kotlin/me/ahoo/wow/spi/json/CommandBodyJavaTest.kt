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

package me.ahoo.wow.spi.json

import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * The contract of [CommandBodyJson] (#7534) for a Java body: a bean's properties with a setter, whatever its field is
 * named, a property its constructor reads, a record's components, and neither one's computed getter. A property a bean reads through a setter it has no getter for cannot be written.
 */
class CommandBodyJavaTest {
    data class Hold(val a: String, val token: JavaToken)

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a Java body is written as its class reads it`(row: BodyRow) = assertCarries(row)

    companion object {
        @JvmStatic
        fun rows(): List<BodyRow> = listOf(
            BodyRow(
                "a Java bean with a computed getter",
                JavaBeanBody().apply {
                    sku = "s-1"
                    quantity = 2
                },
                """{"sku":"s-1","quantity":2}""",
            ),
            BodyRow(
                "a Java record with a computed getter",
                JavaRecordBody("s-1", null),
                """{"sku":"s-1","note":null}""",
            ),
            BodyRow(
                "a Java bean's property read through its setter into a field of another name",
                JavaRenamedFieldBody().apply { quantity = 3 },
                """{"quantity":3}""",
            ),
            BodyRow(
                "a Java body's property read as its constructor's parameter alone",
                JavaCreatorBody("s-1"),
                """{"sku":"s-1"}""",
            ),
            BodyRow(
                "a Java bean's property with a setter and no getter, given a value in code",
                JavaSetterOnlyBody().apply {
                    sku = "s-1"
                    setSecret("1234")
                },
                """{"sku":"s-1"}""",
                carried = false,
                why = "Nothing reads it from the object to write it: it stays where it was set.",
            ),
            BodyRow(
                "a Java polymorphic value whose type id is a read-only field",
                Hold("a", JavaToken.Badge().apply { label = "gold" }),
                """{"a":"a","token":{"kind":"badge","label":"gold"}}""",
            ),
            BodyRow(
                "a Java bean's read-only flag, read through an is getter, given a value in code",
                JavaFlagBody().apply {
                    sku = "s-1"
                    isActive = true
                },
                """{"sku":"s-1"}""",
                carried = false,
                why = "Its class ignores it when it reads: the value set in code stays where it was set.",
            ),
        )
    }
}
