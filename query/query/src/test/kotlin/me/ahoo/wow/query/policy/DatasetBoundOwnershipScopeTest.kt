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
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.admission.QueryTargetException
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.filter.QueryContext
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.tenant.TenantPolicy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Regression tests for bound datasets without an [me.ahoo.wow.api.access.AccessPolicy]:
 * [ScopeQueryPolicy] and [AccessPolicies.ownerRestrictions] must look up [Ownership] on the bound aggregate, not the
 * dataset name, so a `TENANT`-owned aggregate's dataset neither silently degrades to `OWNER` nor opens to another
 * tenant's reserved target.
 */
class DatasetBoundOwnershipScopeTest {
    private val catalogProduct = AggregateType("shop", "product")
    private val personalOrder = AggregateType("shop", "order")
    private val productRows = DatasetName.of("shop", "product_rows")
    private val orderRows = DatasetName.of("shop", "order_rows")
    private val unboundSales = DatasetName.of("shop", "sales_summary")

    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = "shop",
                aggregates = listOf(
                    AggregateManifest(
                        name = "product",
                        state = StateManifest(Manifest.schemaRef("Product")),
                        ownership = Ownership.TENANT,
                    ),
                    AggregateManifest(
                        name = "order",
                        state = StateManifest(Manifest.schemaRef("Order")),
                        ownership = Ownership.OWNER,
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "Product" to mapOf("type" to "object", "properties" to mapOf("sku" to mapOf("type" to "string"))),
            "Order" to mapOf("type" to "object", "properties" to mapOf("sku" to mapOf("type" to "string"))),
        ),
    )

    private fun boundDataset(
        name: DatasetName,
        bound: AggregateType,
        withOwner: Boolean = false,
        withSpace: Boolean = false,
    ): QueryDataset = QueryDataset.of(name) {
        tenant("tenant_id")
        if (withOwner) owner("owner_id")
        if (withSpace) space("space_id")
        identity("row_id")
        access(bound.toString(), "agg_id")
        storage(InMemoryDatasetStorage.binding(name.name))
        listOfNotNull(
            "row_id",
            "tenant_id",
            "agg_id",
            "owner_id".takeIf { withOwner },
            "space_id".takeIf { withSpace },
        ).forEach { field(it) { types(QueryValueType.STRING) } }
    }

    private fun unboundDataset(
        name: DatasetName,
        withOwner: Boolean = false,
        withSpace: Boolean = false,
    ): QueryDataset = QueryDataset.of(name) {
        tenant("tenant_id")
        if (withOwner) owner("owner_id")
        if (withSpace) space("space_id")
        identity("row_id")
        storage(InMemoryDatasetStorage.binding(name.name))
        listOfNotNull(
            "row_id",
            "tenant_id",
            "owner_id".takeIf { withOwner },
            "space_id".takeIf { withSpace },
        ).forEach { field(it) { types(QueryValueType.STRING) } }
    }

