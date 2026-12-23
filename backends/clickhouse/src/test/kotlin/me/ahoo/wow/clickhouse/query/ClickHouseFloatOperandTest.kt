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
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.clickhouse.query.ClickHouseQueryFixtures.SCHEMA
import me.ahoo.wow.clickhouse.query.ClickHouseQueryFixtures.TABLE
import me.ahoo.wow.clickhouse.sink.ClickHouseColumn
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.math.BigInteger

/**
 * A number operand of a `Float32` or `Float64` column (a dataset's, which the schema reads as a decimal field) is bound
 * as the bits of the float the column compares it as: ClickHouse reads the text of some floats as the one beside
 * (#10805). It is never its every digit written out either: `1e-1000000` would have been a string of a million
 * characters, `1e-500000000` half a gigabyte (#7070). One past the range of the column's width, or a nonzero one that
 * rounds to zero there, is refused, since the column holds neither.
 */
class ClickHouseFloatOperandTest {
    private val parameters = SqlParameters()
    private val compiler = ClickHouseFilterCompiler(
        QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), SCHEMA),
        TABLE,
        parameters,
    )
    private val float = TypedColumn(ClickHouseColumn("c", "Float64"))
    private val single = TypedColumn(ClickHouseColumn("c", "Nullable(Float32)"))

    @Test
    fun `a number of a float column is bound by the bits of its double`() {
        compiler.bind(float, BigDecimal("2.50")).assert().isEqualTo("reinterpretAsFloat64({p0:UInt64})")
        compiler.bind(float, 5L)
        compiler.bind(float, BigDecimal.ZERO.setScale(3))
        compiler.bind(float, BigInteger.TWO)
        // A cursor position past a long is its text.
        compiler.bind(float, "123456789012345670000")
        compiler.bind(float, -20.0 / 7)
        bound().map { Double.fromBits(it.toULong().toLong()) }.assert()
            .containsExactly(2.5, 5.0, 0.0, 2.0, 1.2345678901234567e20, -20.0 / 7)
    }

    @Test
    fun `a number of a 32-bit float column is bound by the bits of the float nearest it`() {
        compiler.bind(single, 0.1).assert().isEqualTo("reinterpretAsFloat32({p0:UInt32})")
        // The one float whose shortest text, read as a double, narrows to the float beside it.
        compiler.bind(single, 7.038531e-26)
        compiler.bind(single, -12.0 / 7)
        compiler.bind(single, BigDecimal.ZERO)
        // The largest and the smallest, a subnormal, as a cursor's position holds them.
        compiler.bind(single, 3.4028235e38)
        compiler.bind(single, 1.4e-45)
        bound().map { Float.fromBits(it.toUInt().toInt()) }.assert()
            .containsExactly(0.1f, 7.038531e-26f, -12f / 7, 0f, Float.MAX_VALUE, Float.MIN_VALUE)
    }

    private fun bound(): List<String> = parameters.statement("").parameters.values.map(Any::toString)

    @Test
    fun `a number no double holds is refused, not written out`() {
        assertThrows<QuerySchemaValidationException> { compiler.bind(float, BigDecimal("1e-1000000")) }
        assertThrows<QuerySchemaValidationException> { compiler.bind(float, BigDecimal("1e400")) }
        // A subnormal double, which the shards of a distributed table do not read (#7009).
        assertThrows<QuerySchemaValidationException> { compiler.bind(float, BigDecimal("1e-310")) }
        // A cursor's position that is no number.
        assertThrows<QuerySchemaValidationException> { compiler.bind(float, "abc") }
    }

    /** As 32-bit floats `1e-50` is 0 and `1e39` an infinity: an equality found the rows that hold either. */
    @Test
    fun `a number a double holds and a 32-bit float does not is refused by a 32-bit column`() {
        listOf("1e-50", "-1e-50", "1e39", "-1e39").map(::BigDecimal).forEach { number ->
            compiler.bind(float, number)
            assertThrows<QuerySchemaValidationException>("$number") { compiler.bind(single, number) }
        }
    }
}
