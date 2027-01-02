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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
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
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.Pagination
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.RunningFunction
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.TotalMode
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.backend.paged
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.util.UUID

class MongoQueryCorrectnessIntegrationTest {
    private fun freshType(prefix: String): AggregateType =
        AggregateType("${prefix}_${UUID.randomUUID().toString().replace("-", "").take(12)}", "order")

    private suspend fun setupMongo(
        prefix: String,
        snapshots: List<Pair<String, String>>,
    ): Triple<AggregateType, MongoSnapshotQueryBackend, me.ahoo.wow.query.schema.QueryModelSchema> {
        val type = freshType(prefix)
        val store = MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, type.context)
        store.createCollection(type.name)
        snapshots.forEach { (id, state) -> store.save(QueryFixtures.snapshot(type, id, state)) }
        val storage = MongoSnapshotQueryStorage(MongoLogFixture.client, MongoLogFixture.DATABASE, type.context)
        val binding = checkNotNull(storage.binding(type))
        val schema = QueryFixtures.schema(type, binding.storage)
        return Triple(type, binding.backend as MongoSnapshotQueryBackend, schema)
    }

    private suspend fun setupMemory(
        type: AggregateType,
        snapshots: List<Pair<String, String>>,
    ): Pair<QueryBackend, me.ahoo.wow.query.schema.QueryModelSchema> {
        val storage = InMemoryQueryStorage().also { memory ->
            snapshots.forEach { (id, state) -> memory.save(QueryFixtures.snapshot(type, id, state)) }
        }
        val binding = storage.binding(type)
        return binding.backend to QueryFixtures.schema(type, binding.storage)
    }

    @Test
    fun `count and bounded paged total honor exactness before, at, above limit and at Int MAX_VALUE in real MongoDB`(): Unit =
        runBlocking {
            val docs = listOf(
                "o1" to """{"status":"A","amount":1}""",
                "o2" to """{"status":"A","amount":2}""",
                "o3" to """{"status":"A","amount":3}""",
            )
            val (_, backend, schema) = setupMongo("it_mg_cnt", docs)

            listOf(
                Triple(2, 2L, false),
                Triple(3, 3L, true),
                Triple(4, 3L, true),
                Triple(Int.MAX_VALUE, 3L, true),
            ).forEach { (limit, expectedCount, expectedExact) ->
                val count = backend.countBounded(
                    QueryAdmission.Trusted.count(CountQuery(MatchAllFilter, limit = limit), schema),
                )
                count.count.assert().describedAs("count limit=$limit").isEqualTo(expectedCount)
                count.exact.assert().describedAs("count exact limit=$limit").isEqualTo(expectedExact)

                val page = backend.paged(
                    QueryAdmission.Trusted.paged(
                        PagedQuery(MatchAllFilter, pagination = Pagination.of(1, 2), total = TotalMode.BOUNDED),
                        schema,
                    ),
                    totalLimit = limit,
                )
                page.total.assert().describedAs("paged total limit=$limit").isEqualTo(expectedCount)
                page.exact.assert().describedAs("paged exact limit=$limit").isEqualTo(expectedExact)
            }

            // Empty collection at Int.MAX_VALUE returns 0 exact.
            val (_, emptyBackend, emptySchema) = setupMongo("it_mg_empty", emptyList())
            val emptyCount = emptyBackend.countBounded(
                QueryAdmission.Trusted.count(CountQuery(MatchAllFilter, limit = Int.MAX_VALUE), emptySchema),
            )
            emptyCount.count.assert().isZero()
            emptyCount.exact.assert().isTrue()
        }

    @Test
    fun `HAVING with trailing fractional zeros matches in-memory reference across EQ, range, BETWEEN, IN and wide operands`(): Unit =
        runBlocking {
            val docs = listOf(
                "g1" to """{"status":"below","amount":9007199254740992}""",
                "g2" to """{"status":"exact","amount":9007199254740993}""",
                "g3" to """{"status":"half","amount":9007199254740993.5}""",
                "g4" to """{"status":"above","amount":9007199254740994}""",
            )
            val (type, mongoBackend, mongoSchema) = setupMongo("it_mg_hav", docs)
            val (memoryBackend, memorySchema) = setupMemory(type, docs)

            val exactWith19Zeros = BigDecimal("9007199254740993.0000000000000000000")
            val halfWith19Zeros = BigDecimal("9007199254740993.5000000000000000000")
            val beyondDecimal128 = BigDecimal("1234567890123456789012345678901234567")

            val cases = listOf(
                "eq-trailing" to HavingExpression.Condition.of("total", ComparisonOperator.EQ, exactWith19Zeros),
                "ne-trailing" to HavingExpression.Condition.of("total", ComparisonOperator.NE, exactWith19Zeros),
                "gt-trailing" to HavingExpression.Condition.of("total", ComparisonOperator.GT, exactWith19Zeros),
                "gte-trailing" to HavingExpression.Condition.of("total", ComparisonOperator.GTE, exactWith19Zeros),
                "lt-trailing" to HavingExpression.Condition.of("total", ComparisonOperator.LT, exactWith19Zeros),
                "lte-trailing" to HavingExpression.Condition.of("total", ComparisonOperator.LTE, exactWith19Zeros),
                "between-trailing" to HavingExpression.Between.of("total", exactWith19Zeros, halfWith19Zeros),
                "in-trailing" to HavingExpression.In.of("total", listOf(exactWith19Zeros, halfWith19Zeros)),
                "eq-gt-d128" to HavingExpression.Condition.of("total", ComparisonOperator.EQ, beyondDecimal128),
                "lt-gt-d128" to HavingExpression.Condition.of("total", ComparisonOperator.LT, beyondDecimal128),
                "gt-gt-d128" to HavingExpression.Condition.of("total", ComparisonOperator.GT, beyondDecimal128),
            )
            cases.forEach { (label, having) ->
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
                    sort = listOf(Sort(QueryField("status"), Sort.Direction.ASC)),
                )
                val mongoStatuses = mongoBackend.aggregate(QueryAdmission.Trusted.aggregate(query, mongoSchema))
                    .toList().map { it.path("status").stringValue() }
                val memoryStatuses = memoryBackend.aggregate(QueryAdmission.Trusted.aggregate(query, memorySchema))
                    .toList().map { it.path("status").stringValue() }
                mongoStatuses.assert().describedAs(label).isEqualTo(memoryStatuses)
            }
        }

    @Test
    @Suppress("LongMethod")
    fun `Decimal128 SUM beyond Double range yields null in derived metrics while preserving exact SUM and expression semantics`(): Unit =
        runBlocking {
            // Case 1: two finite-double values whose Decimal128 SUM (2e308) exceeds Double.MAX_VALUE.
            val sumOverflowDocs = listOf(
                "s1" to """{"status":"OVF","amount":1e308}""",
                "s2" to """{"status":"OVF","amount":1e308}""",
            )
            val (_, sumBackend, sumSchema) = setupMongo("it_mg_sumovf", sumOverflowDocs)
            val derivedQuery = AggregationQuery(
                metrics = listOf(
                    AggregationMetric.Numeric(
                        AggregationFunction.SUM,
                        AggregationExpression.Field(QueryField("state.amount")),
                        "total",
                    ),
                    AggregationMetric.Derived("copy", DerivedExpression.MetricRef("total")),
                    AggregationMetric.Derived(
                        "inverse",
                        DerivedExpression.Binary(
                            AggregationExpressionOperator.DIVIDE,
                            DerivedExpression.Constant(1.0),
                            DerivedExpression.MetricRef("total"),
                        ),
                    ),
                    AggregationMetric.Derived(
                        "doubled",
                        DerivedExpression.Binary(
                            AggregationExpressionOperator.MULTIPLY,
                            DerivedExpression.MetricRef("total"),
                            DerivedExpression.Constant(2.0),
                        ),
                    ),
                ),
            )
            val sumRow = sumBackend.aggregate(
                QueryAdmission.Trusted.aggregate(derivedQuery, sumSchema)
            ).toList().single()
            sumRow.path("total").decimalValue().assert().isEqualByComparingTo(BigDecimal("2e308"))
            sumRow.path("copy").isNull.assert().isTrue()
            sumRow.path("inverse").isNull.assert().isTrue()
            sumRow.path("doubled").isNull.assert().isTrue()

            // Case 2: stored 1e400 + 10.5 (beyond Double range at storage level) + record-level expression omits overflow.
            val hugeDocs = listOf(
                "h1" to """{"status":"HUGE","amount":1e400}""",
                "h2" to """{"status":"HUGE","amount":10.5}""",
            )
            val (_, hugeBackend, hugeSchema) = setupMongo("it_mg_huge", hugeDocs)
            val hugeRow = hugeBackend.aggregate(
                QueryAdmission.Trusted.aggregate(derivedQuery, hugeSchema)
            ).toList().single()
            hugeRow.path("total").decimalValue().assert().isEqualByComparingTo(BigDecimal("1e400"))
            hugeRow.path("copy").isNull.assert().isTrue()
            hugeRow.path("inverse").isNull.assert().isTrue()
            hugeRow.path("doubled").isNull.assert().isTrue()

            val exprQuery = AggregationQuery(
                metrics = listOf(
                    AggregationMetric.Numeric(
                        AggregationFunction.SUM,
                        AggregationExpression.Binary(
                            AggregationExpressionOperator.MULTIPLY,
                            AggregationExpression.Field(QueryField("state.amount")),
                            AggregationExpression.Constant(2.0),
                        ),
                        "exprSum",
                    ),
                ),
            )
            // Stored out-of-double-range 1e400 read by a metric expression refuses rather than dropping the record.
            assertThrows<QueryExecutionException> {
                hugeBackend.aggregate(QueryAdmission.Trusted.aggregate(exprQuery, hugeSchema)).toList()
            }.message.assert().contains("must be finite")

            // Computed arithmetic overflow from finite stored inputs (1e308 * 2) is omitted per omitsComputedOverflow.
            val finiteOverflowDocs = listOf(
                "f1" to """{"status":"FIN","amount":1e308}""",
                "f2" to """{"status":"FIN","amount":10.5}""",
            )
            val (_, finiteBackend, finiteSchema) = setupMongo("it_mg_finovf", finiteOverflowDocs)
            val exprRow = finiteBackend.aggregate(
                QueryAdmission.Trusted.aggregate(exprQuery, finiteSchema),
            ).toList().single()
            exprRow.path("exprSum").doubleValue().assert().isEqualTo(21.0)

            // Case 3: window share over overflowing Total yields null (not 0.0), while standalone Total fails.
            val windowDocs = listOf(
                "w1" to """{"status":"A","amount":1e308}""",
                "w2" to """{"status":"B","amount":1e308}""",
            )
            val (_, winBackend, winSchema) = setupMongo("it_mg_win", windowDocs)
            val shareRows = winBackend.aggregate(
                QueryAdmission.Trusted.aggregate(
                    AggregationQuery(
                        groupBy = listOf(AggregationGroup.Terms(QueryField("state.status"), "status")),
                        metrics = listOf(
                            AggregationMetric.Numeric(
                                AggregationFunction.SUM,
                                AggregationExpression.Field(QueryField("state.amount")),
                                "amount",
                            ),
                            AggregationMetric.Derived(
                                "share",
                                DerivedExpression.Binary(
                                    AggregationExpressionOperator.DIVIDE,
                                    DerivedExpression.MetricRef("amount"),
                                    DerivedExpression.Total("amount"),
                                ),
                            ),
                        ),
                    ),
                    winSchema,
                ),
            ).toList()
            shareRows.assert().hasSize(2)
            shareRows.forEach { it.path("share").isNull.assert().isTrue() }

            assertThrows<QueryExecutionException> {
                winBackend.aggregate(
                    QueryAdmission.Trusted.aggregate(
                        AggregationQuery(
                            groupBy = listOf(AggregationGroup.Terms(QueryField("state.status"), "status")),
                            metrics = listOf(
                                AggregationMetric.Numeric(
                                    AggregationFunction.SUM,
                                    AggregationExpression.Field(QueryField("state.amount")),
                                    "amount",
                                ),
                                AggregationMetric.Derived("total", DerivedExpression.Total("amount")),
                            ),
                        ),
                        winSchema,
                    ),
                ).toList()
            }.message.assert().contains("must be finite")
        }

    @Test
    fun `running AVG returns null over overflowing frames and recovers after sliding past them`(): Unit = runBlocking {
        listOf("1e400", "-1e400").forEach { huge ->
            val docs = listOf(
                "r1" to """{"status":"A","amount":2}""",
                "r2" to """{"status":"B","amount":$huge}""",
                "r3" to """{"status":"C","amount":3}""",
            )
            val (type, mongoBackend, mongoSchema) = setupMongo("it_mg_ravg", docs)
            val (memoryBackend, memorySchema) = setupMemory(type, docs)

            listOf(null to listOf<Double?>(2.0, null, null), 1 to listOf<Double?>(2.0, null, 3.0))
                .forEach { (frame, expected) ->
                    val query = AggregationQuery(
                        groupBy = listOf(AggregationGroup.Terms(QueryField("state.status"), "status")),
                        metrics = listOf(
                            AggregationMetric.Numeric(
                                AggregationFunction.SUM,
                                AggregationExpression.Field(QueryField("state.amount")),
                                "total",
                            ),
                            AggregationMetric.Derived(
                                "avg",
                                DerivedExpression.Running(
                                    "total",
                                    Sort(QueryField("status"), Sort.Direction.ASC),
                                    frame = frame,
                                    function = RunningFunction.AVG,
                                ),
                            ),
                        ),
                        sort = listOf(Sort(QueryField("status"), Sort.Direction.ASC)),
                    )
                    val mongoValues = mongoBackend.aggregate(QueryAdmission.Trusted.aggregate(query, mongoSchema))
                        .toList().map { row -> row.path("avg").takeUnless { it.isNull }?.doubleValue() }
                    val memoryValues = memoryBackend.aggregate(QueryAdmission.Trusted.aggregate(query, memorySchema))
                        .toList().map { row -> row.path("avg").takeUnless { it.isNull }?.doubleValue() }
                    mongoValues.assert().describedAs("huge=$huge frame=$frame").isEqualTo(expected)
                    mongoValues.assert().describedAs("parity huge=$huge frame=$frame").isEqualTo(memoryValues)
                }
        }
    }

    @Test
    @Suppress("LongMethod")
    fun `running AVG preserves finite means under intermediate overflow and Decimal128 underflow matches core`(): Unit =
        runBlocking {
            // Finite pairs whose intermediate double sum would overflow (1e308 + 1e308) keep finite mean 1e308;
            // opposite-sign cancellation and Decimal128 underflow (1e-330 -> 0.0) match InMemoryQueryStorage.
            val cases = listOf(
                "decimal-tie" to listOf("0.1", "0.2"),
                "int16-diff" to listOf("1000000000000001", "-1000000000000000"),
                "exact-cancel" to listOf("1e100", "1", "-1e100"),
                "single-53bit" to listOf("9007199254740991"),
                "same-pos" to listOf("1e308", "1e308"),
                "same-neg" to listOf("-1e308", "-1e308"),
                "cancel" to listOf("1e308", "-1e308", "10"),
                "opp-ovf" to listOf("1e400", "-1e400"),
                "underflow" to listOf("1e-330", "5"),
            )
            cases.forEach { (label, amounts) ->
                val docs = amounts.mapIndexed { idx, amt ->
                    "u-$idx" to """{"status":"G$idx","amount":$amt}"""
                }
                val (type, mongoBackend, mongoSchema) = setupMongo("it_mg_w_$label", docs)
                val (memoryBackend, memorySchema) = setupMemory(type, docs)
                listOf(null, 2).forEach { frame ->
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
                                "avg",
                                DerivedExpression.Running(
                                    "total",
                                    Sort(QueryField("status"), Sort.Direction.ASC),
                                    frame = frame,
                                    function = RunningFunction.AVG,
                                ),
                            ),
                        ),
                        sort = listOf(Sort(QueryField("status"), Sort.Direction.ASC)),
                    )
                    val mongoRows = mongoBackend.aggregate(QueryAdmission.Trusted.aggregate(query, mongoSchema))
                        .toList()
                    val memoryRows = memoryBackend.aggregate(QueryAdmission.Trusted.aggregate(query, memorySchema))
                        .toList()
                    val mongoAvg = mongoRows.map { it.path("avg").takeUnless { n -> n.isNull }?.doubleValue() }
                    val memoryAvg = memoryRows.map { it.path("avg").takeUnless { n -> n.isNull }?.doubleValue() }
                    mongoAvg.assert().describedAs("avg $label frame=$frame").isEqualTo(memoryAvg)
                    val mongoCopy = mongoRows.map { it.path("copy").takeUnless { n -> n.isNull }?.doubleValue() }
                    val memoryCopy = memoryRows.map { it.path("copy").takeUnless { n -> n.isNull }?.doubleValue() }
                    mongoCopy.assert().describedAs("copy $label frame=$frame").isEqualTo(memoryCopy)
                }
            }

            // Decimal128 underflow 1e-330 in TOTAL produces 5.0 (not non-finite refusal).
            val underflowDocs = listOf(
                "uf1" to """{"status":"A","amount":1e-330}""",
                "uf2" to """{"status":"B","amount":5}""",
            )
            val (ufType, ufMongo, ufMongoSchema) = setupMongo("it_mg_uf_tot", underflowDocs)
            val (ufMem, ufMemSchema) = setupMemory(ufType, underflowDocs)
            val totalQuery = AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(QueryField("state.status"), "status")),
                metrics = listOf(
                    AggregationMetric.Numeric(
                        AggregationFunction.SUM,
                        AggregationExpression.Field(QueryField("state.amount")),
                        "total",
                    ),
                    AggregationMetric.Derived("grand", DerivedExpression.Total("total")),
                ),
                sort = listOf(Sort(QueryField("status"), Sort.Direction.ASC)),
            )
            val mongoTotals = ufMongo.aggregate(QueryAdmission.Trusted.aggregate(totalQuery, ufMongoSchema))
                .toList().map { it.path("grand").doubleValue() }
            val memTotals = ufMem.aggregate(QueryAdmission.Trusted.aggregate(totalQuery, ufMemSchema))
                .toList().map { it.path("grand").doubleValue() }
            mongoTotals.assert().isEqualTo(listOf(5.0, 5.0)).isEqualTo(memTotals)

            // IEEE-754 overflow midpoint: below midpoint rounds to ±Double.MAX_VALUE; above midpoint overflows.
            val belowPos = "1.79769313486231575E308"
            val belowNeg = "-1.79769313486231575E308"
            val abovePos = "1.7976931348623159E308"
            val aboveNeg = "-1.7976931348623159E308"
            val midDocs = listOf(
                "bp" to """{"status":"BP","amount":$belowPos}""",
                "bn" to """{"status":"BN","amount":$belowNeg}""",
                "ap" to """{"status":"AP","amount":$abovePos}""",
                "an" to """{"status":"AN","amount":$aboveNeg}""",
            )
            val (midType, midMongo, midMongoSchema) = setupMongo("it_mg_mid", midDocs)
            val (midMem, midMemSchema) = setupMemory(midType, midDocs)
            val midQuery = AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(QueryField("state.status"), "status")),
                metrics = listOf(
                    AggregationMetric.Numeric(
                        AggregationFunction.SUM,
                        AggregationExpression.Field(QueryField("state.amount")),
                        "total",
                    ),
                    AggregationMetric.Derived("copy", DerivedExpression.MetricRef("total")),
                ),
                sort = listOf(Sort(QueryField("status"), Sort.Direction.ASC)),
            )
            val midMongoCopy = midMongo.aggregate(QueryAdmission.Trusted.aggregate(midQuery, midMongoSchema))
                .toList().associate { it.path("status").stringValue() to it.path("copy").takeUnless { n -> n.isNull }?.doubleValue() }
            val midMemCopy = midMem.aggregate(QueryAdmission.Trusted.aggregate(midQuery, midMemSchema))
                .toList().associate { it.path("status").stringValue() to it.path("copy").takeUnless { n -> n.isNull }?.doubleValue() }
            midMongoCopy["BP"].assert().isEqualTo(Double.MAX_VALUE)
            midMongoCopy["BN"].assert().isEqualTo(-Double.MAX_VALUE)
            midMongoCopy["AP"].assert().isNull()
            midMongoCopy["AN"].assert().isNull()
            midMongoCopy.assert().isEqualTo(midMemCopy)
        }

    @Test
    @Suppress("LongMethod")
    fun `excluded rows with stored 1e400 are ignored regardless of AND operand order in filters and metric guards`(): Unit =
        runBlocking {
            val docs = listOf(
                "ok-1" to """{"status":"OK","name":"X","amount":10}""",
                "skip-huge" to """{"status":"SKIP","name":"Y","amount":1e400}""",
            )
            val (type, mongoBackend, mongoSchema) = setupMongo("it_mg_excl", docs)
            val (memoryBackend, memorySchema) = setupMemory(type, docs)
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
            val nameFilter = EqualFilter(QueryField("state.name"), "Z")
            val orders = listOf(
                AndFilter(listOf(exprFilter, statusFilter)),
                AndFilter(listOf(statusFilter, exprFilter)),
                AndFilter(listOf(statusFilter, OrFilter(listOf(nameFilter, exprFilter)))),
                AndFilter(listOf(OrFilter(listOf(nameFilter, exprFilter)), statusFilter)),
                AndFilter(listOf(statusFilter, NorFilter(listOf(nameFilter, exprFilter)))),
                AndFilter(listOf(NorFilter(listOf(nameFilter, exprFilter)), statusFilter)),
            )
            orders.forEach { combined ->
                // Metric filter (both operand orders, including nested OR and NOR)
                val aggQuery = AggregationQuery(
                    metrics = listOf(AggregationMetric.Count("n", filter = combined)),
                )
                val mongoN = mongoBackend.aggregate(QueryAdmission.Trusted.aggregate(aggQuery, mongoSchema))
                    .toList().single().path("n").longValue()
                val memN = memoryBackend.aggregate(QueryAdmission.Trusted.aggregate(aggQuery, memorySchema))
                    .toList().single().path("n").longValue()
                mongoN.assert().isEqualTo(memN)

                // Top-level filter in count and list (both operand orders)
                val mongoCount = mongoBackend.count(QueryAdmission.Trusted.count(CountQuery(combined), mongoSchema))
                val memCount = memoryBackend.count(QueryAdmission.Trusted.count(CountQuery(combined), memorySchema))
                mongoCount.assert().isEqualTo(memCount)

                val mongoList = mongoBackend.stream(QueryAdmission.Trusted.list(ListQuery(combined), mongoSchema))
                    .toList()
                val memList = memoryBackend.stream(QueryAdmission.Trusted.list(ListQuery(combined), memorySchema))
                    .toList()
                mongoList.assert().hasSize(memList.size)
            }

            // Excluded row with 1e400 in a filtered computed metric (SUM(amount * 2) FILTER (status = OK)).
            val filtSumQuery = AggregationQuery(
                metrics = listOf(
                    AggregationMetric.Numeric(
                        AggregationFunction.SUM,
                        AggregationExpression.Binary(
                            AggregationExpressionOperator.MULTIPLY,
                            AggregationExpression.Field(QueryField("state.amount")),
                            AggregationExpression.Constant(2.0),
                        ),
                        "s",
                        filter = statusFilter,
                    ),
                ),
            )
            mongoBackend.aggregate(QueryAdmission.Trusted.aggregate(filtSumQuery, mongoSchema))
                .toList().single().path("s").doubleValue().assert().isEqualTo(20.0)

            // Array-field OR beside ExpressionFilter keeps native array-element semantics.
            val arrayDocs = listOf(
                "arr-1" to """{"status":"OK","keywords":["x","y"],"amount":10.5}""",
                "arr-2" to """{"status":"OK","keywords":["z"],"amount":10.5}""",
            )
            val (arrType, arrMongo, arrMongoSchema) = setupMongo("it_mg_arr_or", arrayDocs)
            val (arrMem, arrMemSchema) = setupMemory(arrType, arrayDocs)
            val arrOrExpr = OrFilter(
                listOf(
                    EqualFilter(QueryField("state.keywords"), "x"),
                    ExpressionFilter(
                        AggregationExpression.Binary(
                            AggregationExpressionOperator.MULTIPLY,
                            AggregationExpression.Field(QueryField("state.amount")),
                            AggregationExpression.Constant(2.0),
                        ),
                        ComparisonOperator.GT,
                        1000.0,
                    ),
                ),
            )
            arrMongo.count(QueryAdmission.Trusted.count(CountQuery(arrOrExpr), arrMongoSchema))
                .assert().isEqualTo(1L)
                .isEqualTo(arrMem.count(QueryAdmission.Trusted.count(CountQuery(arrOrExpr), arrMemSchema)))

            // Consistent RANK semantics around 2^53: RANK alone and RANK alongside TOTAL both tie at 1, matching memory.
            val rankDocs = listOf(
                "k1" to """{"status":"A","amount":9007199254740992}""",
                "k2" to """{"status":"B","amount":9007199254740993}""",
            )
            val (rType, rMongo, rMongoSchema) = setupMongo("it_mg_rank_53", rankDocs)
            val (rMem, rMemSchema) = setupMemory(rType, rankDocs)
            val rankOnly = AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(QueryField("state.status"), "status")),
                metrics = listOf(
                    AggregationMetric.Numeric(
                        AggregationFunction.SUM,
                        AggregationExpression.Field(QueryField("state.amount")),
                        "total",
                    ),
                    AggregationMetric.Derived("rank", DerivedExpression.Rank("total", direction = Sort.Direction.DESC)),
                ),
                sort = listOf(Sort(QueryField("status"), Sort.Direction.ASC)),
            )
            val rankWithTotal = rankOnly.copy(
                metrics = rankOnly.metrics + AggregationMetric.Derived("grand", DerivedExpression.Total("total")),
            )
            listOf(rankOnly, rankWithTotal).forEach { q ->
                val mongoRanks = rMongo.aggregate(QueryAdmission.Trusted.aggregate(q, rMongoSchema))
                    .toList().map { it.path("rank").doubleValue() }
                val memRanks = rMem.aggregate(QueryAdmission.Trusted.aggregate(q, rMemSchema))
                    .toList().map { it.path("rank").doubleValue() }
                mongoRanks.assert().isEqualTo(listOf(1.0, 1.0)).isEqualTo(memRanks)
            }
        }
}
