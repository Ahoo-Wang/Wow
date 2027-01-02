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

package me.ahoo.wow.elasticsearch.query

import co.elastic.clients.transport.rest5_client.low_level.Request
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments
import me.ahoo.wow.query.DefaultQueryGateway
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.schema.BeanQuerySchemaSource
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.FixedQueryModelSchemaProvider
import me.ahoo.wow.query.schema.NumericArithmetic
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaDeclaration
import me.ahoo.wow.query.schema.QuerySchemaRegistration
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.querySchema
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import java.io.StringReader

/**
 * Container-backed integration tests proving all Elasticsearch query correctness fixes against live Elasticsearch 9.5.
 */
class ElasticsearchQueryCorrectnessIntegrationTest {
    private val client = ElasticsearchFixture.client

    private suspend fun createSnapshotIndex(indexName: String, statePropertiesJson: String) {
        val body = """
            {
              "settings": { "number_of_shards": 1, "number_of_replicas": 0 },
              "mappings": {
                "_meta": { "wow_index": "snapshot", "wow_format": 1 },
                "dynamic": false,
                "properties": {
                  "aggregate_id": { "type": "keyword" },
                  "tenant_id": { "type": "keyword" },
                  "version": { "type": "integer" },
                  "deleted": { "type": "boolean" },
                  "state": {
                    "type": "object",
                    "properties": $statePropertiesJson
                  }
                }
              }
            }
        """.trimIndent()
        client.indices().create { req -> req.index(indexName).withJson(StringReader(body)) }.await()
    }

    private fun indexRawJson(indexName: String, id: String, body: String) {
        val request = Request("PUT", "/$indexName/_doc/$id?refresh=true")
        request.setJsonEntity(body)
        ElasticsearchFixture.restClient.performRequest(request).entity?.content?.close()
    }

    @Test
    fun `unsigned_long values at or above 2^63 stay positive in expressions, filters, groups, and metrics`(): Unit =
        runBlocking {
            val type = AggregateType(ElasticsearchFixture.newContext(), "unsigned")
            val indexName = ElasticsearchFixture.names.snapshots(type.context, type.name)
            createSnapshotIndex(indexName, """{"big": {"type": "unsigned_long"}}""")
            listOf(
                "d1" to "9223372036854775808",
                "d2" to "18446744073709551615",
                "d3" to "100",
                "d_tie_down" to "9223372036854776832",
                "d_above_half" to "9223372036854776833",
                "d_tie_up" to "9223372036854778880",
            ).forEach { (id, v) ->
                val body = """{"aggregate_id":"$id","tenant_id":"t1","version":1,"deleted":false,"state":{"big":$v}}"""
                indexRawJson(indexName, id, body)
            }
            val declaration = querySchema { field("state.big") { types(QueryValueType.INTEGER) } }
            val (schema, backend) = bindSnapshot(type, declaration)
            val bigField = AggregationExpression.Field(QueryField("state.big"))
            assertUnsignedLongFiltersAndRounding(backend, schema, bigField)
        }

    private suspend fun assertUnsignedLongFiltersAndRounding(
        backend: me.ahoo.wow.query.backend.QueryBackend,
        schema: me.ahoo.wow.query.schema.QueryModelSchema,
        bigField: AggregationExpression.Field,
    ) {
        backend.list(
            QueryAdmission.Trusted.list(ListQuery(ExpressionFilter(bigField, ComparisonOperator.GT, 0.0)), schema),
        ).toList().map { it.path("aggregateId").asString() }.assert()
            .containsExactlyInAnyOrder("d1", "d2", "d3", "d_tie_down", "d_above_half", "d_tie_up")
        // 2^63 + 1025 (9223372036854776833) rounds to 2^63 + 2048 (9223372036854777856.0) without double rounding,
        // while 2^63 + 1024 ties to even (2^63 = 9223372036854775808.0).
        backend.list(
            QueryAdmission.Trusted.list(
                ListQuery(ExpressionFilter(bigField, ComparisonOperator.GT, 9223372036854775808.0)),
                schema,
            ),
        ).toList().map { it.path("aggregateId").asString() }.assert()
            .containsExactlyInAnyOrder("d2", "d_above_half", "d_tie_up")

        val addZero = AggregationExpression.Binary(
            AggregationExpressionOperator.ADD,
            bigField,
            AggregationExpression.Constant(0.0),
        )
        val mulOne = AggregationExpression.Binary(
            AggregationExpressionOperator.MULTIPLY,
            bigField,
            AggregationExpression.Constant(1.0),
        )
        val row = backend.aggregate(
            QueryAdmission.Trusted.aggregate(
                AggregationQuery(
                    filter = EqualFilter(QueryField("aggregateId"), "d_above_half"),
                    metrics = listOf(AggregationMetric.Numeric(AggregationFunction.MAX, addZero, "rounded")),
                ),
                schema,
            ),
        ).toList().single()
        row.path("rounded").asDouble().assert().isEqualTo(9223372036854777856.0)

        val bounds = backend.aggregate(
            QueryAdmission.Trusted.aggregate(
                AggregationQuery(
                    metrics = listOf(
                        AggregationMetric.Numeric(AggregationFunction.MIN, addZero, "minVal"),
                        AggregationMetric.Numeric(AggregationFunction.MAX, mulOne, "maxVal"),
                    ),
                ),
                schema,
            ),
        ).toList().single()
        bounds.path("minVal").asDouble().assert().isEqualTo(100.0)
        bounds.path("maxVal").asDouble().assert().isEqualTo(18446744073709551616.0)
    }

