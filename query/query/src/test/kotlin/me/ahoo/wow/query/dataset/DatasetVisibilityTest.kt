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

package me.ahoo.wow.query.dataset

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.CrossTenant
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.schema.QueryValueType
import org.junit.jupiter.api.Test

/**
 * Table-driven tests for [DatasetVisibility.DEFAULT]: access-governed datasets (`scope.access`) do not require
 * literal `owner` or `space` columns to be visible to owner- or space-scoped callers, while tenant rules still hold.
 */
class DatasetVisibilityTest {
    private val accessGoverned = QueryDataset.of(AggregateType("docs", "document_rows")) {
        tenant("tenant_id")
        identity("row_id")
        access("docs.document", "document_id")
        listOf("row_id", "tenant_id", "document_id").forEach { field(it) { types(QueryValueType.STRING) } }
    }

    private val tenantlessAccessGoverned = QueryDataset.of(AggregateType("docs", "public_docs")) {
        tenantless()
        identity("row_id")
        access("docs.document", "document_id")
        listOf("row_id", "document_id").forEach { field(it) { types(QueryValueType.STRING) } }
    }

    private val tenantOnly = QueryDataset.of(AggregateType("shop", "sales_summary")) {
        tenant("tenant_id")
        identity("id")
        listOf("id", "tenant_id").forEach { field(it) { types(QueryValueType.STRING) } }
    }

    private val ownerOnly = QueryDataset.of(AggregateType("shop", "owner_sales")) {
        tenant("tenant_id")
        owner("owner_id")
        identity("id")
        listOf("id", "tenant_id", "owner_id").forEach { field(it) { types(QueryValueType.STRING) } }
    }

    private data class VisibilityCase(
        val label: String,
        val dataset: QueryDataset,
        val caller: QueryCaller,
        val expected: Boolean,
    )

    private val tenantLevel = QueryCaller(Caller.of("acme"), QueryEntry.HTTP)
    private val ownerScoped = QueryCaller(Caller.of("acme", Scope(ownerId = "alice")), QueryEntry.HTTP)
    private val spaceScoped = QueryCaller(Caller.of("acme", Scope(spaceId = "sp-1")), QueryEntry.HTTP)
    private val ownerAndSpace = QueryCaller(Caller.of("acme", Scope("alice", "sp-1")), QueryEntry.HTTP)

    @Test
    fun `DEFAULT visibility allows access-governed datasets without owner or space columns while enforcing tenant`() {
        val defaultTenantOwnerAndSpace = QueryCaller(
            Caller.of(Caller.DEFAULT_TENANT, Scope("alice", "sp-1")),
            QueryEntry.HTTP,
        )
        val crossTenantAllOwner = QueryCaller(
            Caller(tenantId = "acme", scope = Scope("alice", "sp-1"), crossScope = true),
            QueryEntry.HTTP,
            crossTenant = CrossTenant.ALL,
        )
        val crossTenantOtherOnly = QueryCaller(
            Caller(tenantId = "acme", scope = Scope("alice", "sp-1"), crossScope = true),
            QueryEntry.HTTP,
            crossTenant = CrossTenant(setOf("acme")),
        )

        val cases = listOf(
            VisibilityCase("access-governed + owner caller", accessGoverned, ownerScoped, true),
            VisibilityCase("access-governed + space caller", accessGoverned, spaceScoped, true),
            VisibilityCase("access-governed + owner+space caller", accessGoverned, ownerAndSpace, true),
            VisibilityCase(
                "tenantless access-governed + default tenant owner+space",
                tenantlessAccessGoverned,
                defaultTenantOwnerAndSpace,
                true,
            ),
            VisibilityCase(
                "tenantless access-governed + other tenant owner+space",
                tenantlessAccessGoverned,
                ownerAndSpace,
                false,
            ),
            VisibilityCase(
                "tenantless access-governed + cross-tenant ALL",
                tenantlessAccessGoverned,
                crossTenantAllOwner,
                true,
            ),
            VisibilityCase(
                "tenantless access-governed + cross-tenant excluding default",
                tenantlessAccessGoverned,
                crossTenantOtherOnly,
                false,
            ),
        )

        assertCases(cases)
    }

    @Test
    fun `DEFAULT visibility keeps owner and space column requirements for unbound datasets`() {
        val cases = listOf(
            VisibilityCase("unbound tenant-only + tenant-level caller is visible", tenantOnly, tenantLevel, true),
            VisibilityCase("unbound tenant-only + owner caller stays hidden", tenantOnly, ownerScoped, false),
            VisibilityCase("unbound tenant-only + space caller stays hidden", tenantOnly, spaceScoped, false),
            VisibilityCase("unbound owner-only + owner caller stays visible", ownerOnly, ownerScoped, true),
            VisibilityCase("unbound owner-only + owner+space caller stays hidden", ownerOnly, ownerAndSpace, false),
        )

        assertCases(cases)
    }

    private fun assertCases(cases: List<VisibilityCase>) {
        cases.forEach { case ->
            DatasetVisibility.DEFAULT.visible(case.dataset, case.caller)
                .assert()
                .describedAs(case.label)
                .isEqualTo(case.expected)
        }
    }
}
