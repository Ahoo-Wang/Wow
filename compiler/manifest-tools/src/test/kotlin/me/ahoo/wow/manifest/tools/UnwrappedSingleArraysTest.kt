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

import com.fasterxml.jackson.annotation.JsonFormat
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.JsonNode
import java.util.EnumSet

class UsList(
    val id: String = "",
    @JsonFormat(with = [JsonFormat.Feature.WRITE_SINGLE_ELEM_ARRAYS_UNWRAPPED]) val values: List<Long> = listOf(5L),
)

class UsInts(
    val id: String = "",
    @JsonFormat(with = [JsonFormat.Feature.WRITE_SINGLE_ELEM_ARRAYS_UNWRAPPED]) val values: IntArray = intArrayOf(5),
)

class UsBooleans(
    val id: String = "",
    @JsonFormat(with = [JsonFormat.Feature.WRITE_SINGLE_ELEM_ARRAYS_UNWRAPPED])
    val values: BooleanArray = booleanArrayOf(true),
)

class UsShorts(
    val id: String = "",
    @JsonFormat(with = [JsonFormat.Feature.WRITE_SINGLE_ELEM_ARRAYS_UNWRAPPED])
    val values: ShortArray = shortArrayOf(5),
)

class UsLongs(
    val id: String = "",
    @JsonFormat(with = [JsonFormat.Feature.WRITE_SINGLE_ELEM_ARRAYS_UNWRAPPED]) val values: LongArray = longArrayOf(5),
)

class UsFloats(
    val id: String = "",
    @JsonFormat(with = [JsonFormat.Feature.WRITE_SINGLE_ELEM_ARRAYS_UNWRAPPED])
    val values: FloatArray = floatArrayOf(1.5f),
)

class UsDoubles(
    val id: String = "",
    @JsonFormat(with = [JsonFormat.Feature.WRITE_SINGLE_ELEM_ARRAYS_UNWRAPPED])
    val values: DoubleArray = doubleArrayOf(2.5),
)

class UsColors(
    val id: String = "",
    @JsonFormat(with = [JsonFormat.Feature.WRITE_SINGLE_ELEM_ARRAYS_UNWRAPPED])
    val values: EnumSet<PaColor> = EnumSet.of(PaColor.RED),
)

/** Reading a single value as an array changes nothing Wow's JSON writes. */
class UsAccepting(
    val id: String = "",
    @JsonFormat(with = [JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY]) val values: List<Long> = listOf(5L),
)

/**
 * An array or a collection whose property's format writes it, when it holds one element, as that element alone
 * (`WRITE_SINGLE_ELEM_ARRAYS_UNWRAPPED`) is no array a schema of one describes: the build refuses it and names the
 * way out, where it described it as an array and a client read from the Manifest misread every one-element value.
 */
class UnwrappedSingleArraysTest {
    @ParameterizedTest
    @MethodSource("unwrapped")
    fun `a container written unwrapped when it holds one element is refused`(type: Class<*>) {
        written(type).isArray.assert().isFalse()

        val failure = assertThrows<IllegalStateException> { complete(type) }

        failure.message.assert().contains(
            "${type.name}.values",
            "an array written unwrapped when it holds one element",
            "schemaOverrides",
        )
    }

    @Test
    fun `a container whose format only reads a single value as an array is described as the array it is written as`() {
        written(UsAccepting::class.java).isArray.assert().isTrue()

        val properties = SchemaIntrospectorFixtures.defOf(complete(UsAccepting::class.java), UsAccepting::class.java)
            .getValue("properties") as Map<*, *>

        (properties["values"] as Map<*, *>)["type"].assert().isEqualTo("array")
    }

    private fun complete(type: Class<*>) =
        SchemaIntrospector(javaClass.classLoader).complete(QueryKeywordsTest.fragment(type))

    private fun written(type: Class<*>): JsonNode =
        StateJson.mapper.valueToTree<JsonNode>(type.getDeclaredConstructor().newInstance()).get("values")

    companion object {
        @JvmStatic
        fun unwrapped(): List<Class<*>> = listOf(
            UsList::class.java,
            UsInts::class.java,
            UsBooleans::class.java,
            UsShorts::class.java,
            UsLongs::class.java,
            UsFloats::class.java,
            UsDoubles::class.java,
            UsColors::class.java,
        )
    }
}
