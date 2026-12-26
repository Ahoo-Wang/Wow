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

package me.ahoo.wow.analytics.catalog.server

import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContract
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceReference
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.domain.CatalogApprovals
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogRow
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogTrust
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTable
import me.ahoo.wow.analytics.catalog.testing.MemoryWarehouse
import me.ahoo.wow.analytics.catalog.testing.MemoryWarehouseConfiguration
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.manifest.Manifest
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

/**
 * End-to-end HTTP checks for #10492: every approver decision in [AnalyticsCatalogAuthorizer.ROLES] requires an
 * explicit `If-Match` version (428 `analytics.catalog.version-required`), `ApproveSensitivityChange` requires a
 * non-empty `keys` list, 403/404/retries still behave as before, and non-approval commands stay unconditional.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ApprovalPreconditionsServerTest {
    private val node = startCatalog(
        "wow.analytics.catalog.trusted-writers.wow_sink" to "shop",
        "wow.analytics.catalog.refresh-interval" to "200ms",
        "wow.analytics.catalog.datasets.refresh-interval" to "100ms",
        "wow.analytics.catalog.require-publication-approval" to "true",
        sources = listOf(MemoryWarehouseConfiguration::class.java),
    )
    private val warehouse = node.context.getBean(MemoryWarehouse::class.java)

    @AfterAll
    fun close() {
        node.close()
    }

    @Test
    fun `every approver-only command in AnalyticsCatalogAuthorizer ROLES should require If-Match`() {
        val approverCommands = AnalyticsCatalogAuthorizer.ROLES
            .filterValues { AnalyticsCatalogRoles.EDITOR !in it }
            .keys
        approverCommands.assert().containsExactlyInAnyOrder(
            AnalyticsCatalogContract.Source.Commands.MARK_SOURCE_REVIEWED,
            AnalyticsCatalogContract.Source.Commands.APPROVE_SOURCE,
            AnalyticsCatalogContract.Source.Commands.APPROVE_SENSITIVITY_CHANGE,
            AnalyticsCatalogContract.Dataset.Commands.APPROVE_DATASET_PUBLICATION,
            AnalyticsCatalogContract.Dataset.Commands.REFUSE_DATASET_PUBLICATION,
        )

        val (sourceId, datasetId) = prepareExistingRecords("orders_gate", "gated_orders")
        val routes = manifestRoutes()

        approverCommands.forEach { commandType ->
            val route = routes[commandType]
                ?: error("Manifest has no POST route for $commandType.")
            val isSource = commandType.startsWith("${AnalyticsCatalogContext.NAME}.source.")
            val id = if (isSource) sourceId else datasetId
            val path = route.replace("{id}", id)
            val missingPath = route.replace("{id}", if (isSource) "warehouse:missing:none" else "shop.missing")
            val body = validBodyFor(commandType)

            // 403 for unauthorized role before 428.
            node.post(path, body, Who.EDITOR).assertProblem(FORBIDDEN, "wow.auth.forbidden")

            // 404 for missing aggregate before 428.
            node.post(missingPath, body, Who.APPROVER).assertProblem(NOT_FOUND, "wow.aggregate.not-found")

            // Missing If-Match -> 428 analytics.catalog.version-required.
            node.post(path, body, Who.APPROVER)
                .assertProblem(PRECONDITION_REQUIRED, CatalogApprovals.VERSION_REQUIRED)

            // If-Match: * names no version -> 428 analytics.catalog.version-required.
            node.post(path, body, Who.APPROVER, mapOf(WowHeaders.IF_MATCH to "*"))
                .assertProblem(PRECONDITION_REQUIRED, CatalogApprovals.VERSION_REQUIRED)

            // Wrong If-Match -> 412 wow.aggregate.version-mismatch.
            node.post(path, body, Who.APPROVER, mapOf(WowHeaders.IF_MATCH to "\"999\""))
                .assertProblem(PRECONDITION_FAILED, "wow.aggregate.version-mismatch")
        }
    }

    @Test
    fun `ApproveSensitivityChange should reject missing keys as malformed and empty keys as invalid`() {
        warehouse.put(STATE)
        warehouse.rows += stateRow(listOf(PHONE, CARD), "2026-10-19 10:00:00.000")
        val id = AnalyticsCatalogContext.sourceIdOf("warehouse", MemoryWarehouse.DATABASE, STATE.name)
        eventually("the Wow table adopted") {
            node.get("/analytics-catalog/source/$id/state", Who.VIEWER).status == OK
        }
        warehouse.rows += stateRow(listOf(PHONE), "2026-10-19 11:00:00.000", fingerprint = "f-2")
        eventually("the lower row pending") {
            node.state(id)["state"]["pending"].values().map { it.asString() }.contains(CARD.path)
        }
        val tag = node.sourceVersionTag(id)

        // Omitting keys in JSON -> 400 wow.command.malformed.
        node.command(id, "approve-sensitivity-change", "{}", Who.APPROVER, ifMatch = tag)
            .assertProblem(BAD_REQUEST, "wow.command.malformed")

        // Empty keys array -> 400 analytics.catalog.invalid.
        node.command(id, "approve-sensitivity-change", """{"keys":[]}""", Who.APPROVER, ifMatch = tag)
            .assertProblem(BAD_REQUEST, "analytics.catalog.invalid")

        // Naming the pending key with the current version succeeds, and retrying with the same request id returns it.
        val requestId = "req-approve-card-1"
        val first = node.post(
            "/analytics-catalog/source/$id/approve-sensitivity-change",
            """{"keys":["${CARD.path}"]}""",
            Who.APPROVER,
            mapOf(WowHeaders.IF_MATCH to tag, WowHeaders.REQUEST_ID to requestId),
        ).assertOk()
        val retry = node.post(
            "/analytics-catalog/source/$id/approve-sensitivity-change",
            """{"keys":["${CARD.path}"]}""",
            Who.APPROVER,
            mapOf(WowHeaders.REQUEST_ID to requestId),
        ).assertOk()
        retry.json["version"].asInt().assert().isEqualTo(first.json["version"].asInt())
    }

    @Test
    fun `approved rollback publishes under the rolled-back version's title while working title differs`() {
        val (sourceId, datasetId) = prepareExistingRecords("orders_rb_title", "rb_title_orders")
        // v1 has title "Orders v1"
        val defV1 = """{"sources":[{"alias":"o","sourceId":"$sourceId"}],"subject":"o",""" +
            """"columns":[{"name":"amount","from":"o.amount"}]}"""
        node.datasetCommand(
            datasetId,
            "revise-dataset",
            """{"definition":$defV1,"title":"Orders v1"}""",
            Who.EDITOR,
        ).assertOk()
        node.datasetCommand(datasetId, "publish-dataset", "{}", Who.EDITOR).assertOk()
        node.datasetCommand(
            datasetId,
            "approve-dataset-publication",
            "{}",
            Who.APPROVER,
            ifMatch = node.datasetVersionTag(datasetId),
        ).assertOk()

        // Publish "Orders draft" as v2, revise working title to "Orders working", then request rollback to v1
        node.datasetCommand(
            datasetId,
            "revise-dataset",
            """{"definition":$defV1,"title":"Orders draft"}""",
            Who.EDITOR,
        ).assertOk()
        node.datasetCommand(datasetId, "publish-dataset", "{}", Who.EDITOR).assertOk()
        node.datasetCommand(
            datasetId,
            "approve-dataset-publication",
            "{}",
            Who.APPROVER,
            ifMatch = node.datasetVersionTag(datasetId),
        ).assertOk()
        node.datasetCommand(
            datasetId,
            "revise-dataset",
            """{"definition":$defV1,"title":"Orders working"}""",
            Who.EDITOR,
        ).assertOk()

        node.datasetCommand(datasetId, "rollback-dataset", """{"version":1}""", Who.EDITOR).assertOk()
        val pending = node.get("/analytics-catalog/dataset/$datasetId/state", Who.VIEWER).assertOk().json["state"]
        pending["requestTitle"].asString().assert().isEqualTo("Orders v1")
        pending["title"].asString().assert().isEqualTo("Orders working")

        node.datasetCommand(
            datasetId,
            "approve-dataset-publication",
            "{}",
            Who.APPROVER,
            ifMatch = node.datasetVersionTag(datasetId),
        ).assertOk()
        val after = node.get("/analytics-catalog/dataset/$datasetId/state", Who.VIEWER).assertOk().json["state"]
        after["current"].asInt().assert().isEqualTo(3)
        after["versions"][2]["artifact"]["title"].asString().assert().isEqualTo("Orders v1")
        after["title"].asString().assert().isEqualTo("Orders working")
        after.hasNonNull("requestTitle").assert().isFalse()
    }

    @Test
    fun `non-approval dataset commands should keep accepting requests without If-Match`() {
        val (sourceId, datasetId) = prepareExistingRecords("orders_open", "open_orders")
        node.datasetCommand(
            datasetId,
            "approve-dataset-publication",
            "{}",
            Who.APPROVER,
            ifMatch = node.datasetVersionTag(datasetId),
        ).assertOk()
        node.datasetCommand(datasetId, "publish-dataset", "{}", Who.EDITOR).assertOk()
        node.datasetCommand(datasetId, "rollback-dataset", """{"version":1}""", Who.EDITOR).assertOk()
        node.datasetCommand(datasetId, "retire-dataset", "{}", Who.EDITOR).assertOk()
        node.command(sourceId, "revise-source", """{"tenantColumn":"tenant"}""", Who.EDITOR).assertOk()
    }

    private fun prepareExistingRecords(tableName: String, datasetName: String): Pair<String, String> {
        val table = WarehouseTable(
            MemoryWarehouse.DATABASE,
            tableName,
            "uuid-$tableName",
            "MergeTree",
            listOf(SourceColumn("tenant", "String"), SourceColumn("amount", "Int64")),
            TableReadMode.DIRECT,
        )
        warehouse.put(table)
        val sourceId = AnalyticsCatalogContext.sourceIdOf("warehouse", MemoryWarehouse.DATABASE, tableName)
        node.command(sourceId, "draft-source", """{"database":"${MemoryWarehouse.DATABASE}","table":"$tableName"}""")
            .assertOk()
        node.command(sourceId, "revise-source", """{"tenantColumn":"tenant"}""", Who.EDITOR).assertOk()
        node.command(sourceId, "review-source-sensitivity", """{"fields":[{"path":"tenant"}]}""", Who.EDITOR)
            .assertOk()
        node.command(sourceId, "mark-source-reviewed", "{}", Who.APPROVER, ifMatch = node.sourceVersionTag(sourceId))
            .assertOk()

        val datasetId = AnalyticsCatalogContext.datasetIdOf("shop", datasetName)
        val draft = """{"context":"shop","name":"$datasetName","definition":{"sources":""" +
            """[{"alias":"o","sourceId":"$sourceId"}],"subject":"o","columns":[{"name":"amount","from":"o.amount"}]}}"""
        node.datasetCommand(datasetId, "draft-dataset", draft, Who.EDITOR).assertOk()
        node.datasetCommand(datasetId, "publish-dataset", "{}", Who.EDITOR).assertOk()
        return sourceId to datasetId
    }

    private fun manifestRoutes(): Map<String, String> {
        val manifest = node.context.getBean(Manifest::class.java)
        return buildMap {
            manifest.contexts.forEach { context ->
                context.aggregates.forEach { aggregate ->
                    aggregate.commands.forEach { command ->
                        val route = command.routes.firstOrNull { it.method == "POST" }?.path
                        if (route != null) {
                            put("${context.name}.${aggregate.name}.${command.name}", route)
                        }
                    }
                }
            }
        }
    }

    private fun validBodyFor(commandType: String): String = when (commandType) {
        AnalyticsCatalogContract.Source.Commands.APPROVE_SENSITIVITY_CHANGE -> """{"keys":["state.card"]}"""
        AnalyticsCatalogContract.Dataset.Commands.REFUSE_DATASET_PUBLICATION -> """{"reason":"not approved"}"""
        else -> "{}"
    }

    private companion object {
        const val OK = 200
        const val BAD_REQUEST = 400
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        const val PRECONDITION_FAILED = 412
        const val PRECONDITION_REQUIRED = 428

        val STATE = WarehouseTable(
            MemoryWarehouse.DATABASE,
            "shop__gate_order__state",
            "uuid-gate-state",
            "ReplacingMergeTree",
            listOf(SourceColumn("tenant_id", "String"), SourceColumn("state", "String")),
            TableReadMode.FINAL,
        )
        val PHONE = FieldSensitivity("state.phone", SensitivityLevel.DISPLAY)
        val CARD = FieldSensitivity("state.card", SensitivityLevel.CONFIDENTIAL)

        fun stateRow(sensitive: List<FieldSensitivity>, writtenAt: String, fingerprint: String = "f-1"): CatalogRow =
            CatalogRow(
                database = STATE.database,
                table = STATE.name,
                tableUuid = STATE.uuid,
                role = "state",
                service = "shop-service",
                context = "shop",
                aggregate = "order",
                ownership = "OWNER",
                tenantColumn = "tenant_id",
                ownerColumn = "",
                spaceColumn = "",
                sensitive = sensitive,
                references = listOf(SourceReference("state.memberId", "crm", "member")),
                eventRevisions = emptyMap(),
                fingerprint = fingerprint,
                columnsHash = CatalogTrust.columnsHash(STATE.columns),
                columns = STATE.columns,
                writtenAt = writtenAt,
                writer = "wow_sink",
                access = "default",
            )
    }
}
