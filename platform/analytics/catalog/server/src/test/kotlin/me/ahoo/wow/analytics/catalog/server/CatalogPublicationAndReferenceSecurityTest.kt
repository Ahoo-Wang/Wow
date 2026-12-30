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

@file:OptIn(ExperimentalWowApi::class, InternalWowApi::class, WowSpi::class)

package me.ahoo.wow.analytics.catalog.server

import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompilation
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompiler
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetRejections
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogRow
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogTrust
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTable
import me.ahoo.wow.analytics.catalog.testing.MemoryWarehouse
import me.ahoo.wow.analytics.catalog.testing.MemoryWarehouseConfiguration
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.policy.DatasetPolicyDecision
import me.ahoo.wow.query.policy.DatasetPolicyResolver
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.spi.auth.Authorization
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import tools.jackson.databind.json.JsonMapper

/**
 * Red-Before-Fix verification for server-side catalog defects:
 * - S3b1-01: `redact: true` preserved through row parser -> source -> compiler -> publication sensitivity.
 * - S3b1-02: invalid column semantics rejected at publish time rather than withheld with 409 on subscribers.
 * - G6-H1: reference action routes enforce dataset visibility, ReadAuthorizer, and DatasetPolicyResolver.
 */
class CatalogPublicationAndReferenceSecurityTest {
    private val mapper = JsonMapper.builder().build()

