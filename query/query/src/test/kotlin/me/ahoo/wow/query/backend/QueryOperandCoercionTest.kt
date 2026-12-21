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

package me.ahoo.wow.query.backend

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

class QueryOperandCoercionTest {
    private val field = QueryField("created_at")

    @Test
    fun `parseIsoInstantOrNull parses zoned, offset, naive and date forms`() {
        val expected = Instant.parse("2025-05-01T03:04:05Z")
        parseIsoInstantOrNull("2025-05-01T03:04:05Z").assert().isEqualTo(expected)
        parseIsoInstantOrNull("2025-05-01T11:04:05+08:00").assert().isEqualTo(expected)
        parseIsoInstantOrNull("2025-05-01T03:04:05Z[UTC]").assert().isEqualTo(expected)
        parseIsoInstantOrNull("2025-05-01T03:04:05").assert().isEqualTo(expected)
        parseIsoInstantOrNull("2025-05-01").assert().isEqualTo(Instant.parse("2025-05-01T00:00:00Z"))
        parseIsoInstantOrNull("not-a-date").assert().isNull()
    }

    @Test
    fun `parseIsoInstant and parseInstantOperand coerce temporal values and reject invalid ones`() {
        parseIsoInstant("2025-05-01", field).assert().isEqualTo(Instant.parse("2025-05-01T00:00:00Z"))
        assertThrows<QuerySchemaValidationException> { parseIsoInstant("invalid", field) }

        parseInstantOperand(Instant.EPOCH, field).assert().isEqualTo(Instant.EPOCH)
        parseInstantOperand(OffsetDateTime.ofInstant(Instant.EPOCH, ZoneOffset.UTC), field)
            .assert().isEqualTo(Instant.EPOCH)
        parseInstantOperand(2_000L, field).assert().isEqualTo(Instant.ofEpochMilli(2_000L))
        parseInstantOperand("2025-05-01T00:00:00Z", field).assert().isEqualTo(Instant.parse("2025-05-01T00:00:00Z"))
        assertThrows<QuerySchemaValidationException> { parseInstantOperand(false, field) }
    }

    @Test
    fun `toBigDecimalOrNull and toLongExactOrNull handle finite numbers, non-finite floats and overflow`() {
        toBigDecimalOrNull(BigDecimal("12.34")).assert().isEqualTo(BigDecimal("12.34"))
        toBigDecimalOrNull(BigInteger.TEN).assert().isEqualTo(BigDecimal.TEN)
        toBigDecimalOrNull(42L).assert().isEqualTo(BigDecimal.valueOf(42L))
        toBigDecimalOrNull(7).assert().isEqualTo(BigDecimal.valueOf(7L))
        toBigDecimalOrNull(3.5).assert().isEqualTo(BigDecimal.valueOf(3.5))
        toBigDecimalOrNull(1.25f).assert().isEqualTo(BigDecimal("1.25"))
        toBigDecimalOrNull(Double.NaN).assert().isNull()
        toBigDecimalOrNull(Double.POSITIVE_INFINITY).assert().isNull()
        toBigDecimalOrNull(Float.NaN).assert().isNull()
        toBigDecimalOrNull(Float.NEGATIVE_INFINITY).assert().isNull()
        toBigDecimalOrNull("123").assert().isNull()
        toBigDecimalOrNull(null).assert().isNull()

        BigDecimal("99.00").toLongExactOrNull().assert().isEqualTo(99L)
        BigDecimal("99.5").toLongExactOrNull().assert().isNull()
        BigDecimal("99999999999999999999999").toLongExactOrNull().assert().isNull()
    }
}
