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
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessRule
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.DefaultDatasetQueryGateway
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.policy.AccessPolicies
import me.ahoo.wow.query.policy.AccessQueryPolicy
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.SupportMode
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode

/**
 * The in-memory dataset storage reads a governed dataset's sources as PostgreSQL and ClickHouse read their compiled
 * views (#9819): each row carries a source's inlined access columns, a `RESTRICT` source filters the rows, a `LEFT`
 * `MASK_COLUMNS` source empties the columns that depend on it where its record does not admit the caller, before the
 * caller's filter, sort and groups read them, and no inlined access column is answered.
 */
@OptIn(InternalWowApi::class, WowSpi::class)
class InMemoryDatasetSourcesTest {
    private data class OrderState(val id: String)
    private data class CustomerState(val id: String)

    private val orderType = AggregateType("shop", "order")
    private val customerType = AggregateType("crm", "customer")
    private val datasetType = AggregateType("shop", "order_customer")
    private val region: AccessAttribute.Single<OrderState, String> = AccessAttribute.single(
        "region",
        String::class.java
    )

    /** An order is read in the caller's own department. */
    private val orderRule: AccessRule = accessPolicy<OrderState> {
        read(region eq callerClaim("dept"))
        write(denyAll())
    }.readRule!!

    /** A customer is read by its owner. */
    private val customerRule: AccessRule = accessPolicy<CustomerState> {
        read(AccessAttribute.OWNER eq callerSubject())
        write(denyAll())
    }.readRule!!

    private val orders = QueryDatasetAccessSource.of(
        alias = "o",
        aggregate = orderType,
        role = DatasetAccessSourceRole.PRIMARY,
        mode = DatasetJoinAccessMode.RESTRICT,
        accessColumnPrefix = "__access_o_",
        rawAccessColumn = "__access_o__raw",
        dependentColumns = setOf("order_id", "amount"),
        accessRule = orderRule,
        ownership = Ownership.OWNER,
    )

    private fun customers(
        mode: DatasetJoinAccessMode = DatasetJoinAccessMode.MASK_COLUMNS,
        allowUnmatched: Boolean = false,
    ) = QueryDatasetAccessSource.of(
        alias = "c",
        aggregate = customerType,
        role = DatasetAccessSourceRole.LEFT,
        mode = mode,
        allowUnmatched = allowUnmatched,
        accessColumnPrefix = "__access_c_",
        rawAccessColumn = "__access_c__raw",
        dependentColumns = setOf("customer_name"),
        accessRule = customerRule,
        ownership = Ownership.OWNER,
    )

    private fun datasetOf(vararg sources: QueryDatasetAccessSource): QueryDataset = QueryDataset.of(datasetType) {
        tenant("tenant_id")
        owner("owner_id")
        identity("order_id")
        storage(InMemoryDatasetStorage.binding(datasetType.name))
        field("tenant_id") { types(QueryValueType.STRING) }
        field("owner_id") { types(QueryValueType.STRING) }
        field("order_id") { types(QueryValueType.STRING) }
        field("amount") { types(QueryValueType.INTEGER) }
        field("customer_name") {
            types(QueryValueType.STRING)
            nullable(true)
        }
        sources.forEach(::accessSource)
    }

    /**
     * An order of [region] for the customer [customer] owns (none: the order has no customer), with the inlined access
     * columns a compiled view gives it.
     */
    private fun row(id: String, region: String, customer: String?, name: String?): ObjectNode {
        val row = WowJson.mapper.createObjectNode()
            .put("tenant_id", "t-1")
            .put("owner_id", "u-9")
            .put("order_id", id)
            .put("amount", 10)
            .put("customer_name", name)
            .put("__access_o__raw", """{"region":"$region"}""")
            .put("__access_o_region", region)
        if (customer == null) {
            row.putNull("__access_c__raw").putNull("__access_c_owner")
        } else {
            row.put("__access_c__raw", """{"owner":"$customer"}""").put("__access_c_owner", customer)
        }
        return row
    }

