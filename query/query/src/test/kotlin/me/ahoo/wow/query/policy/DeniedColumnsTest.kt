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

package me.ahoo.wow.query.policy

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.dataset.DatasetQueryGateway
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.descriptor.SemanticMetricDescriptor
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.schema.NumericFormat
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Reference
import me.ahoo.wow.spi.auth.Authorization
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** A column the policy denies a caller is named by nothing that caller is told of the dataset. */
class DeniedColumnsTest {
    private val name = AggregateType("sales", "references")

    private val dataset = QueryDataset.of(name) {
        tenant("tenant_id")
        identity("order_id")
        lineage(QueryDatasetLineage.NONE)
        storage(InMemoryDatasetStorage.binding("references"))
        listOf("tenant_id", "currency", "tenant").forEach { field(it) { types(QueryValueType.STRING) } }
        field("order_id") {
            types(QueryValueType.STRING)
            reference("sales", "order", tenantField = "tenant_id")
        }
        field("amount") {
            types(QueryValueType.DECIMAL)
            moneyByField("currency", scale = 2)
        }
        metric(SemanticMetricDescriptor.of("turnover", sum("amount"), semantic = money))
        // Declared before the one it is computed from.
        metric(SemanticMetricDescriptor.of("quadrupled", derived("quadrupled", "doubled")))
        metric(SemanticMetricDescriptor.of("doubled", derived("doubled", "turnover"), semantic = money))
        metric(SemanticMetricDescriptor.of("orders", AggregationMetric.Count("orders")))
        metric(
            SemanticMetricDescriptor.of(
                "running",
                AggregationMetric.Derived(
                    "running",
                    DerivedExpression.Running("orders", Sort(QueryField("turnover"), Sort.Direction.DESC)),
                ),
            ),
        )
        // The shipment's own currency is not the amount's.
        metric(
            SemanticMetricDescriptor.of(
                "boxed",
                sum("amount", "boxed", EqualFilter(QueryField("shipment.kind"), "box")),
                semantic = money,
            ),
        )
        field("rates") {
            property("currency") { types(QueryValueType.STRING) }
            values {
                types(QueryValueType.DECIMAL)
                moneyByField("currency", scale = 2)
            }
        }
        field("shipment") {
            aliases("parcel")
            listOf(
                "kind",
                "owner_context",
                "tenant",
                "currency"
            ).forEach { property(it) { types(QueryValueType.STRING) } }
            property("id") {
                types(QueryValueType.STRING)
                semantic(
                    Reference(contextNameField = "owner_context", aggregateNameField = "kind", tenantField = "tenant"),
                )
            }
        }
    }

    private val money get() = NumericFormat.Money.of(currencyField = "currency", scale = 2)

    private fun sum(field: String, alias: String = "turnover", filter: FilterExpression = MatchAllFilter) =
        AggregationMetric.Numeric(
            AggregationFunction.SUM,
            AggregationExpression.Field(QueryField(field)),
            alias,
            filter,
        )

    private fun derived(alias: String, metric: String) = AggregationMetric.Derived(
        alias,
        DerivedExpression.Binary(
            AggregationExpressionOperator.ADD,
            DerivedExpression.MetricRef(metric),
            DerivedExpression.MetricRef(metric),
        ),
    )

    private fun gateway(dataset: QueryDataset, vararg denied: String): DatasetQueryGateway =
        QueryEngine.Builder(Manifest())
            .datasets(
                QueryDatasets(listOf(dataset)),
                InMemoryDatasetStorage().apply { put("references", emptyList()) },
            )
            .readAuthorizers(
                listOf(
                    ReadAuthorizer { caller, _ ->
                        if (caller.subject == "sam") Authorization.Denied.of("Not a reader.") else Authorization.Allowed
                    },
                ),
            )
            .datasetPolicyResolvers(
                listOf(
                    DatasetPolicyResolver { caller, _, _ ->
                        if (caller.subject == "max") {
                            DatasetPolicyDecision.deny()
                        } else {
                            DatasetPolicyDecision.of(columnActions = denied.associateWith { ColumnAction.DENY })
                        }
                    },
                ),
            )
            .build().datasets[name]!!

    private fun caller(subject: String) =
        QueryCaller.of(Caller.of(subject = subject, tenantId = "t1", tenantLevel = true))

    private suspend fun semantics(vararg denied: String) =
        gateway(dataset, *denied).describe(QueryEntry.HTTP, caller("ann")).fields.associate { it.path to it.semantic }

