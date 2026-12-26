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
import me.ahoo.wow.api.access.AccessPolicy
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.CrossTenant
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.policy.AccessPolicies
import me.ahoo.wow.query.policy.QueryOwnership
import me.ahoo.wow.query.schema.QueryValueType
import org.junit.jupiter.api.Test

/**
 * Table-driven tests for [DatasetVisibility.DEFAULT] and [DatasetVisibility.of]: a dataset whose queries fail closed
 * (`UNKNOWN_FIELD`) for an owner- or space-scoped caller is not listed, while datasets governed by an access policy,
 * owned by their tenant, or governed by a matching primary source remain visible (with tenant rules enforced).
 */
class DatasetVisibilityTest {
    private data class DocumentState(val id: String)

    private val documentType = AggregateType("docs", "document")
    private val notesType = AggregateType("docs", "notes")
    private val customerType = AggregateType("crm", "customer")

    private val accessGoverned = QueryDataset.of(DatasetName.of("docs", "document_rows")) {
        tenant("tenant_id")
        identity("row_id")
        access("docs.document", "document_id")
        listOf("row_id", "tenant_id", "document_id").forEach { field(it) { types(QueryValueType.STRING) } }
    }

    private val boundWithOwnerOnly = QueryDataset.of(DatasetName.of("docs", "document_owner_rows")) {
        tenant("tenant_id")
        owner("owner_id")
        identity("row_id")
        access("docs.document", "document_id")
        listOf("row_id", "tenant_id", "owner_id", "document_id").forEach {
            field(it) { types(QueryValueType.STRING) }
        }
    }

    private val tenantlessAccessGoverned = QueryDataset.of(DatasetName.of("docs", "public_docs")) {
        tenantless()
        identity("row_id")
        access("docs.document", "document_id")
        listOf("row_id", "document_id").forEach { field(it) { types(QueryValueType.STRING) } }
    }

    private val tenantOwnedBound = QueryDataset.of(DatasetName.of("docs", "catalog_rows")) {
        tenant("tenant_id")
        identity("row_id")
        access("docs.catalog", "catalog_id")
        listOf("row_id", "tenant_id", "catalog_id").forEach { field(it) { types(QueryValueType.STRING) } }
    }

    private val tenantOnly = QueryDataset.of(DatasetName.of("shop", "sales_summary")) {
        tenant("tenant_id")
        identity("id")
        listOf("id", "tenant_id").forEach { field(it) { types(QueryValueType.STRING) } }
    }

    private val ownerOnly = QueryDataset.of(DatasetName.of("shop", "owner_sales")) {
        tenant("tenant_id")
        owner("owner_id")
        identity("id")
        listOf("id", "tenant_id", "owner_id").forEach { field(it) { types(QueryValueType.STRING) } }
    }

    private fun primarySource(aggregate: AggregateType) = QueryDatasetAccessSource.of(
        alias = "p",
        aggregate = aggregate,
        role = DatasetAccessSourceRole.PRIMARY,
        mode = DatasetJoinAccessMode.RESTRICT,
        accessColumnPrefix = "__access_p_",
        rawAccessColumn = "__access_p__raw",
    )

    private val boundWithOtherPrimary = QueryDataset.of(DatasetName.of("docs", "bound_other_primary")) {
        tenant("tenant_id")
        identity("row_id")
        access("docs.document", "document_id")
        accessSource(primarySource(customerType))
        listOf("row_id", "tenant_id", "document_id").forEach { field(it) { types(QueryValueType.STRING) } }
    }

    private val unboundPrimary = QueryDataset.of(DatasetName.of("crm", "customer_wide")) {
        tenant("tenant_id")
        identity("row_id")
        accessSource(primarySource(customerType))
        listOf("row_id", "tenant_id").forEach { field(it) { types(QueryValueType.STRING) } }
    }

