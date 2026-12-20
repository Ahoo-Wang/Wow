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

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.dataset.DatasetQueryGateway
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.schema.NumericFormat
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Reference
import me.ahoo.wow.spi.auth.Authorization
import org.junit.jupiter.api.Test

/** A column the policy denies a caller is named by nothing that caller is told of the dataset. */
class DeniedColumnsTest {
    private val name = AggregateType("sales", "references")

    private val dataset = QueryDataset.of(name) {
        tenant("tenant_id")
        identity("order_id")
        lineage(QueryDatasetLineage.NONE)
        storage(InMemoryDatasetStorage.binding("references"))
        listOf("tenant_id", "currency").forEach { field(it) { types(QueryValueType.STRING) } }
        field("order_id") {
            types(QueryValueType.STRING)
            reference("sales", "order", tenantField = "tenant_id")
        }
        field("amount") {
            types(QueryValueType.DECIMAL)
            moneyByField("currency", scale = 2)
        }
        field("shipment") {
            aliases("parcel")
            listOf("kind", "owner_context", "tenant").forEach { property(it) { types(QueryValueType.STRING) } }
            property("id") {
                types(QueryValueType.STRING)
                semantic(
                    Reference(contextNameField = "owner_context", aggregateNameField = "kind", tenantField = "tenant"),
                )
            }
        }
    }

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

    private fun caller(subject: String) = QueryCaller.of(Caller.of(subject = subject, tenantId = "t1"))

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
    fun `the columns a caller is denied are told by name, alias and below, and to a caller who may describe`(): Unit =
        runTest {
            listOf(dataset, dataset.withUnavailable("needs revision")).forEach { served ->
                val gateway = gateway(served, "parcel", "currency")
                val denied = gateway.deniedColumns(caller("ann"))!!
                listOf("shipment", "parcel", "shipment.id", "parcel.id", "currency").forEach {
                    (it in denied).assert().describedAs(it).isTrue()
                }
                listOf("amount", "tenant_id", "currency_code").forEach {
                    (it in denied).assert().describedAs(it).isFalse()
                }
                listOf("sam", "max").forEach { subject ->
                    gateway.deniedColumns(caller(subject)).assert().describedAs(subject).isNull()
                    gateway.allowsDescribe(caller(subject)).assert().describedAs(subject).isFalse()
                }
                ("currency" in gateway(served).deniedColumns(caller("ann"))!!).assert().isFalse()
            }
        }
}
