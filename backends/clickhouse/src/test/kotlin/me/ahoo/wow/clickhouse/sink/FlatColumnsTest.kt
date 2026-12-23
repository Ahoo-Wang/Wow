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

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class FlatColumnsTest {
    @Test
    fun `top-level scalars should become typed columns, decimals read exactly`() {
        FlatColumns.of(SinkFixtures.ORDER_STATE_SCHEMA, emptyMap()).assert().containsExactly(
            FlatColumn("status", "String", "JSONExtractString(state, 'status')"),
            FlatColumn("note", "Nullable(String)", "JSONExtract(state, 'note', 'Nullable(String)')"),
            FlatColumn("quantity", "Int64", "JSONExtract(state, 'quantity', 'Int64')"),
            FlatColumn("total", "Decimal(76, 38)", "toDecimal256OrZero(state_numbers['total'], 38)"),
            FlatColumn("price", "Decimal(76, 38)", "toDecimal256OrZero(state_numbers['price'], 38)"),
            FlatColumn("discount", "Nullable(Decimal(76, 38))", "toDecimal256OrNull(state_numbers['discount'], 38)"),
            FlatColumn("rate", "Float64", "JSONExtract(state, 'rate', 'Float64')"),
            FlatColumn("paid", "Bool", "JSONExtract(state, 'paid', 'Bool')"),
            // A property named as a system column is prefixed.
            FlatColumn("state_version", "Int64", "JSONExtract(state, 'version', 'Int64')", "version"),
        )
    }

    @Test
    fun `a number's column should follow its format, never the scale it is shown with`() {
        // The formats `manifest-tools` writes: a Long's, an Int's, a BigInteger's, a BigDecimal's, a Double's and a Float's.
        val money = mapOf("x-wow-money" to mapOf("currency" to "CNY", "scale" to 4))
        listOf(
            mapOf("type" to "integer", "format" to "int64") to "Int64",
            mapOf("type" to "integer", "format" to "int32") + money to "Int64",
            mapOf("type" to "integer", "format" to "bigint") to "Int256",
            mapOf("type" to "integer", "format" to "bigint") + money to "Int256",
            // Of no format, as a schema the module declares may write it: any integer.
            mapOf("type" to "integer") to "Int256",
            mapOf("type" to "number", "format" to "decimal") to "Decimal(76, 38)",
            mapOf("type" to "number", "format" to "decimal") + money to "Decimal(76, 38)",
            mapOf("type" to "number", "format" to "decimal", "x-wow-decimal" to mapOf("scale" to 2)) to "Decimal(76, 38)",
            mapOf("type" to "number") to "Float64",
            mapOf("type" to "number") + money to "Float64",
            mapOf("type" to "number", "format" to "float") to "Float64",
        ).forEach { (property, type) ->
            val columns = FlatColumns.of(mapOf("properties" to mapOf("n" to property)), DEFS)
            columns.single().type.assert().describedAs("$property").isEqualTo(type)
        }
    }

    @Test
    fun `the sum of 2^32 of the greatest number a column holds should stay within 256 bits`() {
        // ClickHouse wraps a sum past them around, without an error.
        listOf("Decimal(76, 38)" to 38, "Int256" to 0).forEach { (type, scale) ->
            val column = FlatColumn("n", type, "")
            val greatest = (1..80).map { BigDecimal("9".repeat(it)) }.last(column::holds)
            val sum = greatest.movePointRight(scale).toBigInteger().shiftLeft(32)
            sum.bitLength().assert().describedAs(type).isLessThanOrEqualTo(255)
        }
    }

    @Test
    fun `a nullable property should be a nullable column, and a name be quoted`() {
        val schema = mapOf(
            "properties" to mapOf(
                "a" to mapOf("type" to listOf("integer", "null"), "format" to "bigint"),
                "c" to mapOf("type" to listOf("integer", "null"), "format" to "int64"),
                "d" to mapOf("type" to listOf("boolean", "null")),
                "it's" to mapOf("type" to "string"),
            ),
        )
        FlatColumns.of(schema, DEFS).map { it.name to it.type }.assert().containsExactly(
            "a" to "Nullable(Int256)",
            "c" to "Nullable(Int64)",
            "d" to "Nullable(Bool)",
            "it's" to "String",
        )
        FlatColumns.of(schema, DEFS).last().expression.assert().isEqualTo("JSONExtractString(state, 'it\\'s')")
    }

    @Test
    fun `what is not a single scalar should be left out`() {
        val schema = mapOf(
            "properties" to mapOf(
                "object" to mapOf("type" to "object"),
                "union" to mapOf("type" to listOf("string", "integer")),
                "unknown" to mapOf("type" to 1),
                "array" to mapOf("type" to "array", "items" to STRING),
                "missing" to mapOf("\$ref" to "#/\$defs/X"),
                "address" to mapOf("\$ref" to "#/\$defs/Address"),
                "payment" to mapOf("anyOf" to listOf(mapOf("type" to "null"), STRING, mapOf("type" to "integer"))),
                "onlyNull" to mapOf("type" to "null"),
                "notASchema" to "string",
            ),
        )
        FlatColumns.of(schema, DEFS).assert().isEmpty()
        FlatColumns.of(null, DEFS).assert().isEmpty()
        FlatColumns.of(mapOf("type" to "object"), DEFS).assert().isEmpty()
    }

    @Test
    fun `the name of each column _state has should be Wow's, and one added later should start with wow_`() {
        // A name added here renames the flat column of every property that has it: name the column `wow_…` instead.
        val known = setOf(
            "id", "tenant_id", "aggregate_id", "version", "command_id", "request_id", "command_type", "commit_time",
            "owner_id", "space_id", "deleted", "access", "correlation_id", "causation_id", "operator_id",
            "operator_tenant_id", "operator_acted_elsewhere", "state", "schema_fingerprint", "state_numbers",
            "access_as_of", "access_is_stamp", "replacing_order",
        )
        val names = ClickHouseSinkSchema.STATE_COLUMNS.map { it.name } + ReplacingOrder.NAME
        names.filterNot { it.startsWith("wow_") }.assert().containsExactlyInAnyOrderElementsOf(known)
        val properties = mapOf("type" to "object", "properties" to names.associateWith { STRING })
        FlatColumns.of(properties, DEFS).map { it.name }.assert().isEqualTo(names.map { "state_$it" })
    }

    private companion object {
        val STRING = mapOf("type" to "string")
        val DEFS = mapOf("Address" to mapOf("type" to "object", "properties" to mapOf("city" to STRING)))
    }
}
