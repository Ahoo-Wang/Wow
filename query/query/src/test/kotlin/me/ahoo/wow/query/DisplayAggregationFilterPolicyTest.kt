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

package me.ahoo.wow.query

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.query.AggregationElement
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.SearchFilter
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasetScope
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.error.QueryError
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.schema.DeclarationValue
import me.ahoo.wow.query.schema.FixedQueryModelSchemaProvider
import me.ahoo.wow.query.schema.ManifestFixtures
import me.ahoo.wow.query.schema.MaskRule
import me.ahoo.wow.query.schema.QueryFieldDeclaration
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaDeclaration
import me.ahoo.wow.query.schema.QuerySensitivityPolicy
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test

/**
 * Regression tests for `QuerySensitivityPolicy.displayAggregationFilterable` (default `false`):
 * blocks `DISPLAY`-sensitivity fields inside aggregation root/element/metric filters (including `Count(filter)`)
 * while preserving 9.x `displayComparable = true` behaviour on `LIST` and `PAGED` queries.
 */
class DisplayAggregationFilterPolicyTest {
    private suspend fun gateway(sensitivity: QuerySensitivityPolicy): QueryGateway {
        val storage = InMemoryQueryStorage()
        storage.save(order("o1", "13812345678"))
        storage.save(order("o2", "13900000000"))
        val schema = ManifestFixtures.orderSchema(sensitivity)
        val binding = storage.binding(ManifestFixtures.ORDER)
        return DefaultQueryGateway(
            QueryModelRef.Snapshot(ManifestFixtures.ORDER),
            binding.backend,
            FixedQueryModelSchemaProvider(schema),
        )
    }

    @Test
    fun `DISPLAY fields are blocked in aggregation filters and Count(filter) by default even when displayComparable is true`() =
        runTest {
            val gw = gateway(QuerySensitivityPolicy(displayComparable = true))
            val described = gw.describe(QueryEntry.HTTP, QueryCaller.IN_PROCESS, 20)
            described.fields.single { it.path == PHONE.path }.sensitivity!!.run {
                comparable.assert().isTrue()
                aggregationFilterable.assert().isFalse()
            }

            // Normal LIST, PAGED, and COUNT queries still work under 9.x displayComparable = true.
            gw.list(ListQuery(EqualFilter(PHONE, "13812345678"), limit = 10), QueryCaller.IN_PROCESS)
                .toList().map { it.path("aggregateId").stringValue() }.assert().containsExactly("o1")
            gw.paged(PagedQuery(GreaterThanFilter(PHONE, "13850000000")), QueryCaller.IN_PROCESS)
                .list.map { it.path("aggregateId").stringValue() }.assert().containsExactly("o2")
            gw.count(CountQuery(EqualFilter(PHONE, "13812345678")), QueryCaller.IN_PROCESS)
                .count.assert().isEqualTo(1L)

            // Aggregation Count(filter) on DISPLAY field is blocked by default.
            rejected(QueryErrorCodes.PROTECTED_COMPARISON) {
                gw.aggregate(
                    AggregationQuery(
                        metrics = listOf(AggregationMetric.Count("hits", EqualFilter(PHONE, "13812345678"))),
                    ),
                    QueryCaller.IN_PROCESS,
                ).toList()
            }

            // Aggregation Numeric metric filter on DISPLAY field is blocked by default.
            rejected(QueryErrorCodes.PROTECTED_COMPARISON) {
                gw.aggregate(
                    AggregationQuery(
                        metrics = listOf(
                            AggregationMetric.Numeric(
                                AggregationFunction.SUM,
                                AggregationExpression.Field(TOTAL),
                                "sum",
                                filter = GreaterThanFilter(PHONE, "13850000000"),
                            ),
                        ),
                    ),
                    QueryCaller.IN_PROCESS,
                ).toList()
            }

            // Aggregation root filter on DISPLAY field is blocked by default.
            rejected(QueryErrorCodes.PROTECTED_COMPARISON) {
                gw.aggregate(
                    AggregationQuery(
                        filter = GreaterThanFilter(PHONE, "13850000000"),
                        metrics = listOf(AggregationMetric.Count("hits")),
                    ),
                    QueryCaller.IN_PROCESS,
                ).toList()
            }
        }

