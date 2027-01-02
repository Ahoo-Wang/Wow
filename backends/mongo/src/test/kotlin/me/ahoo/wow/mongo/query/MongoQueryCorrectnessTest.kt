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

package me.ahoo.wow.mongo.query

import com.mongodb.client.AggregateIterable
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.model.CountOptions
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.Pagination
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.TotalMode
import me.ahoo.wow.mongo.query.pipeline.MongoAggregationCompiler
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.backend.paged
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.spi.VirtualThreads
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class MongoQueryCorrectnessTest {
    private val schema = MongoQueryTestSchemas.SCHEMA
    private val type = MongoQueryTestSchemas.TYPE

    @Test
    fun `count and bounded paged total at Int MAX_VALUE probe 64-bit limit without truncating exactness`() =
        runBlocking {
            val cases = listOf(
                Triple(Int.MAX_VALUE.toLong() - 1L, Int.MAX_VALUE.toLong() - 1L, true),
                Triple(Int.MAX_VALUE.toLong(), Int.MAX_VALUE.toLong(), true),
                Triple(Int.MAX_VALUE.toLong() + 1L, Int.MAX_VALUE.toLong(), false),
            )
            cases.forEach { (matched, expectedCount, expectedExact) ->
                val pipelineSlot = slot<List<Bson>>()
                val aggregateIterable = mockk<AggregateIterable<Document>> {
                    every { maxTime(any(), any()) } returns this
                    every { first() } returns Document("_id", 1).append("n", matched)
                }
                val emptyCursor = mockk<MongoCursor<Document>>(relaxed = true) {
                    every { hasNext() } returns false
                }
                val findIterable = mockk<FindIterable<Document>> {
                    every { projection(any()) } returns this
                    every { sort(any()) } returns this
                    every { skip(any()) } returns this
                    every { limit(any()) } returns this
                    every { batchSize(any()) } returns this
                    every { maxTime(any(), any()) } returns this
                    every { cursor() } returns emptyCursor
                }
                val collection = mockk<MongoCollection<Document>> {
                    every { aggregate(capture(pipelineSlot)) } returns aggregateIterable
                    every { find(any<Bson>()) } returns findIterable
                }
                val backend = MongoSnapshotQueryBackend(
                    ref = QueryModelRef.Snapshot(type),
                    collection = collection,
                    dispatcher = VirtualThreads.dispatcher,
                )

                val countResult = backend.countBounded(
                    QueryAdmission.Trusted.count(CountQuery(MatchAllFilter, limit = Int.MAX_VALUE), schema),
                )
                countResult.count.assert().describedAs("count matched=$matched").isEqualTo(expectedCount)
                countResult.exact.assert().describedAs("count exact matched=$matched").isEqualTo(expectedExact)
                pipelineSlot.captured.map { it.toBsonDocument().toJson() }
                    .joinToString("\n")
                    .assert().contains("2147483648")

                val pageResult = backend.paged(
                    QueryAdmission.Trusted.paged(
                        PagedQuery(MatchAllFilter, pagination = Pagination.of(1, 10), total = TotalMode.BOUNDED),
                        schema,
                    ),
                    totalLimit = Int.MAX_VALUE,
                )
                pageResult.total.assert().describedAs("paged total matched=$matched").isEqualTo(expectedCount)
                pageResult.exact.assert().describedAs("paged exact matched=$matched").isEqualTo(expectedExact)
                verify(exactly = 0) { collection.countDocuments(any<Bson>(), any<CountOptions>()) }
            }
        }

    @Test
    fun `HAVING preserves exact Decimal128 precision when operand has trailing fractional zeros`() {
        val exactText = "9007199254740993"
        val with19TrailingZeros = BigDecimal("$exactText.0000000000000000000")
        val withFractionAndTrailingZeros = BigDecimal("$exactText.5000000000000000000")
        val genuinelyBeyondDecimal128 = BigDecimal("1234567890123456789012345678901234567")

        fun compileHaving(having: HavingExpression): String {
            val query = AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(QueryField("state.status"), "status")),
                metrics = listOf(
                    AggregationMetric.Numeric(
                        AggregationFunction.SUM,
                        AggregationExpression.Field(QueryField("state.amount")),
                        "total",
                    ),
                ),
                having = having,
            )
            return MongoAggregationCompiler.compile(QueryAdmission.Trusted.aggregate(query, schema), 10)
                .joinToString("\n") { it.toBsonDocument().toJson() }
        }

        // EQ, range, BETWEEN, and IN must keep exact 9007199254740993 instead of downgrading to double 9007199254740992.
        listOf(
            HavingExpression.Condition.of("total", ComparisonOperator.EQ, with19TrailingZeros),
            HavingExpression.Condition.of("total", ComparisonOperator.GTE, with19TrailingZeros),
            HavingExpression.Condition.of("total", ComparisonOperator.LT, with19TrailingZeros),
            HavingExpression.Between.of("total", with19TrailingZeros, withFractionAndTrailingZeros),
            HavingExpression.In.of("total", listOf(with19TrailingZeros)),
        ).forEach { having ->
            val compiled = compileHaving(having)
            compiled.assert()
                .contains("""{"${'$'}numberDecimal": "$exactText"}""")
                .doesNotContain("""{"${'$'}numberDecimal": "9.007199254740992E+15"}""")
        }

        // Genuinely > 34 significant digits still falls back to double's Decimal128 representation.
        compileHaving(HavingExpression.Condition.of("total", ComparisonOperator.EQ, genuinelyBeyondDecimal128))
            .assert().contains("""{"${'$'}numberDecimal": "1.2345678901234568E+36"}""")
    }

    @Test
    fun `derived MetricRef and Window stages use onError-guarded convert and Running AVG guards non-finite outputs`() {
        val query = AggregationQuery(
            groupBy = listOf(AggregationGroup.Terms(QueryField("state.status"), "status")),
            metrics = listOf(
                AggregationMetric.Numeric(
                    AggregationFunction.SUM,
                    AggregationExpression.Field(QueryField("state.amount")),
                    "total",
                ),
                AggregationMetric.Derived("copy", DerivedExpression.MetricRef("total")),
                AggregationMetric.Derived(
                    "share",
                    DerivedExpression.Binary(
                        AggregationExpressionOperator.DIVIDE,
                        DerivedExpression.MetricRef("total"),
                        DerivedExpression.Total("total"),
                    ),
                ),
                AggregationMetric.Derived(
                    "avgRunning",
                    DerivedExpression.Running(
                        "total",
                        me.ahoo.wow.api.query.Sort(QueryField("status"), me.ahoo.wow.api.query.Sort.Direction.ASC),
                        frame = 1,
                        function = me.ahoo.wow.api.query.RunningFunction.AVG,
                    ),
                ),
            ),
        )
        val compiled = MongoAggregationCompiler.compile(QueryAdmission.Trusted.aggregate(query, schema), 10)
            .joinToString("\n") { it.toBsonDocument().toJson() }

        compiled.assert()
            .doesNotContain("\"\$toDouble\"")
            .contains("\"\$convert\"")
            .contains("\"onError\"")
            .contains("\"\$avg\"")
            .contains("\"\$toDecimal\"")
            .contains("1.7976931348623157E+308")
    }

    @Test
    fun `AND filters place ordinary predicates before ExpressionFilter in match documents and metric guards`() {
        val exprFilter = ExpressionFilter(
            AggregationExpression.Binary(
                AggregationExpressionOperator.MULTIPLY,
                AggregationExpression.Field(QueryField("state.amount")),
                AggregationExpression.Constant(2.0),
            ),
            ComparisonOperator.GT,
            0.0,
        )
        val statusFilter = EqualFilter(QueryField("state.status"), "OK")
        val query = AggregationQuery(
            filter = AndFilter(listOf(exprFilter, statusFilter)),
            metrics = listOf(
                AggregationMetric.Count("n", filter = AndFilter(listOf(exprFilter, statusFilter))),
            ),
        )
        val compiled = MongoAggregationCompiler.compile(QueryAdmission.Trusted.aggregate(query, schema), 10)
        val matchJson = compiled.first().toBsonDocument().toJson()
        (matchJson.indexOf("\"state.status\"") < matchJson.indexOf("\"\$expr\"")).assert().isTrue()
        val groupJson = compiled.first { it.toBsonDocument().containsKey("\$group") }.toBsonDocument().toJson()
        groupJson.assert().contains("\"\$cond\"")
        (groupJson.indexOf("\"state.status\"") < groupJson.indexOf("non-finite:")).assert().isTrue()
    }
}
