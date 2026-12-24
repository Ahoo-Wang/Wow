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

package me.ahoo.wow.clickhouse.sink

/** The exact numbers a state holds, as `manifest-tools` writes their schemas, and numbers of each at its column's edge. */
object ExactNumbers {
    private val DECIMAL = mapOf("type" to "number", "format" to "decimal")
    private val BIGINT = mapOf("type" to "integer", "format" to "bigint")

    /** The properties of a state: exact numbers however each is declared, a double, a text, and a list, no column. */
    val PROPERTIES: Map<String, Any?> = linkedMapOf(
        "amount" to DECIMAL,
        "price" to DECIMAL + ("x-wow-money" to mapOf("currency" to "USD")),
        "ratio" to DECIMAL + ("x-wow-decimal" to mapOf("scale" to 34)),
        "maybeAmount" to DECIMAL + ("type" to listOf("number", "null")),
        "supply" to BIGINT,
        "maybeSupply" to BIGINT + ("type" to listOf("integer", "null")),
        // No format: any integer, as JSON Schema says.
        "count" to mapOf("type" to "integer"),
        "rate" to mapOf("type" to "number"),
        "status" to mapOf("type" to "string"),
        "lines" to mapOf("type" to "array", "items" to DECIMAL),
    )

    private val WHOLE = "9".repeat(29)
    private val FRACTION = "9".repeat(38)

    /** Each number with its property and why it is told: one the property's column holds with its every digit. */
    val HELD: List<Triple<String, String, String>> = listOf(
        Triple("amount", "2.50", "a plain decimal"),
        Triple("price", "0.0125", "more digits than its currency's"),
        Triple("ratio", "12345.6", "more whole digits than its display scale leaves"),
        Triple("maybeAmount", "12345678901234567890.5", "more digits than a double's"),
        Triple("amount", "0.3333333333333333333333333333333333", "a quotient of 34 digits"),
        Triple("amount", "$WHOLE.$FRACTION", "the most digits"),
        Triple("maybeAmount", "-$WHOLE.$FRACTION", "the most digits below zero"),
        Triple("amount", "1.5${"0".repeat(60)}", "zeros past the scale"),
        Triple("amount", "1E+28", "an exponent"),
        Triple("amount", "0E-60", "a zero"),
        Triple("supply", "9223372036854775808", "one past a Long"),
        Triple("maybeSupply", "18446744073709551615", "the greatest ULong"),
        Triple("count", "9223372036854775808", "one past a Long"),
        Triple("supply", "18446744073709551615", "the greatest"),
        Triple("maybeSupply", "-9223372036854775808", "the least"),
    )

    /** Each number with its property and why it is told: one the property's column does not hold. */
    val BEYOND: List<Triple<String, String, String>> = listOf(
        Triple("amount", "1$WHOLE.0", "a whole digit too many"),
        Triple("price", "0.${"0".repeat(38)}1", "a fraction digit too many"),
        Triple("ratio", "-1$WHOLE.5", "a whole digit too many below zero"),
        Triple("maybeAmount", "1E+400", "past a double"),
        Triple("maybeAmount", "1E-400", "below a double"),
        Triple("amount", "1E+2147483647", "the greatest exponent"),
        // More digits than Jackson reads of a number by default, which Wow's JSON writes and reads.
        Triple("amount", "${"9".repeat(1001)}.5", "1,002 digits"),
        Triple("unknown", """{"deep":${"9".repeat(1001)}}""", "1,001 digits, deep in what is no property"),
        Triple("supply", "1E+2", "an integer Wow's JSON never writes"),
        Triple("maybeSupply", "1.5", "no integer"),
        // What Wow's JSON writes of a double that is no finite number, in a property of type `Number`.
        Triple("amount", "\"NaN\"", "not-a-number"),
        Triple("maybeAmount", "\"-Infinity\"", "an infinity"),
        Triple("supply", "\"NaN\"", "not-a-number"),
        // What ClickHouse's JSON functions read nothing of the state for, wherever it is.
        Triple("supply", "18446744073709551616", "2^64"),
        Triple("maybeSupply", "-9223372036854775809", "one below -2^63"),
        Triple("count", "18446744073709551616", "2^64"),
        Triple("amount", "18446744073709551616", "a whole number of 2^64"),
        Triple("lines", "[1.5,18446744073709551616]", "2^64 in a list"),
        Triple("unknown", """{"deep":[{"n":1E+400}]}""", "past a double, deep in what is no property of the schema"),
    )
}