    private suspend fun bindSnapshot(type: AggregateType, declaration: QuerySchemaDeclaration) =
        ElasticsearchSnapshotQueries(client, ElasticsearchFixture.names).let { queries ->
            val context = QuerySchemaContext(QueryModelRef.Snapshot(type))
            val schema = DefaultQueryModelSchemaProvider(
                context,
                listOf(BeanQuerySchemaSource(listOf(QuerySchemaRegistration(context, declaration)))),
                queries.binding(type).storage,
            ).schema()
            schema to queries.binding(type).backend
        }

    @Test
    fun `filtered COUNT and DISTINCT_COUNT aliased _count or _key order native top-N accurately`(): Unit =
        runBlocking {
            val type = AggregateType(ElasticsearchFixture.newContext(), "order")
            val declaration: QuerySchemaDeclaration = querySchema {
                field("state.category") { types(QueryValueType.STRING) }
                field("state.paid") { types(QueryValueType.BOOLEAN) }
                field("state.customer") { types(QueryValueType.STRING) }
            }
            val store = ElasticsearchFixture.snapshots(type)
            val (schema, backend) = bindSnapshot(type, declaration)
            val records = listOf(
                listOf("a1", "a", true, "c1"), listOf("a2", "a", false, "c1"),
                listOf("a3", "a", false, "c1"), listOf("a4", "a", false, "c1"),
                listOf("z1", "z", true, "c1"), listOf("z2", "z", true, "c2"), listOf("z3", "z", true, "c3"),
                listOf("n1", null, true, "c1"), listOf("n2", null, true, "c2"),
            )
            records.forEach { rec ->
                val id = rec[0] as String
                val cat = rec[1] as String?
                val paid = rec[2] as Boolean
                val cust = rec[3] as String
                val catJson = if (cat == null) "null" else "\"$cat\""
                store.save(
                    SnapshotRecord.of(
                        ref = type.ref("t1", id),
                        version = 1,
                        schemaFingerprint = "it",
                        state = """{"category":$catJson,"paid":$paid,"customer":"$cust"}""",
                        scope = Scope("owner"),
                        firstEventTime = 1_000L,
                        lastEventTime = 1_000L,
                        appendId = "a-$id",
                    ),
                )
            }
            listOf("_count", "_key").forEach { alias ->
                assertAliasedTopN(backend, schema, alias)
            }
        }

    private suspend fun assertAliasedTopN(
        backend: me.ahoo.wow.query.backend.QueryBackend,
        schema: me.ahoo.wow.query.schema.QueryModelSchema,
        alias: String,
    ) {
        val catGroup = listOf(AggregationGroup.Terms(QueryField("state.category"), "category"))
        fun catOf(node: ObjectNode): String? =
            if (node.path("category").isNull) null else node.path("category").asString()
        suspend fun top2(metric: AggregationMetric) = backend.aggregate(
            QueryAdmission.Trusted.aggregate(
                AggregationQuery(
                    groupBy = catGroup,
                    metrics = listOf(metric),
                    sort = listOf(Sort(QueryField(alias), Sort.Direction.DESC)),
                    limit = 2,
                ),
                schema,
            ),
            GroupWindow.First(2),
        ).toList().map { catOf(it) to it.path(alias).asLong() }

        top2(AggregationMetric.Count(alias, EqualFilter(QueryField("state.paid"), true)))
            .assert().describedAs("filtered count alias=$alias").containsExactly("z" to 3L, null to 2L)
        top2(AggregationMetric.DistinctCount(AggregationExpression.Field(QueryField("state.customer")), alias))
            .assert().describedAs("distinct count alias=$alias").containsExactly("z" to 3L, null to 2L)

        val derivedRows = backend.aggregate(
            QueryAdmission.Trusted.aggregate(
                AggregationQuery(
                    groupBy = catGroup,
                    metrics = listOf(
                        AggregationMetric.Count(alias, EqualFilter(QueryField("state.paid"), true)),
                        AggregationMetric.Derived(
                            "doubled",
                            DerivedExpression.Binary(
                                AggregationExpressionOperator.MULTIPLY,
                                DerivedExpression.MetricRef(alias),
                                DerivedExpression.Constant(2.0),
                            ),
                        ),
                    ),
                    sort = listOf(Sort(QueryField("category"), Sort.Direction.ASC)),
                ),
                schema,
            ),
            GroupWindow.All,
        ).toList()
        derivedRows.associate { catOf(it) to it.path("doubled").asDouble() }
            .assert().describedAs("derived ref alias=$alias").isEqualTo(mapOf(null to 4.0, "a" to 2.0, "z" to 6.0))
    }

