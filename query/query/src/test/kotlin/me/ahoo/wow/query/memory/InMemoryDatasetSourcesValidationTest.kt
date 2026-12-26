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

package me.ahoo.wow.query.memory

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.IsEmptyFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.DatasetAccess
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.DefaultDatasetQueryGateway
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.policy.QueryPolicy
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchemaProvider
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal

/**
 * Verifies [InMemoryDatasetSources] hidden access column and operand validation, aligned with
 * `DatasetAccessSourcesSpec` and ClickHouse `AccessPredicates`:
 * - cross-type comparisons within the valid access-type universe (`String`, integral numbers, `Boolean`, and
 *   homogeneous arrays thereof) evaluate to `false`;
 * - operands outside that universe (`Double`, `BigDecimal`, `null`, etc.) are refused across all list elements,
 *   reporting only the type name;
 * - invalid stored hidden-column shapes (mixed arrays, objects, decimals, non-string raw records) are refused
 *   before predicate evaluation regardless of `OR` short-circuit or `NOR`.
 */
@OptIn(InternalWowApi::class)
class InMemoryDatasetSourcesValidationTest {
    private val orderType = AggregateType("shop", "order")
    private val datasetType = DatasetName.of("shop", "order_validation")
    private val orders = QueryDatasetAccessSource.of(
        alias = "o",
        aggregate = orderType,
        role = DatasetAccessSourceRole.PRIMARY,
        mode = DatasetJoinAccessMode.RESTRICT,
        allowUnmatched = false,
        accessColumnPrefix = "__access_o_",
        rawAccessColumn = "__access_o__raw",
    )

    private val dataset: QueryDataset = QueryDataset.of(datasetType) {
        tenant("tenant_id")
        identity("order_id")
        storage(InMemoryDatasetStorage.binding(datasetType.name))
        accessSource(orders)
        field("tenant_id") { types(QueryValueType.STRING) }
        field("order_id") { types(QueryValueType.STRING) }
    }