    @Test
    fun `redact true on protected non-text columns is preserved to PublicationSensitivity`() {
        val row = ClickHouseWarehouseCatalog.catalogRowOf(mapper.readTree(REDACTED_ACCOUNT_ROW_JSON))
        val sourceId = AnalyticsCatalogContext.sourceIdOf("warehouse", "db", "shop__account__state")
        val source = adoptedAccountSource(row)
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("a", sourceId)),
            subject = "a",
            columns = listOf(
                DatasetColumn("vip", from = "a.vip"),
                DatasetColumn("pin", from = "a.pin"),
            ),
        )
        val compiled = DatasetCompiler.compile(
            context = "shop",
            name = "accounts",
            version = 1,
            database = "bi",
            definition = definition,
            sources = mapOf(sourceId to source),
        ) as DatasetCompilation.Compiled
        val publication = PublishedDatasetDescriptors.fromArtifact(
            compiled.artifact.copy(
                columns = listOf(
                    SourceColumn("tenant_id", "String"),
                    SourceColumn("vip", "String"),
                    SourceColumn("pin", "String"),
                ),
            ),
        )
        publication.schema.fields.getValue("vip").sensitive!!.redact.assert().isTrue()
        publication.schema.fields.getValue("pin").sensitive!!.redact.assert().isTrue()
    }

    private fun adoptedAccountSource(row: CatalogRow): SourceState = SourceState().apply {
        onSourcing(
            WowEnrichmentAdopted(
                connection = "warehouse",
                engine = "clickhouse",
                database = "db",
                table = "shop__account__state",
                tableUuid = "00000000-0000-0000-0000-000000000002",
                tableEngine = "ReplacingMergeTree",
                columns = row.columns,
                describedColumns = row.columns,
                tenantColumn = "tenant_id",
                sensitivity = row.sensitive,
                references = emptyList(),
                tableReadMode = TableReadMode.FINAL,
                enrichment = WowEnrichment(
                    service = "shop",
                    context = "shop",
                    aggregate = "account",
                    role = "state_flat",
                    ownership = "TENANT",
                    fingerprint = "fp-redact-1",
                    writer = "wow_sink",
                    writtenAt = "2026-12-01 10:00:00.000",
                    access = "default",
                ),
            ),
        )
    }

    @Test
    fun `publishing a dataset with incompatible column semantic is rejected at publish time`() {
        startCatalog(
            "wow.analytics.catalog.watch.enabled" to "false",
            sources = listOf(MemoryWarehouseConfiguration::class.java),
        ).use { node ->
            val warehouse = node.context.getBean(MemoryWarehouse::class.java)
            val table = WarehouseTable(
                MemoryWarehouse.DATABASE,
                "bad_semantic_orders",
                "uuid-bad-sem",
                "MergeTree",
                listOf(SourceColumn("tenant", "String"), SourceColumn("label", "String")),
                TableReadMode.DIRECT,
            )
            warehouse.put(table)
            val sourceId = AnalyticsCatalogContext.sourceIdOf("warehouse", MemoryWarehouse.DATABASE, table.name)
            node.command(
                sourceId,
                "draft-source",
                """{"database":"${MemoryWarehouse.DATABASE}","table":"${table.name}"}"""
            )
                .assertOk()
            node.command(sourceId, "revise-source", """{"tenantColumn":"tenant"}""").assertOk()
            node.command(
                sourceId,
                "review-source-sensitivity",
                """{"fields":[{"path":"tenant"},{"path":"label"}]}""",
            ).assertOk()
            node.command(
                sourceId,
                "mark-source-reviewed",
                "{}",
                Who.APPROVER,
                ifMatch = node.sourceVersionTag(sourceId)
            )
                .assertOk()

            val datasetId = AnalyticsCatalogContext.datasetIdOf("shop", "bad_money")
            val definition = """{
                "sources":[{"alias":"o","sourceId":"$sourceId"}],
                "subject":"o",
                "columns":[{
                    "name":"label",
                    "from":"o.label",
                    "semantic":{"type":"${DatasetColumnSemantic.MONEY}","currency":"USD","scale":2}
                }]
            }"""
            node.datasetCommand(
                datasetId,
                "draft-dataset",
                """{"context":"shop","name":"bad_money","definition":$definition}""",
                Who.EDITOR,
            ).assertOk()
            node.datasetCommand(datasetId, "publish-dataset", "{}", Who.EDITOR)
                .assertProblem(400, DatasetRejections.DEFINITION_INVALID)
        }
    }

    @Configuration(proxyBeanMethods = false)
    class ReferencePolicyTestConfig {
        @Bean
        fun denyDatasetReadAuthorizer(): ReadAuthorizer = ReadAuthorizer { caller, read ->
            if (read.ref is QueryModelRef.Dataset && caller.subject == "blocked-reader") {
                Authorization.Denied.of("blocked-reader may not read datasets")
            } else {
                Authorization.Allowed
            }
        }

        @Bean
        fun denyDatasetPolicyResolver(): DatasetPolicyResolver = DatasetPolicyResolver { caller, _, _ ->
            if (caller.subject == "blocked-policy") {
                DatasetPolicyDecision.deny()
            } else {
                DatasetPolicyDecision.ALLOW
            }
        }
    }

    @Test
    fun `reference action routes refuse callers denied by ReadAuthorizer or DatasetPolicyResolver with 404`() {
        startCatalog(
            "wow.analytics.catalog.trusted-writers.wow_sink" to "crm",
            "wow.analytics.catalog.refresh-interval" to "200ms",
            "wow.analytics.catalog.datasets.refresh-interval" to "100ms",
            sources = listOf(MemoryWarehouseConfiguration::class.java, ReferencePolicyTestConfig::class.java),
        ).use { node ->
            val datasetId = publishInvoicesDataset(node)
            val served = node.context.getBean(QueryDatasets::class.java)
            eventually("the invoices served by the node") { served[DatasetName.of("shop", "invoices")] != null }

            val blockedReader = Who.of("blocked-reader", "analytics.catalog.viewer")
            val blockedPolicy = Who.of("blocked-policy", "analytics.catalog.viewer")
            node.get("/analytics-catalog/datasets/$datasetId/reference-actions", blockedReader)
                .assertProblem(404, ReferenceActionErrors.DATASET_NOT_SERVED)
            node.get("/analytics-catalog/datasets/$datasetId/reference-actions", blockedPolicy)
                .assertProblem(404, ReferenceActionErrors.DATASET_NOT_SERVED)
        }
    }

    private fun publishInvoicesDataset(node: CatalogNode): String {
        val warehouse = node.context.getBean(MemoryWarehouse::class.java)
        adoptMemberSource(node, warehouse)
        val invoicesTable = WarehouseTable(
            MemoryWarehouse.DATABASE,
            "invoices",
            "uuid-invoices",
            "MergeTree",
            listOf(
                SourceColumn("tenant", "String"),
                SourceColumn("member_id", "String"),
                SourceColumn("total", "Decimal(18, 2)"),
            ),
            TableReadMode.DIRECT,
        )
        warehouse.put(invoicesTable)
        val sourceId = AnalyticsCatalogContext.sourceIdOf("warehouse", MemoryWarehouse.DATABASE, invoicesTable.name)
        node.command(sourceId, "draft-source", """{"database":"${MemoryWarehouse.DATABASE}","table":"invoices"}""")
            .assertOk()
        node.command(
            sourceId,
            "revise-source",
            """{"tenantColumn":"tenant","references":[{"path":"member_id","context":"crm","aggregate":"member"}]}""",
        ).assertOk()
        node.command(sourceId, "review-source-sensitivity", """{"fields":[{"path":"tenant"},{"path":"member_id"}]}""")
            .assertOk()
        node.command(
            sourceId,
            "mark-source-reviewed",
            "{}",
            Who.APPROVER,
            ifMatch = node.sourceVersionTag(sourceId),
        ).assertOk()
        val datasetId = AnalyticsCatalogContext.datasetIdOf("shop", "invoices")
        val definition = """{"sources":[{"alias":"i","sourceId":"$sourceId"}],"subject":"i",""" +
            """"columns":[{"name":"member","from":"i.member_id"},{"name":"total","from":"i.total"}]}"""
        node.datasetCommand(
            datasetId,
            "draft-dataset",
            """{"context":"shop","name":"invoices","definition":$definition}""",
            Who.EDITOR,
        ).assertOk()
        node.datasetCommand(datasetId, "publish-dataset", "{}", Who.EDITOR).assertOk()
        return datasetId
    }

    private fun adoptMemberSource(node: CatalogNode, warehouse: MemoryWarehouse) {
        val memberTable = WarehouseTable(
            MemoryWarehouse.DATABASE,
            "crm__member__state",
            "uuid-member-state",
            "ReplacingMergeTree",
            listOf(SourceColumn("tenant_id", "String"), SourceColumn("state", "String")),
            TableReadMode.FINAL,
        )
        warehouse.put(memberTable)
        warehouse.rows += CatalogRow(
            database = memberTable.database,
            table = memberTable.name,
            tableUuid = memberTable.uuid,
            role = "state",
            service = "crm-service",
            context = "crm",
            aggregate = "member",
            ownership = "OWNER",
            tenantColumn = "tenant_id",
            ownerColumn = "",
            spaceColumn = "",
            sensitive = emptyList(),
            references = emptyList(),
            eventRevisions = emptyMap(),
            fingerprint = "f-1",
            columnsHash = CatalogTrust.columnsHash(memberTable.columns),
            columns = memberTable.columns,
            writtenAt = "2026-10-19 10:00:00.000",
            writer = "wow_sink",
            access = "default",
        )
        val membersId = AnalyticsCatalogContext.sourceIdOf("warehouse", MemoryWarehouse.DATABASE, memberTable.name)
        eventually("members adopted") {
            node.get("/analytics-catalog/source/$membersId/state", Who.VIEWER).status == 200
        }
    }

    private companion object {
        const val REDACTED_ACCOUNT_ROW_JSON = """{
            "format":1,"database":"db","table":"shop__account__state",
            "table_uuid":"00000000-0000-0000-0000-000000000002",
            "role":"state_flat","service":"shop","context":"shop","aggregate":"account","ownership":"TENANT",
            "tenant_column":"tenant_id","owner_column":"","space_column":"",
            "sensitive":[
                {"path":"vip","level":"confidential","mask":"{\"redact\":true}","event":"","revision":0},
                {"path":"pin","level":"display","mask":"{\"redact\":true}","event":"","revision":0}
            ],
            "references":[],"event_revisions":{},"fingerprint":"fp-redact-1",
            "columns_hash":"h1",
            "columns":[
                {"name":"tenant_id","type":"String"},
                {"name":"vip","type":"Bool"},
                {"name":"pin","type":"Int64"}
            ],
            "written_at":"2026-12-01 10:00:00.000","writer":"wow_sink","access":"default",
            "declared_paths":[],"access_attributes":[],"access_policy_mode":"","access_policy_digest":"",
            "access_policy_rule":"","path_types":""
        }"""
    }
}