    @Test
    fun `INT32 fields publish SUM and AVG as double in descriptor while keeping MIN and MAX exact`(): Unit =
        runBlocking {
            val type = AggregateType(ElasticsearchFixture.newContext(), "counts")
            val indexName = ElasticsearchFixture.names.snapshots(type.context, type.name)
            createSnapshotIndex(indexName, """{"qty": {"type": "integer"}}""")
            val declaration = querySchema {
                field("state.qty") {
                    types(QueryValueType.INTEGER)
                }
            }
            val queries = ElasticsearchSnapshotQueries(client, ElasticsearchFixture.names)
            val context = QuerySchemaContext(QueryModelRef.Snapshot(type))
            val schema = DefaultQueryModelSchemaProvider(
                context,
                listOf(BeanQuerySchemaSource(listOf(QuerySchemaRegistration(context, declaration)))),
                queries.binding(type).storage,
            ).schema()
            val expected = mapOf(
                AggregationFunction.SUM to NumericArithmetic.DOUBLE,
                AggregationFunction.AVG to NumericArithmetic.DOUBLE,
            )
            schema.field(QueryField("version"))!!.rounding.assert().isEqualTo(expected)
            schema.field(QueryField("state.qty"))!!.rounding.assert().isEqualTo(expected)

            val descriptor = DefaultQueryGateway(
                QueryModelRef.Snapshot(type),
                queries.binding(type).backend,
                FixedQueryModelSchemaProvider(schema),
            ).describe(QueryEntry.IN_PROCESS, QueryCaller.IN_PROCESS)
            val sumAvgFields = descriptor.analysis.rounding.orEmpty()
                .filter { it.arithmetic == "double" && "sum" in it.functions && "avg" in it.functions }
                .flatMap { it.fields }
            val minMaxFields = descriptor.analysis.rounding.orEmpty()
                .filter { it.arithmetic == "double" && ("min" in it.functions || "max" in it.functions) }
                .flatMap { it.fields }
            sumAvgFields.assert().contains("version", "state.qty")
            minMaxFields.assert().doesNotContain("version", "state.qty")
        }

    @Test
    fun `negative zero and positive zero merge into one bucket across Terms, Histogram, DistinctCount, and paging`(): Unit =
        runBlocking {
            val type = AggregateType(ElasticsearchFixture.newContext(), "signed_zero")
            val indexName = ElasticsearchFixture.names.snapshots(type.context, type.name)
            createSnapshotIndex(indexName, """{"rate": {"type": "double"}, "weight": {"type": "double"}}""")
            listOf(
                Triple("d_neg_zero", "-0.0", 10.0),
                Triple("d_pos_zero", "0.0", 20.0),
                Triple("d_neg", "-2.0", 5.0),
                Triple("d_pos", "2.0", 7.0),
                Triple("d_null", "null", 3.0),
            ).forEach { (id, rate, weight) ->
                val body = """{"aggregate_id":"$id","tenant_id":"t1","version":1,"deleted":false,""" +
                    """"state":{"rate":$rate,"weight":$weight}}"""
                indexRawJson(indexName, id, body)
            }
            val declaration = querySchema {
                field("state.rate") { types(QueryValueType.DECIMAL) }
                field("state.weight") { types(QueryValueType.DECIMAL) }
            }
            val (schema, _) = bindSnapshot(type, declaration)
            val pagedBackend = ElasticsearchQueryBackend(
                ref = QueryModelRef.Snapshot(type),
                client = client,
                indexName = indexName,
                documents = object : ElasticsearchQueryDocuments {
                    override val payload: String = ElasticsearchSnapshotDocuments.STATE
                    override fun record(source: ObjectNode): ObjectNode = ElasticsearchSnapshotDocuments.record(source)
                },
                batchSize = 1,
            )

            val termsRows = groupedRateRows(pagedBackend, schema, AggregationGroup.Terms(QueryField("state.rate"), "k"))
            assertMergedSignedZero(termsRows)
            java.lang.Double.doubleToRawLongBits(termsRows[2].path("k").asDouble()).assert().isEqualTo(0L)

            val histRows = groupedRateRows(
                pagedBackend,
                schema,
                AggregationGroup.Histogram(QueryField("state.rate"), "k", 1.0),
            )
            assertMergedSignedZero(histRows)

            val distinct = pagedBackend.aggregate(
                QueryAdmission.Trusted.aggregate(
                    AggregationQuery(
                        filter = MatchAllFilter,
                        metrics = listOf(
                            AggregationMetric.DistinctCount(AggregationExpression.Field(QueryField("state.rate")), "d"),
                        ),
                    ),
                    schema,
                ),
                GroupWindow.All,
            ).toList().single()
            distinct.path("d").asLong().assert().isEqualTo(3L)
        }

