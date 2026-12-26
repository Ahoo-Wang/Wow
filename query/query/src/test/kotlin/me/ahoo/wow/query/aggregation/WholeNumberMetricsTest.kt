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

package me.ahoo.wow.query.aggregation

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.query.AggregationElement
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.QueryManifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.BackendPage
import me.ahoo.wow.query.backend.CursorPositionCodec
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorageAdapter
import me.ahoo.wow.query.read.InProcessQueryApi
import me.ahoo.wow.query.read.ReadModels
import me.ahoo.wow.query.schema.BeanQuerySchemaSource
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaRegistration
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.SupportMode
import me.ahoo.wow.query.schema.querySchema
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.exc.InvalidFormatException
import tools.jackson.databind.node.DecimalNode
import tools.jackson.databind.node.DoubleNode
import tools.jackson.databind.node.IntNode
import tools.jackson.databind.node.LongNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.math.BigInteger
import java.util.concurrent.TimeUnit

class WholeNumberMetricsTest {
    private val type = AggregateType("test", "order")
    private val context = QuerySchemaContext(QueryModelRef.Snapshot(type))

    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "test",
                aggregates = listOf(
                    AggregateManifest(
                        "order",
                        state = StateManifest(Manifest.schemaRef("order")),
                        queries = listOf(QueryManifest(QueryRoutes.SNAPSHOT)),
                    ),
                ),
            ),
        ),
        defs = mapOf("order" to mapOf("type" to "object")),
    )

    private val declaration = querySchema {
        field("state.status") { types(QueryValueType.STRING) }
        field("state.quantity") { types(QueryValueType.INTEGER) }
        field("state.amount") { types(QueryValueType.DECIMAL) }
        field("state.mixed") { types(QueryValueType.INTEGER, QueryValueType.DECIMAL) }
        field("state.createdAt") {
            types(QueryValueType.INTEGER)
            temporalEpoch(TimeUnit.MILLISECONDS)
        }
        field("state.counts") {
            values { types(QueryValueType.INTEGER) }
        }
        field("state.lines") {
            items {
                kind(QueryValueKind.OBJECT)
                property("qty") { types(QueryValueType.INTEGER) }
            }
        }
    }

    data class Total(val status: String, val total: Long, val low: Int, val high: Long)

    data class NullableTotal(val total: Long?)

    data class HugeTotal(val total: BigInteger)

    private fun schema(): QueryModelSchema = runBlocking {
        DefaultQueryModelSchemaProvider(
            context,
            listOf(BeanQuerySchemaSource(listOf(QuerySchemaRegistration(context, declaration)))),
            InMemoryQueryStorageAdapter,
        ).schema()
    }

    private fun fakeBackend(rows: List<ObjectNode>): QueryBackend = object : QueryBackend {
        override val ref: QueryModelRef = QueryModelRef.Snapshot(type)
        override val cursorPositions: CursorPositionCodec = CursorPositionCodec.EXACT
        override fun stream(query: AdmittedQuery<ListQuery>) = error("unused")
        override suspend fun page(query: AdmittedQuery<Queryable<*>>, window: PageWindow) =
            BackendPage(emptyList(), null)
        override suspend fun count(query: AdmittedQuery<CountQuery>) = 0L
        override fun aggregate(query: AdmittedQuery<AggregationQuery>, window: GroupWindow): Flow<ObjectNode> =
            flowOf(*rows.map { it.deepCopy() }.toTypedArray())
    }

    private fun metric(function: AggregationFunction, path: String, alias: String) =
        AggregationMetric.Numeric(function, AggregationExpression.Field(QueryField(path)), alias)

    private fun snapshot(id: String, quantity: Int) = SnapshotRecord(
        ref = type.ref("t1", id),
        version = 1,
        schemaFingerprint = "v1",
        state = """{"status":"PAID","quantity":$quantity,"amount":1.5}""",
        scope = Scope("u1"),
        firstEventTime = 10L,
        lastEventTime = 10L,
    )

    private fun apiFor(bindings: QueryBindings<AggregateType>): InProcessQueryApi {
        val source = BeanQuerySchemaSource(listOf(QuerySchemaRegistration(context, declaration)))
        val engine = QueryEngine.Builder(manifest).schemaSources(listOf(source)).snapshots(bindings) { it == type }
            .build()
        return InProcessQueryApi(engine, ReadModels.NONE)
    }

    @Test
    fun `InProcessQueryApi decodes whole-number sum, min and max into Long and Int on memory and double stores (#10814)`(): Unit =
        runBlocking {
            val storage = InMemoryQueryStorage().apply {
                save(snapshot("o1", 1))
                save(snapshot("o2", 2))
            }
            val query = AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(QueryField("state.status"), "status")),
                metrics = listOf(
                    metric(AggregationFunction.SUM, "state.quantity", "total"),
                    metric(AggregationFunction.MIN, "state.quantity", "low"),
                    metric(AggregationFunction.MAX, "state.quantity", "high"),
                ),
            )
            apiFor(storage).trusted().snapshots(type).aggregate(query, Total::class.java).toList()
                .assert().containsExactly(Total("PAID", 3L, 1, 2L))

            val doubleRow = WowJson.mapper.createObjectNode().apply {
                put("status", "PAID")
                set("total", DoubleNode.valueOf(3.0))
                set("low", DoubleNode.valueOf(1.0))
                set("high", DoubleNode.valueOf(2.0))
            }
            val doubleBindings = QueryBindings<AggregateType> { key ->
                if (key == type) {
                    QueryBackendBinding(fakeBackend(listOf(doubleRow)), InMemoryQueryStorageAdapter)
                } else {
                    null
                }
            }
            apiFor(doubleBindings).trusted().snapshots(type).aggregate(query, Total::class.java).toList()
                .assert().containsExactly(Total("PAID", 3L, 1, 2L))
        }

    @Test
    fun `normalization converts integral decimal, double, int, and biginteger nodes to long or biginteger`(): Unit =
        runBlocking {
            val schema = schema()
            val query = AggregationQuery(
                metrics = listOf(
                    metric(AggregationFunction.SUM, "state.quantity", "fromDouble"),
                    metric(AggregationFunction.MIN, "state.quantity", "fromNegZero"),
                    metric(AggregationFunction.MAX, "state.quantity", "fromInt"),
                    metric(AggregationFunction.SUM, "state.quantity", "fromMinLong"),
                    metric(AggregationFunction.SUM, "state.quantity", "fromMaxLong"),
                    metric(AggregationFunction.SUM, "state.quantity", "fromPastMaxLong"),
                    metric(AggregationFunction.SUM, "state.quantity", "fromPastMinLong"),
                    metric(AggregationFunction.SUM, "state.quantity", "fromDoubleTwoPow63"),
                    metric(AggregationFunction.SUM, "state.quantity", "fromExactHuge"),
                    metric(AggregationFunction.SUM, "state.quantity", "fromSmallBigInt"),
                ),
            )
            val row = WowJson.mapper.createObjectNode().apply {
                set("fromDouble", DoubleNode.valueOf(9007199254740992.0))
                set("fromNegZero", DoubleNode.valueOf(-0.0))
                set("fromInt", IntNode.valueOf(4))
                set("fromMinLong", DecimalNode.valueOf(BigDecimal(Long.MIN_VALUE)))
                set("fromMaxLong", DecimalNode.valueOf(BigDecimal(Long.MAX_VALUE)))
                set("fromPastMaxLong", DecimalNode.valueOf(BigDecimal(Long.MAX_VALUE).add(BigDecimal.ONE)))
                set("fromPastMinLong", DecimalNode.valueOf(BigDecimal(Long.MIN_VALUE).subtract(BigDecimal.ONE)))
                set("fromDoubleTwoPow63", DoubleNode.valueOf(9223372036854775808.0))
                set("fromExactHuge", DecimalNode.valueOf(BigDecimal("10000000000000000002")))
                put("fromSmallBigInt", BigInteger.valueOf(42))
            }
            val emitted = fakeBackend(listOf(row))
                .aggregate(QueryAdmission.Trusted.aggregate(query, schema)).toList().single()
            mapOf(
                "fromDouble" to 9007199254740992L,
                "fromNegZero" to 0L,
                "fromInt" to 4L,
                "fromMinLong" to Long.MIN_VALUE,
                "fromMaxLong" to Long.MAX_VALUE,
                "fromSmallBigInt" to 42L,
            ).forEach { (alias, expected) -> emitted.path(alias).assert().isEqualTo(LongNode.valueOf(expected)) }
            mapOf(
                "fromPastMaxLong" to BigInteger("9223372036854775808"),
                "fromPastMinLong" to BigInteger("-9223372036854775809"),
                // Exact binary value of Double 2^63, NOT shortest decimal text 9223372036854776000.
                "fromDoubleTwoPow63" to BigInteger("9223372036854775808"),
                "fromExactHuge" to BigInteger("10000000000000000002"),
            ).forEach { (alias, expected) ->
                emitted.path(alias).isBigInteger.assert().isTrue()
                emitted.path(alias).bigIntegerValue().assert().isEqualTo(expected)
            }
            WowJson.mapper.treeToValue(
                WowJson.mapper.createObjectNode().set("total", emitted.path("fromExactHuge")),
                HugeTotal::class.java,
            ).assert().isEqualTo(HugeTotal(BigInteger("10000000000000000002")))
        }

    @Test
    fun `normalization leaves fractional, null, non-finite, and huge-scale nodes intact`(): Unit = runBlocking {
        val schema = schema()
        val query = AggregationQuery(
            metrics = listOf(
                metric(AggregationFunction.SUM, "state.quantity", "fromFractional"),
                metric(AggregationFunction.SUM, "state.quantity", "fromDoubleFractional"),
                metric(AggregationFunction.SUM, "state.quantity", "fromNull"),
                metric(AggregationFunction.SUM, "state.quantity", "fromMissing"),
                metric(AggregationFunction.SUM, "state.quantity", "fromAlreadyLong"),
                metric(AggregationFunction.SUM, "state.quantity", "fromWideBigInt"),
                metric(AggregationFunction.SUM, "state.quantity", "fromText"),
                metric(AggregationFunction.SUM, "state.quantity", "fromHugeScale"),
            ),
        )
        val wide = BigInteger("9223372036854775808")
        val row = WowJson.mapper.createObjectNode().apply {
            set("fromFractional", DecimalNode.valueOf(BigDecimal("2.5")))
            set("fromDoubleFractional", DoubleNode.valueOf(2.5))
            putNull("fromNull")
            set("fromAlreadyLong", LongNode.valueOf(7L))
            put("fromWideBigInt", wide)
            put("fromText", "not-a-number")
            set("fromHugeScale", DecimalNode.valueOf(BigDecimal.ONE.scaleByPowerOfTen(131_073)))
        }
        val emitted = fakeBackend(listOf(row))
            .aggregate(QueryAdmission.Trusted.aggregate(query, schema)).toList().single()
        emitted.path("fromFractional").isBigDecimal.assert().isTrue()
        assertThrows<InvalidFormatException> {
            WowJson.mapper.treeToValue(emitted.path("fromFractional"), Long::class.java)
        }
        emitted.path("fromDoubleFractional").isDouble.assert().isTrue()
        emitted.path("fromNull").isNull.assert().isTrue()
        emitted.has("fromMissing").assert().isFalse()
        emitted.path("fromAlreadyLong").assert().isEqualTo(LongNode.valueOf(7L))
        emitted.path("fromWideBigInt").bigIntegerValue().assert().isEqualTo(wide)
        emitted.path("fromText").stringValue().assert().isEqualTo("not-a-number")
        emitted.path("fromHugeScale").isBigDecimal.assert().isTrue()
        val nonFinite = WowJson.mapper.createObjectNode().apply {
            set("fromNaN", DoubleNode.valueOf(Double.NaN))
            set("fromInfinity", DoubleNode.valueOf(Double.POSITIVE_INFINITY))
        }.normalizeWholeNumbers(setOf("fromNaN", "fromInfinity"))
        nonFinite.path("fromNaN").doubleValue().isNaN().assert().isTrue()
        nonFinite.path("fromInfinity").doubleValue().isInfinite().assert().isTrue()
        WowJson.mapper.treeToValue(
            WowJson.mapper.createObjectNode().putNull("total"),
            NullableTotal::class.java,
        ).assert().isEqualTo(NullableTotal(null))
    }

    @Test
    fun `only plain-field SUM, MIN and MAX on strictly INTEGER fields normalize`(): Unit = runBlocking {
        val schema = schema()
        val query = AggregationQuery(
            metrics = listOf(
                metric(AggregationFunction.SUM, "state.createdAt", "sumEpoch"),
                metric(AggregationFunction.SUM, "state.counts.a", "sumDynamic"),
                metric(AggregationFunction.AVG, "state.quantity", "avgInt"),
                metric(AggregationFunction.SUM, "state.amount", "sumDecimal"),
                metric(AggregationFunction.SUM, "state.mixed", "sumMixed"),
                AggregationMetric.Numeric(
                    AggregationFunction.SUM,
                    AggregationExpression.Binary(
                        AggregationExpressionOperator.MULTIPLY,
                        AggregationExpression.Field(QueryField("state.quantity")),
                        AggregationExpression.Constant(1.0),
                    ),
                    "sumExpr",
                ),
                AggregationMetric.Derived("derivedSum", DerivedExpression.MetricRef("sumEpoch")),
            ),
        )
        val row = WowJson.mapper.createObjectNode().apply {
            set("sumEpoch", DecimalNode.valueOf(BigDecimal("1000.0")))
            set("sumDynamic", DecimalNode.valueOf(BigDecimal("7.0")))
            set("avgInt", DecimalNode.valueOf(BigDecimal("2.0")))
            set("sumDecimal", DecimalNode.valueOf(BigDecimal("3.00")))
            set("sumMixed", DecimalNode.valueOf(BigDecimal("3.0")))
            set("sumExpr", DoubleNode.valueOf(3.0))
            set("derivedSum", DoubleNode.valueOf(3.0))
        }
        val emitted = fakeBackend(listOf(row))
            .aggregate(QueryAdmission.Trusted.aggregate(query, schema))
            .toList()
            .single()

        emitted.path("sumEpoch").assert().isEqualTo(LongNode.valueOf(1000L))
        emitted.path("sumDynamic").assert().isEqualTo(LongNode.valueOf(7L))
        emitted.path("avgInt").isBigDecimal.assert().isTrue()
        emitted.path("sumDecimal").isBigDecimal.assert().isTrue()
        emitted.path("sumMixed").isBigDecimal.assert().isTrue()
        emitted.path("sumExpr").isDouble.assert().isTrue()
        emitted.path("derivedSum").isDouble.assert().isTrue()
    }

    @Test
    fun `normalization runs after residual HAVING so double HAVING semantics stay intact and covers both topN and take paths`(): Unit =
        runBlocking {
            val residualSchema = schema()
            val row = WowJson.mapper.createObjectNode().apply {
                put("status", "EVEN")
                set("total", DoubleNode.valueOf(9007199254740992.0))
            }
            // In doubles, 9007199254740992.0 == 9007199254740993; normalizing BEFORE residual HAVING would drop this row!
            val havingQuery = AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(QueryField("state.status"), "status")),
                metrics = listOf(metric(AggregationFunction.SUM, "state.quantity", "total")),
                having = HavingExpression.Condition.of("total", ComparisonOperator.EQ, BigDecimal("9007199254740993")),
                sort = listOf(Sort(QueryField("total"), Sort.Direction.DESC)),
                limit = 5,
            )
            val topNRows = fakeBackend(listOf(row))
                .aggregate(QueryAdmission.Trusted.aggregate(havingQuery, residualSchema))
                .toList()
            topNRows.assert().hasSize(1)
            topNRows.single().path("total").assert().isEqualTo(LongNode.valueOf(9007199254740992L))

            // Element scope + plain (non-topN) take path.
            val elementQuery = AggregationQuery(
                elements = listOf(AggregationElement(QueryField("state.lines"), MatchAllFilter)),
                metrics = listOf(metric(AggregationFunction.SUM, "qty", "total")),
            )
            val elementRow = WowJson.mapper.createObjectNode().apply {
                set("total", DoubleNode.valueOf(12.0))
            }
            val takeRows = fakeBackend(listOf(elementRow))
                .aggregate(QueryAdmission.Trusted.aggregate(elementQuery, residualSchema))
                .toList()
            takeRows.single().path("total").assert().isEqualTo(LongNode.valueOf(12L))
            residualSchema.storage.aggregation.having.assert().isEqualTo(SupportMode.RESIDUAL)
            residualSchema.storage.aggregation.topN.assert().isEqualTo(SupportMode.RESIDUAL)
        }
}
