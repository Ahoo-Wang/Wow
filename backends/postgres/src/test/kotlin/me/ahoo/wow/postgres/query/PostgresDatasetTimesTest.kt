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

package me.ahoo.wow.postgres.query

import io.mockk.every
import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.wow.postgres.query.PostgresDatasetNullability.NULLABLE
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.schema.QueryViolation
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.ResultSet
import java.sql.SQLException
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

class PostgresDatasetTimesTest {
    private val dateCol = PostgresDatasetColumn("day", "date", NULLABLE)
    private val tsCol = PostgresDatasetColumn("local_ts", "timestamp", NULLABLE)
    private val tstzCol = PostgresDatasetColumn("utc_ts", "timestamptz", NULLABLE)
    private val textCol = PostgresDatasetColumn("txt", "text", NULLABLE)

    @Test
    fun `textOf and read align infinity, -infinity, finite and null across date, timestamp and timestamptz`() {
        PostgresDatasetTimes.textOf(LocalDate.MAX).assert().isEqualTo("infinity")
        PostgresDatasetTimes.textOf(LocalDate.MIN).assert().isEqualTo("-infinity")
        PostgresDatasetTimes.textOf(LocalDate.of(2025, 6, 15)).assert().isEqualTo("2025-06-15T00:00:00Z")

        PostgresDatasetTimes.textOf(LocalDateTime.MAX).assert().isEqualTo("infinity")
        PostgresDatasetTimes.textOf(LocalDateTime.MIN).assert().isEqualTo("-infinity")
        PostgresDatasetTimes.textOf(LocalDateTime.of(2025, 6, 15, 1, 2, 3))
            .assert().isEqualTo("2025-06-15T01:02:03Z")

        PostgresDatasetTimes.textOf(OffsetDateTime.MAX).assert().isEqualTo("infinity")
        PostgresDatasetTimes.textOf(OffsetDateTime.MIN).assert().isEqualTo("-infinity")
        PostgresDatasetTimes.textOf(OffsetDateTime.ofInstant(Instant.EPOCH, ZoneOffset.UTC))
            .assert().isEqualTo("1970-01-01T00:00:00Z")

        val rs = mockk<ResultSet>(relaxed = true) {
            every { getObject("day", LocalDate::class.java) } returnsMany listOf(LocalDate.MAX, LocalDate.MIN, null)
            every { getObject("local_ts", LocalDateTime::class.java) } returnsMany listOf(
                LocalDateTime.MAX,
                LocalDateTime.MIN,
                null,
            )
            every { getObject("utc_ts", OffsetDateTime::class.java) } returnsMany listOf(
                OffsetDateTime.MAX,
                OffsetDateTime.MIN,
                null,
            )
        }
        listOf(dateCol, tsCol, tstzCol).forEach { col ->
            PostgresDatasetTimes.read(rs, col).stringValue().assert().isEqualTo("infinity")
            PostgresDatasetTimes.read(rs, col).stringValue().assert().isEqualTo("-infinity")
            PostgresDatasetTimes.read(rs, col).isNull.assert().isTrue()
        }
        assertThrows<QueryExecutionException> { PostgresDatasetTimes.read(rs, textCol) }
    }

    @Test
    fun `parameterOf inverts textOf and rejects malformed or out-of-range tokens`() {
        PostgresDatasetTimes.parameterOf("infinity").assert().isEqualTo(SqlParameter.TimestampTz.INFINITY)
        PostgresDatasetTimes.parameterOf("-infinity").assert().isEqualTo(SqlParameter.TimestampTz.NEGATIVE_INFINITY)
        PostgresDatasetTimes.parameterOf(SqlParameter.TimestampTz.EARLIEST.toString()).value.toInstant()
            .assert().isEqualTo(SqlParameter.TimestampTz.EARLIEST)
        PostgresDatasetTimes.parameterOf(SqlParameter.TimestampTz.LATEST.toString()).value.toInstant()
            .assert().isEqualTo(SqlParameter.TimestampTz.LATEST)

        listOf<Any>("", "Infinity", "-4713-12-31T23:59:59Z", "+294277-01-01T00:00:00Z", 123L).forEach { bad ->
            assertThrows<QueryRequestException> { PostgresDatasetTimes.parameterOf(bad) }
                .violation.assert().isEqualTo(QueryViolation.InvalidCursor)
        }
    }

    @Test
    fun `read and readPosition wrap DateTimeException and SQLException with DateTimeException cause`() {
        val direct = DateTimeException("Invalid date 'February 29' as '5' is not a leap year")
        val wrapped = SQLException("bad date", direct)
        val unrelated = SQLException("connection reset", "08006")
        val rs = mockk<ResultSet>(relaxed = true) {
            every { getObject("day", LocalDate::class.java) } throwsMany listOf(direct, wrapped, unrelated)
            every { getObject("p0", OffsetDateTime::class.java) } throwsMany listOf(
                direct,
                wrapped,
                unrelated,
            )
            every { getObject("p_bc", OffsetDateTime::class.java) } returns
                OffsetDateTime.of(-4713, 12, 1, 0, 0, 0, 0, ZoneOffset.UTC)
        }
        repeat(2) {
            val error = assertThrows<QueryExecutionException> { PostgresDatasetTimes.read(rs, dateCol) }
            error.message.assert().isEqualTo("Query result [day] holds a time the PostgreSQL driver cannot read.")
            error.cause.assert().isNull()
        }
        (assertThrows<SQLException> { PostgresDatasetTimes.read(rs, dateCol) } as Throwable).assert()
            .isSameAs(unrelated)

        repeat(2) {
            val error = assertThrows<QueryExecutionException> { PostgresDatasetTimes.readPosition(rs, "p0", tstzCol) }
            error.message.assert().isEqualTo("Query result [utc_ts] holds a time the PostgreSQL driver cannot read.")
            error.cause.assert().isNull()
        }
        (assertThrows<SQLException> { PostgresDatasetTimes.readPosition(rs, "p0", tstzCol) } as Throwable).assert()
            .isSameAs(unrelated)

        assertThrows<QueryExecutionException> { PostgresDatasetTimes.readPosition(rs, "p_bc", tstzCol) }
            .message.assert().isEqualTo("Query result [utc_ts] is before the earliest timestamp the driver can bind.")
    }
}
