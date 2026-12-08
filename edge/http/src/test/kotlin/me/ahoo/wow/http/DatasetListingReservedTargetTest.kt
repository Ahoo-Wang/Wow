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

package me.ahoo.wow.http

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessPolicy
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.matrix.MatrixCallers
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.policy.AccessPolicies
import me.ahoo.wow.query.policy.OwnerRestrictions
import me.ahoo.wow.query.policy.QueryOwnership
import me.ahoo.wow.query.policy.ScopeQueryPolicy
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.tenant.TenantPolicy
import org.junit.jupiter.api.Test

/**
 * The dataset listing under a reserved target of another tenant than the caller's (#8499): it lists the datasets the
 * target opens and leaves out one whose rows are a governed aggregate's whose policy does not hold the caller to the
 * target's owner, as a query of that dataset is refused, instead of refusing the whole listing.
 */
class DatasetListingReservedTargetTest {
    private val sales = AggregateType(CONTEXT, "sales")
    private val carts = AggregateType(CONTEXT, "cart_rows")
    private val team = TargetScope.of(TENANT, Scope("(team)"))

    /** A policy of the cart on claims alone: the owner the target names restricts none of its rows. */
    private val claimsOnly: AccessPolicy<Cart> = accessPolicy { readWrite { allowAll() } }

    private fun dataset(name: AggregateType, bound: Boolean) = QueryDataset.of(name) {
        tenant("tenant_id")
        owner("owner_id")
        identity("id")
        if (bound) {
            access(cartType.toString(), "id")
        }
        storage(InMemoryDatasetStorage.binding(name.name))
        listOf("id", "tenant_id", "owner_id").forEach { field(it) { types(QueryValueType.STRING) } }
    }

    private val node: HttpNode = run {
        val storage = InMemoryDatasetStorage()
        val datasets = QueryDatasets(listOf(dataset(sales, bound = false), dataset(carts, bound = true)))
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val gateways = DatasetQueryGateways.of(
            datasets,
            catalog,
            storage,
            policies = listOf(
                ScopeQueryPolicy(ownerships = QueryOwnership.OWNERS, restrictions = OwnerRestrictions.BY_OWNERSHIP),
            ),
        )
        val access = AccessPolicies.of(
            queryManifest(),
            setOf(CONTEXT),
            listOf(claimsOnly),
            { state -> if (state == Cart::class.java) listOf(cartType) else emptyList() },
        )
        HttpNode(
            manifest = queryManifest(),
            callers = MatrixCallers.resolver,
            tenants = TenantPolicy.CALLERS.withReserved(listOf(team)),
        ) { HttpQueries(datasets = gateways, access = access, displayShared = true) }
    }

    private fun listed(caller: String) = node.get(
        "/wow/dataset",
        null,
        mapOf(MatrixCallers.HEADER to caller, WowHeaders.SCOPE to """tenant="$TENANT", owner="(team)""""),
    )

    @Test
    fun `a caller of another tenant lists only the datasets the reserved target opens`() {
        val answer = listed("gina")
        answer.status.assert().describedAs("${answer.body}").isEqualTo(200)
        answer.body!!["datasets"].values().map { it["name"].asString() }.assert().containsExactly(sales.toString())
    }

    @Test
    fun `a caller of the target's own tenant lists every dataset`() {
        val answer = listed("alice")
        answer.status.assert().describedAs("${answer.body}").isEqualTo(200)
        answer.body!!["datasets"].values().map { it["name"].asString() }.assert()
            .containsExactly(carts.toString(), sales.toString())
    }

    @Test
    fun `a caller of another tenant naming a target the service does not reserve is still refused`() {
        val answer = node.get(
            "/wow/dataset",
            null,
            mapOf(MatrixCallers.HEADER to "gina", WowHeaders.SCOPE to """tenant="$TENANT", owner="bob""""),
        )
        answer.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
    }
}