    private fun accountsGateway(sensitivity: QuerySensitivityPolicy): QueryGateway {
        val stringField = QueryFieldDeclaration(
            kind = DeclarationValue.Set(QueryValueKind.SCALAR),
            valueTypes = DeclarationValue.Set(setOf(QueryValueType.STRING)),
            nullable = DeclarationValue.Set(false),
        )
        val contactDataset = QueryDataset(
            name = DatasetName.of("crm", "accounts"),
            scope = QueryDatasetScope(tenant = QueryField("tenant_id")),
            identity = QueryField("id"),
            storage = WowJson.mapper.createObjectNode().put("table", "accounts"),
            lineage = QueryDatasetLineage.NONE,
            declaration = QuerySchemaDeclaration(
                mapOf(
                    QueryField("id") to stringField,
                    QueryField("tenant_id") to stringField,
                    QueryField("contacts") to QueryFieldDeclaration(
                        kind = DeclarationValue.Set(QueryValueKind.ARRAY),
                        items = DeclarationValue.Set(
                            QueryFieldDeclaration(
                                kind = DeclarationValue.Set(QueryValueKind.OBJECT),
                                properties = DeclarationValue.Set(
                                    mapOf(
                                        "label" to stringField,
                                        "phone" to stringField.copy(
                                            maskRule = DeclarationValue.Set(MaskRule(SensitivityLevel.DISPLAY)),
                                        ),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val storage = InMemoryDatasetStorage()
        storage.put(
            "accounts",
            listOf(
                WowJson.mapper.createObjectNode().apply {
                    put("id", "a1")
                    put("tenant_id", "acme")
                    putArray("contacts").addObject().put("phone", "13812345678")
                },
            ),
        )
        val engine = QueryEngine.Builder(Manifest())
            .sensitivity(sensitivity)
            .datasets(QueryDatasets(listOf(contactDataset)), storage)
            .build()
        return engine.datasets[DatasetName.of("crm", "accounts")]!!
    }

    @Test
    fun `model-wide SearchFilter, ElementMatchFilter, and AggregationElement filter honor displayAggregationFilterable`() =
        runTest {
            val gw = gateway(QuerySensitivityPolicy(displayComparable = true))
            rejected(QueryErrorCodes.MODEL_SEARCH_UNSUPPORTED) {
                gw.aggregate(
                    AggregationQuery(
                        filter = SearchFilter("13812345678"),
                        metrics = listOf(AggregationMetric.Count("hits")),
                    ),
                    QueryCaller.IN_PROCESS,
                ).toList()
            }

            val accounts = accountsGateway(QuerySensitivityPolicy(displayComparable = true))
            accounts.list(
                ListQuery(ElementMatchFilter(QueryField("contacts"), EqualFilter(QueryField("phone"), "13812345678"))),
                QueryCaller.IN_PROCESS,
            ).toList().size.assert().isEqualTo(1)

            rejected(QueryErrorCodes.PROTECTED_COMPARISON) {
                accounts.aggregate(
                    AggregationQuery(
                        filter = ElementMatchFilter(
                            QueryField("contacts"),
                            EqualFilter(QueryField("phone"), "13812345678"),
                        ),
                        metrics = listOf(AggregationMetric.Count("hits")),
                    ),
                    QueryCaller.IN_PROCESS,
                ).toList()
            }

            rejected(QueryErrorCodes.PROTECTED_COMPARISON) {
                accounts.aggregate(
                    AggregationQuery(
                        elements = listOf(
                            AggregationElement(
                                QueryField("contacts"),
                                EqualFilter(QueryField("phone"), "13812345678"),
                            ),
                        ),
                        metrics = listOf(AggregationMetric.Count("hits")),
                    ),
                    QueryCaller.IN_PROCESS,
                ).toList()
            }
        }

    @Test
    fun `enabling displayAggregationFilterable alongside displayComparable permits DISPLAY filters in aggregations while keeping CONFIDENTIAL and grouping blocked`() =
        runTest {
            val gw = gateway(QuerySensitivityPolicy.of(displayComparable = true, displayAggregationFilterable = true))
            val described = gw.describe(QueryEntry.HTTP, QueryCaller.IN_PROCESS, 20)
            described.fields.single { it.path == PHONE.path }.sensitivity!!.run {
                comparable.assert().isTrue()
                aggregationFilterable.assert().isTrue()
            }
            described.fields.single { it.path == PASSWORD.path }.sensitivity!!.run {
                comparable.assert().isFalse()
                aggregationFilterable.assert().isFalse()
            }

            val counted = gw.aggregate(
                AggregationQuery(
                    metrics = listOf(
                        AggregationMetric.Count("hits", EqualFilter(PHONE, "13812345678")),
                        AggregationMetric.Numeric(
                            AggregationFunction.SUM,
                            AggregationExpression.Field(TOTAL),
                            "sum",
                            filter = GreaterThanFilter(PHONE, "13850000000"),
                        ),
                    ),
                ),
                QueryCaller.IN_PROCESS,
            ).toList().single()
            counted["hits"].longValue().assert().isEqualTo(1L)
            counted["sum"].doubleValue().assert().isEqualTo(10.0)

            val rootFiltered = gw.aggregate(
                AggregationQuery(
                    filter = GreaterThanFilter(PHONE, "13850000000"),
                    metrics = listOf(AggregationMetric.Count("hits")),
                ),
                QueryCaller.IN_PROCESS,
            ).toList().single()
            rootFiltered["hits"].longValue().assert().isEqualTo(1L)

            // CONFIDENTIAL remains blocked in aggregation filters even when displayAggregationFilterable is true.
            rejected(QueryErrorCodes.PROTECTED_COMPARISON) {
                gw.aggregate(
                    AggregationQuery(
                        filter = EqualFilter(PASSWORD, "secret"),
                        metrics = listOf(AggregationMetric.Count("hits")),
                    ),
                    QueryCaller.IN_PROCESS,
                ).toList()
            }

            // Direct grouping on DISPLAY remains blocked by PROTECTED_AGGREGATION.
            rejected(QueryErrorCodes.PROTECTED_AGGREGATION) {
                gw.aggregate(
                    AggregationQuery(
                        groupBy = listOf(AggregationGroup.Terms(PHONE, "phone")),
                        metrics = listOf(AggregationMetric.Count("hits")),
                    ),
                    QueryCaller.IN_PROCESS,
                ).toList()
            }
        }

    @Test
    fun `displayAggregationFilterable alone fails closed when displayComparable is false`() = runTest {
        val policy = QuerySensitivityPolicy.of(displayComparable = false, displayAggregationFilterable = true)
        policy.comparable(SensitivityLevel.DISPLAY).assert().isFalse()
        policy.aggregationFilterable(SensitivityLevel.DISPLAY).assert().isFalse()
        policy.aggregationFilterable(SensitivityLevel.CONFIDENTIAL).assert().isFalse()
        policy.aggregationFilterable(null).assert().isTrue()

        val gw = gateway(policy)
        rejected(QueryErrorCodes.PROTECTED_COMPARISON) {
            gw.list(ListQuery(EqualFilter(PHONE, "13812345678"), limit = 10), QueryCaller.IN_PROCESS).toList()
        }
        rejected(QueryErrorCodes.PROTECTED_COMPARISON) {
            gw.aggregate(
                AggregationQuery(
                    filter = EqualFilter(PHONE, "13812345678"),
                    metrics = listOf(AggregationMetric.Count("hits")),
                ),
                QueryCaller.IN_PROCESS,
            ).toList()
        }
    }

    @Test
    fun `QuerySensitivityPolicy value semantics distinguish displayAggregationFilterable`() {
        val off = QuerySensitivityPolicy.of(displayComparable = true)
        val on = QuerySensitivityPolicy.of(displayComparable = true, displayAggregationFilterable = true)
        off.assert().isEqualTo(off)
        off.assert().isNotEqualTo(on)
        off.assert().isNotEqualTo(null)
        off.assert().isNotEqualTo("other")
        off.hashCode().assert().isNotEqualTo(on.hashCode())
        off.toString().assert().contains("displayAggregationFilterable=false")
        on.toString().assert().contains("displayAggregationFilterable=true")
        QuerySensitivityPolicy.of(true, false).assert().isEqualTo(off)
    }

    private suspend fun rejected(code: String, block: suspend () -> Unit) {
        val error = runCatching { block() }.exceptionOrNull()
        (error as QueryError).violations.first().code.assert().isEqualTo(code)
    }

    private companion object {
        val PHONE = QueryField("state.phone")
        val PASSWORD = QueryField("state.password")
        val TOTAL = QueryField("state.total")

        fun order(id: String, phone: String) = SnapshotRecord(
            ref = ManifestFixtures.ORDER.ref("tenant", id),
            version = 1,
            schemaFingerprint = "test",
            state = """
                {"address":{"city":"Shanghai","street":"Nanjing Rd"},"backupPhone":"12345","buyer":"Alice",
                 "buyerId":"m1","createdAt":1,"currency":"CNY","lines":[{"quantity":1.5,"sku":"A"}],"note":"n",
                 "paid":1.25,"password":"secret","phone":"$phone","placedAt":"2026-01-01T00:00:00Z",
                 "productIds":["p1"],"rate":0.1,"timeout":30,"tip":1,"token":"abc","total":10,
                 "email":"a@b.c","shipping":null}
            """.trimIndent(),
            scope = Scope("owner"),
            firstEventTime = 1,
            lastEventTime = 1,
        )
    }
}