    @Test
    fun `ScopeQueryPolicy resolves ownership from the bound aggregate for ungoverned datasets`() = runTest {
        val tenantBound = boundDataset(productRows, catalogProduct, withOwner = true, withSpace = true)
        val ownerBound = boundDataset(orderRows, personalOrder, withOwner = true, withSpace = true)
        val storage = InMemoryDatasetStorage()
        val datasets = QueryDatasets(listOf(tenantBound, ownerBound))
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val policy = ScopeQueryPolicy(
            ownerships = QueryOwnership.of(manifest),
            restrictions = OwnerRestrictions.BY_OWNERSHIP,
            access = AccessPolicies.NONE,
        )
        val caller = QueryCaller(Caller.of("acme", Scope("alice", "sp-1")), QueryEntry.HTTP)

        val tenantRestriction = policy.evaluate(
            caller,
            QueryContext(
                ListQuery(MatchAllFilter),
                QueryModelRef.Dataset(productRows),
                catalog.schema(QueryModelRef.Dataset(productRows)),
                QueryType.LIST,
                QueryEntry.HTTP,
            ),
        )
        // TENANT-owned bound aggregate: restricts by tenant and space, NOT by owner.
        tenantRestriction.assert().isEqualTo(AndFilter(listOf(TenantIdFilter("acme"), SpaceIdFilter("sp-1"))))

        val ownerRestriction = policy.evaluate(
            caller,
            QueryContext(
                ListQuery(MatchAllFilter),
                QueryModelRef.Dataset(orderRows),
                catalog.schema(QueryModelRef.Dataset(orderRows)),
                QueryType.LIST,
                QueryEntry.HTTP,
            ),
        )
        // OWNER-owned bound aggregate: restricts by tenant, owner, and space.
        ownerRestriction.assert().isEqualTo(
            AndFilter(listOf(TenantIdFilter("acme"), OwnerIdFilter("alice"), SpaceIdFilter("sp-1"))),
        )

        // The bound aggregate decides too for a caller with no owner, which reaches the rows that record none.
        suspend fun restriction(caller: Caller, rows: DatasetName) = policy.evaluate(
            QueryCaller(caller, QueryEntry.HTTP),
            QueryContext(
                ListQuery(MatchAllFilter),
                QueryModelRef.Dataset(rows),
                catalog.schema(QueryModelRef.Dataset(rows)),
                QueryType.LIST,
                QueryEntry.HTTP,
            ),
        )
        val guest = Caller.of("acme", subject = "guest")
        val clerk = Caller.of("acme", subject = "clerk", tenantLevel = true)
        val owner = QueryField("owner_id")
        restriction(guest, productRows).assert().isEqualTo(TenantIdFilter("acme"))
        restriction(guest, orderRows).assert().isEqualTo(
            AndFilter(listOf(TenantIdFilter("acme"), OrFilter(listOf(IsNullFilter(owner), EqualFilter(owner, ""))))),
        )
        restriction(clerk, orderRows).assert().isEqualTo(TenantIdFilter("acme"))
    }

    @Test
    fun `engine queries an ungoverned TENANT-bound dataset without an owner column and refuses cross-tenant reserved target`() =
        runTest {
            val storage = InMemoryDatasetStorage()
            storage.put(
                "product_rows",
                listOf(
                    WowJson.mapper.createObjectNode()
                        .put("row_id", "r-1")
                        .put("tenant_id", "acme")
                        .put("agg_id", "p-1"),
                    WowJson.mapper.createObjectNode()
                        .put("row_id", "r-2")
                        .put("tenant_id", "acme")
                        .put("agg_id", "p-2"),
                ),
            )
            val dataset = boundDataset(productRows, catalogProduct, withOwner = false, withSpace = false)
            val team = TargetScope.of("acme", Scope("(team)"))
            val engine = QueryEngine.Builder(manifest)
                .tenants(TenantPolicy.CALLERS.withReserved(listOf(team)))
                .datasets(QueryDatasets(listOf(dataset)), storage)
                .build()

            // Owner-scoped caller in the same tenant reads all tenant rows without failing UNKNOWN_FIELD(ownerId).
            val productRef = QueryModelRef.Dataset(productRows)
            val alice = Caller.of("acme", Scope(ownerId = "alice"), "alice")
            val aliceCaller = engine.targets.of(productRef, alice)
            engine.datasets[productRows]!!
                .list(ListQuery(MatchAllFilter, limit = 10), aliceCaller)
                .toList()
                .map { it["row_id"].asString() }
                .assert()
                .containsExactlyInAnyOrder("r-1", "r-2")
            // So does a caller with no owner, which needs no tenant level for rows of the tenant's.
            engine.datasets[productRows]!!
                .count(CountQuery(MatchAllFilter), engine.targets.of(productRef, Caller.of("acme", subject = "guest")))
                .count.assert().isEqualTo(2)

            // A reserved target of another tenant must NOT open a TENANT-owned bound dataset to another tenant's caller.
            val gina = Caller.of("globex", Scope(ownerId = "gina"), "gina")
            assertThrows<QueryTargetException> { engine.targets.of(productRef, gina, team) }
                .errorCode.assert().isEqualTo(QueryErrors.FORBIDDEN)

            // Trusted in-process code with no caller is allowed to describe even when a ReadAuthorizer denies callers.
            val denyAll = ReadAuthorizer { _, _ -> me.ahoo.wow.spi.auth.Authorization.Denied.of("denied") }
            val guardedEngine = QueryEngine.Builder(manifest)
                .datasets(QueryDatasets(listOf(dataset)), storage)
                .readAuthorizers(listOf(denyAll))
                .build()
            guardedEngine.datasets[productRows]!!.allowsDescribe(QueryCaller.IN_PROCESS).assert().isTrue()
            guardedEngine.datasets[productRows]!!.allowsDescribe(aliceCaller).assert().isFalse()
        }

