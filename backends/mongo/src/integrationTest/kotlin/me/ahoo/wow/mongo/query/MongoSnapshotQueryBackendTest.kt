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

import com.mongodb.client.model.Indexes
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregateIdsFilter
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.tck.QueryBackendSpec
import me.ahoo.wow.query.tck.SnapshotDateBucketCases.Companion.GAP_MID_HOUR
import me.ahoo.wow.query.tck.SnapshotDateBucketCases.Companion.GAP_MID_UNIT
import me.ahoo.wow.query.tck.SnapshotMatrixCases.Companion.SEARCH_UNDER_OR_REFUSED
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.bson.Document
import org.bson.types.Decimal128
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.math.BigInteger

/** The query backend contract against MongoDB: each test's fresh context is a fresh snapshot collection. */
class MongoSnapshotQueryBackendTest : QueryBackendSpec() {
    override val matrixColumn: String = "mongo"

    /**
     * The snapshots, in a collection with a text index on `state.name`, as an operator gives one (MongoDB searches only
     * where a collection has one, and grants `FULL_TEXT_TERMS` from it): the search cases and the matrix's search rows
     * run on MongoDB's `$text` rather than being refused for want of an index.
     */
    override suspend fun store(snapshots: List<SnapshotRecord>) {
        val store = MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, type.context)
        store.createCollection(type.name)
        MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            .getCollection(MongoSnapshotStore.collectionName(type.context, type.name))
            .createIndex(Indexes.text("state.name"))
        snapshots.forEach { store.save(it) }
    }

    // When a unit's local start lies inside a spring-forward gap, MongoDB's `$dateTrunc(minute)` (Monrovia 00:44)
    // and `$dateFromParts` (Pacific/Chatham 03:00) do not align to the transition instant; for hours the `<= input`
    // guard falls back to the pre-gap key (never after the record).
    override val semanticDivergences: Set<String> = setOf(GAP_MID_HOUR, GAP_MID_UNIT, SEARCH_UNDER_OR_REFUSED)

    override fun binding(type: AggregateType): QueryBackendBinding<QueryBackend> =
        checkNotNull(
            MongoSnapshotQueryStorage(MongoLogFixture.client, MongoLogFixture.DATABASE, type.context).binding(type)
        )

    @Test
    fun `legacy Decimal128 NaN metric fails numeric HAVING and matches IS NULL natively and residually`(): Unit =
        runBlocking {
            val fixture = given(
                listOf(
                    snapshot("nan", """{"name":"NaN","status":"BAD","amount":1,"createdAt":$T0}"""),
                    snapshot("ok", """{"name":"Ok","status":"OK","amount":2,"createdAt":${T0 + DAY}}"""),
                ),
            )
            // Simulate a legacy BSON Decimal128 NaN stored directly in the collection.
            MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
                .getCollection(MongoSnapshotStore.collectionName(type.context, type.name))
                .updateOne(
                    Document("aggregate_id", "nan"),
                    Document("\$set", Document("state.amount", Decimal128.NaN)),
                ).modifiedCount.assert().isEqualTo(1L)

            val total = AggregationMetric.Numeric(
                AggregationFunction.SUM,
                AggregationExpression.Field(QueryField("state.amount")),
                "total",
            )
            val createdAt = QueryField("state.createdAt")
            suspend fun days(dense: Boolean, having: HavingExpression) = fixture.aggregate(
                AggregationQuery(
                    filter = GreaterThanOrEqualFilter(createdAt, T0),
                    groupBy = listOf(
                        AggregationGroup.DateHistogram(createdAt, "day", AggregationDateUnit.DAY, dense = dense),
                    ),
                    metrics = listOf(total),
                    having = having,
                ),
            ).map { it.path("day").longValue() }

            val cases = listOf(
                "lt-zero" to HavingExpression.Condition.of("total", ComparisonOperator.LT, 0.0) to emptyList(),
                "ne-zero" to HavingExpression.Condition.of("total", ComparisonOperator.NE, 0.0) to listOf(T0 + DAY),
                "between" to HavingExpression.Between.of("total", -10.0, 10.0) to listOf(T0 + DAY),
                "in" to HavingExpression.In.of("total", listOf(2.0)) to listOf(T0 + DAY),
                "is-null" to HavingExpression.IsNull("total") to listOf(T0),
                "is-not-null" to HavingExpression.IsNull("total", negated = true) to listOf(T0 + DAY),
            )
            cases.forEach { (case, expected) ->
                val (label, having) = case
                // Native HAVING (non-dense) and residual HAVING (dense fill forces HAVING over ExactBson rows).
                days(dense = false, having = having).assert().describedAs("native $label").isEqualTo(expected)
                days(dense = true, having = having).assert().describedAs("residual $label").isEqualTo(expected)
            }
        }

    @Test
    fun `native HAVING and LIMIT refuse groups whose double metric overflows to non-finite`(): Unit = runBlocking {
        val fixture = given(
            listOf(
                snapshot("a1", """{"name":"a1","status":"A","amount":1,"createdAt":$T0}"""),
                snapshot("a2", """{"name":"a2","status":"A","amount":1,"createdAt":$T0}"""),
                snapshot("z1", """{"name":"z1","status":"Z","amount":1,"createdAt":${T0 + DAY}}"""),
                snapshot("z2", """{"name":"z2","status":"Z","amount":1,"createdAt":${T0 + DAY}}"""),
            ),
        )
        val collection = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            .getCollection(MongoSnapshotStore.collectionName(type.context, type.name))
        collection.updateOne(Document("aggregate_id", "z1"), Document("\$set", Document("state.amount", 1.0e200)))
        collection.updateOne(Document("aggregate_id", "z2"), Document("\$set", Document("state.amount", -1.0e200)))

        val status = AggregationGroup.Terms(QueryField("state.status"), "status")
        val byStatusAsc = listOf(Sort(QueryField("status"), Sort.Direction.ASC))
        val amount = AggregationExpression.Field(QueryField("state.amount"))
        val metrics = listOf(
            AggregationMetric.Numeric(AggregationFunction.STDDEV, amount, "spread"),
            AggregationMetric.Numeric(AggregationFunction.VARIANCE, amount, "var"),
        )
        metrics.forEach { metric ->
            assertThrows<QueryExecutionException> {
                fixture.aggregate(
                    AggregationQuery(
                        groupBy = listOf(status),
                        metrics = listOf(metric),
                        having = HavingExpression.Condition.of(metric.alias, ComparisonOperator.LT, 100.0),
                        sort = byStatusAsc,
                    ),
                )
            }.message.assert().contains("must be finite")
            assertThrows<QueryExecutionException> {
                fixture.aggregate(
                    AggregationQuery(
                        groupBy = listOf(status),
                        metrics = listOf(metric),
                        sort = byStatusAsc,
                        limit = 1,
                    ),
                )
            }.message.assert().contains("must be finite")
        }
    }

    @Test
    fun `native HAVING IS NOT NULL and LIMIT refuse stored BSON double NaN`(): Unit = runBlocking {
        val fixture = given(
            listOf(
                snapshot("a1", """{"name":"a1","status":"A","amount":1,"createdAt":$T0}"""),
                snapshot("z1", """{"name":"z1","status":"Z","amount":1,"createdAt":${T0 + DAY}}"""),
            ),
        )
        MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            .getCollection(MongoSnapshotStore.collectionName(type.context, type.name))
            .updateOne(Document("aggregate_id", "z1"), Document("\$set", Document("state.amount", Double.NaN)))

        val status = AggregationGroup.Terms(QueryField("state.status"), "status")
        val min = AggregationMetric.Numeric(
            AggregationFunction.MIN,
            AggregationExpression.Field(QueryField("state.amount")),
            "low",
        )
        assertThrows<QueryExecutionException> {
            fixture.aggregate(
                AggregationQuery(
                    groupBy = listOf(status),
                    metrics = listOf(min),
                    having = HavingExpression.IsNull("low", negated = true),
                    sort = listOf(Sort(QueryField("status"), Sort.Direction.ASC)),
                    limit = 1,
                ),
            )
        }.message.assert().contains("must be finite")
    }

    @Test
    fun `groups ordered by ANY, FIRST or LAST of drifted object, array and boolean agree natively and after dense fill`(): Unit =
        runBlocking {
            // #9038: a STRING field holding objects, arrays, booleans, strings, numbers and nulls orders identically
            // in MongoDB's list sort, native aggregation $sort, and core residual BoundedTopRows after a dense fill.
            val values = listOf(
                "d1" to """{"k":2}""",
                "d2" to """{"k":10}""",
                "d3" to "true",
                "d4" to "[2,10]",
                "d5" to """"a"""",
                "d6" to "5",
                "d7" to """[null,"z"]""",
                "d8" to "null",
            )
            val fixture = given(
                values.mapIndexed { index, (id, json) ->
                    snapshot(id, """{"name":"$id","createdAt":${T0 + index * DAY},"probeText":$json}""")
                },
            )
            val probeText = QueryField("state.probeText")
            val createdAt = QueryField("state.createdAt")
            val filter = AggregateIdsFilter(values.map { it.first })
            val metrics = listOf(
                AggregationMetric.AnyValue(probeText, "value"),
                AggregationMetric.First(probeText, "value", createdAt),
                AggregationMetric.Last(probeText, "value", createdAt),
            )
            val groups = listOf(
                AggregationGroup.Terms(QueryField("state.name"), "group"),
                AggregationGroup.DateHistogram(createdAt, "group", AggregationDateUnit.DAY, dense = true),
            )
            Sort.Direction.entries.forEach { direction ->
                val listed = fixture.ids(
                    filter,
                    listOf(Sort(probeText, direction), Sort(QueryField("aggregateId"), Sort.Direction.ASC)),
                )
                val expected = if (direction == Sort.Direction.ASC) {
                    listOf("d7", "d8", "d4", "d6", "d5", "d1", "d2", "d3")
                } else {
                    listOf("d3", "d2", "d1", "d7", "d5", "d4", "d6", "d8")
                }
                listed.assert().isEqualTo(expected)
                assertDriftedGroupOrder(fixture, filter, values, groups, metrics, direction, listed)
            }
        }

    /** A group's row as a Kotlin caller reads it: a whole-number sum as an integer. */
    data class Small(val status: String, val total: Long)

    /** [Small], for a sum that may pass 64 bits. */
    data class Large(val status: String, val total: BigInteger)

    @Test
    fun `a whole sum reads as an integer, of 32 or 64 bits as it fits, and a decimal sum or an average as a decimal`(): Unit =
        runBlocking {
            // The sum is computed in decimals (#10641), which a reader of a Long refuses.
            val fixture = given(
                listOf(
                    snapshot("int-1", """{"status":"INT","quantity":1,"amount":1.25}"""),
                    snapshot("int-2", """{"status":"INT","quantity":3,"amount":1.75}"""),
                    snapshot("long-1", """{"status":"LONG","quantity":2147483647,"amount":1}"""),
                    snapshot("long-2", """{"status":"LONG","quantity":1,"amount":2}"""),
                    snapshot("past-1", """{"status":"PAST","quantity":9223372036854775807,"amount":1}"""),
                    snapshot("past-2", """{"status":"PAST","quantity":1,"amount":1}"""),
                ),
            )
            fun numeric(function: AggregationFunction, field: String, alias: String) =
                AggregationMetric.Numeric(function, AggregationExpression.Field(QueryField("state.$field")), alias)
            val rows = fixture.aggregate(
                AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(QueryField("state.status"), "status")),
                    metrics = listOf(
                        numeric(AggregationFunction.SUM, "quantity", "total"),
                        numeric(AggregationFunction.SUM, "amount", "amount"),
                        numeric(AggregationFunction.AVG, "quantity", "mean"),
                    ),
                    sort = listOf(Sort(QueryField("status"), Sort.Direction.ASC)),
                ),
            )
            val mapper = WowJson.mapper
            val read = rows.map { mapper.treeToValue(it, Map::class.java) }
            read.map { it["total"] }.assert()
                .isEqualTo(listOf<Any>(4L, 2147483648L, BigInteger("9223372036854775808")))
            read.map { it["amount"] }.assert().isEqualTo(listOf<Any>(BigDecimal("3.00"), 3, 2))
            read.first()["mean"].assert().isEqualTo(BigDecimal("2"))

            rows.take(2).map { mapper.treeToValue(it, Small::class.java) }.assert()
                .containsExactly(Small("INT", 4), Small("LONG", 2147483648L))
            mapper.treeToValue(rows.last(), Large::class.java).assert()
                .isEqualTo(Large("PAST", BigInteger("9223372036854775808")))
        }

    private data class BigStats(
        val key: BigInteger,
        val high: BigInteger,
        val low: BigInteger,
        val mean: BigDecimal,
    )

    @Test
    fun `typed MAX, MIN, and terms key past 2^63 read into BigInteger while AVG stays a decimal (#10813)`(): Unit =
        runBlocking {
            val high = BigInteger("10000000000000000002")
            val low = BigInteger("10000000000000000000")
            val mid = BigDecimal("10000000000000000001")
            val fixture = given(
                listOf(
                    snapshot("w1", """{"status":"BIG","quantity":$high,"amount":1}"""),
                    snapshot("w2", """{"status":"BIG","quantity":$low,"amount":1}"""),
                ),
            )
            val qty = AggregationExpression.Field(QueryField("state.quantity"))
            val summary = fixture.aggregate(
                AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(QueryField("state.status"), "status")),
                    metrics = listOf(
                        AggregationMetric.Numeric(AggregationFunction.MAX, qty, "high"),
                        AggregationMetric.Numeric(AggregationFunction.MIN, qty, "low"),
                        AggregationMetric.Numeric(AggregationFunction.AVG, qty, "mean"),
                    ),
                ),
            ).single()
            val byKey = fixture.aggregate(
                AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(QueryField("state.quantity"), "key")),
                    metrics = listOf(
                        AggregationMetric.Numeric(AggregationFunction.MAX, qty, "high"),
                        AggregationMetric.Numeric(AggregationFunction.MIN, qty, "low"),
                        AggregationMetric.Numeric(AggregationFunction.AVG, qty, "mean"),
                    ),
                    sort = listOf(Sort(QueryField("key"), Sort.Direction.ASC)),
                ),
            )
            val mapper = WowJson.mapper
            mapper.treeToValue(summary.path("high"), BigInteger::class.java).assert().isEqualTo(high)
            mapper.treeToValue(summary.path("low"), BigInteger::class.java).assert().isEqualTo(low)
            summary.path("mean").isBigDecimal.assert().isTrue()
            mapper.treeToValue(summary, Map::class.java)["mean"].assert().isEqualTo(mid)
            byKey.map { mapper.treeToValue(it, BigStats::class.java) }.assert().containsExactly(
                BigStats(low, low, low, BigDecimal(low)),
                BigStats(high, high, high, BigDecimal(high)),
            )
        }

    private suspend fun assertDriftedGroupOrder(
        fixture: Fixture,
        filter: AggregateIdsFilter,
        values: List<Pair<String, String>>,
        groups: List<AggregationGroup>,
        metrics: List<AggregationMetric>,
        direction: Sort.Direction,
        listed: List<String>,
    ) {
        groups.forEach { group ->
            metrics.forEach { metric ->
                listOf(values.size, 3).forEach { limit ->
                    val rows = fixture.aggregate(
                        AggregationQuery(
                            filter = filter,
                            groupBy = listOf(group),
                            metrics = listOf(metric),
                            sort = listOf(
                                Sort(QueryField("value"), direction),
                                Sort(QueryField("group"), Sort.Direction.ASC),
                            ),
                            limit = limit,
                        ),
                    )
                    val keys = rows.map { row ->
                        val key = row.path("group")
                        if (key.isString) key.stringValue() else values[((key.longValue() - T0) / DAY).toInt()].first
                    }
                    val label = "${metric.javaClass.simpleName} by ${group.javaClass.simpleName} $direction top $limit"
                    keys.assert().describedAs(label).isEqualTo(listed.take(limit))
                }
            }
        }
    }
}