    @Test
    fun `what a column means names no column the caller is denied`(): Unit = runTest {
        val whole = semantics()
        whole["amount"].assert().isEqualTo(NumericFormat.Money.of(currencyField = "currency", scale = 2))
        (whole["order_id"] as Reference).tenantField.assert().isEqualTo("tenant_id")

        semantics("currency")["amount"].assert().isEqualTo(NumericFormat.Decimal(2))
        semantics("tenant_id")["order_id"].assert()
            .isEqualTo(Reference(contextName = "sales", aggregateName = "order"))
        // A sibling is named relative to the object both are in, and denied by its alias too.
        semantics("parcel.tenant")["shipment.id"].assert()
            .isEqualTo(Reference(contextNameField = "owner_context", aggregateNameField = "kind"))
        listOf("shipment.kind", "shipment.owner_context").forEach { denied ->
            semantics(denied)["shipment.id"].assert().describedAs(denied).isNull()
        }
        semantics("amount", "tenant")["shipment.id"].assert().isEqualTo(whole["shipment.id"])
    }

    @Test
    fun `what a metric or a map's values mean names no column the caller is denied`(): Unit = runTest {
        val whole = gateway(dataset).describe(QueryEntry.HTTP, caller("ann"))
        whole.metrics!!.first().semantic.assert().isEqualTo(money)
        whole.dynamic.single { it.pattern.startsWith("rates") }.semantic.assert().isEqualTo(money)

        val described = gateway(dataset, "currency", "rates.currency").describe(QueryEntry.HTTP, caller("ann"))
        val decimal = NumericFormat.Decimal(2)
        described.metrics!!.filter { it.semantic != null }.associate { it.name to it.semantic }.assert()
            .isEqualTo(mapOf("turnover" to decimal, "doubled" to decimal, "boxed" to decimal))
        // Beside what the metric filters by, not beside what it sums.
        gateway(dataset, "shipment.currency").describe(QueryEntry.HTTP, caller("ann")).metrics.assert()
            .isEqualTo(whole.metrics)
        described.dynamic.single {
            it.pattern.startsWith(
                "rates"
            )
        }.semantic.assert().isEqualTo(NumericFormat.Decimal(2))
        // A metric computed from one that reads a denied column, or run along it, reads it too.
        gateway(dataset, "amount").describe(QueryEntry.HTTP, caller("ann")).metrics!!.map { it.name }.assert()
            .containsExactly("orders")
    }

    /** The caller may not know the name: its query wrote an alias, an object above it, or a system field. */
    @Test
    fun `a refusal names a column as the query wrote it`(): Unit = runTest {
        val gateway = gateway(dataset, "shipment.kind", "tenant_id")
        suspend fun refused(filter: FilterExpression) =
            assertThrows<ReadDeniedException> { gateway.count(CountQuery(filter), caller("ann")) }.message
        refused(EqualFilter(QueryField("parcel.kind"), "box")).assert().contains("[parcel.kind]")
        refused(
            TenantIdFilter("t1")
        ).assert().contains("The column the tenant filter reads").doesNotContain("tenant_id")
        val any = AggregationQuery(metrics = listOf(AggregationMetric.Any(QueryField("parcel"), "any")))
        assertThrows<ReadDeniedException> { gateway.aggregate(any, caller("ann")).toList() }.message.assert()
            .contains("A column within [parcel]").doesNotContain("kind").doesNotContain("shipment")
        assertThrows<ReadDeniedException> {
            gateway.single(
                SingleQuery(MatchAllFilter, Projection(include = listOf(QueryField("parcel.kind")))),
                caller("ann"),
            )
        }.message.assert().contains("[parcel.kind]")
    }

    @Test
    fun `the columns a caller is denied are told by name, alias and below, and to a caller who may describe`(): Unit =
        runTest {
            listOf(dataset, dataset.withUnavailable("needs revision")).forEach { served ->
                val gateway = gateway(served, "parcel", "currency")
                val denied = gateway.effectiveDataset(caller("ann"))!!.denied
                listOf("shipment", "parcel", "shipment.id", "parcel.id", "currency").forEach {
                    (it in denied).assert().describedAs(it).isTrue()
                }
                listOf("amount", "tenant_id", "currency_code").forEach {
                    (it in denied).assert().describedAs(it).isFalse()
                }
                listOf("sam", "max").forEach { subject ->
                    gateway.effectiveDataset(caller(subject)).assert().describedAs(subject).isNull()
                    gateway.allowsDescribe(caller(subject)).assert().describedAs(subject).isFalse()
                }
                ("currency" in gateway(served).effectiveDataset(caller("ann"))!!.denied).assert().isFalse()
            }
        }
}