    private val rows = listOf(
        // Read, and its customer's name with it.
        row("o1", "east", customer = "u-1", name = "Ann"),
        // Read; its customer is another's, so the name is not.
        row("o2", "east", customer = "u-2", name = "Bob"),
        // Not read: another department's.
        row("o3", "west", customer = "u-1", name = "Cid"),
        // Read; it has no customer.
        row("o4", "east", customer = null, name = null),
    )

    private val caller = QueryCaller.of(
        Caller.of(subject = "u-1", tenantId = "t-1", attributes = mapOf("dept" to listOf("east"))),
        QueryEntry.HTTP,
    )

    private fun gatewayOf(dataset: QueryDataset): DefaultDatasetQueryGateway {
        val storage = InMemoryDatasetStorage()
        storage.put(datasetType.name, rows)
        val datasets = QueryDatasets(listOf(dataset))
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        return DefaultDatasetQueryGateway(
            dataset = dataset,
            backend = checkNotNull(storage.binding(dataset)).backend,
            schemaProvider = catalog.provider(dataset.name, QueryModel.DATASET),
            policies = listOf(AccessQueryPolicy(AccessPolicies.NONE)),
        )
    }

    private suspend fun DefaultDatasetQueryGateway.read(filter: FilterExpression = MatchAllFilter) =
        listResult(ListQuery(filter, limit = 100), caller).list.associateBy { it.get("order_id").stringValue() }

    @Test
    fun `a masking source empties the columns of a record it does not admit, before the caller's filter reads them`() =
        runTest {
            val gateway = gatewayOf(datasetOf(orders, customers()))
            val read = gateway.read()
            read.keys.assert().containsExactlyInAnyOrder("o1", "o2", "o4")
            read.getValue("o1").get("customer_name").stringValue().assert().isEqualTo("Ann")
            read.getValue("o2").get("customer_name").isNull.assert().isTrue()
            read.getValue("o4").get("customer_name").isNull.assert().isTrue()
            // No inlined access column is answered.
            read.values.flatMap { it.propertyNames() }.filter { it.startsWith("__access_") }.assert().isEmpty()
            // A masked value is found by no filter: it is NULL to the caller.
            gateway.read(EqualFilter(QueryField("customer_name"), "Bob")).assert().isEmpty()
            gateway.read(IsNullFilter(QueryField("customer_name"))).keys.assert()
                .containsExactlyInAnyOrder("o2", "o4")
            gateway.count(CountQuery(MatchAllFilter), caller).count.assert().isEqualTo(3L)
            // Nor grouped by: the masked name groups with no name.
            gateway.aggregate(
                AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(QueryField("customer_name"), "name")),
                    metrics = listOf(AggregationMetric.Count("orders")),
                ),
                caller,
            ).toList().associate { it.get("name").takeUnless { name -> name.isNull }?.stringValue() to it.get("orders").asLong() }
                .assert().isEqualTo(mapOf("Ann" to 1L, null to 2L))
        }

    @Test
    fun `a restricting joined source drops the rows it does not admit, and an unmatched one unless it allows them`() =
        runTest {
            gatewayOf(datasetOf(orders, customers(DatasetJoinAccessMode.RESTRICT))).read().keys.assert()
                .containsExactly("o1")
            gatewayOf(datasetOf(orders, customers(DatasetJoinAccessMode.RESTRICT, allowUnmatched = true))).read()
                .keys.assert().containsExactlyInAnyOrder("o1", "o4")
        }

    @Test
    fun `the storage reads governed sources, and a masked column orders no cursor`() = runTest {
        val dataset = datasetOf(orders, customers())
        val storage = InMemoryDatasetStorage()
        val datasets = QueryDatasets(listOf(dataset))
        val schema = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        ).schema(dataset.name, QueryModel.DATASET)
        schema.storage.datasetSources.assert().isEqualTo(SupportMode.NATIVE)
        checkNotNull(schema.field(QueryField("customer_name"))).capabilities.assert()
            .doesNotContain(QueryCapability.CURSOR_SORT).contains(QueryCapability.PRESENCE)
        checkNotNull(schema.field(QueryField("order_id"))).capabilities.assert().contains(QueryCapability.CURSOR_SORT)
    }
}