    @Test
    fun `unbound dataset defaults to OWNER ownership across ScopeQueryPolicy and reserved targets`() = runTest {
        val dataset = unboundDataset(unboundSales, withOwner = true, withSpace = true)
        val storage = InMemoryDatasetStorage()
        fun row(id: String, owner: String?) = WowJson.mapper.createObjectNode()
            .put("row_id", id).put("tenant_id", "acme").put("space_id", "sp-1")
            .apply { if (owner == null) putNull("owner_id") else put("owner_id", owner) }
        storage.put("sales_summary", listOf(row("s-1", "alice"), row("s-2", "bob"), row("s-3", null)))
        val datasets = QueryDatasets(listOf(dataset))
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val policy = ScopeQueryPolicy(
            ownerships = QueryOwnership.of(manifest),
            restrictions = OwnerRestrictions.BY_OWNERSHIP,
            access = AccessPolicies.NONE,
        )
        val ref = QueryModelRef.Dataset(unboundSales)
        val alice = Caller.of("acme", Scope("alice", "sp-1"), "alice")
        val guest = Caller.of("acme", subject = "guest")
        val clerk = Caller.of("acme", subject = "clerk", tenantLevel = true)

        suspend fun evaluate(caller: Caller) = policy.evaluate(
            QueryCaller(caller, QueryEntry.HTTP),
            QueryContext(ListQuery(MatchAllFilter), ref, catalog.schema(ref), QueryType.LIST, QueryEntry.HTTP),
        )

        // Unbound dataset applies default OWNER rule: owner + space for owner-scoped, unowned-only for guest, tenant-wide for clerk.
        evaluate(alice).assert()
            .isEqualTo(AndFilter(listOf(TenantIdFilter("acme"), OwnerIdFilter("alice"), SpaceIdFilter("sp-1"))))
        val ownerField = QueryField("owner_id")
        evaluate(guest).assert().isEqualTo(
            AndFilter(
                listOf(TenantIdFilter("acme"), OrFilter(listOf(IsNullFilter(ownerField), EqualFilter(ownerField, ""))))
            ),
        )
        evaluate(clerk).assert().isEqualTo(TenantIdFilter("acme"))

        // End-to-end through QueryEngine: owner-scoped caller reads only own row; cross-tenant reserved target opens owner-scoped unbound dataset.
        val team = TargetScope.of("acme", Scope("(team)"))
        val engine = QueryEngine.Builder(manifest)
            .tenants(TenantPolicy.CALLERS.withReserved(listOf(team)))
            .datasets(datasets, storage)
            .build()
        engine.datasets[unboundSales]!!
            .list(ListQuery(MatchAllFilter, limit = 10), engine.targets.of(ref, alice))
            .toList()
            .map { it["row_id"].asString() }
            .assert()
            .containsExactly("s-1")
        val gina = Caller.of("globex", Scope(ownerId = "gina"), "gina")
        engine.targets.of(ref, gina, team).tenantId.assert().isEqualTo("acme")
    }
}