    private val unboundLeftOnly = QueryDataset.of(DatasetName.of("crm", "left_only")) {
        tenant("tenant_id")
        identity("row_id")
        accessSource(
            QueryDatasetAccessSource.of(
                alias = "c",
                aggregate = customerType,
                role = DatasetAccessSourceRole.LEFT,
                mode = DatasetJoinAccessMode.MASK_COLUMNS,
                accessColumnPrefix = "__access_c_",
                rawAccessColumn = "__access_c__raw",
            ),
        )
        listOf("row_id", "tenant_id").forEach { field(it) { types(QueryValueType.STRING) } }
    }

    private val hostedUngovernedSamePrimary = QueryDataset.of(DatasetName.of("docs", "notes_wide")) {
        tenant("tenant_id")
        identity("row_id")
        access("docs.notes", "note_id")
        accessSource(primarySource(notesType))
        listOf("row_id", "tenant_id", "note_id").forEach { field(it) { types(QueryValueType.STRING) } }
    }

    private val remoteSamePrimary = QueryDataset.of(DatasetName.of("crm", "remote_customer")) {
        tenant("tenant_id")
        identity("row_id")
        access("crm.customer", "customer_id")
        accessSource(primarySource(customerType))
        listOf("row_id", "tenant_id", "customer_id").forEach { field(it) { types(QueryValueType.STRING) } }
    }

    private data class VisibilityCase(
        val label: String,
        val dataset: QueryDataset,
        val caller: QueryCaller,
        val expected: Boolean,
    )

    private val tenantLevel = QueryCaller(Caller.of("acme", tenantLevel = true), QueryEntry.HTTP)
    private val guest = QueryCaller(Caller.of("acme", subject = "guest"), QueryEntry.HTTP)
    private val ownerScoped = QueryCaller(Caller.of("acme", Scope(ownerId = "alice")), QueryEntry.HTTP)
    private val spaceScoped = QueryCaller(Caller.of("acme", Scope(spaceId = "sp-1")), QueryEntry.HTTP)
    private val ownerAndSpace = QueryCaller(Caller.of("acme", Scope("alice", "sp-1")), QueryEntry.HTTP)

