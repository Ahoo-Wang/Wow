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
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.IdFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.read.DatasetName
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
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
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
            val name = DatasetName.of("shop", "int_tenant_orders")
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
            val schema = catalog.schema(QueryModelRef.Dataset(dataset.name))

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
            gateway.list(
                ListQuery(MatchAllFilter),
                QueryCaller.of(Caller.of(subject = "u1", tenantId = "42", tenantLevel = true)),
            )
                .toList().map { it.path("id").longValue() }.assert().containsExactly(1L)
            gateway.list(
                ListQuery(MatchAllFilter),
                QueryCaller.of(Caller.of(subject = "u1", tenantId = "042", tenantLevel = true)),
            )
                .toList().assert().isEmpty()
        }

    @Test
    fun `protected integer tenant still refuses explicit tenant filter before integer coercion`() = runTest {
        val storage = InMemoryDatasetStorage()
        val name = DatasetName.of("shop", "protected_int_tenant")
        val binding = storage.put(
            name.name,
            listOf(WowJson.mapper.readTree("""{"id":1,"tenant_id":42}""") as ObjectNode),
        )
        val dataset = QueryDataset.of(name) {
            tenant("tenant_id")
            identity("id")
            storage(binding)
            field("id") { types(QueryValueType.INTEGER) }
            field("tenant_id") { types(QueryValueType.INTEGER) }
            sensitive(
                "tenant_id",
                me.ahoo.wow.api.query.annotation.SensitivityLevel.CONFIDENTIAL,
                me.ahoo.wow.query.schema.QueryMask.REDACT,
            )
        }
        val datasets = QueryDatasets(listOf(dataset))
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val schema = catalog.schema(QueryModelRef.Dataset(dataset.name))
        // Protection check runs before integer coercion, so even non-canonical "042" is refused as protected.
        assertThrows<QuerySchemaValidationException> {
            QueryAdmission.Trusted.list(ListQuery(TenantIdFilter("042")), schema)
        }
    }

    @Test
    fun `SystemOperands coerce handles aggregate id filters, deletion filters, and array scope keys`() = runTest {
        val intSchema = me.ahoo.wow.query.schema.QueryValueSchema(
            kind = me.ahoo.wow.api.query.QueryValueKind.SCALAR,
            valueTypes = setOf(QueryValueType.INTEGER),
        )
        val field = me.ahoo.wow.api.query.QueryField("id")
        val deletion = me.ahoo.wow.api.query.DeletionFilter(me.ahoo.wow.api.query.DeletionState.ACTIVE)
        SystemOperands.coerce(deletion, intSchema, field).assert().isSameAs(deletion)
        SystemOperands.coerce(me.ahoo.wow.api.query.AggregateIdFilter("42"), intSchema, field)
            .assert().isEqualTo(me.ahoo.wow.api.query.AggregateIdFilter("42"))
        SystemOperands.coerce(me.ahoo.wow.api.query.AggregateIdFilter("042"), intSchema, field)
            .assert().isEqualTo(MatchNoneFilter)
        SystemOperands.coerce(me.ahoo.wow.api.query.AggregateIdsFilter(listOf("1", "01")), intSchema, field)
            .assert().isEqualTo(me.ahoo.wow.api.query.AggregateIdsFilter(listOf("1")))
        SystemOperands.coerce(me.ahoo.wow.api.query.AggregateIdsFilter(listOf("01")), intSchema, field)
            .assert().isEqualTo(MatchNoneFilter)
        SystemOperands.coerce(MatchAllFilter, intSchema, field).assert().isSameAs(MatchAllFilter)

        val nullOnly = me.ahoo.wow.query.schema.QueryValueSchema(kind = me.ahoo.wow.api.query.QueryValueKind.NULL)
        SystemOperands.coerce(IdFilter("a"), nullOnly, field).assert().isEqualTo(IdFilter("a"))

        // In-memory DatasetSchemaBinding refuses array scope keys cleanly.
        val storage = InMemoryDatasetStorage()
        val arrayDataset = QueryDataset.of(DatasetName.of("shop", "array_scope")) {
            tenant("tenant_id")
            identity("id")
            storage(storage.put("array_scope", emptyList()))
            field("id") { types(QueryValueType.STRING) }
            field("tenant_id") { items { types(QueryValueType.STRING) } }
        }
        val datasets = QueryDatasets(listOf(arrayDataset))
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        assertThrows<QuerySchemaValidationException> {
            catalog.schema(QueryModelRef.Dataset(arrayDataset.name))
        }
    }
}
