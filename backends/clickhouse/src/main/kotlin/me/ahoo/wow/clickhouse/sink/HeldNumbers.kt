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

import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.state.StateEventRecord
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import java.math.BigInteger

/**
 * A number of the state's [property], or of a value inside it, that ClickHouse does not hold: the cause of the refusal
 * of its commit, by which the reason the aggregate parks with names the property (`ClickHouseFailureDescriber`).
 */
internal class UnheldNumberException(val property: String) :
    ArithmeticException("The state's $property has a number ClickHouse does not hold.")

/**
 * The numbers of a state the flat columns are right with. ClickHouse gives no error for the others:
 *
 * - one its own column does not hold ([fits]) is written as another number;
 * - a whole number below -2^63 or from 2^64 on, or a number past the range of a double, wherever in the state it is:
 *   ClickHouse's JSON functions then read nothing of the whole text, and each column read from `state` is empty.
 */
internal object HeldNumbers {
    private val LEAST: BigInteger = Long.MIN_VALUE.toBigInteger()
    private val PAST: BigInteger = BigInteger.ONE.shiftLeft(ULong.SIZE_BITS)

    /**
     * Refuses [records] for good when the state of one has a number its [columns] would be wrong with, naming the commit
     * and the property. The subscription then writes each aggregate alone, and parks that one.
     */
    fun require(records: List<StateEventRecord>, columns: List<FlatColumn>) {
        if (columns.isEmpty()) return
        val byProperty = columns.associateBy { it.property }
        records.forEach { record ->
            val property = record.state?.let { unheld(ClickHouseRows.textOf(it), byProperty) } ?: return@forEach
            throw StorageRefusedException(
                "The commit ${record.id} is not written to ClickHouse: its state's $property has a number ClickHouse " +
                    "does not hold, and would change without an error. A decimal is finite there, of at most " +
                    "${FlatColumns.DECIMAL_WHOLE_DIGITS} whole and ${FlatColumns.DECIMAL_SCALE} fraction digits, and a " +
                    "number without a fraction has at most 64 bits, wherever in the state it is.",
                UnheldNumberException(property),
            )
        }
    }

    /** The top-level property of [state] that is, or holds, the first number ClickHouse does not hold; null for none. */
    private fun unheld(state: String, columns: Map<String, FlatColumn>): String? {
        // Wow's own: Jackson's default refuses a number of more than 1,000 digits, naming nothing.
        WowJson.mapper.createParser(state).use { parser ->
            var depth = 0
            var property = ""
            while (true) {
                val token = parser.nextToken() ?: return null
                when {
                    token.isStructStart -> depth++
                    token.isStructEnd -> depth--
                    token == JsonToken.PROPERTY_NAME -> if (depth == 1) property = parser.currentName()
                    token.isNumeric && !parser.isReadable() -> return property
                    depth == 1 && columns[property]?.let { parser.fits(it) } == false -> return property
                }
            }
        }
    }

    /**
     * Whether [column] is right with the value the parser is at. An exact number's is read from the numbers of the state
     * alone, so a text would be 0 there: Wow's JSON writes the `NaN` or the infinity of a property of type `Number` as
     * one. The Manifest bounds what the other columns hold.
     */
    private fun JsonParser.fits(column: FlatColumn): Boolean {
        val token = currentToken()
        return when {
            token == JsonToken.VALUE_NULL -> true
            FlatColumns.BIG_INTEGER in column.type -> token == JsonToken.VALUE_NUMBER_INT
            FlatColumns.DECIMAL in column.type -> token.isNumeric && FlatColumns.holds(decimalValue)
            else -> true
        }
    }

    /** Whether ClickHouse's JSON functions read the number the parser is at. */
    private fun JsonParser.isReadable(): Boolean = when {
        currentToken() == JsonToken.VALUE_NUMBER_FLOAT -> decimalValue.toDouble().isFinite()
        numberType == JsonParser.NumberType.BIG_INTEGER -> bigIntegerValue >= LEAST && bigIntegerValue < PAST
        else -> true
    }
}