    private suspend fun runWith(rawJson: String, predicate: FilterExpression): List<ObjectNode> {
        val storage = InMemoryDatasetStorage()
        storage.put(datasetType.name, listOf(WowJson.mapper.readTree(rawJson) as ObjectNode))
        val datasets = QueryDatasets(listOf(dataset))
        val schema = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        ).schema(QueryModelRef.Dataset(dataset.name))
        val gateway = DefaultDatasetQueryGateway(
            dataset = dataset,
            backend = checkNotNull(storage.binding(dataset)).backend,
            schemaProvider = object : QueryModelSchemaProvider {
                override suspend fun schema() = schema
            },
            policies = listOf(QueryPolicy { _, _ -> DatasetAccess.sourceRestriction("o", predicate) }),
        )
        return gateway.list(ListQuery(MatchAllFilter), QueryCaller.of(Caller.of(subject = "u-1", tenantId = "t1")))
            .toList()
    }

    @Test
    fun `cross-type comparisons within valid access types evaluate to false while matching valid typed attributes`() =
        runTest {
            val row = """{"tenant_id":"t1","order_id":"o-1","__access_o__raw":"{}",""" +
                """"__access_o_level":2,"__access_o_groups":["g1","g2"],"__access_o_flag":true,""" +
                """"__access_o_region":"east","__access_o_empty":[]}"""
            // Matches DatasetAccessSourcesSpec and ClickHouse AccessPredicates.
            runWith(row, EqualFilter(QueryField("level"), "not-a-number")).assert().isEmpty()
            runWith(row, EqualFilter(QueryField("level"), true)).assert().isEmpty()
            runWith(row, ContainsAllFilter(QueryField("groups"), listOf(1L))).assert().isEmpty()
            runWith(row, StartsWithFilter(QueryField("level"), "2")).assert().isEmpty()
            runWith(row, IsEmptyFilter(QueryField("region"))).assert().isEmpty()
            runWith(row, InFilter(QueryField("level"), listOf("bad", true))).assert().isEmpty()

            // Valid boolean, integer, string-array, empty-array IS_EMPTY, and NOR match.
            runWith(
                row,
                AndFilter(
                    listOf(
                        EqualFilter(QueryField("level"), 2L),
                        EqualFilter(QueryField("flag"), true),
                        ContainsAllFilter(QueryField("groups"), listOf("g1", "g2")),
                        IsEmptyFilter(QueryField("empty")),
                        NorFilter(listOf(EqualFilter(QueryField("level"), 99L))),
                    ),
                ),
            ).assert().hasSize(1)
        }

    @Test
    fun `operands outside the access-type universe are refused across all list elements with type name only`() {
        val sources = checkNotNull(InMemoryDatasetSources.of(dataset, datasetType.name))
        // Valid operands across the entire access-type universe pass.
        sources.validateOperands(EqualFilter(QueryField("v"), "ok"))
        sources.validateOperands(EqualFilter(QueryField("v"), 1.toByte()))
        sources.validateOperands(EqualFilter(QueryField("v"), 2.toShort()))
        sources.validateOperands(EqualFilter(QueryField("v"), 3))
        sources.validateOperands(EqualFilter(QueryField("v"), 4L))
        sources.validateOperands(EqualFilter(QueryField("v"), true))
        sources.validateOperands(InFilter(QueryField("v"), listOf("a", 1L, false)))
        sources.validateOperands(ContainsAllFilter(QueryField("v"), listOf("a", "b")))
        sources.validateOperands(IsNullFilter(QueryField("v")))

        // Out-of-universe operands (including non-first elements in IN / CONTAINS_ALL) fail with type name only.
        assertThrows<QuerySchemaValidationException> {
            sources.validateOperands(EqualFilter(QueryField("v"), 3.14159))
        }.message.assert().contains("Double").doesNotContain("3.14159")
        assertThrows<QuerySchemaValidationException> {
            sources.validateOperands(EqualFilter(QueryField("v"), null))
        }.message.assert().contains("[null]")
        assertThrows<QuerySchemaValidationException> {
            sources.validateOperands(InFilter(QueryField("v"), listOf("a", BigDecimal("9.99"))))
        }.message.assert().contains("BigDecimal").doesNotContain("9.99")
        assertThrows<QuerySchemaValidationException> {
            sources.validateOperands(ContainsAllFilter(QueryField("v"), listOf("g1", 2.718)))
        }.message.assert().contains("Double").doesNotContain("2.718")
    }

    @Test
    fun `invalid stored hidden column shapes and non-string raw records are refused even under OR short-circuit`() =
        runTest {
            val badShapes = listOf(
                """{"tenant_id":"t1","order_id":"o-1","__access_o__raw":"{}","__access_o_region":"east","__access_o_owner":["a",1]}""" to
                    OrFilter(listOf(EqualFilter(QueryField("region"), "east"), EqualFilter(QueryField("owner"), "a"))),
                """{"tenant_id":"t1","order_id":"o-1","__access_o__raw":"{}","__access_o_owner":[null]}""" to
                    EqualFilter(QueryField("owner"), "a"),
                """{"tenant_id":"t1","order_id":"o-1","__access_o__raw":"{}","__access_o_owner":[1.5]}""" to
                    EqualFilter(QueryField("owner"), "a"),
                """{"tenant_id":"t1","order_id":"o-1","__access_o__raw":"{}","__access_o_owner":[[]]}""" to
                    EqualFilter(QueryField("owner"), "a"),
                """{"tenant_id":"t1","order_id":"o-1","__access_o__raw":"{}","__access_o_owner":{"k":"v"}}""" to
                    ExistsFilter(QueryField("owner")),
                """{"tenant_id":"t1","order_id":"o-1","__access_o__raw":"{}","__access_o_owner":1.5}""" to
                    IsNullFilter(QueryField("owner")),
                """{"tenant_id":"t1","order_id":"o-1","__access_o__raw":"{}","__access_o_owner":1.5}""" to
                    NorFilter(listOf(EqualFilter(QueryField("owner"), "u-1"))),
                """{"tenant_id":"t1","order_id":"o-1","__access_o__raw":123,"__access_o_owner":"u-1"}""" to
                    EqualFilter(QueryField("owner"), "u-1"),
            )
            badShapes.forEach { (row, predicate) ->
                assertThrows<QuerySchemaValidationException> { runWith(row, predicate) }
            }
            assertThrows<QuerySchemaValidationException> {
                runWith(
                    """{"tenant_id":"t1","order_id":"o-1","__access_o__raw":"{}","__access_o_owner":1.5}""",
                    IsNullFilter(QueryField("owner")),
                )
            }.message.assert().contains("__access_o_owner").doesNotContain("1.5")
            assertThrows<QuerySchemaValidationException> {
                runWith(
                    """{"tenant_id":"t1","order_id":"o-1","__access_o__raw":123,"__access_o_owner":"u-1"}""",
                    EqualFilter(QueryField("owner"), "u-1"),
                )
            }.message.assert().contains("__access_o__raw").doesNotContain("123")
        }
}
