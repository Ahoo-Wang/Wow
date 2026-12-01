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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.json.JsonReadFailure.Reason
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import tools.jackson.core.JacksonException

/**
 * Kotlin's unsigned numbers and `Number` read by the rule every integer and number does (#7715): a decimal is refused
 * for an unsigned number, a value of another JSON kind is a wrong kind, and a number past an unsigned type's range is
 * refused naming that range, at the property's path. jackson-module-kotlin's readers of the unsigned numbers truncate
 * a decimal (`1.5` as `1`) and answer a string or a boolean as a number out of range.
 */
class UnsignedReadsTest {
    data class OfUByte(val v: UByte)
    data class OfUShort(val v: UShort)
    data class OfUInt(val v: UInt)
    data class OfULong(val v: ULong)
    data class OfNumber(val v: Number)

    private val failures = JsonReadFailures(WowJson.mapper)

    /** Each unsigned type: its property's holder, its largest value, and the text of one past it. */
    private val unsigned = listOf(
        Triple(OfUByte::class.java, "255", "256"),
        Triple(OfUShort::class.java, "65535", "65536"),
        Triple(OfUInt::class.java, "4294967295", "4294967296"),
        Triple(OfULong::class.java, "18446744073709551615", "18446744073709551616"),
    )

    /** What reading `{"v": [input]}` as [type] gives: the value read, or the failure's path, reason and message. */
    private fun read(type: Class<*>, input: String): Any {
        val json = """{"v":$input}"""
        return try {
            WowJson.mapper.readValue(json, type)
        } catch (failure: JacksonException) {
            failures.of(WowJson.mapper.readTree(json), type, failure)!!.let { Triple(it.path, it.reason, it.message) }
        }
    }

    @TestFactory
    fun `an unsigned number reads an integer of its range alone, and names the range it refuses`(): List<DynamicTest> =
        unsigned.flatMap { (type, max, past) ->
            val range = "Out of range: 0 to $max."
            listOf(
                "0" to null,
                max to null,
                "-1" to Triple("v", Reason.OUT_OF_RANGE, range),
                past to Triple("v", Reason.OUT_OF_RANGE, range),
                "1.5" to Triple("v", Reason.WRONG_KIND, "Expected an integer, given a number."),
                "1e2" to Triple("v", Reason.WRONG_KIND, "Expected an integer, given a number."),
                "1.0" to Triple("v", Reason.WRONG_KIND, "Expected an integer, given a number."),
                "\"7\"" to Triple("v", Reason.WRONG_KIND, "Expected an integer, given a string."),
                "true" to Triple("v", Reason.WRONG_KIND, "Expected an integer, given a boolean."),
            ).map { (input, refused) ->
                DynamicTest.dynamicTest("${type.simpleName} $input") {
                    val result = read(type, input)
                    if (refused == null) {
                        WowJson.mapper.writeValueAsString(result).assert().isEqualTo("""{"v":$input}""")
                    } else {
                        result.assert().isEqualTo(refused)
                    }
                }
            }
        }

    @TestFactory
    fun `a Number reads any number, and a value of another kind is a wrong kind`(): List<DynamicTest> = listOf(
        "1.5" to null,
        "-7" to null,
        "\"7\"" to Triple("v", Reason.WRONG_KIND, "Expected a number, given a string."),
        "true" to Triple("v", Reason.WRONG_KIND, "Expected a number, given a boolean."),
    ).map { (input, refused) ->
        DynamicTest.dynamicTest("Number $input") {
            val result = read(OfNumber::class.java, input)
            if (refused == null) {
                WowJson.mapper.writeValueAsString(result).assert().isEqualTo("""{"v":$input}""")
            } else {
                result.assert().isEqualTo(refused)
            }
        }
    }
}