    private suspend fun groupedRateRows(
        backend: ElasticsearchQueryBackend,
        schema: me.ahoo.wow.query.schema.QueryModelSchema,
        group: AggregationGroup,
    ): List<ObjectNode> = backend.aggregate(
        QueryAdmission.Trusted.aggregate(
            AggregationQuery(
                groupBy = listOf(group),
                metrics = listOf(
                    AggregationMetric.Count("n"),
                    AggregationMetric.Numeric(
                        AggregationFunction.SUM,
                        AggregationExpression.Field(QueryField("state.weight")),
                        "totalWeight",
                    ),
                ),
                sort = listOf(Sort(QueryField("k"), Sort.Direction.ASC)),
            ),
            schema,
        ),
        GroupWindow.All,
    ).toList()

    private fun assertMergedSignedZero(rows: List<ObjectNode>) {
        rows.map { row ->
            val key = if (row.path("k").isNull) null else row.path("k").asDouble()
            Triple(key, row.path("n").asLong(), row.path("totalWeight").asDouble())
        }.assert().containsExactly(
            Triple(null, 1L, 3.0),
            Triple(-2.0, 1L, 5.0),
            Triple(0.0, 2L, 30.0),
            Triple(2.0, 1L, 7.0),
        )
    }

    @Test
    fun `float arrays with more than 100 distinct values group and count natively without hitting script emit caps`(): Unit =
        runBlocking {
            val type = AggregateType(ElasticsearchFixture.newContext(), "float_array")
            val indexName = ElasticsearchFixture.names.snapshots(type.context, type.name)
            createSnapshotIndex(indexName, """{"scores": {"type": "double"}}""")
            val values = (0..149).map { "$it.0" }
            indexRawJson(
                indexName,
                "a1",
                """{"aggregate_id":"a1","tenant_id":"t1","version":1,"deleted":false,""" +
                    """"state":{"scores":[${values.joinToString(",")}]}}""",
            )
            val declaration = querySchema {
                field("state.scores") {
                    kind(me.ahoo.wow.api.query.QueryValueKind.ARRAY)
                    items { types(QueryValueType.DECIMAL) }
                }
            }
            val (schema, backend) = bindSnapshot(type, declaration)
            val rows = backend.aggregate(
                QueryAdmission.Trusted.aggregate(
                    AggregationQuery(
                        groupBy = listOf(AggregationGroup.Terms(QueryField("state.scores"), "score")),
                        metrics = listOf(AggregationMetric.Count("n")),
                        sort = listOf(Sort(QueryField("score"), Sort.Direction.ASC)),
                        limit = 200,
                    ),
                    schema,
                ),
                GroupWindow.First(200),
            ).toList()
            rows.size.assert().isEqualTo(150)
            rows.first().path("score").asDouble().assert().isEqualTo(0.0)
            rows.last().path("score").asDouble().assert().isEqualTo(149.0)

            val distinct = backend.aggregate(
                QueryAdmission.Trusted.aggregate(
                    AggregationQuery(
                        metrics = listOf(
                            AggregationMetric.DistinctCount(
                                AggregationExpression.Field(QueryField("state.scores")),
                                "d",
                            ),
                        ),
                    ),
                    schema,
                ),
                GroupWindow.All,
            ).toList().single()
            distinct.path("d").asLong().assert().isEqualTo(150L)
        }
}
