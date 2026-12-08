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
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.query.policy.QueryPolicy
import org.junit.jupiter.api.Test

/**
 * Test-fixture parity (#7862 item 9): [HttpNode] runs `ManifestCheck` at construction, and [QueryNode]'s snapshot
 * gateway and policy gateway wire `QueryOwnership.of(manifest)` into `ScopeQueryPolicy`.
 */
class HttpFixtureParityTest {
    private fun Manifest.asTenantOwned(): Manifest {
        val context = contexts.single()
        return copyWith(
            contexts = listOf(
                context.copyWith(aggregates = context.aggregates.map { it.copyWith(ownership = Ownership.TENANT) }),
            ),
        )
    }

    @Test
    fun `HttpNode refuses a TENANT Manifest over an OWNER cart model`() {
        assertThrownBy<IllegalStateException> {
            HttpNode(manifest = cartManifest().asTenantOwned())
        }.message().contains("TENANT", "OWNER")
    }

    @Test
    fun `QueryNode snapshot gateway and policy gateway enforce the Manifest's TENANT ownership`() {
        val manifest = queryManifest(ownership = Ownership.TENANT)
        val queried = QueryNode(manifest = manifest, ownership = Ownership.TENANT)
        queried.save("c-1", owner = "alice", items = 2)
        val rows = queried.query("""{"kind":"list","filter":{"op":"match-all"}}""", user = "bob")
        rows.status.assert().isEqualTo(200)
        rows.body!!["list"].size().assert().isEqualTo(1)
        rows.body["list"][0]["aggregateId"].asString().assert().isEqualTo("c-1")

        val policyOnly = QueryNode(
            manifest = manifest,
            ownership = Ownership.TENANT,
            snapshots = { null },
            policies = listOf(QueryPolicy { _, _ -> MatchAllFilter }),
        )
        policyOnly.http.post("/shop/cart/c-1/add-item", """{"sku":"apple"}""", user = "alice")
            .status.assert().isEqualTo(200)
        policyOnly.http.get("/shop/cart/c-1/state?version=1", user = "bob").status.assert().isEqualTo(200)
    }
}
