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

package me.ahoo.wow.clickhouse.query

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.ComparisonOperator.EQ
import me.ahoo.wow.api.query.ComparisonOperator.GT
import me.ahoo.wow.api.query.ComparisonOperator.GTE
import me.ahoo.wow.api.query.ComparisonOperator.LT
import me.ahoo.wow.api.query.ComparisonOperator.LTE
import me.ahoo.wow.api.query.ComparisonOperator.NE
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.clickhouse.query.ClickHouseQueryFixtures.SCHEMA
import me.ahoo.wow.clickhouse.query.ClickHouseQueryFixtures.TABLE
import me.ahoo.wow.clickhouse.sink.ClickHouseColumn
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigInteger

/** How an operand meets its column (ClickHouseFilterCompiler.comparison), and which columns compare as their text. */
class ClickHouseOperandBindingTest {
    private val parameters = SqlParameters()
    private val compiler =
        ClickHouseFilterCompiler(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), SCHEMA), TABLE, parameters)

    private fun column(type: String) = TypedColumn(ClickHouseColumn("c", type))

    @Test
    fun `a UUID or an Enum orders and matches as its text, any other column as itself`() {
        column("UUID").compared.assert().isEqualTo("toString(`c`)")
        column("Nullable(UUID)").compared.assert().isEqualTo("toString(`c`)")
        column("Enum8('a' = 1)").compared.assert().isEqualTo("toString(`c`)")
        column("Enum16('a' = 1)").compared.assert().isEqualTo("toString(`c`)")
        column("String").compared.assert().isEqualTo("`c`")
        column("LowCardinality(String)").compared.assert().isEqualTo("`c`")
        column("UInt8").compared.assert().isEqualTo("`c`")
    }

    @Test
    fun `an equality keeps a UUID or an Enum native for a value it prints`() {
        column("UUID").prints("00000000-0000-4000-8000-000000000002").assert().isTrue()
        column("UUID").prints("00000000-0000-4000-8000-00000000000A").assert().isFalse()
        column("UUID").prints("not a uuid").assert().isFalse()
        val labels = column("Enum8('Zebra' = 1, 'it\\'s' = 2, 'a\\\\b' = -3)")
        labels.prints("Zebra").assert().isTrue()
        labels.prints("it's").assert().isTrue()
        labels.prints("a\\b").assert().isTrue()
        labels.prints("zebra").assert().isFalse()
        column("String").prints("anything").assert().isTrue()
        column("Decimal(18, 2)").decimal.assert().isEqualTo(18 to 2)
        column("Decimal128(4)").decimal.assert().isEqualTo(38 to 4)
        column("Int64").decimal.assert().isNull()
    }

    private fun compared(type: String, operator: ComparisonOperator, value: Any): String =
        compiler.comparison(column(type), operator, value)

    @Test
    fun `a number is bound in its column's own type, rounded toward the operator's side, from any form it comes in`() {
        compared("UInt8", LT, 256L).assert().isEqualTo("`c` < {p0:Int256}")
        compared("UInt64", EQ, "18446744073709551615").assert().isEqualTo("`c` = {p1:Int256}")
        compared("Decimal(18, 2)", GTE, BigInteger.TEN).assert().isEqualTo("`c` >= {p2:Decimal(18, 2)}")
        compared("Decimal(18, 2)", EQ, "1.250").assert().isEqualTo("`c` = {p3:Decimal(18, 2)}")
        // More than 1.255 is more than 1.25, and at least 1.255 is at least 1.26.
        compared("Decimal64(2)", GT, "1.255").assert().isEqualTo("`c` > {p4:Decimal64(2)}")
        compared("Decimal64(2)", LTE, "1.255").assert().isEqualTo("`c` <= {p5:Decimal64(2)}")
        compared("Decimal64(2)", GTE, "1.255").assert().isEqualTo("`c` >= {p6:Decimal64(2)}")
        compared("Decimal64(2)", LT, "1.255").assert().isEqualTo("`c` < {p7:Decimal64(2)}")
        compared("Int8", GT, -1.25).assert().isEqualTo("`c` > {p8:Int256}")
        parameters.statement("").parameters.values.assert()
            .containsExactly("256", "18446744073709551615", "10", "1.25", "1.25", "1.25", "1.26", "1.26", "-2")
    }

    @Test
    fun `a number no value of its column equals, or past them all, decides alone`() {
        val always = "isNotNull(`c`)"
        listOf("Decimal(18, 2)" to "1.255", "Int8" to "1.5").forEach { (type, between) ->
            compared(type, EQ, between).assert().isEqualTo("0")
            compared(type, NE, between).assert().isEqualTo(always)
        }
        // Of 76 digits a scale of 38 leaves 38 whole ones, and one of 30 leaves 46.
        listOf("Decimal(76, 38)" to "1E+38", "Decimal(38, 30)" to "1E+46").forEach { (type, past) ->
            fun answers(operand: String) = ComparisonOperator.entries.associateWith { compared(type, it, operand) }
            answers(past).assert().describedAs(type)
                .isEqualTo(mapOf(EQ to "0", NE to always, GT to "0", GTE to "0", LT to always, LTE to always))
            answers("-$past").assert().describedAs(type)
                .isEqualTo(mapOf(EQ to "0", NE to always, GT to always, GTE to always, LT to "0", LTE to "0"))
        }
        compared("Decimal(76, 38)", LT, "9".repeat(38)).assert().isEqualTo("`c` < {p0:Decimal(76, 38)}")
        // Past the digits the column declares, still in its scale, so that ClickHouse scales neither side.
        compared("Decimal(4, 2)", LT, "99.991").assert().isEqualTo("`c` < {p1:Decimal(76, 2)}")
    }

    @Test
    fun `a number that no Decimal256 holds, or an operand that is no number, is refused`() {
        assertThrows<QuerySchemaValidationException> { compared("Int64", EQ, BigInteger.TEN.pow(80)) }
        assertThrows<QuerySchemaValidationException> { compared("Int64", EQ, "ten") }
        assertThrows<QuerySchemaValidationException> { compared("Int64", EQ, true) }
        assertThrows<QuerySchemaValidationException> { compared("DateTime64(3)", EQ, true) }
    }
}
