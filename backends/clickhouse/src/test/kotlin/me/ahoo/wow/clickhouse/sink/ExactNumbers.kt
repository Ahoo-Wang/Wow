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

    /** The properties of a state: exact numbers however each is declared, a double, and a list, which is no column. */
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
        "lines" to mapOf("type" to "array", "items" to DECIMAL),
    )

    private val NINES = "9".repeat(38)

    /** 2^255: one past the widest integer. */
    private const val PAST_INT256 = "57896044618658097711785492504343953926634992332820282019728792003956564819968"
    private const val PAST_MIN_INT256 = "-57896044618658097711785492504343953926634992332820282019728792003956564819969"
    private const val MAX_INT256 = "57896044618658097711785492504343953926634992332820282019728792003956564819967"

    /** Each number with its property and why it is told: one the property's column holds with its every digit. */
    val HELD: List<Triple<String, String, String>> = listOf(
        Triple("amount", "2.50", "a plain decimal"),
        Triple("price", "0.0125", "more digits than its currency's"),
        Triple("ratio", "12345.6", "more whole digits than its display scale leaves"),
        Triple("maybeAmount", "12345678901234567890.5", "more digits than a double's"),
        Triple("amount", "0.3333333333333333333333333333333333", "a quotient of 34 digits"),
        Triple("amount", "$NINES.$NINES", "the most digits"),
        Triple("maybeAmount", "-$NINES.$NINES", "the most digits below zero"),
        Triple("amount", "1.5${"0".repeat(60)}", "zeros past the scale"),
        Triple("amount", "1E+37", "an exponent"),
        Triple("amount", "0E-60", "a zero"),
        Triple("supply", "9223372036854775808", "one past a Long"),
        Triple("maybeSupply", "18446744073709551615", "the greatest ULong"),
        Triple("count", "9223372036854775808", "one past a Long"),
        Triple("supply", MAX_INT256, "the greatest"),
        Triple("maybeSupply", "-$PAST_INT256", "the least"),
    )

    /** Each number with its property and why it is told: one the property's column does not hold. */
    val BEYOND: List<Triple<String, String, String>> = listOf(
        Triple("amount", "1$NINES", "a whole digit too many"),
        Triple("price", "0.${"0".repeat(38)}1", "a fraction digit too many"),
        Triple("ratio", "-1$NINES.5", "a whole digit too many below zero"),
        Triple("maybeAmount", "1E+400", "past a double"),
        Triple("maybeAmount", "1E-400", "below a double"),
        Triple("amount", "1E+2147483647", "the greatest exponent"),
        Triple("supply", PAST_INT256, "2^255"),
        Triple("maybeSupply", PAST_MIN_INT256, "one below -2^255"),
        Triple("count", PAST_INT256, "2^255"),
    )
}
