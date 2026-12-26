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

package me.ahoo.wow.query.resolve

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.IdFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.policy.OwnerRestrictions
import me.ahoo.wow.query.policy.QueryOwnership
import me.ahoo.wow.query.policy.ScopeQueryPolicy
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode

@OptIn(InternalWowApi::class)
class SystemOperandsTest {
    @Test
    fun `isCanonicalInteger accepts ASCII canonical integers including values past Long and rejects aliases`() {
        listOf("0", "1", "-1", "42", "-9223372036854775808", "18446744073709551615").forEach {
            SystemOperands.isCanonicalInteger(it).assert().describedAs(it).isTrue()
        }
        listOf("", "-", " ", "00", "01", "-0", "-01", "+1", " 1", "1 ", "1.0", "1e2", "abc", "\u0661").forEach {
            SystemOperands.isCanonicalInteger(it).assert().describedAs(it).isFalse()
        }
    }

    @Test
    fun `canonical integer tenant preserves pinnedTenant while non-canonical tenant fails closed through gateway`() =
        runTest {
            val storage = InMemoryDatasetStorage()
            val name = AggregateType("shop", "int_tenant_orders")
            val binding = storage.put(
                name.name,
                listOf(
                    WowJson.mapper.readTree("""{"id":1,"tenant_id":42}""") as ObjectNode,
                    WowJson.mapper.readTree("""{"id":2,"tenant_id":99}""") as ObjectNode,
                ),
            )
            val dataset = QueryDataset.of(name) {
                tenant("tenant_id")
                identity("id")
                storage(binding)
                field("id") { types(QueryValueType.INTEGER) }
                field("tenant_id") { types(QueryValueType.INTEGER) }
            }
            val datasets = QueryDatasets(listOf(dataset))
            val catalog = QuerySchemaCatalog(
                storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
                compiler = QueryModelCompiler.of(datasets = datasets),
                datasets = datasets,
            )
            val schema = catalog.schema(dataset.name, QueryModel.DATASET)

            val canonical = QueryAdmission.Trusted.list(ListQuery(TenantIdFilter("42")), schema)
            canonical.pinnedTenant.assert().isEqualTo("42")
            val nonCanonical = QueryAdmission.Trusted.list(ListQuery(TenantIdFilter("042")), schema)
            nonCanonical.query.filter.assert().isEqualTo(MatchNoneFilter)

            // Unpaired surrogate refusal runs before integer coercion.
            assertThrows<QuerySchemaValidationException> {
                QueryAdmission.Trusted.list(ListQuery(IdFilter("\uD800")), schema)
            }

            // Through the gateway, caller tenant "042" cannot read tenant 42's rows.
            val gateways = DatasetQueryGateways.of(
                datasets,
                catalog,
                storage,
                policies = listOf(
                    ScopeQueryPolicy(ownerships = QueryOwnership.OWNERS, restrictions = OwnerRestrictions.BY_OWNERSHIP),
                ),
            )
            val gateway = checkNotNull(gateways[dataset.name])
            gateway.list(ListQuery(MatchAllFilter), QueryCaller.of(Caller.of(subject = "u1", tenantId = "42")))
                .toList().map { it.path("id").longValue() }.assert().containsExactly(1L)
            gateway.list(ListQuery(MatchAllFilter), QueryCaller.of(Caller.of(subject = "u1", tenantId = "042")))
                .toList().assert().isEmpty()
        }
}