    private fun policyAwareVisibility(): DatasetVisibility {
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "docs",
                    aggregates = listOf(
                        AggregateManifest(
                            name = "document",
                            state = StateManifest(Manifest.schemaRef("Document")),
                            ownership = Ownership.OWNER,
                        ),
                        AggregateManifest(
                            name = "catalog",
                            state = StateManifest(Manifest.schemaRef("Catalog")),
                            ownership = Ownership.TENANT,
                        ),
                        AggregateManifest(
                            name = "notes",
                            state = StateManifest(Manifest.schemaRef("Notes")),
                            ownership = Ownership.OWNER,
                        ),
                    ),
                ),
            ),
        )
        val docPolicy: AccessPolicy<DocumentState> = accessPolicy { readWrite { allowAll() } }
        val access = AccessPolicies.of(
            manifest = manifest,
            contexts = setOf("docs"),
            policies = listOf(docPolicy),
            aggregatesOf = { state -> if (state == DocumentState::class.java) listOf(documentType) else emptyList() },
        )
        return DatasetVisibility.of(access, QueryOwnership.of(manifest))
    }

    @Test
    fun `policy-aware visibility allows governed bound datasets without owner or space columns and enforces tenant`() {
        val visibility = policyAwareVisibility()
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
            VisibilityCase("governed bound + owner caller", accessGoverned, ownerScoped, true),
            VisibilityCase("governed bound + space caller", accessGoverned, spaceScoped, true),
            VisibilityCase("governed bound + owner+space caller", accessGoverned, ownerAndSpace, true),
            VisibilityCase(
                "tenantless governed + default tenant",
                tenantlessAccessGoverned,
                defaultTenantOwnerAndSpace,
                true,
            ),
            VisibilityCase("tenantless governed + other tenant", tenantlessAccessGoverned, ownerAndSpace, false),
            VisibilityCase(
                "tenantless governed + cross-tenant ALL",
                tenantlessAccessGoverned,
                crossTenantAllOwner,
                true,
            ),
            VisibilityCase(
                "tenantless governed + cross-tenant other",
                tenantlessAccessGoverned,
                crossTenantOtherOnly,
                false,
            ),
            VisibilityCase("tenant-owned bound + owner caller", tenantOwnedBound, ownerScoped, true),
            VisibilityCase("tenant-owned bound + space caller", tenantOwnedBound, spaceScoped, false),
            VisibilityCase("governed bound + caller without an owner", accessGoverned, guest, true),
            VisibilityCase("tenant-owned bound + caller without an owner", tenantOwnedBound, guest, true),
            VisibilityCase("hosted ungoverned + same primary", hostedUngovernedSamePrimary, ownerScoped, false),
            VisibilityCase("remote bound + same primary", remoteSamePrimary, ownerAndSpace, true),
        )
        assertCases(cases, visibility)
    }

    @Test
    fun `DEFAULT visibility hides bound datasets without a policy when owner or space columns are missing`() {
        val cases = listOf(
            VisibilityCase("ungoverned bound + tenant-level caller", accessGoverned, tenantLevel, true),
            VisibilityCase("ungoverned bound + caller without an owner", accessGoverned, guest, false),
            VisibilityCase("ungoverned bound + owner caller", accessGoverned, ownerScoped, false),
            VisibilityCase("ungoverned bound + space caller", accessGoverned, spaceScoped, false),
            VisibilityCase("ungoverned bound + owner+space caller", accessGoverned, ownerAndSpace, false),
            VisibilityCase("ungoverned bound with owner col + owner caller", boundWithOwnerOnly, ownerScoped, true),
            VisibilityCase("ungoverned bound with owner col + space caller", boundWithOwnerOnly, spaceScoped, false),
            VisibilityCase("ungoverned bound + other primary + tenant", boundWithOtherPrimary, tenantLevel, true),
            VisibilityCase("ungoverned bound + other primary + owner", boundWithOtherPrimary, ownerScoped, false),
            VisibilityCase("ungoverned bound + other primary + space", boundWithOtherPrimary, spaceScoped, false),
            VisibilityCase("unbound primary source + owner+space caller", unboundPrimary, ownerAndSpace, true),
            VisibilityCase("unbound left-only source + tenant caller", unboundLeftOnly, tenantLevel, true),
            VisibilityCase("unbound left-only source + owner caller", unboundLeftOnly, ownerScoped, false),
        )
        assertCases(cases, DatasetVisibility.DEFAULT)
    }

    @Test
    fun `DEFAULT visibility keeps owner and space column requirements for unbound datasets`() {
        val cases = listOf(
            VisibilityCase("unbound tenant-only + tenant-level caller is visible", tenantOnly, tenantLevel, true),
            VisibilityCase("unbound tenant-only + caller without an owner is hidden", tenantOnly, guest, false),
            VisibilityCase("unbound owner-only + caller without an owner is visible", ownerOnly, guest, true),
            VisibilityCase("unbound tenant-only + owner caller stays hidden", tenantOnly, ownerScoped, false),
            VisibilityCase("unbound tenant-only + space caller stays hidden", tenantOnly, spaceScoped, false),
            VisibilityCase("unbound owner-only + owner caller stays visible", ownerOnly, ownerScoped, true),
            VisibilityCase("unbound owner-only + owner+space caller stays hidden", ownerOnly, ownerAndSpace, false),
        )
        assertCases(cases, DatasetVisibility.DEFAULT)
    }

    private fun assertCases(cases: List<VisibilityCase>, visibility: DatasetVisibility) {
        cases.forEach { case ->
            visibility.visible(case.dataset, case.caller)
                .assert()
                .describedAs(case.label)
                .isEqualTo(case.expected)
        }
    }
}
