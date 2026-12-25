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

import com.clickhouse.client.api.ServerException
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.clickhouse.ClickHouseStreamException
import me.ahoo.wow.clickhouse.query.ClickHouseQueryFixtures.SCHEMA
import me.ahoo.wow.clickhouse.query.ClickHouseQueryFixtures.TABLE
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.error.QueryExecutionException
import org.junit.jupiter.api.Test

/** Unit tests for ClickHouse non-finite float guard compilation and `throwIf` error translation (#10747). */
class ClickHouseFloatGuardTest {
    @Test
    fun `ClickHouseExecutor translates guarded throwIf non-finite failures into named QueryExecutionException`() {
        val serverError = ServerException(
            ClickHouseExecutor.THROW_IF_TRIGGERED,
            "Code: 395. DB::Exception: " +
                "<<WOW_NON_FINITE:Query result [score] must be finite.:WOW_NON_FINITE>>: While executing",
            500,
            null,
        )
        val translatedServer = ClickHouseExecutor.translate(serverError, timeout = null)
        translatedServer.assert().isInstanceOf(QueryExecutionException::class.java)
        translatedServer.message.assert().isEqualTo("Query result [score] must be finite.")

        val streamError = ClickHouseStreamException(
            "Code: 395. DB::Exception: <<WOW_NON_FINITE:Aggregation group [bucket] must be finite.:WOW_NON_FINITE>>",
        )
        val translatedStream = ClickHouseExecutor.translate(streamError, timeout = null)
        translatedStream.assert().isInstanceOf(QueryExecutionException::class.java)
        translatedStream.message.assert().isEqualTo("Aggregation group [bucket] must be finite.")

        val unrelated = ServerException(
            ClickHouseExecutor.THROW_IF_TRIGGERED,
            "Code: 395. DB::Exception: A group holds more rows than its integer sum is exact for.",
            500,
            null,
        )
        ClickHouseExecutor.translate(unrelated, timeout = null).assert().isSameAs(unrelated)
    }

    @Test
    fun `compileGuarded gates float filter checks by sibling non-float conjuncts`() {
        val filter = AndFilter(
            listOf(
                NotEqualFilter(QueryField("id"), "s1"),
                LessThanFilter(QueryField("rate"), 100.0),
            ),
        )
        val admitted = QueryAdmission.Trusted.list(ListQuery(filter), SCHEMA)
        val parameters = SqlParameters()
        val compiler = ClickHouseFilterCompiler(admitted, TABLE, parameters)
        val sql = ClickHouseFloatGuards.compileGuarded(compiler, admitted.query.filter)
        sql.assert().contains(
            "throwIf(ifNull((`id` != {p0:String}) AND NOT isFinite(ifNull(`rate`, toFloat64(0))), 0), " +
                "'<<WOW_NON_FINITE:Query result [rate] must be finite.:WOW_NON_FINITE>>')",
            "+ toUInt8(ifNull((`rate` < reinterpretAsFloat64(",
        )
    }
}
